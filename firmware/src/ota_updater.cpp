#include "ota_updater.h"

#include <ArduinoJson.h>
#include <ESP8266HTTPClient.h>
#include <ESP8266WiFi.h>
#include <Updater.h>
#include <bearssl/bearssl_hash.h>
#include <memory>
#include <time.h>

#include "command_guard.h"
#include "hmac_auth.h"
#include "ota_signing_key.h"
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
// 2048-byte HTTP Range slices keep every TLS record + HTTP header comfortably
// inside BearSSL's 4096-byte RX buffer and align evenly with 4 KB flash sectors.
constexpr uint32_t OTA_RANGE_SLICE_BYTES = 2048U;
constexpr size_t OTA_READ_BUF_BYTES = 512U;
constexpr uint8_t OTA_CHUNK_MAX_RETRIES = 3U;

// Clears Update's signature hooks on every exit path so it never keeps pointers to the
// stack-allocated hash/verifier after checkAndUpdate() returns.
struct UpdateSignatureGuard {
    ~UpdateSignatureGuard() { Update.installSignature(nullptr, nullptr); }
};

String normalizeBaseUrl(const char *raw) {
    String url(raw ? raw : "");
    url.trim();
    while (url.endsWith("/")) {
        url.remove(url.length() - 1);
    }
    return url;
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
        case OtaResult::SIGNATURE_INVALID: return "signature_invalid";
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

    Serial.printf("[ota] Checking manifest at %s/version.json (freeHeap=%u maxBlock=%u)\n",
                  baseUrl.c_str(),
                  ESP.getFreeHeap(),
                  ESP.getMaxFreeBlockSize());

    // Allocate slice buffer BEFORE BearSSL + Update.begin() to avoid heap fragmentation.
    std::unique_ptr<uint8_t[]> sliceBuf(new (std::nothrow) uint8_t[OTA_RANGE_SLICE_BYTES]);
    if (!sliceBuf) {
        Serial.println(F("[ota] Failed to allocate 2 KB slice buffer"));
        return OtaResult::FLASH_ERROR;
    }

    // Parse the pinned RSA public key (PEM kept in flash, copied to heap only for this attempt).
    // Every image must carry a valid signature from the release key; Update.end() verifies it
    // over the whole image before marking it bootable.
    std::unique_ptr<BearSSL::PublicKey> signingKey;
    {
        String pem(FPSTR(OTA_SIGNING_PUBLIC_KEY_PEM));
        signingKey.reset(new (std::nothrow) BearSSL::PublicKey(pem.c_str()));
    }
    if (!signingKey || !signingKey->isRSA()) {
        Serial.println(F("[ota] Aborted: OTA signing public key failed to parse"));
        return OtaResult::NOT_CONFIGURED;
    }
    BearSSL::HashSHA256 signingHash;
    BearSSL::SigningVerifier signingVerifier(signingKey.get());

    BearSSL::WiFiClientSecure client;
    client.setTrustAnchors(trustAnchors_);
    client.setX509Time(now);
    client.setBufferSizes(4096, 1024);

    HTTPClient http;
    http.setReuse(true);
    http.setFollowRedirects(HTTPC_DISABLE_FOLLOW_REDIRECTS);
    http.setTimeout(15000);

    String manifestUrl = baseUrl + F("/version.json");
    if (!http.begin(client, manifestUrl)) {
        Serial.println(F("[ota] Failed to begin manifest HTTPS request"));
        return OtaResult::MANIFEST_ERROR;
    }

    int code = http.GET();
    if (code != HTTP_CODE_OK) {
        char sslErr[96];
        int errCode = client.getLastSSLError(sslErr, sizeof(sslErr));
        Serial.printf("[ota] Manifest HTTP error: %d (sslErr=%d: %s)\n", code, errCode, sslErr);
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
    expectedSha256.toLowerCase();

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

    UpdateSignatureGuard signatureGuard;
    Update.installSignature(&signingHash, &signingVerifier);
    if (!Update.begin(expectedSize, U_FLASH)) {
        Serial.printf("[ota] Update.begin failed: error=%u\n", Update.getError());
        return OtaResult::FLASH_ERROR;
    }

    br_sha256_context shaCtx;
    br_sha256_init(&shaCtx);

    uint32_t offset = 0;
    uint32_t lastPctLogged = 0;
    bool ledToggle = false;

    while (offset < expectedSize) {
        uint32_t sliceLen = expectedSize - offset;
        if (sliceLen > OTA_RANGE_SLICE_BYTES) {
            sliceLen = OTA_RANGE_SLICE_BYTES;
        }
        uint32_t rangeEnd = offset + sliceLen - 1U;

        bool sliceOk = false;
        for (uint8_t attempt = 0; attempt < OTA_CHUNK_MAX_RETRIES && !sliceOk; ++attempt) {
            if (attempt > 0) {
                client.stop();
                delay(200);
            }

            if (!http.begin(client, binUrl)) {
                continue;
            }

            char rangeHdr[48];
            snprintf(rangeHdr, sizeof(rangeHdr), "bytes=%u-%u", offset, rangeEnd);
            http.addHeader(F("Range"), rangeHdr);
            http.addHeader(F("Accept-Encoding"), F("identity"));

            int binCode = http.GET();
            int contentLength = http.getSize();
            if (binCode != HTTP_CODE_PARTIAL_CONTENT ||
                contentLength != static_cast<int>(sliceLen)) {
                char sslErr[96];
                int errCode = client.getLastSSLError(sslErr, sizeof(sslErr));
                Serial.printf("[ota] Slice %u-%u failed (http=%d len=%d expected=%u ssl=%d: %s) attempt %u/%u\n",
                              offset,
                              rangeEnd,
                              binCode,
                              contentLength,
                              sliceLen,
                              errCode,
                              sslErr,
                              attempt + 1U,
                              OTA_CHUNK_MAX_RETRIES);
                http.end();
                continue;
            }

            WiFiClient *stream = http.getStreamPtr();
            uint32_t sliceRead = 0;
            uint32_t lastDataMs = millis();
            bool streamFailed = false;

            // Buffer the 2 KB slice before committing to flash/SHA-256 so a partial
            // network retry never corrupts flash or SHA-256 state.
            while (sliceRead < sliceLen) {
                size_t avail = stream->available();
                if (avail > 0) {
                    size_t toRead = sliceLen - sliceRead;
                    if (toRead > OTA_READ_BUF_BYTES) {
                        toRead = OTA_READ_BUF_BYTES;
                    }
                    if (toRead > avail) {
                        toRead = avail;
                    }
                    int n = stream->readBytes(sliceBuf.get() + sliceRead, toRead);
                    if (n > 0) {
                        sliceRead += static_cast<uint32_t>(n);
                        lastDataMs = millis();
                    }
                } else {
                    if (!http.connected() || (uint32_t)(millis() - lastDataMs) >= OTA_STREAM_TIMEOUT_MS) {
                        streamFailed = true;
                        break;
                    }
                    delay(1);
                }
                yield();
            }

            http.end();

            if (streamFailed || sliceRead != sliceLen) {
                Serial.printf("[ota] Slice %u-%u truncated (%u/%u), retrying...\n",
                              offset,
                              rangeEnd,
                              sliceRead,
                              sliceLen);
                continue;
            }

            br_sha256_update(&shaCtx, sliceBuf.get(), sliceLen);
            size_t written = Update.write(sliceBuf.get(), sliceLen);
            if (written != sliceLen) {
                Serial.printf("[ota] Flash write error at %u/%u (err=%u)\n",
                              offset,
                              expectedSize,
                              Update.getError());
                Update.end(false);
                return OtaResult::FLASH_ERROR;
            }

            offset += sliceLen;
            sliceOk = true;

            ledToggle = !ledToggle;
            digitalWrite(PIN_STATUS_LED, ledToggle ? STATUS_LED_ON : STATUS_LED_OFF);

            uint32_t pct = (offset * 100U) / expectedSize;
            if (pct >= lastPctLogged + 20U || offset == expectedSize) {
                lastPctLogged = pct;
                Serial.printf("[ota] Progress: %u%% (%u/%u bytes, freeHeap=%u)\n",
                              pct,
                              offset,
                              expectedSize,
                              ESP.getFreeHeap());
            }
        }

        if (!sliceOk) {
            Serial.printf("[ota] Aborted after retries at %u/%u bytes\n", offset, expectedSize);
            Update.end(false);
            return OtaResult::DOWNLOAD_ERROR;
        }
    }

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

    Serial.printf("[ota] SHA-256 verified (%s). Verifying signature and finalizing flash...\n", computedHex);
    if (!Update.end(true) || !Update.isFinished()) {
        uint8_t updErr = Update.getError();
        if (updErr == UPDATE_ERROR_SIGN) {
            Serial.println(F("[ota] SIGNATURE INVALID: image not signed by the release key. ABORTING!"));
            digitalWrite(PIN_STATUS_LED, STATUS_LED_OFF);
            return OtaResult::SIGNATURE_INVALID;
        }
        Serial.printf("[ota] Update.end failed: error=%u\n", updErr);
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
