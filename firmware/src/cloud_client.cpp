#define ENABLE_USER_AUTH
#define ENABLE_DATABASE

#include "cloud_client.h"

#include <ArduinoJson.h>
#include <ESP8266WiFi.h>
#include <FirebaseClient.h>
#include <sys/time.h>
#include <time.h>

#include "command_guard.h"
#include "version.h"

namespace {
constexpr time_t MIN_VALID_EPOCH_SEC = 1700000000L; // Nov 2023
constexpr uint32_t HEARTBEAT_INTERVAL_MS = 5UL * 60UL * 1000UL;
constexpr uint32_t REBOOT_DELAY_MS = 1500U;
constexpr uint32_t STREAM_REOPEN_DELAY_MS = 50U;
// Debounce toggle commandAcks so rapid taps (e.g. open -> stop -> reverse at ~1s cadence)
// keep the SSE stream continuously open instead of tearing down TLS on every tap.
constexpr uint32_t ACK_DEBOUNCE_MS = 2500U;
constexpr uint32_t SECRET_RETRY_BACKOFF_MS = 30000U;

CloudClient *gActiveCloudClient = nullptr;
} // namespace

struct CloudClient::Impl {
    BearSSL::Session restSession;
    BearSSL::Session streamSession;
    BearSSL::WiFiClientSecure restSsl;
    BearSSL::WiFiClientSecure streamSsl;
    AsyncClientClass restClient;
    AsyncClientClass streamClient;
    UserAuth *userAuth = nullptr;
    FirebaseApp app;
    RealtimeDatabase db;

    Impl()
        : restClient(restSsl),
          streamClient(streamSsl) {}

    ~Impl() {
        delete userAuth;
        userAuth = nullptr;
    }
};

static void onFirebaseResult(AsyncResult &aResult) {
    if (!aResult.isResult()) {
        return;
    }
    if (aResult.isEvent()) {
        Serial.printf("[cloud] event (%s): %s (code %d)\n",
                      aResult.uid().c_str(),
                      aResult.eventLog().message().c_str(),
                      aResult.eventLog().code());
    }
    if (aResult.isError()) {
        Serial.printf("[cloud] error (%s): %s (code %d)\n",
                      aResult.uid().c_str(),
                      aResult.error().message().c_str(),
                      aResult.error().code());
        if (gActiveCloudClient != nullptr && aResult.uid() == "setSecret") {
            gActiveCloudClient->onSecretPublishFailed();
        }
    }
    if (aResult.available()) {
        RealtimeDatabaseResult &rtdb = aResult.to<RealtimeDatabaseResult>();
        if (rtdb.isStream()) {
            String event = rtdb.event();
            String path = rtdb.dataPath();
            String payload = rtdb.to<String>();
            if (event == "put" || event == "patch") {
                Serial.printf("[cloud] stream %s path=%s heap=%u\n",
                              event.c_str(),
                              path.c_str(),
                              ESP.getFreeHeap());
                if (gActiveCloudClient != nullptr && path == "/" && payload != "null" && payload.length() > 2) {
                    cloudClientCallback(gActiveCloudClient, &payload);
                }
            }
        }
    }
}

void cloudClientCallback(void *ctx, void *result) {
    CloudClient *self = static_cast<CloudClient *>(ctx);
    String *payload = static_cast<String *>(result);
    if (self != nullptr && payload != nullptr) {
        self->handleCommandJson(*payload);
    }
}

CloudClient::CloudClient() = default;

CloudClient::~CloudClient() {
    stop();
    if (gActiveCloudClient == this) {
        gActiveCloudClient = nullptr;
    }
}

void CloudClient::begin(
    ConfigStore *store,
    WifiService *wifi,
    RelayController *relay,
    DoorSensor *sensor,
    BearSSL::X509List *trustAnchors) {
    store_ = store;
    wifi_ = wifi;
    relay_ = relay;
    sensor_ = sensor;
    trustAnchors_ = trustAnchors;
    gActiveCloudClient = this;
}

bool CloudClient::hasCredentials() const {
    if (store_ == nullptr) {
        return false;
    }
    const FirebaseConfig &fb = store_->config().firebase;
    return !fb.apiKey.isEmpty() &&
           !fb.databaseUrl.isEmpty() &&
           !fb.email.isEmpty() &&
           !fb.password.isEmpty();
}

