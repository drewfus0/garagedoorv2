#define ENABLE_USER_AUTH
#define ENABLE_DATABASE

#include "cloud_client.h"

#include <ArduinoJson.h>
#include <FirebaseClient.h>
#include <WiFi.h>
#include <WiFiClientSecure.h>
#include <sys/time.h>
#include <time.h>

#include "command_guard.h"
#include "version.h"

namespace {
constexpr time_t MIN_VALID_EPOCH_SEC = 1700000000L; // Nov 2023
constexpr uint32_t HEARTBEAT_INTERVAL_MS = 5UL * 60UL * 1000UL;
constexpr uint32_t CLOUD_SILENCE_RESTART_MS = 15UL * 60UL * 1000UL;
constexpr uint32_t CLOUD_SILENCE_REBOOT_MS = 30UL * 60UL * 1000UL;
constexpr uint32_t REBOOT_DELAY_MS = 1500U;
// At most one pong per interval: a burst of pings (many viewers, or a buggy client) costs one write.
// A ping inside the interval is answered when it ends (newest id wins), never dropped, so viewers'
// 10 s timeout still sees a reply.
constexpr uint32_t PONG_MIN_INTERVAL_MS = 5000U;
// Key requests arrive on the device stream; this is only the safety net behind lan_recheck commands
// and the re-check that runs whenever the stream (re)connects.
constexpr uint32_t LAN_RECHECK_INTERVAL_MS = 60UL * 60UL * 1000UL;  // every stored key vs Firebase
constexpr uint32_t LAN_STEP_TIMEOUT_MS = 20000U;
constexpr uint32_t LAN_RETRY_BACKOFF_MS = 30000U;  // after a failed check (not a poll)
constexpr uint32_t ADOPT_POST_MIN_MS = 15000U;         // pending record (backs off when no invite is open)
constexpr uint32_t ADOPT_PROBE_MIN_MS = 10000U;        // "has an admin mapped me yet?"
constexpr uint32_t ADOPT_RETRY_MAX_MS = 5UL * 60UL * 1000UL;  // cap adoption retries at 5 min
constexpr uint32_t SIGNUP_RETRY_MS = 60000U;
// Bounds a stalled TLS handshake (the ESP32 default is 120 s, which would freeze loop()).
constexpr int TLS_HANDSHAKE_TIMEOUT_SEC = 15;

CloudClient *gActiveCloudClient = nullptr;
} // namespace

struct CloudClient::Impl {
    WiFiClientSecure restSsl;
    WiFiClientSecure streamSsl;
    AsyncClientClass restClient;
    AsyncClientClass streamClient;
    UserAuth *userAuth = nullptr;
    UserAccount *userAccount = nullptr;
    FirebaseApp app;
    RealtimeDatabase db;

    Impl()
        : restClient(restSsl),
          streamClient(streamSsl) {}

    ~Impl() {
        delete userAuth;
        userAuth = nullptr;
        delete userAccount;
        userAccount = nullptr;
    }
};

