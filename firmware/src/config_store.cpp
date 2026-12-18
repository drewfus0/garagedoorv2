#include "config_store.h"

#include <ArduinoJson.h>
#include <LittleFS.h>
#include <WiFi.h>
#include <bootloader_random.h>
#include <esp_mac.h>
#include <esp_random.h>

#include "hmac_auth.h"

#if defined(__has_include) && __has_include("secrets.h")
#include "secrets.h"
#else
#include "secrets.h.example"
#endif

namespace {
constexpr const char *CONFIG_PATH = "/config.json";
constexpr const char *CONFIG_TMP_PATH = "/config.tmp";
constexpr const char *CONFIG_BAK_PATH = "/config.bak";
constexpr const char *CONFIG_CORRUPT_PATH = "/config.corrupt";
constexpr const char *LAST_CMD_PATH = "/last_cmd.txt";
constexpr const char *LAN_KEYS_PATH = "/lan_keys.json";
constexpr const char *LAN_KEYS_TMP_PATH = "/lan_keys.tmp";
constexpr const char *LAN_KEYS_BAK_PATH = "/lan_keys.bak";
} // namespace

void ConfigStore::fillRandomBytes(uint8_t *out, size_t len) {
    // esp_fill_random() is a true RNG only while an entropy source runs: the WiFi/BT radio, or the
    // SAR ADC noise source that bootloader_random_enable() switches on. The first-boot localSecret
    // is generated before WiFi starts, so enable the ADC source for that case.
    bool radioOff = (WiFi.getMode() == WIFI_MODE_NULL);
    if (radioOff) {
        bootloader_random_enable();
    }
    esp_fill_random(out, len);
    if (radioOff) {
        bootloader_random_disable();
    }
}

String ConfigStore::deriveDefaultDeviceId() {
    // Last 3 bytes of the factory (eFuse) MAC, the same scheme the ESP8266 chip ID used, so IDs
    // stay 6 lowercase hex chars (garage-<id>.local, GarageDoor-<id>).
    uint8_t mac[6] = {0};
    esp_efuse_mac_get_default(mac);
    char buf[16];
    snprintf(buf, sizeof(buf), "%02x%02x%02x", mac[3], mac[4], mac[5]);
    return String(buf);
}

String ConfigStore::deriveApPassword(const String &deviceId) {
    // Derive a unique 16-char WPA2 password from ChipID + FACTORY_AP_SALT via HMAC-SHA256.
    const char *salt = FACTORY_AP_SALT;
    uint8_t mac[HMAC_SHA256_BYTES];
    hmac_sha256_raw(
        reinterpret_cast<const uint8_t *>(salt),
        strlen(salt),
        reinterpret_cast<const uint8_t *>(deviceId.c_str()),
        deviceId.length(),
        mac);

    char hex[HMAC_SHA256_HEX_LEN + 1];
    hmac_bytes_to_hex(mac, HMAC_SHA256_BYTES, hex);
    // 16 hex chars satisfies WPA2-PSK (8..63 chars) and is unique per device + factory salt.
    return String(hex).substring(0, 16);
}

bool ConfigStore::begin() {
    // Mounts the "spiffs" data partition from default_16MB.csv.
    if (!LittleFS.begin()) {
        Serial.println(F("[config] LittleFS mount failed; formatting..."));
        if (!LittleFS.format() || !LittleFS.begin()) {
            Serial.println(F("[config] LittleFS mount failed after format"));
            return false;
        }
    }
    mounted_ = true;
    bool ok = load();
    loadLanKeys();
    return ok;
}

void ConfigStore::loadLanKeys() {
    lan_table_init(&lanKeys_);
    for (const char *path : {LAN_KEYS_PATH, LAN_KEYS_TMP_PATH, LAN_KEYS_BAK_PATH}) {
        File file = LittleFS.open(path, "r");
        if (!file) {
            continue;
        }
        JsonDocument doc;
        DeserializationError err = deserializeJson(doc, file);
        file.close();
        if (err || !doc.is<JsonArray>()) {
            Serial.printf("[config] %s unreadable (%s); trying the next copy\n", path, err.c_str());
            continue;
        }
        for (JsonObject entry : doc.as<JsonArray>()) {
            const char *uid = entry["uid"] | "";
            const char *key = entry["key"] | "";
            LanLevel level = lan_level_parse(entry["level"] | "");
            if (!lan_table_put(&lanKeys_, uid, level, key)) {
                Serial.println(F("[config] Skipping an invalid LAN key entry"));
            }
        }
        Serial.printf("[config] Loaded %u LAN user key(s) from %s\n",
                      static_cast<unsigned>(lan_table_count(&lanKeys_)), path);
        return;
    }
}