bool CloudClient::isTimeSynced() const {
    return time(nullptr) >= MIN_VALID_EPOCH_SEC;
}

uint32_t CloudClient::currentEpochSec() const {
    time_t now = time(nullptr);
    return (now >= MIN_VALID_EPOCH_SEC) ? static_cast<uint32_t>(now) : 0U;
}

uint64_t CloudClient::currentEpochMs() const {
    struct timeval tv;
    gettimeofday(&tv, nullptr);
    if (tv.tv_sec < MIN_VALID_EPOCH_SEC) {
        return 0ULL;
    }
    return static_cast<uint64_t>(tv.tv_sec) * 1000ULL +
           static_cast<uint64_t>(tv.tv_usec / 1000L);
}

void CloudClient::stop() {
    stopped_ = true;
    ready_ = false;
    started_ = false;
    initialPublished_ = false;
    streamStarted_ = false;
    if (impl_ != nullptr) {
        impl_->restClient.stopAsync(true);
        impl_->streamClient.stopAsync(true);
        impl_->restSsl.stop();
        impl_->streamSsl.stop();
        delete impl_;
        impl_ = nullptr;
    }
}

void CloudClient::onDoorStateChanged() {
    stateDirty_ = true;
}

void CloudClient::onMetaChanged() {
    metaDirty_ = true;
}

void CloudClient::onSecretPublishFailed() {
    secretDirty_ = true;
    secretRetryAtMs_ = millis() + SECRET_RETRY_BACKOFF_MS;
    Serial.println(F("[cloud] localSecret upload failed; retrying in 30 s"));
}

void CloudClient::onCredentialsChanged() {
    Serial.println(F("[cloud] Firebase credentials updated; restarting cloud client"));
    stop();
    resume();
}

bool CloudClient::consumeOtaRequested() {
    if (otaRequested_ &&
        !ackPending_ &&
        (impl_ == nullptr || impl_->restClient.taskCount() == 0)) {
        otaRequested_ = false;
        return true;
    }
    return false;
}

bool CloudClient::consumeRebootRequested() {
    if (rebootRequested_ &&
        !ackPending_ &&
        (impl_ == nullptr || impl_->restClient.taskCount() == 0) &&
        (uint32_t)(millis() - rebootRequestedAtMs_) >= REBOOT_DELAY_MS) {
        rebootRequested_ = false;
        return true;
    }
    return false;
}

void CloudClient::startFirebase() {
    if (started_ || stopped_ || !hasCredentials() || trustAnchors_ == nullptr) {
        return;
    }

    const FirebaseConfig &fb = store_->config().firebase;
    const String &deviceId = store_->config().deviceId;

    impl_ = new Impl();

    // Pin Root CAs via BearSSL::X509List — never call setInsecure().
    // Single-active-TLS design keeps ~24 KB free heap during every handshake on ESP8266.
    time_t now = time(nullptr);
    impl_->restSsl.setTrustAnchors(trustAnchors_);
    impl_->restSsl.setX509Time(now);
    impl_->restSsl.setBufferSizes(2048, 1024);
    impl_->restSsl.setSession(&impl_->restSession);

    impl_->streamSsl.setTrustAnchors(trustAnchors_);
    impl_->streamSsl.setX509Time(now);
    impl_->streamSsl.setBufferSizes(2048, 512);
    impl_->streamSsl.setSession(&impl_->streamSession);

    impl_->userAuth = new UserAuth(
        fb.apiKey.c_str(),
        fb.email.c_str(),
        fb.password.c_str(),
        3000 /* refresh token before 3600s expiry */);

    Serial.printf("[cloud] Starting FirebaseClient for device '%s' (freeHeap=%u)\n",
                  deviceId.c_str(),
                  ESP.getFreeHeap());

    initializeApp(impl_->restClient, impl_->app, getAuth(*impl_->userAuth), onFirebaseResult, "authTask");
    impl_->app.getApp<RealtimeDatabase>(impl_->db);
    impl_->db.url(fb.databaseUrl.c_str());

    started_ = true;
    streamStarted_ = false;
    restFinishedAtMs_ = 0;
}

