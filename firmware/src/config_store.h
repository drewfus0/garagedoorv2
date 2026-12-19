#ifndef GARAGEDOOR_CONFIG_STORE_H
#define GARAGEDOOR_CONFIG_STORE_H

#include <Arduino.h>
#include <stddef.h>
#include <stdint.h>

#include "lan_access.h"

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
    // Self-registration (design phase 3): `registered` = the email/password account exists in
    // Firebase Auth; `adopted` = an admin mapped it to this device. A login handed over by the app's
    // enrollment flow counts as both. Configs written before these flags existed are migrated:
    // a complete login means adopted.
    bool registered = false;
    bool adopted = false;
};

struct DeviceConfig {
    String deviceId;
    String name;
    bool sensorInverted = false;
    // Setup secret: 64-char lowercase hex (32 random bytes). Shown to setup-network clients and
    // accepted on the LAN only while the device is unenrolled; replaced when it is enrolled.
    // (Stored as "localSecret", its name from when it was the shared LAN secret.)
    String localSecret;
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
    // Factory reset from the touch pad. keepWifi = true forgets the Firebase login and LAN keys
    // (a new setup secret is generated) but keeps WiFi networks, name and sensor polarity, so the device stays
    // on the home network, unenrolled, with its setup network up. keepWifi = false deletes every
    // config file; the next boot starts from defaults. Either way the caller reboots right after.
    // Note: on boot, empty values are refilled from the BOOTSTRAP_* values in secrets.h (bench builds).
    bool factoryReset(bool keepWifi);
    // True once the device has a complete Firebase login and an admin adopted it.
    bool isEnrolled() const;
    // Self-registration steps; each saves before returning true (and rolls back otherwise).
    bool startSelfRegistration(const String &email, const String &password);
    bool markRegistered();
    // Also replaces the setup secret, so the copy handed out during setup is dead even after a reset.
    bool markAdopted(const String &name);
    // Drops a self-registered login that was never adopted (e.g. sign-up failed for good).
    bool abandonSelfRegistration();

    // Per-user LAN keys (/lan_keys.json). Every change is saved before it returns true; on a failed
    // save the table in memory is restored, so a key never works unless it is on flash.
    const LanKeyTable &lanKeys() const { return lanKeys_; }
    bool putLanKey(const char *uid, LanLevel level, const char *key);
    bool removeLanKey(const char *uid);
    // A new random 64-hex key (also used for the setup secret).
    static String newRandomKey();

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
    static String newLocalSecret();
    void loadLanKeys();
    bool saveLanKeys();

    DeviceConfig config_;
    LanKeyTable lanKeys_;
    bool mounted_ = false;
};

#endif // GARAGEDOOR_CONFIG_STORE_H