bool ConfigStore::saveLanKeys() {
    if (!mounted_) {
        return false;
    }
    JsonDocument doc;
    JsonArray arr = doc.to<JsonArray>();
    for (size_t i = 0; i < LAN_MAX_USERS; ++i) {
        const LanKeyEntry &e = lanKeys_.entries[i];
        if (!e.used) {
            continue;
        }
        JsonObject o = arr.add<JsonObject>();
        o["uid"] = e.uid;
        o["level"] = lan_level_str(static_cast<LanLevel>(e.level));
        o["key"] = e.key;
    }
    File tmp = LittleFS.open(LAN_KEYS_TMP_PATH, "w");
    if (!tmp) {
        return false;
    }
    size_t expected = measureJson(doc);
    size_t written = serializeJson(doc, tmp);
    tmp.close();
    if (written != expected) {
        LittleFS.remove(LAN_KEYS_TMP_PATH);
        return false;
    }
    // Same order as save(): keep the current file as the backup, then promote the temp file.
    if (LittleFS.exists(LAN_KEYS_PATH)) {
        LittleFS.remove(LAN_KEYS_BAK_PATH);
        if (!LittleFS.rename(LAN_KEYS_PATH, LAN_KEYS_BAK_PATH)) {
            LittleFS.remove(LAN_KEYS_PATH);
        }
    }
    return LittleFS.rename(LAN_KEYS_TMP_PATH, LAN_KEYS_PATH);
}

// Rollback restores only the touched entry: copying the whole table (~6 KB) would sit on the
// 8 KB loop-task stack.
bool ConfigStore::putLanKey(const char *uid, LanLevel level, const char *key) {
    int existing = lan_table_find(&lanKeys_, uid);
    LanKeyEntry previous = {};
    if (existing >= 0) {
        previous = lanKeys_.entries[existing];
    }
    if (!lan_table_put(&lanKeys_, uid, level, key)) {
        return false;
    }
    if (!saveLanKeys()) {
        if (existing >= 0) {
            lanKeys_.entries[existing] = previous;
        } else {
            lan_table_remove(&lanKeys_, uid);
        }
        return false;
    }
    return true;
}

bool ConfigStore::removeLanKey(const char *uid) {
    int index = lan_table_find(&lanKeys_, uid);
    if (index < 0) {
        return true;  // already gone
    }
    LanKeyEntry previous = lanKeys_.entries[index];
    lan_table_remove(&lanKeys_, uid);
    if (!saveLanKeys()) {
        lanKeys_.entries[index] = previous;
        return false;
    }
    return true;
}

void ConfigStore::applyDefaultsAndBootstrap() {
    bool changed = false;

    if (config_.deviceId.isEmpty()) {
        config_.deviceId = deriveDefaultDeviceId();
        changed = true;
    }

    if (config_.name.isEmpty()) {
        config_.name = F("Garage Door");
        changed = true;
    }

    if (config_.localSecret.length() != HMAC_SECRET_HEX_LEN) {
        config_.localSecret = newLocalSecret();
        changed = true;
    }

    if (config_.apPassword.length() < 8) {
        config_.apPassword = deriveApPassword(config_.deviceId);
        changed = true;
    }

    if (config_.wifiCount == 0 && strlen(BOOTSTRAP_WIFI_SSID) > 0) {
        config_.wifiNetworks[0].ssid = BOOTSTRAP_WIFI_SSID;
        config_.wifiNetworks[0].password = BOOTSTRAP_WIFI_PASSWORD;
        config_.wifiNetworks[0].enabled = true;
        config_.wifiCount = 1;
        changed = true;
    }

    if (config_.firebase.apiKey.isEmpty() && strlen(BOOTSTRAP_FIREBASE_API_KEY) > 0) {
        config_.firebase.apiKey = BOOTSTRAP_FIREBASE_API_KEY;
        changed = true;
    }
    if (config_.firebase.databaseUrl.isEmpty() && strlen(BOOTSTRAP_FIREBASE_DB_URL) > 0) {
        config_.firebase.databaseUrl = BOOTSTRAP_FIREBASE_DB_URL;
        changed = true;
    }
    if (config_.firebase.email.isEmpty() && strlen(BOOTSTRAP_FIREBASE_EMAIL) > 0) {
        config_.firebase.email = BOOTSTRAP_FIREBASE_EMAIL;
        changed = true;
    }
    if (config_.firebase.password.isEmpty() && strlen(BOOTSTRAP_FIREBASE_PASSWORD) > 0) {
        config_.firebase.password = BOOTSTRAP_FIREBASE_PASSWORD;
        changed = true;
    }
    // A bench login from secrets.h was provisioned by hand, so it counts as adopted.
    if (strlen(BOOTSTRAP_FIREBASE_EMAIL) > 0 && config_.firebase.email == BOOTSTRAP_FIREBASE_EMAIL &&
        !config_.firebase.adopted) {
        config_.firebase.registered = true;
        config_.firebase.adopted = true;
        changed = true;
    }

    if (changed && mounted_) {
        save();
    }
}

