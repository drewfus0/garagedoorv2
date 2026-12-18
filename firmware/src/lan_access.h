#ifndef GARAGEDOOR_LAN_ACCESS_H
#define GARAGEDOOR_LAN_ACCESS_H

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

// Per-user LAN access (LAN API v2). The device holds one random key per user who may use the LAN,
// with that user's access level. Levels mirror the Firebase grants; global admins rank highest.
typedef enum {
    LAN_LEVEL_NONE = 0,
    LAN_LEVEL_TOGGLE = 1,
    LAN_LEVEL_OTA_REBOOT = 2,
    LAN_LEVEL_MANAGE_USERS = 3,
    LAN_LEVEL_ADMIN = 4
} LanLevel;

#define LAN_MAX_USERS     32U
#define LAN_UID_MAX_LEN   128U
#define LAN_KEY_HEX_LEN   64U

// Level from the two values the device reads from Firebase: the user's
// /accessControl/users/<uid>/role ("admin" wins) and /accessControl/users/<uid>/devices/<deviceId>.
// NULL or unknown strings count as no access.
LanLevel lan_level_from_firebase(const char *role, const char *grant);

// A string value as FirebaseClient's RealtimeDatabaseResult::to<String>() returns it: a JSON string
// arrives with its quotes already stripped ("admin" -> admin), and a missing node as null. Returns
// the value, or NULL for a missing node / empty payload. A payload still in quotes is also accepted.
// Copies into `out` (out_len bytes, truncating).
const char *lan_rtdb_string(const char *payload, char *out, size_t out_len);

// Adoption proof (design phase 3): lowercase hex HMAC-SHA256 keyed with the setup WiFi password from
// the sticker over "adopt\n" + deviceId + "\n" + uid. The admin's app recomputes it from the sticker
// to confirm a pending record came from the real device. `out_hex` needs 65 bytes.
void lan_adoption_proof(const char *ap_password, const char *device_id, const char *uid, char out_hex[65]);

// Wire names used in /lan_keys.json: "toggle", "ota_reboot", "manage_users", "admin" ("none" for 0).
const char *lan_level_str(LanLevel level);
LanLevel lan_level_parse(const char *wire);

// A uid may go into the signed message and an HTTP header, so only Firebase-style ids are accepted:
// 1..LAN_UID_MAX_LEN characters from [A-Za-z0-9_.-].
bool lan_uid_is_valid(const char *uid);

// 64 lowercase hex characters.
bool lan_key_is_valid(const char *key);

typedef struct {
    bool used;
    uint8_t level;  // LanLevel
    char uid[LAN_UID_MAX_LEN + 1U];
    char key[LAN_KEY_HEX_LEN + 1U];
} LanKeyEntry;

typedef struct {
    LanKeyEntry entries[LAN_MAX_USERS];
} LanKeyTable;

void lan_table_init(LanKeyTable *table);

// Index of `uid`, or -1.
int lan_table_find(const LanKeyTable *table, const char *uid);

// Adds or replaces the entry for `uid`. False on an invalid uid/key/level (NONE is not stored) or a
// full table.
bool lan_table_put(LanKeyTable *table, const char *uid, LanLevel level, const char *key);

// Removes `uid`; true if it was present.
bool lan_table_remove(LanKeyTable *table, const char *uid);

size_t lan_table_count(const LanKeyTable *table);

#ifdef __cplusplus
}
#endif

#endif // GARAGEDOOR_LAN_ACCESS_H
