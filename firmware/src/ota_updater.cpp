#include "ota_updater.h"

#include <ArduinoJson.h>
#include <HTTPClient.h>
#include <Update.h>
#include <WiFi.h>
#include <WiFiClientSecure.h>
#include <mbedtls/pk.h>
#include <mbedtls/sha256.h>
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
constexpr int OTA_TLS_HANDSHAKE_TIMEOUT_SEC = 15;
// Each slice is one HTTP Range request over the kept-alive TLS session. The CDN serves exact
// 206 Partial Content lengths for ranged requests, and a slice is buffered whole before it touches
// flash or the hashes, so a retried slice can never corrupt either.
constexpr uint32_t OTA_RANGE_SLICE_BYTES = 16384U;
constexpr size_t OTA_READ_BUF_BYTES = 4096U;
constexpr uint8_t OTA_CHUNK_MAX_RETRIES = 3U;

// Signed release layout (scripts/release-firmware.sh):
//   app image || RSA-2048 PKCS#1 v1.5 signature over SHA-256(app image) || uint32_le(256)
constexpr size_t OTA_SIGNATURE_BYTES = 256U;
constexpr size_t OTA_TRAILER_BYTES = OTA_SIGNATURE_BYTES + 4U;
constexpr size_t OTA_MIN_IMAGE_BYTES = 64U * 1024U;

// mbedTLS 2.x (Arduino-ESP32 2.x) names the SHA-256 calls *_ret; 3.x dropped the suffix.
#if MBEDTLS_VERSION_NUMBER >= 0x03000000
#define OTA_SHA256_STARTS(ctx) mbedtls_sha256_starts((ctx), 0)
#define OTA_SHA256_UPDATE(ctx, d, n) mbedtls_sha256_update((ctx), (d), (n))
#define OTA_SHA256_FINISH(ctx, out) mbedtls_sha256_finish((ctx), (out))
#else
#define OTA_SHA256_STARTS(ctx) mbedtls_sha256_starts_ret((ctx), 0)
#define OTA_SHA256_UPDATE(ctx, d, n) mbedtls_sha256_update_ret((ctx), (d), (n))
#define OTA_SHA256_FINISH(ctx, out) mbedtls_sha256_finish_ret((ctx), (out))
#endif

class Sha256 {
public:
    Sha256() {
        mbedtls_sha256_init(&ctx_);
        OTA_SHA256_STARTS(&ctx_);
    }
    ~Sha256() { mbedtls_sha256_free(&ctx_); }
    Sha256(const Sha256 &) = delete;
    Sha256 &operator=(const Sha256 &) = delete;

    void update(const uint8_t *data, size_t len) {
        if (len > 0U) {
            OTA_SHA256_UPDATE(&ctx_, data, len);
        }
    }
    void finish(uint8_t out[32]) { OTA_SHA256_FINISH(&ctx_, out); }

private:
    mbedtls_sha256_context ctx_;
};

class PublicKey {
public:
    PublicKey() { mbedtls_pk_init(&pk_); }
    ~PublicKey() { mbedtls_pk_free(&pk_); }
    PublicKey(const PublicKey &) = delete;
    PublicKey &operator=(const PublicKey &) = delete;

    // Accepts only an RSA-2048 key, matching the 256-byte signatures the release script makes.
    bool parsePem(const char *pem) {
        int rc = mbedtls_pk_parse_public_key(
            &pk_, reinterpret_cast<const unsigned char *>(pem), strlen(pem) + 1U);
        return rc == 0 &&
               mbedtls_pk_can_do(&pk_, MBEDTLS_PK_RSA) &&
               mbedtls_pk_get_bitlen(&pk_) == OTA_SIGNATURE_BYTES * 8U;
    }

    bool verifySha256(const uint8_t digest[32], const uint8_t *sig, size_t sigLen) {
        return mbedtls_pk_verify(&pk_, MBEDTLS_MD_SHA256, digest, 32U, sig, sigLen) == 0;
    }

private:
    mbedtls_pk_context pk_;
};

String normalizeBaseUrl(const char *raw) {
    String url(raw ? raw : "");
    url.trim();
    while (url.endsWith("/")) {
        url.remove(url.length() - 1);
    }
    return url;
}

String lastTlsError(WiFiClientSecure &client) {
    char buf[96] = {0};
    int code = client.lastError(buf, sizeof(buf));
    return String(code) + ": " + buf;
}

unsigned long ul(uint32_t v) { return static_cast<unsigned long>(v); }
} // namespace

