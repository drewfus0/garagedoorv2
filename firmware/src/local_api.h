#ifndef GARAGEDOOR_LOCAL_API_H
#define GARAGEDOOR_LOCAL_API_H

#include <Arduino.h>
#include <WebServer.h>

#include "config_store.h"
#include "lan_access.h"
#include "door_sensor.h"
#include "hmac_auth.h"
#include "relay_controller.h"
#include "wifi_service.h"

class LocalApi {
public:
    LocalApi();

    void begin(
        ConfigStore *store,
        WifiService *wifi,
        RelayController *relay,
        DoorSensor *sensor);

    void loop();

    void setFirebaseConnected(bool connected) { firebaseConnected_ = connected; }
    bool consumeOtaRequested();
    bool consumeRebootRequested();
    bool consumeDoorStateChanged();
    bool consumeMetaChanged();
    bool consumeCloudCredentialsChanged();
    // Latest LAN toggle request (executed or refused by cooldown), for the Firebase localToggle feed.
    // Latest LAN toggle: caller IP, caller uid (empty when the shared localSecret was used).
    bool consumeLocalToggle(String &from, String &uid, bool &executed);

private:
    uint32_t clientId();
    bool verifyHmac(const char *method, const char *path, const String &body, LanLevel minLevel);
    void sendJson(int statusCode, const String &json);
    void sendError(int statusCode, const char *code, const char *message);

    void handleRoot();
    void handleInfo();
    void handleSetupSecret();
    bool isEnrolled() const;
    bool clientOnSetupAp();
    void handleChallenge();
    void handleStatus();
    void handleToggle();
    void handleWifiList();
    void handleWifiScan();
    void handleWifiUpsert();
    void handleWifiDelete();
    void handleDeviceUpdate();
    void handleOtaUpdate();
    void handleReboot();
    void handleNotFound();

    WebServer server_;
    HmacAuth hmac_;
    ConfigStore *store_ = nullptr;
    WifiService *wifi_ = nullptr;
    RelayController *relay_ = nullptr;
    DoorSensor *sensor_ = nullptr;
    bool firebaseConnected_ = false;
    bool otaRequested_ = false;
    bool rebootRequested_ = false;
    uint32_t rebootRequestedAtMs_ = 0;
    bool doorStateChanged_ = false;
    bool metaChanged_ = false;
    bool cloudCredentialsChanged_ = false;
    bool localTogglePending_ = false;
    bool localToggleExecuted_ = false;
    String localToggleFrom_;
    String localToggleUid_;
    String callerUid_;  // uid of the request being handled (empty = localSecret)
};

#endif // GARAGEDOOR_LOCAL_API_H