bool ConfigStore::parseConfigFile(const char *path, DeviceConfig &out) {
    File file = LittleFS.open(path, "r");
    if (!file) {
        return false;
    }
    JsonDocument doc;
    DeserializationError err = deserializeJson(doc, file);
    file.close();
    if (err || !doc.is<JsonObject>()) {
        Serial.printf("[config] %s is unreadable (%s)\n", path, err ? err.c_str() : "not an object");
        return false;
    }

    out = DeviceConfig{};
    out.deviceId = doc["deviceId"] | "";
    out.name = doc["name"] | "";
    out.sensorInverted = doc["sensorInverted"] | false;
    out.localSecret = doc["localSecret"] | "";
    out.apPassword = doc["apPassword"] | "";
    out.lastHandledCommandId = doc["lastHandledCommandId"] | "";

    JsonArray networks = doc["wifiNetworks"].as<JsonArray>();
    out.wifiCount = 0;
    if (!networks.isNull()) {
        for (JsonObject net : networks) {
            if (out.wifiCount >= MAX_WIFI_NETWORKS) {
                break;
            }
            const char *ssid = net["ssid"] | "";
            if (strlen(ssid) == 0) {
                continue;
            }
            WifiNetworkEntry &entry = out.wifiNetworks[out.wifiCount++];
            entry.ssid = ssid;
            entry.password = net["password"] | "";
            entry.enabled = net["enabled"] | true;
        }
    }

    JsonObject fb = doc["firebase"].as<JsonObject>();
    if (!fb.isNull()) {
        out.firebase.apiKey = fb["apiKey"] | "";
        out.firebase.databaseUrl = fb["databaseUrl"] | "";
        out.firebase.email = fb["email"] | "";
        out.firebase.password = fb["password"] | "";
        bool hasLogin = !out.firebase.email.isEmpty() && !out.firebase.password.isEmpty();
        out.firebase.adopted = fb["adopted"] | hasLogin;
        out.firebase.registered = fb["registered"] | out.firebase.adopted;
    }
    return true;
}

bool ConfigStore::load() {
    if (!mounted_) {
        return false;
    }

    config_ = DeviceConfig{};

    // Newest first: the live file, an interrupted save's temp file, then the previous good copy.
    // Falling back keeps localSecret (and WiFi/Firebase settings) instead of silently resetting.
    const char *const candidates[] = {CONFIG_PATH, CONFIG_TMP_PATH, CONFIG_BAK_PATH};
    const char *loadedFrom = nullptr;
    for (const char *path : candidates) {
        if (LittleFS.exists(path) && parseConfigFile(path, config_)) {
            loadedFrom = path;
            break;
        }
    }

    if (loadedFrom == nullptr) {
        bool hadConfig = LittleFS.exists(CONFIG_PATH);
        if (hadConfig) {
            // Keep the broken file for diagnosis instead of overwriting it.
            LittleFS.remove(CONFIG_CORRUPT_PATH);
            LittleFS.rename(CONFIG_PATH, CONFIG_CORRUPT_PATH);
            Serial.println(F("[config] WARNING: /config.json and its backups are unreadable; kept as "
                             "/config.corrupt and starting from defaults. A NEW localSecret will be generated "
                             "and published to Firebase; LAN clients without cloud access must re-enter it."));
        } else {
            Serial.println(F("[config] No /config.json found; initializing defaults"));
        }
        config_ = DeviceConfig{};
        applyDefaultsAndBootstrap();
        return !hadConfig;
    }

    if (strcmp(loadedFrom, CONFIG_PATH) != 0) {
        Serial.printf("[config] Recovered configuration from %s\n", loadedFrom);
    }

    if (LittleFS.exists(LAST_CMD_PATH)) {
        File cmdFile = LittleFS.open(LAST_CMD_PATH, "r");
        if (cmdFile) {
            String storedId = cmdFile.readString();
            cmdFile.close();
            storedId.trim();
            if (!storedId.isEmpty()) {
                config_.lastHandledCommandId = storedId;
            }
        }
    }

    applyDefaultsAndBootstrap();
    if (strcmp(loadedFrom, CONFIG_PATH) != 0) {
        save();  // rewrite /config.json from the recovered copy
    } else if (LittleFS.exists(CONFIG_TMP_PATH)) {
        LittleFS.remove(CONFIG_TMP_PATH);  // leftover from an interrupted save
    }
    return true;
}