void CloudClient::pauseCommandStream() {
    if (impl_ == nullptr || !streamStarted_) {
        return;
    }
    impl_->streamClient.stopAsync(true);
    impl_->streamSsl.stop();
    streamStarted_ = false;
}

void CloudClient::startCommandStream() {
    if (impl_ == nullptr || streamStarted_ || !ready_) {
        return;
    }
    impl_->restSsl.stop();
    impl_->streamSsl.setX509Time(time(nullptr));
    impl_->streamClient.setSSEFilters("get,put,patch,keep-alive,cancel,auth_revoked");
    String cmdPath = "/devices/" + store_->config().deviceId + "/command";
    impl_->db.get(impl_->streamClient, cmdPath.c_str(), onFirebaseResult, true /* SSE */, "cmdStream");
    streamStarted_ = true;
    Serial.printf("[cloud] Opened command SSE stream on %s (freeHeap=%u)\n",
                  cmdPath.c_str(),
                  ESP.getFreeHeap());
}

void CloudClient::publishInitialNodes() {
    if (bootEpochSec_ == 0U) {
        bootEpochSec_ = currentEpochSec();
    }
    publishMeta();
    publishLocalSecret();
    publishState();
    initialPublished_ = true;
    stateDirty_ = false;
    metaDirty_ = false;
    lastHeartbeatMs_ = millis();
}

void CloudClient::publishMeta() {
    if (impl_ == nullptr || !ready_) {
        return;
    }
    const DeviceConfig &cfg = store_->config();
    String currentIp = wifi_->currentIp();
    JsonDocument doc;
    doc["name"] = cfg.name;
    doc["firmwareVersion"] = FIRMWARE_VERSION;
    doc["ip"] = currentIp;
    doc["mac"] = WiFi.macAddress();
    doc["bootAtSec"] = bootEpochSec_;

    String json;
    serializeJson(doc, json);

    impl_->restSsl.setX509Time(time(nullptr));
    String path = "/devices/" + cfg.deviceId + "/meta";
    impl_->db.set<object_t>(impl_->restClient, path.c_str(), object_t(json.c_str()), onFirebaseResult, "setMeta");
    lastPublishedIp_ = currentIp;
}

void CloudClient::publishLocalSecret() {
    if (impl_ == nullptr || !ready_) {
        return;
    }
    const DeviceConfig &cfg = store_->config();
    impl_->restSsl.setX509Time(time(nullptr));
    String path = "/devices/" + cfg.deviceId + "/localSecret";
    impl_->db.set<String>(impl_->restClient, path.c_str(), cfg.localSecret, onFirebaseResult, "setSecret");
}

void CloudClient::publishState() {
    if (impl_ == nullptr || !ready_) {
        return;
    }
    const DeviceConfig &cfg = store_->config();
    JsonDocument doc;
    doc["door"] = door_sensor_state_str(door_sensor_state(sensor_));
    doc["updatedAtSec"] = currentEpochSec();
    doc["rssi"] = wifi_->currentRssi();
    String ssid = wifi_->currentSsid();
    if (!ssid.isEmpty()) {
        doc["ssid"] = ssid;
    }
    doc["uptimeSec"] = millis() / 1000U;

    String json;
    serializeJson(doc, json);

    impl_->restSsl.setX509Time(time(nullptr));
    String path = "/devices/" + cfg.deviceId + "/state";
    impl_->db.set<object_t>(impl_->restClient, path.c_str(), object_t(json.c_str()), onFirebaseResult, "setState");
}

void CloudClient::publishCommandAck(const String &cmdId, const char *status) {
    pendingAckId_ = cmdId;
    pendingAckStatus_ = status;
    ackPending_ = true;
    ackQueuedAtMs_ = millis();
    // Flush OTA/reboot acks right away; debounce toggle/cooldown/stale acks to keep SSE hot.
    ackImmediate_ = (strcmp(status, "ota_scheduled") == 0 ||
                     strcmp(status, "rebooting") == 0 ||
                     strcmp(status, "secret_rotated") == 0);
}