// An RTDB REST error body ({"error":"Permission denied"} with HTTP 401). FirebaseClient can hand such a
// body over as data, so a read is only a success when isError() is false AND the body is not an error.
// A missing node reads as "null", never as an empty body, so an empty body is a failed request too:
// on a 401, FirebaseClient reports an empty result first and the error only afterwards
// (seen on 2.1.0-alpha.12/13 serial logs).
static bool isRtdbErrorBody(const String &payload) {
    String p = payload;
    p.trim();
    return p.length() == 0 || p.startsWith("{\"error\"");
}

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
        if (gActiveCloudClient != nullptr && aResult.uid().startsWith("lanGet")) {
            gActiveCloudClient->onLanSyncResult(aResult.uid(), nullptr);
        }
        if (gActiveCloudClient != nullptr &&
            (aResult.uid().startsWith("adopt") || aResult.uid() == "signupTask")) {
            gActiveCloudClient->onAdoptionResult(aResult.uid(), nullptr, aResult.error().message());
        }
    }
    if (aResult.available()) {
        RealtimeDatabaseResult &rtdb = aResult.to<RealtimeDatabaseResult>();
        bool lanOrAdopt = aResult.uid().startsWith("lanGet") || aResult.uid().startsWith("adopt");
        if (!rtdb.isStream() && gActiveCloudClient != nullptr && lanOrAdopt) {
            // A refused read (e.g. "not adopted yet") must never count as data: 2.1.0-alpha.11 took
            // a 401 body on the adoption probe as approval.
            if (aResult.isError()) {
                return;  // already reported as a failure above
            }
            String payload = rtdb.to<String>();
            bool failed = isRtdbErrorBody(payload);
            if (aResult.uid().startsWith("lanGet")) {
                gActiveCloudClient->onLanSyncResult(aResult.uid(), failed ? nullptr : &payload);
            } else {
                gActiveCloudClient->onAdoptionResult(aResult.uid(), failed ? nullptr : &payload,
                                                     failed ? payload : String());
            }
            return;
        }
        if (rtdb.isStream()) {
            String event = rtdb.event();
            String path = rtdb.dataPath();
            String payload = rtdb.to<String>();
            if (event == "put" || event == "patch") {
                Serial.printf("[cloud] stream %s path=%s heap=%lu\n",
                              event.c_str(),
                              path.c_str(),
                              static_cast<unsigned long>(ESP.getFreeHeap()));
                if (gActiveCloudClient != nullptr) {
                    gActiveCloudClient->onStreamEvent(event, path, payload);
                }
            }
        } else if (gActiveCloudClient != nullptr && !aResult.isError() &&
                   (aResult.uid() == "setState" || aResult.uid() == "setMeta" ||
                    aResult.uid() == "setAck" || aResult.uid() == "setPong")) {
            gActiveCloudClient->onCloudActivityOk();
        }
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
    const char *caBundlePem) {
    store_ = store;
    wifi_ = wifi;
    relay_ = relay;
    sensor_ = sensor;
    caBundlePem_ = caBundlePem;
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
    resetLanSync();
    signupInFlight_ = false;
    adoptBusy_ = false;
    adoptApproved_ = false;
    adoptNameDone_ = false;
    adoptProbeOk_ = 0;
    adoptPostAtMs_ = 0;
    adoptProbeAtMs_ = 0;
    adoptPostIntervalMs_ = ADOPT_POST_MIN_MS;
    adoptProbeIntervalMs_ = ADOPT_PROBE_MIN_MS;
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

void CloudClient::onLocalToggle(const String &from, const String &uid, bool executed) {
    localToggleFrom_ = from;
    localToggleUid_ = uid;
    localToggleExecuted_ = executed;
    localToggleAtSec_ = currentEpochSec();
    localTogglePending_ = true;
    if (executed) {
        queueLastToggle("lan", uid, from);
    }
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
    if (watchdogRebootRequested_) {
        watchdogRebootRequested_ = false;
        return true;
    }
    if (rebootRequested_ &&
        !ackPending_ &&
        (impl_ == nullptr || impl_->restClient.taskCount() == 0) &&
        (uint32_t)(millis() - rebootRequestedAtMs_) >= REBOOT_DELAY_MS) {
        rebootRequested_ = false;
        return true;
    }
    return false;
}

void CloudClient::onCloudActivityOk() {
    lastCloudOkMs_ = millis();
    cloudSilenceRestarted_ = false;
}

bool CloudClient::consumeFactoryResetRequested(bool &outKeepWifi) {
    if (factoryResetRequested_ &&
        !ackPending_ &&
        (impl_ == nullptr || impl_->restClient.taskCount() == 0) &&
        (uint32_t)(millis() - factoryResetRequestedAtMs_) >= REBOOT_DELAY_MS) {
        factoryResetRequested_ = false;
        outKeepWifi = factoryResetKeepWifi_;
        return true;
    }
    return false;
}

void CloudClient::startFirebase() {
    if (started_ || stopped_ || !hasCredentials() || caBundlePem_ == nullptr) {
        return;
    }

    const FirebaseConfig &fb = store_->config().firebase;
    const String &deviceId = store_->config().deviceId;

    impl_ = new Impl();

    // Pin Root CAs (mbedTLS checks validity against the NTP-synced clock); never setInsecure().
    // Two TLS sessions stay open side by side (~45 KB each): streamSsl carries the command SSE
    // stream, restSsl carries auth and writes. app.loop() services both, and the library reopens
    // the stream by itself after a token refresh.
    impl_->restSsl.setCACert(caBundlePem_);
    impl_->restSsl.setHandshakeTimeout(TLS_HANDSHAKE_TIMEOUT_SEC);
    impl_->streamSsl.setCACert(caBundlePem_);
    impl_->streamSsl.setHandshakeTimeout(TLS_HANDSHAKE_TIMEOUT_SEC);

    Serial.printf("[cloud] Starting FirebaseClient for device '%s' (freeHeap=%lu)\n",
                  deviceId.c_str(),
                  static_cast<unsigned long>(ESP.getFreeHeap()));

    if (!fb.registered) {
        // Self-registration: create this email/password account. A successful sign-up also signs in.
        impl_->userAccount = new UserAccount(fb.apiKey.c_str());
        impl_->userAccount->email(fb.email.c_str()).password(fb.password.c_str());
        signupInFlight_ = true;
        Serial.println(F("[adopt] Creating this device's Firebase account"));
        signup(impl_->restClient, impl_->app, getAuth(*impl_->userAccount), onFirebaseResult, "signupTask");
    } else {
        impl_->userAuth = new UserAuth(
            fb.apiKey.c_str(),
            fb.email.c_str(),
            fb.password.c_str(),
            3000 /* refresh token before 3600s expiry */);
        initializeApp(impl_->restClient, impl_->app, getAuth(*impl_->userAuth), onFirebaseResult, "authTask");
    }
    impl_->app.getApp<RealtimeDatabase>(impl_->db);
    impl_->db.url(fb.databaseUrl.c_str());

    started_ = true;
    streamStarted_ = false;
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
    impl_->streamClient.setSSEFilters("get,put,patch,keep-alive,cancel,auth_revoked");
    // One stream on the whole device node: commands and LAN key requests arrive as events (no
    // polling). The device's own writes echo back too and are ignored by path.
    String devPath = "/devices/" + store_->config().deviceId;
    impl_->db.get(impl_->streamClient, devPath.c_str(), onFirebaseResult, true /* SSE */, "devStream");
    streamStarted_ = true;
    Serial.printf("[cloud] Opened device SSE stream on %s (freeHeap=%lu)\n",
                  devPath.c_str(),
                  static_cast<unsigned long>(ESP.getFreeHeap()));
}

// Routes one stream event by its path under /devices/<id> (see command_guard_stream_route()).
void CloudClient::onStreamEvent(const String &event, const String &path, const String &payload) {
    char uid[LAN_UID_MAX_LEN + 2U];
    StreamRoute route = command_guard_stream_route(path.c_str(), uid, sizeof(uid));
    if (route == STREAM_ROUTE_IGNORE || payload.length() == 0 || payload == "null") {
        return;
    }
    if (route == STREAM_ROUTE_LAN_REQUEST_ONE) {
        enqueueLanUid(String(uid), true);
        return;
    }
    JsonDocument doc;
    if (deserializeJson(doc, payload)) {
        return;
    }
    if (route == STREAM_ROUTE_ROOT) {
        if (!doc.is<JsonObject>()) {
            return;
        }
        if (event == "put") {
            // The whole node, sent on every (re)connect: re-check every stored key once, since
            // revocations may have happened while the stream was down.
            lanRecheckRequested_ = true;
        }
        // A put carries whole children; a patch may carry deeper keys such as "lanKeyRequests/<uid>".
        for (JsonPair kv : doc.as<JsonObject>()) {
            String childPath = String("/") + kv.key().c_str();
            char childUid[LAN_UID_MAX_LEN + 2U];
            StreamRoute child = command_guard_stream_route(childPath.c_str(), childUid, sizeof(childUid));
            JsonVariantConst value = kv.value();
            if (value.isNull()) {
                continue;
            }
            if (child == STREAM_ROUTE_COMMAND && value.is<JsonObjectConst>()) {
                String json;
                serializeJson(value, json);
                handleCommandJson(json);
            } else if (child == STREAM_ROUTE_PING && value.is<JsonObjectConst>()) {
                // On (re)connect this is usually an old ping: the age check drops it.
                String json;
                serializeJson(value, json);
                handlePingJson(json);
            } else if (child == STREAM_ROUTE_LAN_REQUESTS && value.is<JsonObjectConst>()) {
                for (JsonPairConst req : value.as<JsonObjectConst>()) {
                    enqueueLanUid(String(req.key().c_str()), true);
                }
            } else if (child == STREAM_ROUTE_LAN_REQUEST_ONE) {
                enqueueLanUid(String(childUid), true);
            }
        }
        return;
    }
    if (route == STREAM_ROUTE_COMMAND && doc.is<JsonObject>()) {
        handleCommandJson(payload);
    } else if (route == STREAM_ROUTE_PING && doc.is<JsonObject>()) {
        handlePingJson(payload);
    } else if (route == STREAM_ROUTE_LAN_REQUESTS && doc.is<JsonObject>()) {
        for (JsonPair req : doc.as<JsonObject>()) {
            enqueueLanUid(String(req.key().c_str()), true);
        }
    }
}

void CloudClient::publishInitialNodes() {
    if (bootEpochSec_ == 0U) {
        bootEpochSec_ = currentEpochSec();
    }
    publishMeta();
    removeLegacySecret();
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

    String path = "/devices/" + cfg.deviceId + "/meta";
    impl_->db.set<object_t>(impl_->restClient, path.c_str(), object_t(json.c_str()), onFirebaseResult, "setMeta");
    if (cfg.apPassword.length() >= 8) {
        String apPath = "/devices/" + cfg.deviceId + "/apPassword";
        impl_->db.set<String>(impl_->restClient, apPath.c_str(), cfg.apPassword, onFirebaseResult, "setApPassword");
    }
    lastPublishedIp_ = currentIp;
}

// Firmware before 2.1.0-alpha.18 published the shared LAN secret to RTDB. It is now only a setup
// credential that works while unenrolled, so a copy left in RTDB is deleted once per connection.
// No retry: a failed delete (offline, older rules) just tries again at the next connection.
void CloudClient::removeLegacySecret() {
    if (impl_ == nullptr || !ready_) {
        return;
    }
    String path = "/devices/" + store_->config().deviceId + "/localSecret";
    impl_->db.remove(impl_->restClient, path.c_str(), onFirebaseResult, "delSecret");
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

    String path = "/devices/" + cfg.deviceId + "/state";
    impl_->db.set<object_t>(impl_->restClient, path.c_str(), object_t(json.c_str()), onFirebaseResult, "setState");
}

void CloudClient::publishCommandAck(const String &cmdId, const char *status) {
    pendingAckId_ = cmdId;
    pendingAckStatus_ = status;
    ackPending_ = true;
}

void CloudClient::publishLocalToggle() {
    JsonDocument doc;
    doc["status"] = localToggleExecuted_ ? "executed" : "cooldown";
    doc["from"] = localToggleFrom_;
    doc["atSec"] = localToggleAtSec_;
    if (localToggleUid_.length() > 0) {
        doc["uid"] = localToggleUid_;
    }

    String json;
    serializeJson(doc, json);

    String path = "/devices/" + store_->config().deviceId + "/localToggle";
    impl_->db.set<object_t>(impl_->restClient, path.c_str(), object_t(json.c_str()), onFirebaseResult, "setLocalToggle");
    localTogglePending_ = false;
}

void CloudClient::queueLastToggle(const char *source, const String &uid, const String &from) {
    if (!isTimeSynced()) {
        return;  // a LAN toggle before NTP: no meaningful time to record (localToggle still notes it)
    }
    lastToggleSource_ = source;
    lastToggleUid_ = uid;
    lastToggleFrom_ = from;
    lastToggleAtSec_ = currentEpochSec();
    lastTogglePending_ = true;
}

void CloudClient::flushPendingWrites() {
    if (impl_ == nullptr || !ready_) {
        return;
    }
    if (ackPending_) {
        JsonDocument doc;
        doc["id"] = pendingAckId_;
        doc["status"] = pendingAckStatus_;
        doc["handledAtSec"] = currentEpochSec();

        String json;
        serializeJson(doc, json);

            String path = "/devices/" + store_->config().deviceId + "/commandAck";
        impl_->db.set<object_t>(impl_->restClient, path.c_str(), object_t(json.c_str()), onFirebaseResult, "setAck");
        ackPending_ = false;
    }

    if (localTogglePending_) {
        publishLocalToggle();
    }

    if (lastTogglePending_) {
        JsonDocument doc;
        doc["atSec"] = lastToggleAtSec_;
        doc["source"] = lastToggleSource_;
        if (lastToggleUid_.length() > 0) {
            doc["uid"] = lastToggleUid_;
        }
        if (lastToggleFrom_.length() > 0) {
            doc["from"] = lastToggleFrom_;
        }
        String json;
        serializeJson(doc, json);
        String path = "/devices/" + store_->config().deviceId + "/lastToggle";
        impl_->db.set<object_t>(impl_->restClient, path.c_str(), object_t(json.c_str()), onFirebaseResult, "setLastToggle");
        lastTogglePending_ = false;
    }

    if (pongReady(millis())) {
        JsonDocument doc;
        doc["id"] = pongId_;
        doc["atSec"] = currentEpochSec();
        String json;
        serializeJson(doc, json);
        String path = "/devices/" + store_->config().deviceId + "/pong";
        impl_->db.set<object_t>(impl_->restClient, path.c_str(), object_t(json.c_str()), onFirebaseResult, "setPong");
        pongPending_ = false;
        pongSent_ = true;
        lastPongAtMs_ = millis();
    }

    if (metaDirty_) {
        metaDirty_ = false;
        publishMeta();
    }

    if (stateDirty_) {
        stateDirty_ = false;
        lastHeartbeatMs_ = millis();
        publishState();
    }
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
            queueLastToggle("cloud", String(doc["requestedBy"] | ""), String());
        } else {
            Serial.printf("[cloud] Toggle command id=%s rejected by cooldown\n", cmdId.c_str());
            publishCommandAck(cmdId, "cooldown");
        }
    } else if (action == CMD_ACTION_OTA_UPDATE) {
        Serial.printf("[cloud] Scheduled OTA update command id=%s\n", cmdId.c_str());
        publishCommandAck(cmdId, "ota_scheduled");
        otaRequested_ = true;
    } else if (action == CMD_ACTION_LAN_RECHECK) {
        Serial.printf("[cloud] LAN key re-check requested (command id=%s)\n", cmdId.c_str());
        lanRecheckRequested_ = true;
        publishCommandAck(cmdId, "lan_rechecked");
    } else if (action == CMD_ACTION_REBOOT) {
        Serial.printf("[cloud] Scheduled reboot command id=%s\n", cmdId.c_str());
        publishCommandAck(cmdId, "rebooting");
        rebootRequested_ = true;
        rebootRequestedAtMs_ = millis();
    } else if (action == CMD_ACTION_FACTORY_RESET_KEEP_WIFI || action == CMD_ACTION_FACTORY_RESET) {
        bool keepWifi = (action == CMD_ACTION_FACTORY_RESET_KEEP_WIFI);
        Serial.printf("[cloud] Scheduled remote factory reset (%s) command id=%s\n",
                      keepWifi ? "keep WiFi" : "everything",
                      cmdId.c_str());
        publishCommandAck(cmdId, "factory_resetting");
        factoryResetRequested_ = true;
        factoryResetKeepWifi_ = keepWifi;
        factoryResetRequestedAtMs_ = millis();
    }
}