void OtaUpdater::begin(const char *caBundlePem) {
    caBundlePem_ = caBundlePem;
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
    if (!baseUrl.startsWith("https://") || caBundlePem_ == nullptr) {
        Serial.println(F("[ota] Aborted: OTA_BASE_URL is not configured with https://"));
        return OtaResult::NOT_CONFIGURED;
    }
    // Each board has its own channel, so an image built for other hardware is never offered here.
    String channelUrl = baseUrl + "/" + OTA_BOARD;

    time_t now = time(nullptr);
    if (now < MIN_VALID_EPOCH_SEC) {
        Serial.println(F("[ota] Aborted: NTP time not synced (required for TLS verification)"));
        return OtaResult::NO_TIME_SYNC;
    }

    Serial.printf("[ota] Checking manifest at %s/version.json (freeHeap=%lu maxAlloc=%lu)\n",
                  channelUrl.c_str(),
                  ul(ESP.getFreeHeap()),
                  ul(ESP.getMaxAllocHeap()));

    std::unique_ptr<uint8_t[]> sliceBuf(new (std::nothrow) uint8_t[OTA_RANGE_SLICE_BYTES]);
    if (!sliceBuf) {
        Serial.println(F("[ota] Failed to allocate slice buffer"));
        return OtaResult::FLASH_ERROR;
    }

    // Every image must carry a valid signature from the release key (ota_signing_key.h). The
    // signature is checked after the download and before the new slot is marked bootable.
    PublicKey signingKey;
    if (!signingKey.parsePem(OTA_SIGNING_PUBLIC_KEY_PEM)) {
        Serial.println(F("[ota] Aborted: OTA signing public key failed to parse"));
        return OtaResult::NOT_CONFIGURED;
    }

    WiFiClientSecure client;
    client.setCACert(caBundlePem_);
    client.setHandshakeTimeout(OTA_TLS_HANDSHAKE_TIMEOUT_SEC);

    HTTPClient http;
    http.setReuse(true);
    http.setFollowRedirects(HTTPC_DISABLE_FOLLOW_REDIRECTS);
    http.setTimeout(15000);

    String manifestUrl = channelUrl + "/version.json";
    if (!http.begin(client, manifestUrl)) {
        Serial.println(F("[ota] Failed to begin manifest HTTPS request"));
        return OtaResult::MANIFEST_ERROR;
    }

    int code = http.GET();
    if (code != HTTP_CODE_OK) {
        Serial.printf("[ota] Manifest HTTP error: %d (tls %s)\n", code, lastTlsError(client).c_str());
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
    String remoteBoard = doc["board"] | "";
    uint32_t expectedSize = doc["size"] | 0U;
    String expectedSha256 = doc["sha256"] | "";
    String artifactPath = doc["path"] | "firmware.bin";
    expectedSha256.toLowerCase();

    if (remoteVersion.isEmpty() ||
        remoteBoard != OTA_BOARD ||
        !ota_is_safe_filename(artifactPath.c_str()) ||
        !ota_is_valid_sha256_hex(expectedSha256.c_str()) ||
        expectedSize < OTA_MIN_IMAGE_BYTES + OTA_TRAILER_BYTES) {
        Serial.printf("[ota] Manifest failed validation checks (board='%s', expected '%s')\n",
                      remoteBoard.c_str(),
                      OTA_BOARD);
        return OtaResult::MANIFEST_ERROR;
    }

    if (ota_compare_semver(remoteVersion.c_str(), FIRMWARE_VERSION) <= 0) {
        Serial.printf("[ota] Firmware up-to-date (current=%s remote=%s)\n",
                      FIRMWARE_VERSION,
                      remoteVersion.c_str());
        return OtaResult::UP_TO_DATE;
    }

    const uint32_t imageSize = expectedSize - OTA_TRAILER_BYTES;
    uint32_t freeSketch = ESP.getFreeSketchSpace();
    if (imageSize > freeSketch) {
        Serial.printf("[ota] Image too large: %lu > OTA slot %lu\n", ul(imageSize), ul(freeSketch));
        return OtaResult::MANIFEST_ERROR;
    }

    String binUrl = channelUrl + "/" + artifactPath;
    Serial.printf("[ota] Downloading v%s (%lu bytes) from %s\n",
                  remoteVersion.c_str(),
                  ul(expectedSize),
                  binUrl.c_str());

    // Update writes into the inactive OTA slot; the running slot stays bootable until end(true).
    if (!Update.begin(imageSize, U_FLASH)) {
        Serial.printf("[ota] Update.begin failed: error=%u (%s)\n", Update.getError(), Update.errorString());
        return OtaResult::FLASH_ERROR;
    }

    Sha256 fileSha;   // whole signed file, compared with the manifest
    Sha256 imageSha;  // app image only, the message the release key signed
    uint8_t trailer[OTA_TRAILER_BYTES];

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
            snprintf(rangeHdr, sizeof(rangeHdr), "bytes=%lu-%lu", ul(offset), ul(rangeEnd));
            http.addHeader("Range", rangeHdr);
            http.addHeader("Accept-Encoding", "identity");

            int binCode = http.GET();
            int contentLength = http.getSize();
            if (binCode != HTTP_CODE_PARTIAL_CONTENT ||
                contentLength != static_cast<int>(sliceLen)) {
                Serial.printf("[ota] Slice %lu-%lu failed (http=%d len=%d expected=%lu tls %s) attempt %u/%u\n",
                              ul(offset),
                              ul(rangeEnd),
                              binCode,
                              contentLength,
                              ul(sliceLen),
                              lastTlsError(client).c_str(),
                              attempt + 1U,
                              OTA_CHUNK_MAX_RETRIES);
                http.end();
                continue;
            }

            WiFiClient *stream = http.getStreamPtr();
            uint32_t sliceRead = 0;
            uint32_t lastDataMs = millis();
            bool streamFailed = false;

            // Buffer the whole slice before committing to flash/hashes so a partial
            // network retry never corrupts flash or hash state.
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
            }

            http.end();

            if (streamFailed || sliceRead != sliceLen) {
                Serial.printf("[ota] Slice %lu-%lu truncated (%lu/%lu), retrying...\n",
                              ul(offset),
                              ul(rangeEnd),
                              ul(sliceRead),
                              ul(sliceLen));
                continue;
            }

            fileSha.update(sliceBuf.get(), sliceLen);

            // Split the slice at the image/trailer boundary: image bytes go to flash and the
            // signed-message hash, trailer bytes (signature + length) are kept aside.
            uint32_t imagePart = 0;
            if (offset < imageSize) {
                imagePart = imageSize - offset;
                if (imagePart > sliceLen) {
                    imagePart = sliceLen;
                }
            }
            if (imagePart > 0U) {
                imageSha.update(sliceBuf.get(), imagePart);
                size_t written = Update.write(sliceBuf.get(), imagePart);
                if (written != imagePart) {
                    Serial.printf("[ota] Flash write error at %lu/%lu (err=%u %s)\n",
                                  ul(offset),
                                  ul(imageSize),
                                  Update.getError(),
                                  Update.errorString());
                    Update.abort();
                    return OtaResult::FLASH_ERROR;
                }
            }
            if (imagePart < sliceLen) {
                uint32_t trailerOffset = offset + imagePart - imageSize;
                memcpy(trailer + trailerOffset, sliceBuf.get() + imagePart, sliceLen - imagePart);
            }

            offset += sliceLen;
            sliceOk = true;

            ledToggle = !ledToggle;
            digitalWrite(PIN_STATUS_LED, ledToggle ? STATUS_LED_ON : STATUS_LED_OFF);

            uint32_t pct = static_cast<uint32_t>((static_cast<uint64_t>(offset) * 100U) / expectedSize);
            if (pct >= lastPctLogged + 20U || offset == expectedSize) {
                lastPctLogged = pct;
                Serial.printf("[ota] Progress: %lu%% (%lu/%lu bytes, freeHeap=%lu)\n",
                              ul(pct),
                              ul(offset),
                              ul(expectedSize),
                              ul(ESP.getFreeHeap()));
            }
        }

        if (!sliceOk) {
            Serial.printf("[ota] Aborted after retries at %lu/%lu bytes\n", ul(offset), ul(expectedSize));
            Update.abort();
            return OtaResult::DOWNLOAD_ERROR;
        }
    }
    digitalWrite(PIN_STATUS_LED, STATUS_LED_OFF);

    // 1. Manifest SHA-256 over the whole signed file (early integrity check).
    uint8_t fileDigest[32];
    fileSha.finish(fileDigest);
    char fileHex[HMAC_SHA256_HEX_LEN + 1];
    hmac_bytes_to_hex(fileDigest, sizeof(fileDigest), fileHex);
    if (!hmac_constant_time_equal(fileHex, expectedSha256.c_str(), HMAC_SHA256_HEX_LEN)) {
        Serial.printf("[ota] SHA-256 MISMATCH! computed=%s expected=%s, ABORTING!\n",
                      fileHex,
                      expectedSha256.c_str());
        Update.abort();
        return OtaResult::HASH_MISMATCH;
    }

    // 2. Trailer must declare exactly one RSA-2048 signature.
    const uint8_t *lenField = trailer + OTA_SIGNATURE_BYTES;
    uint32_t sigLen = static_cast<uint32_t>(lenField[0]) |
                      (static_cast<uint32_t>(lenField[1]) << 8) |
                      (static_cast<uint32_t>(lenField[2]) << 16) |
                      (static_cast<uint32_t>(lenField[3]) << 24);
    if (sigLen != OTA_SIGNATURE_BYTES) {
        Serial.printf("[ota] SIGNATURE INVALID: unexpected signature length %lu. ABORTING!\n", ul(sigLen));
        Update.abort();
        return OtaResult::SIGNATURE_INVALID;
    }

    // 3. RSA signature by the release key over the app image.
    uint8_t imageDigest[32];
    imageSha.finish(imageDigest);
    if (!signingKey.verifySha256(imageDigest, trailer, OTA_SIGNATURE_BYTES)) {
        Serial.println(F("[ota] SIGNATURE INVALID: image not signed by the release key. ABORTING!"));
        Update.abort();
        return OtaResult::SIGNATURE_INVALID;
    }

    // 4. Update.end() validates the ESP32 image format and only then switches the boot slot.
    Serial.printf("[ota] SHA-256 and signature verified (%s). Finalizing flash...\n", fileHex);
    if (!Update.end(true) || !Update.isFinished()) {
        Serial.printf("[ota] Update.end failed: error=%u (%s)\n", Update.getError(), Update.errorString());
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
