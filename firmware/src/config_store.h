#ifndef GARAGEDOOR_CONFIG_STORE_H
#define GARAGEDOOR_CONFIG_STORE_H

#include <Arduino.h>
#include <stddef.h>
#include <stdint.h>

static constexpr size_t MAX_WIFI_NETWORKS = 5;

struct WifiNetworkEntry {
    String ssid;
    String password;
    bool enabled = true;
};

struct FirebaseConfig {
    String apiKey;
    String databaseUrl;
    String email;
    String password;
};

struct DeviceConfig {
    String deviceId;
    String name;
    bool sensorInverted = false;
    String localSecret;          // 64-char lowercase hex (32 random bytes)
    String apPassword;           // Derived per-device WPA2 password
    String lastHandledCommandId; // Persisted for anti-replay across reboots
    WifiNetworkEntry wifiNetworks[MAX_WIFI_NETWORKS];
    size_t wifiCount = 0;
    FirebaseConfig firebase;
};

class ConfigStore {
public:
    bool begin();
    bool load();
    bool save();
    // Lightweight persistence for lastHandledCommandId without re-serializing /config.json.
    bool saveLastHandledCommandId(const String &cmdId);
    // Generates a new random localSecret and persists it. On save failure the previous secret is
    // restored in memory so the device never runs with a secret that is not on flash.
    bool rotateLocalSecret();

    DeviceConfig &config() { return config_; }
    const DeviceConfig &config() const { return config_; }

    // Adds or updates a WiFi network. If updating and `password` is empty, preserves existing password.
    bool upsertWifiNetwork(const String &ssid, const String &password, bool enabled);
    bool removeWifiNetwork(const String &ssid);

    static void fillRandomBytes(uint8_t *out, size_t len);
    static String deriveDefaultDeviceId();
    static String deriveApPassword(const String &deviceId);

private:
    // Parses one config file into `out`; false if missing or unreadable.
    static bool parseConfigFile(const char *path, DeviceConfig &out);
    // save(); on failure restores `before` so memory never diverges from flash.
    bool saveOrRollback(const DeviceConfig &before);
    void applyDefaultsAndBootstrap();

    DeviceConfig config_;
    bool mounted_ = false;
};

#endif // GARAGEDOOR_CONFIG_STORE_H