// Answers an app's presence ping with /pong. Never touches the relay or the command slot, so a ping
// can't replace, queue behind or delay a toggle; the reply goes out with the next batch of writes.
void CloudClient::handlePingJson(const String &payload) {
    JsonDocument doc;
    if (deserializeJson(doc, payload)) {
        return;
    }
    String pingId = doc["id"] | "";
    uint64_t requestedAtMs = doc["requestedAtMs"] | 0ULL;
    CommandDecision decision = command_guard_evaluate_ping(
        lastPingId_.c_str(), pingId.c_str(), requestedAtMs, currentEpochMs(), COMMAND_MAX_AGE_MS);
    if (decision != CMD_DECISION_ACCEPT) {
        return;  // duplicate, stale (e.g. replayed on reconnect), malformed, or no clock yet
    }
    lastPingId_ = pingId;
    pongId_ = pingId;
    pongPending_ = true;
}

bool CloudClient::pongReady(uint32_t nowMs) const {
    return pongPending_ && (!pongSent_ || (uint32_t)(nowMs - lastPongAtMs_) >= PONG_MIN_INTERVAL_MS);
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
        lastCloudOkMs_ = millis();
        cloudSilenceRestarted_ = false;
        if (started_ && initialPublished_) {
            // WiFi STA reconnected after an outage: drop any stale TLS sockets and refresh IP/state.
            pauseCommandStream();
            if (impl_ != nullptr) {
                impl_->restSsl.stop();
            }
            if (wifi_->currentIp() != lastPublishedIp_) {
                metaDirty_ = true;
            }
            stateDirty_ = true;
            Serial.printf("[cloud] WiFi STA reconnected (ip=%s); refreshing cloud state and SSE stream\n",
                          wifi_->currentIp().c_str());
        }
    }

    // Real-time safety: never run TLS handshakes while the 300 ms relay pulse is active.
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

    if (restartRequested_) {
        restartRequested_ = false;
        stop();
        resume();
        return;
    }

    if (!started_) {
        if ((int32_t)(millis() - signupRetryAtMs_) < 0) {
            return;
        }
        if (!hasCredentials() && !prepareSelfRegistration()) {
            return;
        }
        startFirebase();
        return;
    }

    impl_->app.loop();
    ready_ = impl_->app.ready();

    // Cloud-silence self-recovery: if an enrolled device stays connected to WiFi with no
    // successful cloud write or stream keep-alive for 15 min, restart CloudClient; after 30 min,
    // schedule a clean reboot (checked in main.cpp only when the relay is idle).
    if (store_->config().firebase.adopted && lastCloudOkMs_ != 0U) {
        uint32_t silenceMs = (uint32_t)(millis() - lastCloudOkMs_);
        if (!cloudSilenceRestarted_ && silenceMs >= CLOUD_SILENCE_RESTART_MS) {
            Serial.println(F("[cloud] No cloud activity for 15 min while WiFi is up; restarting CloudClient"));
            cloudSilenceRestarted_ = true;
            stop();
            resume();
            return;
        }
        if (cloudSilenceRestarted_ && silenceMs >= CLOUD_SILENCE_REBOOT_MS) {
            Serial.println(F("[cloud] No cloud activity for 30 min; scheduling recovery reboot"));
            watchdogRebootRequested_ = true;
            return;
        }
    }

    // Re-check immediately in case an SSE command just energized the relay inside app.loop().
    if (!ready_ || (relay_ != nullptr && relay_controller_is_energized(relay_))) {
        return;
    }

    if (signupInFlight_) {
        // Sign-up succeeded (the app is ready): remember that the account exists.
        signupInFlight_ = false;
        if (store_->markRegistered()) {
            Serial.printf("[adopt] Registered as %s; waiting for an admin to adopt %s\n",
                          impl_->app.getUid().c_str(), store_->config().deviceId.c_str());
        }
    }

    if (!store_->config().firebase.adopted) {
        serviceAdoption(millis());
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

    // The command stream stays open while writes go out on the separate REST session.
    if (!streamStarted_) {
        startCommandStream();
    }

    // Flush queued acks/state/meta as soon as the previous batch of writes has finished.
    // Acks are sent right away (no debounce needed now that writes don't interrupt the stream);
    // a newer ack replaces one that is still queued, so rapid taps report the latest outcome.
    if ((ackPending_ || localTogglePending_ || lastTogglePending_ || pongReady(nowMs) || stateDirty_ || metaDirty_) &&
        impl_->restClient.taskCount() == 0) {
        flushPendingWrites();
    }

    serviceLanSync(nowMs);
}