void CloudClient::flushPendingWrites() {
    if (impl_ == nullptr || !ready_) {
        return;
    }
    // Pause SSE stream first so restSsl gets ~24 KB free heap for its BearSSL TLS handshake.
    pauseCommandStream();

    if (ackPending_) {
        JsonDocument doc;
        doc["id"] = pendingAckId_;
        doc["status"] = pendingAckStatus_;
        doc["handledAtSec"] = currentEpochSec();

        String json;
        serializeJson(doc, json);

        impl_->restSsl.setX509Time(time(nullptr));
        String path = "/devices/" + store_->config().deviceId + "/commandAck";
        impl_->db.set<object_t>(impl_->restClient, path.c_str(), object_t(json.c_str()), onFirebaseResult, "setAck");
        ackPending_ = false;
    }

    if (metaDirty_) {
        metaDirty_ = false;
        publishMeta();
    }

    if (secretDirty_ && (int32_t)(millis() - secretRetryAtMs_) >= 0) {
        secretDirty_ = false;
        publishLocalSecret();
    }

    if (stateDirty_) {
        stateDirty_ = false;
        lastHeartbeatMs_ = millis();
        publishState();
    }

    restFinishedAtMs_ = 0;
}

void CloudClient::handleCommandJson(const String &payload) {
    JsonDocument doc;
    DeserializationError err = deserializeJson(doc, payload);
    if (err) {
        Serial.printf("[cloud] Failed to parse command JSON: %s\n", err.c_str());
        return;
    }

    String cmdId = doc["id"] | "";
    String actionStr = doc["action"] | "";
    uint64_t requestedAtMs = doc["requestedAtMs"] | 0ULL;

    CommandAction action = CMD_ACTION_NONE;
    CommandDecision decision = command_guard_evaluate(
        store_->config().lastHandledCommandId.c_str(),
        cmdId.c_str(),
        actionStr.c_str(),
        requestedAtMs,
        currentEpochMs(),
        COMMAND_MAX_AGE_MS,
        &action);

    switch (decision) {
        case CMD_DECISION_IGNORE_DUPLICATE:
            Serial.printf("[cloud] Ignoring duplicate command id=%s\n", cmdId.c_str());
            return;

        case CMD_DECISION_DEFER_NO_CLOCK:
            Serial.println(F("[cloud] Deferring command: NTP clock not synced"));
            return;

        case CMD_DECISION_REJECT_INVALID:
            Serial.printf("[cloud] Rejecting malformed command id='%s' action='%s'\n",
                          cmdId.c_str(),
                          actionStr.c_str());
            return;

        case CMD_DECISION_IGNORE_STALE:
            Serial.printf("[cloud] Ignoring stale command id=%s (older than 30s)\n", cmdId.c_str());
            store_->saveLastHandledCommandId(cmdId);
            publishCommandAck(cmdId, "ignored_stale");
            return;

        case CMD_DECISION_ACCEPT:
            break;
    }

    // Persist handled command ID BEFORE executing action so crashes/reboots cannot replay it.
    store_->saveLastHandledCommandId(cmdId);

    if (action == CMD_ACTION_TOGGLE) {
        if (relay_controller_trigger(relay_, millis())) {
            Serial.printf("[cloud] Executed toggle command id=%s\n", cmdId.c_str());
            publishCommandAck(cmdId, "executed");
        } else {
            Serial.printf("[cloud] Toggle command id=%s rejected by cooldown\n", cmdId.c_str());
            publishCommandAck(cmdId, "cooldown");
        }
    } else if (action == CMD_ACTION_OTA_UPDATE) {
        Serial.printf("[cloud] Scheduled OTA update command id=%s\n", cmdId.c_str());
        publishCommandAck(cmdId, "ota_scheduled");
        otaRequested_ = true;
    } else if (action == CMD_ACTION_ROTATE_SECRET) {
        if (store_->rotateLocalSecret()) {
            // The local API reads the secret from the config on every request, so the old secret
            // stops working immediately. No grace period: a revoked user must not keep access.
            Serial.printf("[cloud] Rotated localSecret per command id=%s\n", cmdId.c_str());
            secretDirty_ = true;
            secretRetryAtMs_ = millis();
            publishCommandAck(cmdId, "secret_rotated");
        } else {
            Serial.printf("[cloud] Failed to persist rotated localSecret (command id=%s)\n", cmdId.c_str());
            publishCommandAck(cmdId, "error");
        }
    } else if (action == CMD_ACTION_REBOOT) {
        Serial.printf("[cloud] Scheduled reboot command id=%s\n", cmdId.c_str());
        publishCommandAck(cmdId, "rebooting");
        rebootRequested_ = true;
        rebootRequestedAtMs_ = millis();
    }
}

