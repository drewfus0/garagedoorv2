#include "wifi_service.h"

#include <ESPmDNS.h>
#include <WiFi.h>

#include "version.h"

namespace {
constexpr uint32_t STA_CONNECT_TIMEOUT_MS = 20000U;
constexpr uint8_t STA_MAX_PASSES = 2U;
constexpr uint32_t STA_DISCONNECT_GRACE_MS = 30000U;
constexpr uint32_t AP_RESCUE_SCAN_INTERVAL_MS = 5UL * 60UL * 1000UL; // 5 minutes
constexpr uint32_t RECONNECT_DELAY_MS = 1000U;
constexpr uint16_t DNS_PORT = 53;
} // namespace

void WifiService::begin(ConfigStore *store) {
    store_ = store;
    WiFi.persistent(false);
    WiFi.setAutoReconnect(true);

    // ESP32: the DHCP hostname must be set before the WiFi driver starts (first WiFi.mode()).
    String hostname = "garage-" + store_->config().deviceId;
    WiFi.setHostname(hostname.c_str());

    if (!hasEnabledNetwork()) {
        Serial.println(F("[wifi] No enabled WiFi networks configured; entering AP setup mode"));
        enterApFallback(millis());
        return;
    }

    attemptIndex_ = 0;
    staPass_ = 0;
    startNextStaAttempt(millis());
}

bool WifiService::hasEnabledNetwork() const {
    const DeviceConfig &cfg = store_->config();
    for (size_t i = 0; i < cfg.wifiCount; ++i) {
        if (cfg.wifiNetworks[i].enabled && !cfg.wifiNetworks[i].ssid.isEmpty()) {
            return true;
        }
    }
    return false;
}

String WifiService::apSsid() const {
    return "GarageDoor-" + store_->config().deviceId;
}

String WifiService::currentIp() const {
    if (isApMode()) {
        return WiFi.softAPIP().toString();
    }
    if (WiFi.status() == WL_CONNECTED) {
        return WiFi.localIP().toString();
    }
    return String(F("0.0.0.0"));
}

String WifiService::currentSsid() const {
    if (WiFi.status() == WL_CONNECTED) {
        return WiFi.SSID();
    }
    return String();
}

int32_t WifiService::currentRssi() const {
    if (WiFi.status() == WL_CONNECTED) {
        return WiFi.RSSI();
    }
    return 0;
}

void WifiService::requestReconnect() {
    reconnectRequested_ = true;
    reconnectRequestedAtMs_ = millis();
}

void WifiService::startMdns() {
    if (mdnsRunning_) {
        return;
    }
    String host = "garage-" + store_->config().deviceId;
    if (MDNS.begin(host.c_str())) {
        MDNS.addService("garagedoor", "tcp", 80);
        MDNS.addServiceTxt("garagedoor", "tcp", "id", store_->config().deviceId.c_str());
        MDNS.addServiceTxt("garagedoor", "tcp", "ver", FIRMWARE_VERSION);
        MDNS.addServiceTxt("garagedoor", "tcp", "api", String(LOCAL_API_VERSION).c_str());
        mdnsRunning_ = true;
        Serial.printf("[mdns] Advertising _garagedoor._tcp at %s.local\n", host.c_str());
    } else {
        Serial.println(F("[mdns] Failed to start mDNS responder"));
    }
}

void WifiService::stopMdns() {
    if (!mdnsRunning_) {
        return;
    }
    MDNS.end();
    mdnsRunning_ = false;
}

void WifiService::exitApFallback() {
    if (setupApWanted_ && apUp_) {
        // Unenrolled: keep the setup AP (and any phone on it) up while STA connects.
        WiFi.mode(WIFI_AP_STA);
        return;
    }
    stopSetupAp();
    WiFi.mode(WIFI_STA);
}

// Starts the WPA2 setup AP and its captive DNS in the current WiFi mode (AP or AP+STA).
bool WifiService::startSetupAp() {
    IPAddress apIp(192, 168, 4, 1);
    IPAddress subnet(255, 255, 255, 0);
    WiFi.softAPConfig(apIp, apIp, subnet);

    String ssid = apSsid();
    String pass = store_->config().apPassword;
    if (!WiFi.softAP(ssid.c_str(), pass.c_str())) {
        Serial.println(F("[wifi] Failed to start SoftAP"));
        apUp_ = false;
        return false;
    }
    dnsServer_.start(DNS_PORT, "*", apIp);
    apUp_ = true;
    Serial.printf("[wifi] Setup AP active: SSID=%s IP=%s\n", ssid.c_str(), WiFi.softAPIP().toString().c_str());
    return true;
}

void WifiService::stopSetupAp() {
    if (!apUp_) {
        return;
    }
    dnsServer_.stop();
    WiFi.softAPdisconnect(true);
    apUp_ = false;
    Serial.println(F("[wifi] Setup AP stopped"));
}

// Outside AP fallback, runs the setup AP next to STA exactly while the device is unenrolled.
void WifiService::reconcileSetupAp() {
    if (mode_ == WifiModeState::AP_FALLBACK) {
        return;
    }
    if (setupApWanted_ && !apUp_) {
        WiFi.mode(WIFI_AP_STA);
        startSetupAp();
    } else if (!setupApWanted_ && apUp_) {
        stopSetupAp();
        WiFi.mode(WIFI_STA);
    }
}