// ---- Per-user LAN keys --------------------------------------------------------------------------

void CloudClient::resetLanSync() {
    lanStep_ = LanStep::Idle;
    lanQueueCount_ = 0;
    lanCurUid_ = String();
    lanRecheckRequested_ = true;  // re-verify everything once the cloud is back
    lanPruneRequested_ = true;
    lanStaleCount_ = 0;
}

bool CloudClient::enqueueLanUid(const String &uid, bool fromRequest) {
    if (!lan_uid_is_valid(uid.c_str())) {
        return false;
    }
    for (size_t i = 0; i < lanQueueCount_; ++i) {
        if (lanQueue_[i] == uid) {
            lanQueueFromRequest_[i] = lanQueueFromRequest_[i] || fromRequest;
            return true;
        }
    }
    if (lanQueueCount_ >= LAN_QUEUE_LEN) {
        return false;
    }
    lanQueue_[lanQueueCount_] = uid;
    lanQueueFromRequest_[lanQueueCount_] = fromRequest;
    ++lanQueueCount_;
    return true;
}

// Runs from the Firebase callback; only records results. Network and flash work happens in loop().
void CloudClient::onLanSyncResult(const String &tag, const String *payload) {
    if (payload == nullptr) {
        // A failed read keeps whatever the device has: a transient error must not lock users out.
        // The stream won't resend the request, so the check goes back in the queue after a pause.
        Serial.printf("[lan] %s failed; retrying in 30 s\n", tag.c_str());
        if (lanStep_ == LanStep::WaitRole || lanStep_ == LanStep::WaitGrant) {
            enqueueLanUid(lanCurUid_, lanCurFromRequest_);
        }
        lanBackoffUntilMs_ = millis() + LAN_RETRY_BACKOFF_MS;
        lanStep_ = LanStep::Idle;
        return;
    }
    JsonDocument doc;
    bool parsed = !deserializeJson(doc, *payload);
    if (tag == "lanGetKeys" && lanStep_ == LanStep::WaitKeys) {
        lanStaleCount_ = 0;
        if (parsed && doc.is<JsonObject>()) {
            const LanKeyTable &keys = store_->lanKeys();
            for (JsonPair kv : doc.as<JsonObject>()) {
                const char *uid = kv.key().c_str();
                if (lan_table_find(&keys, uid) < 0 && lan_uid_is_valid(uid) && lanStaleCount_ < LAN_MAX_USERS) {
                    lanStaleUids_[lanStaleCount_++] = String(uid);
                }
            }
        }
        lanStep_ = LanStep::HaveKeys;
    } else if (tag == "lanGetRole" && lanStep_ == LanStep::WaitRole) {
        // String values arrive unquoted from the library, so they are not parsed as JSON.
        char value[32];
        const char *role = lan_rtdb_string(payload->c_str(), value, sizeof(value));
        lanCurRole_ = role != nullptr ? String(role) : String();
        lanStep_ = LanStep::HaveRole;
    } else if (tag == "lanGetGrant" && lanStep_ == LanStep::WaitGrant) {
        char value[32];
        const char *grant = lan_rtdb_string(payload->c_str(), value, sizeof(value));
        lanCurGrant_ = grant != nullptr ? String(grant) : String();
        Serial.printf("[lan] %s: role=%s grant=%s\n", lanCurUid_.c_str(),
                      lanCurRole_.length() ? lanCurRole_.c_str() : "-",
                      lanCurGrant_.length() ? lanCurGrant_.c_str() : "-");
        lanStep_ = LanStep::HaveGrant;
    }
}

