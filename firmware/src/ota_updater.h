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
    void begin(const char *caBundlePem);

    // Checks OTA_BASE_URL/<OTA_BOARD>/version.json over verified TLS. If a newer semver for this
    // board is available, streams the signed image into the inactive OTA slot, verifies its exact
    // length, the manifest SHA-256 and the RSA release signature, and only then switches the boot
    // slot and restarts.
    OtaResult checkAndUpdate();

    static const char *resultStr(OtaResult res);

private:
    const char *caBundlePem_ = nullptr;
};

#endif // GARAGEDOOR_OTA_UPDATER_H
