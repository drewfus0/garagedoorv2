#include "lan_access.h"

#include <string.h>

#include "hmac_auth.h"

static bool str_eq(const char *a, const char *b) {
    return a != NULL && b != NULL && strcmp(a, b) == 0;
}

LanLevel lan_level_from_firebase(const char *role, const char *grant) {
    if (str_eq(role, "admin")) {
        return LAN_LEVEL_ADMIN;
    }
    if (str_eq(grant, "manage_users")) {
        return LAN_LEVEL_MANAGE_USERS;
    }
    if (str_eq(grant, "ota_reboot")) {
        return LAN_LEVEL_OTA_REBOOT;
    }
    if (str_eq(grant, "toggle")) {
        return LAN_LEVEL_TOGGLE;
    }
    return LAN_LEVEL_NONE;
}

const char *lan_rtdb_string(const char *payload, char *out, size_t out_len) {
    if (payload == NULL || out == NULL || out_len == 0U) {
        return NULL;
    }
    size_t len = strlen(payload);
    if (len == 0U || strcmp(payload, "null") == 0) {
        return NULL;
    }
    if (len >= 2U && payload[0] == '"' && payload[len - 1U] == '"') {
        ++payload;
        len -= 2U;
    }
    if (len >= out_len) {
        len = out_len - 1U;
    }
    memcpy(out, payload, len);
    out[len] = '\0';
    return out;
}

void lan_adoption_proof(const char *ap_password, const char *device_id, const char *uid, char out_hex[65]) {
    char msg[8U + 16U + LAN_UID_MAX_LEN + 2U];
    size_t n = 0U;
    const char *parts[] = {"adopt\n", device_id != NULL ? device_id : "", "\n", uid != NULL ? uid : ""};
    for (size_t p = 0U; p < sizeof(parts) / sizeof(parts[0]); ++p) {
        size_t len = strlen(parts[p]);
        if (n + len >= sizeof(msg)) {
            len = sizeof(msg) - 1U - n;
        }
        memcpy(msg + n, parts[p], len);
        n += len;
    }
    uint8_t mac[HMAC_SHA256_BYTES];
    const char *key = ap_password != NULL ? ap_password : "";
    hmac_sha256_raw((const uint8_t *)key, strlen(key), (const uint8_t *)msg, n, mac);
    hmac_bytes_to_hex(mac, HMAC_SHA256_BYTES, out_hex);
}

const char *lan_level_str(LanLevel level) {
    switch (level) {
        case LAN_LEVEL_TOGGLE:
            return "toggle";
        case LAN_LEVEL_OTA_REBOOT:
            return "ota_reboot";
        case LAN_LEVEL_MANAGE_USERS:
            return "manage_users";
        case LAN_LEVEL_ADMIN:
            return "admin";
        default:
            return "none";
    }
}

LanLevel lan_level_parse(const char *wire) {
    if (str_eq(wire, "admin")) {
        return LAN_LEVEL_ADMIN;
    }
    return lan_level_from_firebase(NULL, wire);
}

bool lan_uid_is_valid(const char *uid) {
    if (uid == NULL) {
        return false;
    }
    size_t len = strlen(uid);
    if (len == 0U || len > LAN_UID_MAX_LEN) {
        return false;
    }
    for (size_t i = 0U; i < len; ++i) {
        char c = uid[i];
        bool ok = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') ||
                  c == '_' || c == '-' || c == '.';
        if (!ok) {
            return false;
        }
    }
    return true;
}

bool lan_key_is_valid(const char *key) {
    if (key == NULL || strlen(key) != LAN_KEY_HEX_LEN) {
        return false;
    }
    for (size_t i = 0U; i < LAN_KEY_HEX_LEN; ++i) {
        char c = key[i];
        if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f'))) {
            return false;
        }
    }
    return true;
}

void lan_table_init(LanKeyTable *table) {
    if (table != NULL) {
        memset(table, 0, sizeof(*table));
    }
}

int lan_table_find(const LanKeyTable *table, const char *uid) {
    if (table == NULL || uid == NULL) {
        return -1;
    }
    for (size_t i = 0U; i < LAN_MAX_USERS; ++i) {
        if (table->entries[i].used && strcmp(table->entries[i].uid, uid) == 0) {
            return (int)i;
        }
    }
    return -1;
}

bool lan_table_put(LanKeyTable *table, const char *uid, LanLevel level, const char *key) {
    if (table == NULL || !lan_uid_is_valid(uid) || !lan_key_is_valid(key) || level <= LAN_LEVEL_NONE ||
        level > LAN_LEVEL_ADMIN) {
        return false;
    }
    int index = lan_table_find(table, uid);
    if (index < 0) {
        for (size_t i = 0U; i < LAN_MAX_USERS; ++i) {
            if (!table->entries[i].used) {
                index = (int)i;
                break;
            }
        }
    }
    if (index < 0) {
        return false;
    }
    LanKeyEntry *e = &table->entries[index];
    e->used = true;
    e->level = (uint8_t)level;
    strcpy(e->uid, uid);
    strcpy(e->key, key);
    return true;
}

bool lan_table_remove(LanKeyTable *table, const char *uid) {
    int index = lan_table_find(table, uid);
    if (index < 0) {
        return false;
    }
    memset(&table->entries[index], 0, sizeof(table->entries[index]));
    return true;
}

size_t lan_table_count(const LanKeyTable *table) {
    size_t n = 0U;
    if (table == NULL) {
        return 0U;
    }
    for (size_t i = 0U; i < LAN_MAX_USERS; ++i) {
        if (table->entries[i].used) {
            ++n;
        }
    }
    return n;
}