void CloudClient::applyLanDecision() {
    const String deviceId = store_->config().deviceId;
    const String keyPath = "/devices/" + deviceId + "/lanKeys/" + lanCurUid_;
    LanLevel level = lan_level_from_firebase(lanCurRole_.c_str(), lanCurGrant_.c_str());
    const LanKeyTable &keys = store_->lanKeys();
    int index = lan_table_find(&keys, lanCurUid_.c_str());

    if (level == LAN_LEVEL_NONE) {
        if (index >= 0) {
            if (store_->removeLanKey(lanCurUid_.c_str())) {
                Serial.printf("[lan] Revoked LAN key of %s\n", lanCurUid_.c_str());
                impl_->db.remove(impl_->restClient, keyPath.c_str(), onFirebaseResult, "lanDelKey");
            } else {
                Serial.println(F("[lan] Could not save the revocation; retrying in 30 s"));
                enqueueLanUid(lanCurUid_, lanCurFromRequest_);
                lanBackoffUntilMs_ = millis() + LAN_RETRY_BACKOFF_MS;
                return;
            }
        }
    } else {
        String key;
        if (index >= 0) {
            key = String(keys.entries[index].key);
        } else {
            key = ConfigStore::newRandomKey();
        }
        bool changed = index < 0 || keys.entries[index].level != static_cast<uint8_t>(level);
        if (changed && !store_->putLanKey(lanCurUid_.c_str(), level, key.c_str())) {
            Serial.println(F("[lan] Could not save a LAN key; retrying in 30 s"));
            enqueueLanUid(lanCurUid_, lanCurFromRequest_);
            lanBackoffUntilMs_ = millis() + LAN_RETRY_BACKOFF_MS;
            return;
        }
        if (changed) {
            Serial.printf("[lan] %s LAN key of %s (%s)\n", index < 0 ? "Issued" : "Updated",
                          lanCurUid_.c_str(), lan_level_str(level));
        }
        // Publish on a request (the user may have lost it) and whenever the key is new.
        if (lanCurFromRequest_ || index < 0) {
            impl_->db.set<String>(impl_->restClient, keyPath.c_str(), key, onFirebaseResult, "lanSetKey");
        }
    }
    if (lanCurFromRequest_) {
        String reqPath = "/devices/" + deviceId + "/lanKeyRequests/" + lanCurUid_;
        impl_->db.remove(impl_->restClient, reqPath.c_str(), onFirebaseResult, "lanDelRequest");
    }
}

