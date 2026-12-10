#include "ota_updater.h"

#include <ArduinoJson.h>
#include <ESP8266HTTPClient.h>
#include <ESP8266WiFi.h>
#include <Updater.h>
#include <bearssl/bearssl_hash.h>
#include <time.h>

#include "command_guard.h"
#include "hmac_auth.h"
#include "pins.h"
#include "version.h"

#if defined(__has_include) && __has_include("secrets.h")
#include "secrets.h"
#else
#include "secrets.h.example"
#endif

namespace {
constexpr time_t MIN_VALID_EPOCH_SEC = 1700000000L;
constexpr uint32_t OTA_STREAM_TIMEOUT_MS = 15000U;
constexpr size_t OTA_CHUNK_SIZE = 512U;

String normalizeBaseUrl(const char *raw) {
    String url(raw ? raw : "");
    url.trim();
    while (url.endsWith("/")) {
        url.remove(url.length() - 1);
    }
    return url;
}

void toLowerInPlace(String &s) {
    s.toLowerCase();
}
} // namespace

void OtaUpdater::begin(BearSSL::X509List *trustAnchors) {
    trustAnchors_ = trustAnchors;
}

const char *OtaUpdater::resultStr(OtaResult res) {
    switch (res) {
        case OtaResult::UPDATED_REBOOTING: return "updated_rebooting";
        case OtaResult::UP_TO_DATE:        return "up_to_date";
        case OtaResult::NOT_CONFIGURED:    return "not_configured";
        case OtaResult::NO_TIME_SYNC:      return "no_time_sync";
        case OtaResult::MANIFEST_ERROR:    return "manifest_error";
        case OtaResult::DOWNLOAD_ERROR:    return "download_error";
        case OtaResult::HASH_MISMATCH:     return "hash_mismatch";
        case OtaResult::FLASH_ERROR:       return "flash_error";
        default:                           return "unknown";
    }
}

