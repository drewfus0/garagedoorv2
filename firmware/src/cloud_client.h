#ifndef GARAGEDOOR_CLOUD_CLIENT_H
#define GARAGEDOOR_CLOUD_CLIENT_H

#include <Arduino.h>
#include <WiFiClientSecure.h>

#include "config_store.h"
#include "door_sensor.h"
#include "lan_access.h"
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
    // `uid` is the per-user LAN key's owner, or empty for the setup secret (unenrolled device).
    void onLocalToggle(const String &from, const String &uid, bool executed);

    bool isConnected() const { return ready_ && !stopped_; }
    bool isTimeSynced() const;
    uint64_t currentEpochMs() const;
    uint32_t currentEpochSec() const;

    bool consumeOtaRequested();
    bool consumeRebootRequested();
    bool consumeFactoryResetRequested(bool &outKeepWifi);

    // Called from the Firebase result callback with the outcome of a LAN key sync read.
    void onLanSyncResult(const String &tag, const String *payload);
    // Called from the Firebase result callback for each put/patch on the /devices/<id> stream.
    void onStreamEvent(const String &event, const String &path, const String &payload);
    // Called from the Firebase result callback for self-registration / adoption requests.
    void onAdoptionResult(const String &tag, const String *payload, const String &error);
    // Called from the Firebase result callback when a cloud write or stream event succeeds.
    void onCloudActivityOk();

private:
    bool hasCredentials() const;
    void startFirebase();
    void startCommandStream();
    void pauseCommandStream();
    void flushPendingWrites();
    void publishInitialNodes();
    void publishMeta();
    void removeLegacySecret();
    void publishState();
    void publishCommandAck(const String &cmdId, const char *status);
    void publishLocalToggle();
    void handleCommandJson(const String &payload);
    void handlePingJson(const String &payload);
    // Records a relay pulse that really happened, for /devices/<id>/lastToggle.
    void queueLastToggle(const char *source, const String &uid, const String &from);
    void resetLanSync();
    bool prepareSelfRegistration();
    void serviceAdoption(uint32_t nowMs);
    void serviceLanSync(uint32_t nowMs);
    bool enqueueLanUid(const String &uid, bool fromRequest);
    void applyLanDecision();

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
    bool wasStaConnected_ = false;
    String lastPublishedIp_;
    bool ackPending_ = false;
    String pendingAckId_;
    String pendingAckStatus_;
    bool localTogglePending_ = false;
    bool localToggleExecuted_ = false;
    String localToggleFrom_;
    String localToggleUid_;
    uint32_t localToggleAtSec_ = 0;
    // Latest executed relay pulse from either path (/lastToggle); acks of other commands never hide it.
    bool lastTogglePending_ = false;
    const char *lastToggleSource_ = "cloud";
    String lastToggleUid_;
    String lastToggleFrom_;
    uint32_t lastToggleAtSec_ = 0;
    // Presence pings (/ping -> /pong). The newest ping wins; ids are kept in RAM only, since answering
    // a ping twice after a reboot is harmless.
    String lastPingId_;
    bool pongPending_ = false;
    String pongId_;
    uint32_t lastPongAtMs_ = 0;
    bool pongSent_ = false;
    bool pongReady(uint32_t nowMs) const;
    uint32_t lastHeartbeatMs_ = 0;
    uint32_t bootEpochSec_ = 0;

    // Per-user LAN keys: requests arrive on the device stream; the device reads each user's role and
    // grant from /accessControl, then mints, updates or revokes that user's key. One read at a time
    // on the REST session; every key is re-checked periodically and on a lan_recheck command.
    enum class LanStep : uint8_t { Idle, WaitRole, HaveRole, WaitGrant, HaveGrant, WaitKeys, HaveKeys };
    static constexpr size_t LAN_QUEUE_LEN = LAN_MAX_USERS + 8U;
    LanStep lanStep_ = LanStep::Idle;
    uint32_t lanStepAtMs_ = 0;
    uint32_t lanRecheckAtMs_ = 0;
    bool lanRecheckRequested_ = true;  // check every stored key after boot
    String lanQueue_[LAN_QUEUE_LEN];
    bool lanQueueFromRequest_[LAN_QUEUE_LEN] = {};
    size_t lanQueueCount_ = 0;
    uint32_t lanBackoffUntilMs_ = 0;
    String lanCurUid_;
    bool lanCurFromRequest_ = false;
    String lanCurRole_;
    String lanCurGrant_;
    // Published keys this device no longer holds (e.g. after a factory reset), to delete from RTDB.
    bool lanPruneRequested_ = true;
    String lanStaleUids_[LAN_MAX_USERS];
    size_t lanStaleCount_ = 0;

    // Self-registration and adoption (design phase 3). Until an admin adopts the device it only
    // posts /pendingAdoptions/<id> (while an invite is open) and checks whether it can read its own
    // /devices/<id>/meta yet, which is the sign that the mapping exists.
    bool signupInFlight_ = false;
    uint32_t signupRetryAtMs_ = 0;
    uint32_t adoptPostAtMs_ = 0;
    uint32_t adoptProbeAtMs_ = 0;
    uint32_t adoptPostIntervalMs_ = 15000U;
    uint32_t adoptProbeIntervalMs_ = 10000U;
    bool adoptBusy_ = false;
    uint32_t adoptBusyAtMs_ = 0;
    bool adoptApproved_ = false;
    uint8_t adoptProbeOk_ = 0;
    String adoptName_;
    bool adoptNameDone_ = false;
    bool restartRequested_ = false;

    bool otaRequested_ = false;
    bool rebootRequested_ = false;
    bool watchdogRebootRequested_ = false;
    uint32_t rebootRequestedAtMs_ = 0;
    uint32_t lastCloudOkMs_ = 0;
    bool cloudSilenceRestarted_ = false;
    bool factoryResetRequested_ = false;
    bool factoryResetKeepWifi_ = true;
    uint32_t factoryResetRequestedAtMs_ = 0;

};

#endif // GARAGEDOOR_CLOUD_CLIENT_H