void CloudClient::serviceLanSync(uint32_t nowMs) {
    if (lanStep_ == LanStep::WaitRole || lanStep_ == LanStep::WaitGrant ||
        lanStep_ == LanStep::WaitKeys) {
        if ((uint32_t)(nowMs - lanStepAtMs_) >= LAN_STEP_TIMEOUT_MS) {
            Serial.println(F("[lan] Read timed out; retrying in 30 s"));
            if (lanStep_ == LanStep::WaitRole || lanStep_ == LanStep::WaitGrant) {
                enqueueLanUid(lanCurUid_, lanCurFromRequest_);
            }
            lanBackoffUntilMs_ = nowMs + LAN_RETRY_BACKOFF_MS;
            lanStep_ = LanStep::Idle;
        }
        return;
    }
    if (impl_->restClient.taskCount() != 0) {
        return;
    }
    const String deviceId = store_->config().deviceId;

    if (lanStep_ == LanStep::HaveRole) {
        String path = "/accessControl/users/" + lanCurUid_ + "/devices/" + deviceId;
        impl_->db.get(impl_->restClient, path.c_str(), onFirebaseResult, false, "lanGetGrant");
        lanStep_ = LanStep::WaitGrant;
        lanStepAtMs_ = nowMs;
        return;
    }
    if (lanStep_ == LanStep::HaveGrant) {
        applyLanDecision();
        lanStep_ = LanStep::Idle;
        return;
    }
    if (lanStep_ == LanStep::HaveKeys) {
        // A key in RTDB that this device does not hold can never work; delete it so that user's app
        // sees no key and asks for a new one.
        for (size_t i = 0; i < lanStaleCount_; ++i) {
            Serial.printf("[lan] Removing stale published key of %s\n", lanStaleUids_[i].c_str());
            String path = "/devices/" + deviceId + "/lanKeys/" + lanStaleUids_[i];
            impl_->db.remove(impl_->restClient, path.c_str(), onFirebaseResult, "lanDelStale");
            lanStaleUids_[i] = String();
        }
        lanStaleCount_ = 0;
        lanStep_ = LanStep::Idle;
        return;
    }

    // Idle: due work in priority order.
    if (lanPruneRequested_) {
        lanPruneRequested_ = false;
        String path = "/devices/" + deviceId + "/lanKeys";
        impl_->db.get(impl_->restClient, path.c_str(), onFirebaseResult, false, "lanGetKeys");
        lanStep_ = LanStep::WaitKeys;
        lanStepAtMs_ = nowMs;
        return;
    }
    if (lanRecheckRequested_ || (uint32_t)(nowMs - lanRecheckAtMs_) >= LAN_RECHECK_INTERVAL_MS) {
        lanRecheckRequested_ = false;
        lanPruneRequested_ = true;  // after this pass, also drop published keys it no longer holds
        lanRecheckAtMs_ = nowMs;
        const LanKeyTable &keys = store_->lanKeys();
        for (size_t i = 0; i < LAN_MAX_USERS; ++i) {
            if (keys.entries[i].used) {
                enqueueLanUid(String(keys.entries[i].uid), false);
            }
        }
    }
    if (lanQueueCount_ > 0 && (int32_t)(nowMs - lanBackoffUntilMs_) >= 0) {
        lanCurUid_ = lanQueue_[0];
        lanCurFromRequest_ = lanQueueFromRequest_[0];
        for (size_t i = 1; i < lanQueueCount_; ++i) {
            lanQueue_[i - 1] = lanQueue_[i];
            lanQueueFromRequest_[i - 1] = lanQueueFromRequest_[i];
        }
        --lanQueueCount_;
        lanQueue_[lanQueueCount_] = String();
        lanCurRole_ = String();
        lanCurGrant_ = String();
        String path = "/accessControl/users/" + lanCurUid_ + "/role";
        impl_->db.get(impl_->restClient, path.c_str(), onFirebaseResult, false, "lanGetRole");
        lanStep_ = LanStep::WaitRole;
        lanStepAtMs_ = nowMs;
        return;
    }
}