bool ConfigStore::save() {
    if (!mounted_) {
        return false;
    }

    JsonDocument doc;
    doc["deviceId"] = config_.deviceId;
    doc["name"] = config_.name;
    doc["sensorInverted"] = config_.sensorInverted;
    doc["localSecret"] = config_.localSecret;
    doc["apPassword"] = config_.apPassword;
    doc["lastHandledCommandId"] = config_.lastHandledCommandId;

    JsonArray networks = doc["wifiNetworks"].to<JsonArray>();
    for (size_t i = 0; i < config_.wifiCount; ++i) {
        JsonObject net = networks.add<JsonObject>();
        net["ssid"] = config_.wifiNetworks[i].ssid;
        net["password"] = config_.wifiNetworks[i].password;
        net["enabled"] = config_.wifiNetworks[i].enabled;
    }

    JsonObject fb = doc["firebase"].to<JsonObject>();
    fb["apiKey"] = config_.firebase.apiKey;
    fb["databaseUrl"] = config_.firebase.databaseUrl;
    fb["email"] = config_.firebase.email;
    fb["password"] = config_.firebase.password;
    fb["registered"] = config_.firebase.registered;
    fb["adopted"] = config_.firebase.adopted;

    File tmp = LittleFS.open(CONFIG_TMP_PATH, "w");
    if (!tmp) {
        Serial.println(F("[config] Failed to open /config.tmp for writing"));
        return false;
    }

    size_t expected = measureJson(doc);
    size_t written = serializeJson(doc, tmp);
    tmp.flush();
    tmp.close();

    if (written == 0 || written != expected) {
        LittleFS.remove(CONFIG_TMP_PATH);
        Serial.printf("[config] Short write of config JSON (%u/%u bytes)\n", written, expected);
        return false;
    }

    // Keep the current file as the backup, then promote the temp file. A power cut at any point
    // leaves at least one of /config.json, /config.tmp, /config.bak readable (see load()).
    if (LittleFS.exists(CONFIG_PATH)) {
        LittleFS.remove(CONFIG_BAK_PATH);
        if (!LittleFS.rename(CONFIG_PATH, CONFIG_BAK_PATH)) {
            LittleFS.remove(CONFIG_PATH);
        }
    }
    if (!LittleFS.rename(CONFIG_TMP_PATH, CONFIG_PATH)) {
        Serial.println(F("[config] Failed to promote /config.tmp to /config.json"));
        return false;
    }

    return true;
}

String ConfigStore::newRandomKey() {
    return newLocalSecret();
}

String ConfigStore::newLocalSecret() {
    uint8_t raw[HMAC_SECRET_BYTES];
    fillRandomBytes(raw, sizeof(raw));
    char hex[HMAC_SECRET_HEX_LEN + 1];
    hmac_bytes_to_hex(raw, sizeof(raw), hex);
    memset(raw, 0, sizeof(raw));
    return String(hex);
}

bool ConfigStore::rotateLocalSecret() {
    String previous = config_.localSecret;
    config_.localSecret = newLocalSecret();
    if (!save()) {
        config_.localSecret = previous;
        return false;
    }
    return true;
}

bool ConfigStore::isEnrolled() const {
    const FirebaseConfig &fb = config_.firebase;
    return fb.adopted && !fb.apiKey.isEmpty() && !fb.databaseUrl.isEmpty() && !fb.email.isEmpty() &&
           !fb.password.isEmpty();
}