void CloudClient::loop() {
    if (stopped_ || wifi_ == nullptr || !wifi_->isStaConnected()) {
        if (wasStaConnected_ || streamStarted_) {
            pauseCommandStream();
            if (impl_ != nullptr) {
                impl_->restSsl.stop();
            }
        }
        wasStaConnected_ = false;
        ready_ = false;
        return;
    }

    if (!wasStaConnected_) {
        wasStaConnected_ = true;
        if (started_ && initialPublished_) {
            // WiFi STA reconnected after an outage: drop any stale TLS sockets and refresh IP/state.
            pauseCommandStream();
            if (impl_ != nullptr) {
                impl_->restSsl.stop();
            }
            restFinishedAtMs_ = 0;
            if (wifi_->currentIp() != lastPublishedIp_) {
                metaDirty_ = true;
            }
            stateDirty_ = true;
            secretDirty_ = true;  // cheap insurance that RTDB holds the current localSecret
            secretRetryAtMs_ = millis();
            Serial.printf("[cloud] WiFi STA reconnected (ip=%s); refreshing cloud state and SSE stream\n",
                          wifi_->currentIp().c_str());
        }
    }

    // Real-time safety: never run BearSSL TLS handshakes while the 300 ms relay pulse is active.
    // This guarantees an exact 300 ms pulse (never swallowed or stretched by TLS latency).
    if (relay_ != nullptr && relay_controller_is_energized(relay_)) {
        return;
    }

    if (!ntpStarted_) {
        configTime(0, 0, "pool.ntp.org", "time.google.com");
        ntpStarted_ = true;
        Serial.println(F("[time] NTP sync started (UTC)"));
    }

    if (!isTimeSynced()) {
        return;
    }

    if (bootEpochSec_ == 0U) {
        bootEpochSec_ = currentEpochSec();
        Serial.printf("[time] NTP synced: epoch=%u\n", bootEpochSec_);
    }

    if (!started_) {
        if (!hasCredentials()) {
            return;
        }
        startFirebase();
        return;
    }

    // If token refresh is underway (app not ready), pause SSE stream so auth handshake has full heap.
    if (streamStarted_ && !impl_->app.ready()) {
        pauseCommandStream();
    }

    impl_->app.loop();
    ready_ = impl_->app.ready();

    // Re-check immediately in case an SSE command just energized the relay inside app.loop().
    if (!ready_ || (relay_ != nullptr && relay_controller_is_energized(relay_))) {
        return;
    }

    if (!initialPublished_) {
        publishInitialNodes();
        return;
    }

    uint32_t nowMs = millis();

    if ((uint32_t)(nowMs - lastHeartbeatMs_) >= HEARTBEAT_INTERVAL_MS) {
        stateDirty_ = true;
    }

    // Flush queued state/ack writes by briefly pausing SSE stream, then reopening once idle.
    // Toggle acks wait for ACK_DEBOUNCE_MS of quiet time so rapid taps keep SSE continuously open.
    bool ackReadyToFlush = ackPending_ &&
        (ackImmediate_ || (uint32_t)(nowMs - ackQueuedAtMs_) >= ACK_DEBOUNCE_MS);
    bool secretReadyToFlush = secretDirty_ && (int32_t)(nowMs - secretRetryAtMs_) >= 0;
    if ((ackReadyToFlush || stateDirty_ || metaDirty_ || secretReadyToFlush) &&
        impl_->restClient.taskCount() == 0) {
        flushPendingWrites();
        return;
    }

    if (!streamStarted_ && impl_->restClient.taskCount() == 0) {
        if (restFinishedAtMs_ == 0U) {
            restFinishedAtMs_ = nowMs;
        } else if ((uint32_t)(nowMs - restFinishedAtMs_) >= STREAM_REOPEN_DELAY_MS) {
            startCommandStream();
        }
    }
}