// ---- Self-registration and adoption -------------------------------------------------------------

// Creates a login for an unenrolled device that has the project's API key and database URL (from
// secrets.h). Only when it is on the home WiFi, so the account is made once it can be used.
bool CloudClient::prepareSelfRegistration() {
    const DeviceConfig &cfg = store_->config();
    if (cfg.firebase.apiKey.isEmpty() || cfg.firebase.databaseUrl.isEmpty() || !wifi_->isStaConnected()) {
        return false;
    }
    if (!cfg.firebase.email.isEmpty() && !cfg.firebase.password.isEmpty()) {
        return true;
    }
    // Same shape as the Android enrollment flow's logins; the domain is never mailed.
    uint8_t raw[24];
    ConfigStore::fillRandomBytes(raw, sizeof(raw));
    static const char ALPHABET[] = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789";
    String password;
    for (size_t i = 0; i < 24; ++i) {
        password += ALPHABET[raw[i] % (sizeof(ALPHABET) - 1)];
    }
    ConfigStore::fillRandomBytes(raw, 3);
    char suffix[7];
    snprintf(suffix, sizeof(suffix), "%02x%02x%02x", raw[0], raw[1], raw[2]);
    memset(raw, 0, sizeof(raw));

    String host = cfg.firebase.databaseUrl;
    host.replace("https://", "");
    int dash = host.indexOf("-default-rtdb");
    String project = dash > 0 ? host.substring(0, dash) : String("garagedoor");
    String email = "garage-" + cfg.deviceId + "-" + suffix + "@devices." + project + ".firebaseapp.com";
    if (!store_->startSelfRegistration(email, password)) {
        Serial.println(F("[adopt] Could not save a new login; retrying later"));
        signupRetryAtMs_ = millis() + SIGNUP_RETRY_MS;
        return false;
    }
    Serial.printf("[adopt] New device login %s (not adopted yet)\n", email.c_str());
    return true;
}