bool ConfigStore::startSelfRegistration(const String &email, const String &password) {
    DeviceConfig before = config_;
    config_.firebase.email = email;
    config_.firebase.password = password;
    config_.firebase.registered = false;
    config_.firebase.adopted = false;
    return saveOrRollback(before);
}

bool ConfigStore::markRegistered() {
    DeviceConfig before = config_;
    config_.firebase.registered = true;
    return saveOrRollback(before);
}

bool ConfigStore::markAdopted(const String &name) {
    DeviceConfig before = config_;
    config_.firebase.registered = true;
    config_.firebase.adopted = true;
    if (name.length() > 0 && name.length() <= 64) {
        config_.name = name;
    }
    return saveOrRollback(before);
}

bool ConfigStore::abandonSelfRegistration() {
    DeviceConfig before = config_;
    config_.firebase.email = String();
    config_.firebase.password = String();
    config_.firebase.registered = false;
    config_.firebase.adopted = false;
    return saveOrRollback(before);
}

bool ConfigStore::factoryReset(bool keepWifi) {
    if (!mounted_) {
        return false;
    }
    // Per-user LAN keys go in both modes: a reset device must not keep honouring old users.
    bool ok = true;
    for (const char *path : {LAN_KEYS_PATH, LAN_KEYS_TMP_PATH, LAN_KEYS_BAK_PATH}) {
        if (LittleFS.exists(path) && !LittleFS.remove(path)) {
            Serial.printf("[config] Factory reset could not delete %s\n", path);
            ok = false;
        }
    }
    lan_table_init(&lanKeys_);

    if (keepWifi) {
        DeviceConfig before = config_;
        config_.firebase = FirebaseConfig();
        config_.localSecret = newLocalSecret();
        return saveOrRollback(before) && ok;
    }

    for (const char *path : {CONFIG_PATH, CONFIG_TMP_PATH, CONFIG_BAK_PATH, CONFIG_CORRUPT_PATH, LAST_CMD_PATH}) {
        if (LittleFS.exists(path) && !LittleFS.remove(path)) {
            Serial.printf("[config] Factory reset could not delete %s\n", path);
            ok = false;
        }
    }
    return ok;
}

bool ConfigStore::saveLastHandledCommandId(const String &cmdId) {
    config_.lastHandledCommandId = cmdId;
    if (!mounted_) {
        return false;
    }
    File f = LittleFS.open(LAST_CMD_PATH, "w");
    if (!f) {
        return false;
    }
    f.print(cmdId);
    f.close();
    return true;
}

bool ConfigStore::saveOrRollback(const DeviceConfig &before) {
    if (save()) {
        return true;
    }
    config_ = before;
    return false;
}

bool ConfigStore::upsertWifiNetwork(const String &ssid, const String &password, bool enabled) {
    if (ssid.isEmpty() || ssid.length() > 32 || password.length() > 64) {
        return false;
    }
    const DeviceConfig before = config_;

    for (size_t i = 0; i < config_.wifiCount; ++i) {
        if (config_.wifiNetworks[i].ssid == ssid) {
            if (!password.isEmpty()) {
                config_.wifiNetworks[i].password = password;
            }
            config_.wifiNetworks[i].enabled = enabled;
            return saveOrRollback(before);
        }
    }

    if (config_.wifiCount >= MAX_WIFI_NETWORKS) {
        return false;
    }

    WifiNetworkEntry &entry = config_.wifiNetworks[config_.wifiCount++];
    entry.ssid = ssid;
    entry.password = password;
    entry.enabled = enabled;
    return saveOrRollback(before);
}

bool ConfigStore::removeWifiNetwork(const String &ssid) {
    if (ssid.isEmpty()) {
        return false;
    }

    const DeviceConfig before = config_;
    for (size_t i = 0; i < config_.wifiCount; ++i) {
        if (config_.wifiNetworks[i].ssid == ssid) {
            for (size_t j = i + 1; j < config_.wifiCount; ++j) {
                config_.wifiNetworks[j - 1] = config_.wifiNetworks[j];
            }
            config_.wifiNetworks[config_.wifiCount - 1] = WifiNetworkEntry{};
            config_.wifiCount--;
            return saveOrRollback(before);
        }
    }

    return false;
}
