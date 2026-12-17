#ifndef GARAGEDOOR_OTA_UPDATER_H
#define GARAGEDOOR_OTA_UPDATER_H

#include <Arduino.h>
#include <WiFiClientSecure.h>

enum class OtaResult {
    UPDATED_REBOOTING,
    UP_TO_DATE,
    NOT_CONFIGURED,
    NO_TIME_SYNC,
    MANIFEST_ERROR,
    DOWNLOAD_ERROR,
    HASH_MISMATCH,
    SIGNATURE_INVALID,
    FLASH_ERROR
};

class OtaUpdater {
public:
    void begin(BearSSL::X509List *trustAnchors);

    // Checks hardcoded OTA_BASE_URL/version.json over verified TLS.
    // If a newer semver is available, downloads firmware.bin, verifies exact
    // Content-Length and SHA-256 while flashing, and restarts ONLY on match.
    OtaResult checkAndUpdate();

    static const char *resultStr(OtaResult res);

private:
    BearSSL::X509List *trustAnchors_ = nullptr;
};

#endif // GARAGEDOOR_OTA_UPDATER_H