void CloudClient::onAdoptionResult(const String &tag, const String *payload, const String &error) {
    if (tag == "signupTask") {
        if (payload != nullptr || error.length() == 0) {
            return;  // success is picked up in loop() once the app is ready
        }
        signupInFlight_ = false;
        if (error.indexOf("EMAIL_EXISTS") >= 0) {
            // A previous attempt created it (e.g. power cut before the flag was saved): sign in instead.
            store_->markRegistered();
            Serial.println(F("[adopt] Account already exists; signing in"));
        } else {
            Serial.printf("[adopt] Sign-up failed (%s); retrying in 60 s\n", error.c_str());
            signupRetryAtMs_ = millis() + SIGNUP_RETRY_MS;
        }
        restartRequested_ = true;
        return;
    }
    adoptBusy_ = false;
    if (payload == nullptr && tag == "adoptProbe") {
        // A refusal may arrive after a result was already reported: it always wins.
        adoptApproved_ = false;
        adoptProbeOk_ = 0;
        adoptNameDone_ = false;
    }
    if (tag == "adoptPost") {
        if (payload != nullptr) {
            Serial.println(F("[adopt] Posted the pending adoption record"));
            // Record is now live: probe promptly for admin approval, and back off re-posting.
            adoptProbeIntervalMs_ = ADOPT_PROBE_MIN_MS;
            adoptPostIntervalMs_ = ADOPT_RETRY_MAX_MS;
        } else {
            // Failure is normal until an admin opens an invite (or once the record already exists).
            uint32_t next = adoptPostIntervalMs_ * 2U;
            adoptPostIntervalMs_ = next > ADOPT_RETRY_MAX_MS ? ADOPT_RETRY_MAX_MS : next;
        }
    } else if (tag == "adoptProbe") {
        if (payload != nullptr) {
            // Our own subtree is readable: the admin mapped this account. Two clean reads in a row
            // (10 s apart) before acting, so a late refusal can still cancel it.
            adoptProbeIntervalMs_ = ADOPT_PROBE_MIN_MS;
            if (++adoptProbeOk_ >= 2) {
                adoptApproved_ = true;
                Serial.println(F("[adopt] Adopted by an admin"));
            }
        } else {
            uint32_t next = adoptProbeIntervalMs_ * 2U;
            adoptProbeIntervalMs_ = next > ADOPT_RETRY_MAX_MS ? ADOPT_RETRY_MAX_MS : next;
        }
    } else if (tag == "adoptName") {
        char value[65];
        const char *name = payload != nullptr ? lan_rtdb_string(payload->c_str(), value, sizeof(value)) : nullptr;
        adoptName_ = name != nullptr ? String(name) : String();
        adoptNameDone_ = payload != nullptr;  // a failed read is retried; a missing name is fine
        if (payload == nullptr) {
            adoptName_ = String();
        }
    }
}

void CloudClient::serviceAdoption(uint32_t nowMs) {
    if (adoptBusy_ && (uint32_t)(nowMs - adoptBusyAtMs_) >= LAN_STEP_TIMEOUT_MS) {
        adoptBusy_ = false;  // a reply that never came must not stall adoption
    }
    if (adoptBusy_ || impl_->restClient.taskCount() != 0) {
        return;
    }
    adoptBusyAtMs_ = nowMs;
    const DeviceConfig &cfg = store_->config();
    const String deviceId = cfg.deviceId;

    if (adoptApproved_) {
        if (!adoptNameDone_) {
            // Set by the approving admin (deviceDirectory can be overwritten with the old name).
            String path = "/devices/" + deviceId + "/adoptedName";
            adoptBusy_ = true;
            impl_->db.get(impl_->restClient, path.c_str(), onFirebaseResult, false, "adoptName");
            return;
        }
        if (store_->markAdopted(adoptName_)) {
            String path = "/devices/" + deviceId + "/adoptedName";
            impl_->db.remove(impl_->restClient, path.c_str(), onFirebaseResult, "adoptNameClear");
            Serial.printf("[adopt] Adoption saved (name '%s'); starting normal cloud sync\n", cfg.name.c_str());
            adoptApproved_ = false;
            adoptNameDone_ = false;
            metaDirty_ = true;
            restartRequested_ = true;
        }
        return;
    }

    if (adoptProbeAtMs_ == 0U || (uint32_t)(nowMs - adoptProbeAtMs_) >= adoptProbeIntervalMs_) {
        adoptProbeAtMs_ = nowMs == 0U ? 1U : nowMs;
        String path = "/devices/" + deviceId + "/meta";
        adoptBusy_ = true;
        impl_->db.get(impl_->restClient, path.c_str(), onFirebaseResult, false, "adoptProbe");
        return;
    }

    if (adoptPostAtMs_ == 0U || (uint32_t)(nowMs - adoptPostAtMs_) >= adoptPostIntervalMs_) {
        adoptPostAtMs_ = nowMs == 0U ? 1U : nowMs;
        String uid = impl_->app.getUid();
        char proof[65];
        lan_adoption_proof(cfg.apPassword.c_str(), deviceId.c_str(), uid.c_str(), proof);
        JsonDocument doc;
        doc["uid"] = uid;
        doc["proof"] = proof;
        doc["createdAtMs"][".sv"] = "timestamp";
        doc["ip"] = wifi_->currentIp();
        doc["firmwareVersion"] = FIRMWARE_VERSION;
        String json;
        serializeJson(doc, json);
        String path = "/pendingAdoptions/" + deviceId;
        adoptBusy_ = true;
        impl_->db.set<object_t>(impl_->restClient, path.c_str(), object_t(json.c_str()), onFirebaseResult, "adoptPost");
    }
}