OtaResult OtaUpdater::checkAndUpdate() {
    // Always guarantee relay stays LOW during any OTA attempt.
    digitalWrite(PIN_GARAGE_RELAY, RELAY_INACTIVE_LEVEL);

    String baseUrl = normalizeBaseUrl(OTA_BASE_URL);
    if (!baseUrl.startsWith(F("https://")) || trustAnchors_ == nullptr) {
        Serial.println(F("[ota] Aborted: OTA_BASE_URL is not configured with https://"));
        return OtaResult::NOT_CONFIGURED;
    }

    time_t now = time(nullptr);
    if (now < MIN_VALID_EPOCH_SEC) {
        Serial.println(F("[ota] Aborted: NTP time not synced (required for TLS verification)"));
        return OtaResult::NO_TIME_SYNC;
    }

    Serial.printf("[ota] Checking manifest at %s/version.json (freeHeap=%u)\n",
                  baseUrl.c_str(),
                  ESP.getFreeHeap());

    BearSSL::WiFiClientSecure client;
    client.setTrustAnchors(trustAnchors_);
    client.setX509Time(now);
    client.setBufferSizes(4096, 1024);

    HTTPClient http;
    http.setFollowRedirects(HTTPC_DISABLE_FOLLOW_REDIRECTS);
    http.setTimeout(15000);

    String manifestUrl = baseUrl + F("/version.json");
    if (!http.begin(client, manifestUrl)) {
        Serial.println(F("[ota] Failed to begin manifest HTTPS request"));
        return OtaResult::MANIFEST_ERROR;
    }

    int code = http.GET();
    if (code != HTTP_CODE_OK) {
        Serial.printf("[ota] Manifest HTTP error: %d\n", code);
        http.end();
        return OtaResult::MANIFEST_ERROR;
    }

    String manifestBody = http.getString();
    http.end();

    JsonDocument doc;
    DeserializationError err = deserializeJson(doc, manifestBody);
    if (err) {
        Serial.printf("[ota] Manifest JSON parse error: %s\n", err.c_str());
        return OtaResult::MANIFEST_ERROR;
    }

    String remoteVersion = doc["version"] | "";
    uint32_t expectedSize = doc["size"] | 0U;
    String expectedSha256 = doc["sha256"] | "";
    String artifactPath = doc["path"] | "firmware.bin";
    toLowerInPlace(expectedSha256);

    if (remoteVersion.isEmpty() ||
        !ota_is_safe_filename(artifactPath.c_str()) ||
        !ota_is_valid_sha256_hex(expectedSha256.c_str()) ||
        expectedSize == 0U) {
        Serial.println(F("[ota] Manifest failed validation checks"));
        return OtaResult::MANIFEST_ERROR;
    }

    if (ota_compare_semver(remoteVersion.c_str(), FIRMWARE_VERSION) <= 0) {
        Serial.printf("[ota] Firmware up-to-date (current=%s remote=%s)\n",
                      FIRMWARE_VERSION,
                      remoteVersion.c_str());
        return OtaResult::UP_TO_DATE;
    }

    uint32_t freeSketch = ESP.getFreeSketchSpace();
    if (expectedSize > freeSketch) {
        Serial.printf("[ota] Image too large: %u > freeSketchSpace %u\n", expectedSize, freeSketch);
        return OtaResult::MANIFEST_ERROR;
    }

    String binUrl = baseUrl + "/" + artifactPath;
    Serial.printf("[ota] Downloading v%s (%u bytes) from %s\n",
                  remoteVersion.c_str(),
                  expectedSize,
                  binUrl.c_str());

    if (!http.begin(client, binUrl)) {
        Serial.println(F("[ota] Failed to begin binary HTTPS request"));
        return OtaResult::DOWNLOAD_ERROR;
    }

    int binCode = http.GET();
    if (binCode != HTTP_CODE_OK) {
        Serial.printf("[ota] Binary HTTP error: %d\n", binCode);
        http.end();
        return OtaResult::DOWNLOAD_ERROR;
    }

    int contentLength = http.getSize();
    if (contentLength <= 0 || static_cast<uint32_t>(contentLength) != expectedSize) {
        Serial.printf("[ota] Content-Length mismatch: got %d expected %u\n",
                      contentLength,
                      expectedSize);
        http.end();
        return OtaResult::DOWNLOAD_ERROR;
    }

    if (!Update.begin(expectedSize, U_FLASH)) {
        Serial.printf("[ota] Update.begin failed: error=%u\n", Update.getError());
        http.end();
        return OtaResult::FLASH_ERROR;
    }

    br_sha256_context shaCtx;
    br_sha256_init(&shaCtx);

    WiFiClient *stream = http.getStreamPtr();
    uint8_t buf[OTA_CHUNK_SIZE];
    uint32_t totalRead = 0;
    uint32_t lastDataMs = millis();
    bool ledToggle = false;

    while (totalRead < expectedSize) {
        size_t avail = stream->available();
        if (avail > 0) {
            size_t toRead = expectedSize - totalRead;
            if (toRead > sizeof(buf)) {
                toRead = sizeof(buf);
            }
            if (toRead > avail) {
                toRead = avail;
            }
            int n = stream->readBytes(buf, toRead);
            if (n <= 0) {
                continue;
            }
            lastDataMs = millis();

            br_sha256_update(&shaCtx, buf, static_cast<size_t>(n));
            size_t written = Update.write(buf, static_cast<size_t>(n));
            if (written != static_cast<size_t>(n)) {
                Serial.printf("[ota] Flash write error at %u/%u (err=%u)\n",
                              totalRead,
                              expectedSize,
                              Update.getError());
                Update.end(false);
                http.end();
                return OtaResult::FLASH_ERROR;
            }
            totalRead += static_cast<uint32_t>(n);

            // Fast blink status LED during OTA download.
            ledToggle = !ledToggle;
            digitalWrite(PIN_STATUS_LED, ledToggle ? STATUS_LED_ON : STATUS_LED_OFF);
        } else {
            if (!http.connected() || (uint32_t)(millis() - lastDataMs) >= OTA_STREAM_TIMEOUT_MS) {
                Serial.printf("[ota] Stream aborted early at %u/%u bytes\n", totalRead, expectedSize);
                Update.end(false);
                http.end();
                return OtaResult::DOWNLOAD_ERROR;
            }
            delay(1);
        }
        yield();
    }

    http.end();

    uint8_t computedDigest[32];
    br_sha256_out(&shaCtx, computedDigest);
    char computedHex[HMAC_SHA256_HEX_LEN + 1];
    hmac_bytes_to_hex(computedDigest, sizeof(computedDigest), computedHex);

    if (!hmac_constant_time_equal(computedHex, expectedSha256.c_str(), HMAC_SHA256_HEX_LEN)) {
        Serial.printf("[ota] SHA-256 MISMATCH! computed=%s expected=%s — ABORTING!\n",
                      computedHex,
                      expectedSha256.c_str());
        Update.end(false);
        digitalWrite(PIN_STATUS_LED, STATUS_LED_OFF);
        return OtaResult::HASH_MISMATCH;
    }

    Serial.printf("[ota] SHA-256 verified (%s). Finalizing flash...\n", computedHex);
    if (!Update.end(true) || !Update.isFinished()) {
        Serial.printf("[ota] Update.end failed: error=%u\n", Update.getError());
        return OtaResult::FLASH_ERROR;
    }

    // Guarantee relay stays LOW across reboot.
    digitalWrite(PIN_GARAGE_RELAY, RELAY_INACTIVE_LEVEL);
    Serial.println(F("[ota] Update succeeded! Restarting..."));
    Serial.flush();
    delay(200);
    ESP.restart();
    return OtaResult::UPDATED_REBOOTING;
}
