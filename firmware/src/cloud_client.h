#ifndef GARAGEDOOR_CLOUD_CLIENT_H
#define GARAGEDOOR_CLOUD_CLIENT_H

#include <Arduino.h>
#include <WiFiClientSecure.h>

#include "config_store.h"
#include "door_sensor.h"
#include "relay_controller.h"
#include "wifi_service.h"

class CloudClient {
public:
    CloudClient();
    ~CloudClient();

    void begin(
        ConfigStore *store,
        WifiService *wifi,
        RelayController *relay,
        DoorSensor *sensor,
        const char *caBundlePem);

    void loop();

    // Closes TLS sockets cleanly (called before OTA so only one TLS session runs at a time).
    void stop();
    // Resumes cloud sync after an aborted or no-op OTA check.
    void resume() { stopped_ = false; }

    // Notifies cloud immediately when debounced door state, metadata, or credentials change.
    void onDoorStateChanged();
    void onMetaChanged();
    void onCredentialsChanged();
    // Queues the latest LAN toggle for /devices/<id>/localToggle (a newer one replaces a queued one).
    void onLocalToggle(const String &from, bool executed);

    bool isConnected() const { return ready_ && !stopped_; }
    bool isTimeSynced() const;
    uint64_t currentEpochMs() const;
    uint32_t currentEpochSec() const;

    bool consumeOtaRequested();
    bool consumeRebootRequested();

    // Called from the Firebase result callback when the localSecret upload fails; schedules a retry.
    void onSecretPublishFailed();

private:
    bool hasCredentials() const;
    void startFirebase();
    void startCommandStream();
    void pauseCommandStream();
    void flushPendingWrites();
    void publishInitialNodes();
    void publishMeta();
    void publishLocalSecret();
    void publishState();
    void publishCommandAck(const String &cmdId, const char *status);
    void publishLocalToggle();
    void handleCommandJson(const String &payload);

    struct Impl;
    Impl *impl_ = nullptr;

    ConfigStore *store_ = nullptr;
    WifiService *wifi_ = nullptr;
    RelayController *relay_ = nullptr;
    DoorSensor *sensor_ = nullptr;
    const char *caBundlePem_ = nullptr;

    bool ntpStarted_ = false;
    bool started_ = false;
    bool ready_ = false;
    bool initialPublished_ = false;
    bool streamStarted_ = false;
    bool stopped_ = false;
    bool stateDirty_ = false;
    bool metaDirty_ = false;
    // localSecret must reach RTDB after a rotation, or remaining users keep a stale secret.
    bool secretDirty_ = false;
    uint32_t secretRetryAtMs_ = 0;
    bool wasStaConnected_ = false;
    String lastPublishedIp_;
    bool ackPending_ = false;
    String pendingAckId_;
    String pendingAckStatus_;
    bool localTogglePending_ = false;
    bool localToggleExecuted_ = false;
    String localToggleFrom_;
    uint32_t localToggleAtSec_ = 0;
    uint32_t lastHeartbeatMs_ = 0;
    uint32_t bootEpochSec_ = 0;

    bool otaRequested_ = false;
    bool rebootRequested_ = false;
    uint32_t rebootRequestedAtMs_ = 0;

    friend void cloudClientCallback(void *ctx, void *result);
};

#endif // GARAGEDOOR_CLOUD_CLIENT_H
