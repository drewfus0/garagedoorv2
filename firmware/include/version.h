#ifndef GARAGEDOOR_VERSION_H
#define GARAGEDOOR_VERSION_H

#define FIRMWARE_VERSION "2.1.0-alpha.13"
#define LOCAL_API_VERSION 2  // 2: per-user keys (X-User) and access levels

// OTA channel and manifest "board" value. Devices only fetch OTA_BASE_URL/<OTA_BOARD>/version.json
// and refuse a manifest for any other board (scripts/release-firmware.sh writes both).
#define OTA_BOARD "lolin_d32_pro"

#endif // GARAGEDOOR_VERSION_H
