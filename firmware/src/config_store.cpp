#include "config_store.h"

#include <ArduinoJson.h>
#include <ESP8266WiFi.h>
#include <LittleFS.h>
#include <osapi.h>

#include "hmac_auth.h"

#if defined(__has_include) && __has_include("secrets.h")
#include "secrets.h"
#else
#include "secrets.h.example"
#endif

namespace {
constexpr const char *CONFIG_PATH = "/config.json";
constexpr const char *CONFIG_TMP_PATH = "/config.tmp";
constexpr const char *LAST_CMD_PATH = "/last_cmd.txt";
} // namespace

void ConfigStore::fillRandomBytes(uint8_t *out, size_t len) {
    // ESP8266 SDK hardware RNG backed by RF/ADC noise.
    os_get_random(out, len);
}

String ConfigStore::deriveDefaultDeviceId() {
    char buf[16];
    snprintf(buf, sizeof(buf), "%06x", ESP.getChipId() & 0xFFFFFFU);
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
    if (!LittleFS.begin()) {
        Serial.println(F("[config] LittleFS mount failed; formatting..."));
        if (!LittleFS.format() || !LittleFS.begin()) {
            Serial.println(F("[config] LittleFS mount failed after format"));
            return false;
        }
    }
    mounted_ = true;
    return load();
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
        uint8_t raw[HMAC_SECRET_BYTES];
        fillRandomBytes(raw, sizeof(raw));
        char hex[HMAC_SECRET_HEX_LEN + 1];
        hmac_bytes_to_hex(raw, sizeof(raw), hex);
        config_.localSecret = String(hex);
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

    if (changed && mounted_) {
        save();
    }
}

bool ConfigStore::load() {
    if (!mounted_) {
        return false;
    }

    config_ = DeviceConfig{};

    if (!LittleFS.exists(CONFIG_PATH) && LittleFS.exists(CONFIG_TMP_PATH)) {
        Serial.println(F("[config] Recovering /config.json from /config.tmp"));
        if (!LittleFS.rename(CONFIG_TMP_PATH, CONFIG_PATH)) {
            Serial.println(F("[config] Failed to promote /config.tmp to /config.json"));
        }
    }

    if (!LittleFS.exists(CONFIG_PATH)) {
        Serial.println(F("[config] No /config.json found; initializing defaults"));
        applyDefaultsAndBootstrap();
        return true;
    }

    File file = LittleFS.open(CONFIG_PATH, "r");
    if (!file) {
        Serial.println(F("[config] Failed to open /config.json for reading"));
        applyDefaultsAndBootstrap();
        return false;
    }

    JsonDocument doc;
    DeserializationError err = deserializeJson(doc, file);
    file.close();

    if (err) {
        Serial.printf("[config] JSON parse error: %s; recreating defaults\n", err.c_str());
        applyDefaultsAndBootstrap();
        return false;
    }

    // Remove any leftover /config.tmp from an interrupted write once /config.json parses cleanly.
    if (LittleFS.exists(CONFIG_TMP_PATH)) {
        LittleFS.remove(CONFIG_TMP_PATH);
    }

    config_.deviceId = doc["deviceId"] | "";
    config_.name = doc["name"] | "";
    config_.sensorInverted = doc["sensorInverted"] | false;
    config_.localSecret = doc["localSecret"] | "";
    config_.apPassword = doc["apPassword"] | "";
    config_.lastHandledCommandId = doc["lastHandledCommandId"] | "";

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

    JsonArray networks = doc["wifiNetworks"].as<JsonArray>();
    config_.wifiCount = 0;
    if (!networks.isNull()) {
        for (JsonObject net : networks) {
            if (config_.wifiCount >= MAX_WIFI_NETWORKS) {
                break;
            }
            const char *ssid = net["ssid"] | "";
            if (strlen(ssid) == 0) {
                continue;
            }
            WifiNetworkEntry &entry = config_.wifiNetworks[config_.wifiCount++];
            entry.ssid = ssid;
            entry.password = net["password"] | "";
            entry.enabled = net["enabled"] | true;
        }
    }

    JsonObject fb = doc["firebase"].as<JsonObject>();
    if (!fb.isNull()) {
        config_.firebase.apiKey = fb["apiKey"] | "";
        config_.firebase.databaseUrl = fb["databaseUrl"] | "";
        config_.firebase.email = fb["email"] | "";
        config_.firebase.password = fb["password"] | "";
    }

    applyDefaultsAndBootstrap();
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

    File tmp = LittleFS.open(CONFIG_TMP_PATH, "w");
    if (!tmp) {
        Serial.println(F("[config] Failed to open /config.tmp for writing"));
        return false;
    }

    size_t written = serializeJson(doc, tmp);
    tmp.flush();
    tmp.close();

    if (written == 0) {
        LittleFS.remove(CONFIG_TMP_PATH);
        Serial.println(F("[config] Failed to serialize config JSON"));
        return false;
    }

    if (LittleFS.exists(CONFIG_PATH)) {
        LittleFS.remove(CONFIG_PATH);
    }
    if (!LittleFS.rename(CONFIG_TMP_PATH, CONFIG_PATH)) {
        Serial.println(F("[config] Failed to atomically replace /config.json"));
        return false;
    }

    return true;
}

bool ConfigStore::rotateLocalSecret() {
    uint8_t raw[HMAC_SECRET_BYTES];
    fillRandomBytes(raw, sizeof(raw));
    char hex[HMAC_SECRET_HEX_LEN + 1];
    hmac_bytes_to_hex(raw, sizeof(raw), hex);
    memset(raw, 0, sizeof(raw));

    String previous = config_.localSecret;
    config_.localSecret = String(hex);
    if (!save()) {
        config_.localSecret = previous;
        return false;
    }
    return true;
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

bool ConfigStore::upsertWifiNetwork(const String &ssid, const String &password, bool enabled) {
    if (ssid.isEmpty() || ssid.length() > 32 || password.length() > 64) {
        return false;
    }

    for (size_t i = 0; i < config_.wifiCount; ++i) {
        if (config_.wifiNetworks[i].ssid == ssid) {
            if (!password.isEmpty()) {
                config_.wifiNetworks[i].password = password;
            }
            config_.wifiNetworks[i].enabled = enabled;
            return save();
        }
    }

    if (config_.wifiCount >= MAX_WIFI_NETWORKS) {
        return false;
    }

    WifiNetworkEntry &entry = config_.wifiNetworks[config_.wifiCount++];
    entry.ssid = ssid;
    entry.password = password;
    entry.enabled = enabled;
    return save();
}

bool ConfigStore::removeWifiNetwork(const String &ssid) {
    if (ssid.isEmpty()) {
        return false;
    }

    for (size_t i = 0; i < config_.wifiCount; ++i) {
        if (config_.wifiNetworks[i].ssid == ssid) {
            for (size_t j = i + 1; j < config_.wifiCount; ++j) {
                config_.wifiNetworks[j - 1] = config_.wifiNetworks[j];
            }
            config_.wifiNetworks[config_.wifiCount - 1] = WifiNetworkEntry{};
            config_.wifiCount--;
            return save();
        }
    }

    return false;
}
