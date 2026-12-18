#ifndef GARAGEDOOR_WIFI_SERVICE_H
#define GARAGEDOOR_WIFI_SERVICE_H

#include <Arduino.h>
#include <DNSServer.h>

#include "config_store.h"

enum class WifiModeState {
    CONNECTING_STA,
    CONNECTED_STA,
    AP_FALLBACK
};

class WifiService {
public:
    void begin(ConfigStore *store);
    void loop(bool deferBlockingScans = false);

    // Schedules a fresh STA connection attempt (e.g. after saving a WiFi network).
    void requestReconnect();

    // While true (the device has no Firebase login), the setup AP also runs next to the home WiFi, so
    // a device that was reset with "keep WiFi" (or whose enrollment was abandoned) can be adopted
    // again. An enrolled device only runs the AP in AP fallback, as before.
    void setSetupApWanted(bool wanted) { setupApWanted_ = wanted; }
    // True while the setup AP (GarageDoor-<id>, 192.168.4.1) is up, in AP fallback or next to STA.
    bool isSetupApActive() const { return apUp_; }

    bool isApMode() const { return mode_ == WifiModeState::AP_FALLBACK; }
    bool isStaConnected() const { return mode_ == WifiModeState::CONNECTED_STA; }
    WifiModeState state() const { return mode_; }
    const char *modeStr() const { return isApMode() ? "ap" : "sta"; }

    String currentIp() const;
    String currentSsid() const;
    String apSsid() const;
    int32_t currentRssi() const;

private:
    bool hasEnabledNetwork() const;
    void startNextStaAttempt(uint32_t nowMs);
    void enterApFallback(uint32_t nowMs);
    void exitApFallback();
    bool startSetupAp();
    void stopSetupAp();
    void reconcileSetupAp();
    void startMdns();
    void stopMdns();
    bool tryApRescueScan(uint32_t nowMs);

    ConfigStore *store_ = nullptr;
    DNSServer dnsServer_;
    WifiModeState mode_ = WifiModeState::CONNECTING_STA;

    size_t attemptIndex_ = 0;
    uint8_t staPass_ = 0;
    uint32_t attemptStartedMs_ = 0;
    uint32_t lastRescueScanMs_ = 0;
    uint32_t staLostSinceMs_ = 0;
    bool mdnsRunning_ = false;
    bool reconnectRequested_ = false;
    bool setupApWanted_ = false;
    bool apUp_ = false;
    uint32_t reconnectRequestedAtMs_ = 0;
};

#endif // GARAGEDOOR_WIFI_SERVICE_H