void WifiService::enterApFallback(uint32_t nowMs) {
    stopMdns();
    WiFi.disconnect(false);
    apUp_ = false;
    WiFi.mode(WIFI_AP);
    startSetupAp();

    mode_ = WifiModeState::AP_FALLBACK;
    lastRescueScanMs_ = nowMs;
}

void WifiService::startNextStaAttempt(uint32_t nowMs) {
    const DeviceConfig &cfg = store_->config();

    while (attemptIndex_ < cfg.wifiCount) {
        const WifiNetworkEntry &net = cfg.wifiNetworks[attemptIndex_++];
        if (!net.enabled || net.ssid.isEmpty()) {
            continue;
        }

        if (mode_ == WifiModeState::AP_FALLBACK) {
            exitApFallback();
        } else if (!apUp_) {
            WiFi.mode(WIFI_STA);
        }

        Serial.printf("[wifi] Connecting to SSID '%s'...\n", net.ssid.c_str());
        WiFi.begin(net.ssid.c_str(), net.password.c_str());
        mode_ = WifiModeState::CONNECTING_STA;
        attemptStartedMs_ = nowMs;
        return;
    }

    if (staPass_ + 1U < STA_MAX_PASSES && hasEnabledNetwork()) {
        staPass_++;
        attemptIndex_ = 0;
        Serial.printf("[wifi] Retrying saved networks (pass %u/%u)...\n", staPass_ + 1U, STA_MAX_PASSES);
        startNextStaAttempt(nowMs);
        return;
    }

    Serial.println(F("[wifi] Exhausted saved WiFi networks; switching to AP fallback"));
    enterApFallback(nowMs);
}

bool WifiService::tryApRescueScan(uint32_t nowMs) {
    if (!hasEnabledNetwork()) {
        return false;
    }

    Serial.println(F("[wifi] AP rescue scan: checking for saved networks..."));
    // Temporarily enable STA alongside AP to perform passive/active scan cleanly.
    WiFi.mode(WIFI_AP_STA);
    int found = WiFi.scanNetworks(/*async=*/false, /*show_hidden=*/false);
    const DeviceConfig &cfg = store_->config();

    bool matched = false;
    for (int i = 0; i < found && !matched; ++i) {
        String scannedSsid = WiFi.SSID(i);
        for (size_t j = 0; j < cfg.wifiCount; ++j) {
            if (cfg.wifiNetworks[j].enabled && cfg.wifiNetworks[j].ssid == scannedSsid) {
                matched = true;
                break;
            }
        }
    }
    WiFi.scanDelete();

    if (matched) {
        Serial.println(F("[wifi] Saved network detected; exiting AP mode and reconnecting STA"));
        exitApFallback();
        attemptIndex_ = 0;
        staPass_ = 0;
        startNextStaAttempt(nowMs);
        return true;
    }

    // Restore pure AP mode so AP remains clean and low-power.
    WiFi.mode(WIFI_AP);
    return false;
}

void WifiService::loop(bool deferBlockingScans) {
    uint32_t nowMs = millis();

    if (reconnectRequested_ && (uint32_t)(nowMs - reconnectRequestedAtMs_) >= RECONNECT_DELAY_MS) {
        reconnectRequested_ = false;
        if (hasEnabledNetwork()) {
            attemptIndex_ = 0;
            staPass_ = 0;
            startNextStaAttempt(nowMs);
            return;
        }
    }

    reconcileSetupAp();
    if (apUp_ && mode_ != WifiModeState::AP_FALLBACK) {
        dnsServer_.processNextRequest();
    }

    switch (mode_) {
        case WifiModeState::CONNECTING_STA:
            if (WiFi.status() == WL_CONNECTED) {
                mode_ = WifiModeState::CONNECTED_STA;
                staLostSinceMs_ = 0;
                Serial.printf("[wifi] Connected! SSID=%s IP=%s RSSI=%d dBm\n",
                              WiFi.SSID().c_str(),
                              WiFi.localIP().toString().c_str(),
                              WiFi.RSSI());
                startMdns();
            } else if ((uint32_t)(nowMs - attemptStartedMs_) >= STA_CONNECT_TIMEOUT_MS) {
                Serial.println(F("[wifi] Connection attempt timed out"));
                startNextStaAttempt(nowMs);
            }
            break;

        case WifiModeState::CONNECTED_STA:
            if (WiFi.status() != WL_CONNECTED) {
                if (staLostSinceMs_ == 0) {
                    staLostSinceMs_ = nowMs;
                    Serial.println(F("[wifi] STA connection lost; waiting for auto-reconnect..."));
                } else if ((uint32_t)(nowMs - staLostSinceMs_) >= STA_DISCONNECT_GRACE_MS) {
                    Serial.println(F("[wifi] Auto-reconnect timed out; retrying saved networks"));
                    stopMdns();
                    staLostSinceMs_ = 0;
                    attemptIndex_ = 0;
                    staPass_ = 0;
                    startNextStaAttempt(nowMs);
                }
            } else {
                staLostSinceMs_ = 0;
            }
            break;

        case WifiModeState::AP_FALLBACK:
            dnsServer_.processNextRequest();
            if (!deferBlockingScans && (uint32_t)(nowMs - lastRescueScanMs_) >= AP_RESCUE_SCAN_INTERVAL_MS) {
                lastRescueScanMs_ = nowMs;
                tryApRescueScan(nowMs);
            }
            break;
    }
}
