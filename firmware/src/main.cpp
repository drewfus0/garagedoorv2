#include <Arduino.h>
#include <WiFiClientSecure.h>
#include <esp_system.h>
#include <esp_task_wdt.h>

#include "cloud_client.h"
#include "config_store.h"
#include "door_sensor.h"
#include "factory_reset.h"
#include "local_api.h"
#include "ota_updater.h"
#include "pins.h"
#include "relay_controller.h"
#include "root_certs.h"
#include "version.h"
#include "wifi_service.h"

namespace {
ConfigStore gConfigStore;
WifiService gWifi;
LocalApi gLocalApi;
CloudClient gCloud;
OtaUpdater gOta;
RelayController gRelay;
DoorSensor gDoorSensor;
FactoryResetButton gResetButton;
ResetTouchPad gResetPad;
uint32_t gLastTouchSampleMs = 0;
bool gLastRelayState = false;

constexpr uint32_t TOUCH_SAMPLE_INTERVAL_MS = 50U;
// Hardware task watchdog for loop(); safely above TLS_HANDSHAKE_TIMEOUT_SEC (15 s) and WiFi scans.
constexpr uint32_t LOOP_WDT_TIMEOUT_SEC = 60U;

void syncRelayOutput(uint32_t nowMs) {
    bool energize = relay_controller_tick(&gRelay, nowMs);
    digitalWrite(PIN_GARAGE_RELAY, energize ? RELAY_ACTIVE_LEVEL : RELAY_INACTIVE_LEVEL);
    if (energize != gLastRelayState) {
        gLastRelayState = energize;
        Serial.printf("[relay] GPIO%d -> %s (t=%lu ms)\n",
                      PIN_GARAGE_RELAY,
                      energize ? "HIGH" : "LOW",
                      static_cast<unsigned long>(nowMs));
    }
}

void updateStatusLed(uint32_t nowMs) {
    if (relay_controller_is_energized(&gRelay)) {
        digitalWrite(PIN_STATUS_LED, STATUS_LED_ON);
        return;
    }

    // Factory-reset hold feedback: solid = release to reset and keep WiFi, fast blink = release to
    // reset everything, off = held too long (releasing does nothing).
    switch (factory_reset_stage(&gResetButton, nowMs)) {
        case FACTORY_RESET_STAGE_KEEP_WIFI:
            digitalWrite(PIN_STATUS_LED, STATUS_LED_ON);
            return;
        case FACTORY_RESET_STAGE_ALL:
            digitalWrite(PIN_STATUS_LED, ((nowMs / 100U) % 2U) == 0U ? STATUS_LED_ON : STATUS_LED_OFF);
            return;
        case FACTORY_RESET_STAGE_STUCK:
            digitalWrite(PIN_STATUS_LED, STATUS_LED_OFF);
            return;
        default:
            break;
    }

    if (gWifi.isApMode()) {
        // Fast double-blink every 1.2 s in AP fallback mode.
        uint32_t phase = nowMs % 1200U;
        bool on = (phase < 100U) || (phase >= 220U && phase < 320U);
        digitalWrite(PIN_STATUS_LED, on ? STATUS_LED_ON : STATUS_LED_OFF);
        return;
    }

    if (!gWifi.isStaConnected()) {
        // Steady 250 ms blink while connecting to STA.
        bool on = ((nowMs / 250U) % 2U) == 0U;
        digitalWrite(PIN_STATUS_LED, on ? STATUS_LED_ON : STATUS_LED_OFF);
        return;
    }

    // Connected STA, adopted, and online in Firebase: keep LED off (no periodic heartbeat blink).
    if (gConfigStore.isEnrolled() && gCloud.isConnected()) {
        digitalWrite(PIN_STATUS_LED, STATUS_LED_OFF);
        return;
    }

    // Connected STA but waiting for adoption or cloud connection: brief single blip every 5 seconds.
    uint32_t phase = nowMs % 5000U;
    bool on = phase < 60U;
    digitalWrite(PIN_STATUS_LED, on ? STATUS_LED_ON : STATUS_LED_OFF);
}

// Samples the reset touch pad and, when a hold ends, resets and reboots. Never runs while the relay
// is energized: touchRead() is short, but nothing extra happens during a pulse.
void serviceFactoryReset(uint32_t nowMs) {
    if (relay_controller_is_energized(&gRelay) ||
        (uint32_t)(nowMs - gLastTouchSampleMs) < TOUCH_SAMPLE_INTERVAL_MS) {
        return;
    }
    gLastTouchSampleMs = nowMs;
    bool touched = reset_pad_update(&gResetPad, touchRead(PIN_RESET_TOUCH));
    FactoryResetAction action = factory_reset_update(&gResetButton, touched, nowMs);
    if (action == FACTORY_RESET_NONE) {
        return;
    }

    bool keepWifi = (action == FACTORY_RESET_KEEP_WIFI);
    Serial.printf("[reset] Factory reset requested (%s)\n", keepWifi ? "keep WiFi" : "everything");
    digitalWrite(PIN_GARAGE_RELAY, RELAY_INACTIVE_LEVEL);
    gCloud.stop();
    if (!gConfigStore.factoryReset(keepWifi)) {
        Serial.println(F("[reset] Factory reset failed to save; not rebooting"));
        if (keepWifi) {
            gCloud.resume();
            return;
        }
        // Some files may be gone; reboot anyway so load() falls back to whatever is left.
    }
    Serial.println(F("[reset] Factory reset done; restarting"));
    Serial.flush();
    delay(100);
    ESP.restart();
}

void runVerifiedOta() {
    // Ensure relay is idle and de-energized before starting OTA.
    digitalWrite(PIN_GARAGE_RELAY, RELAY_INACTIVE_LEVEL);

    // Pause the loop watchdog while streaming/erasing flash; re-add if OTA returns without rebooting.
    esp_task_wdt_delete(nullptr);

    // Close the Firebase TLS sessions so the OTA download is the only network work in flight.
    gCloud.stop();
    delay(50);

    OtaResult res = gOta.checkAndUpdate();
    Serial.printf("[ota] Result: %s\n", OtaUpdater::resultStr(res));

    // If OTA did not reboot (already up-to-date or aborted safely), resume cloud sync.
    gCloud.resume();
    esp_task_wdt_add(nullptr);
}
} // namespace

void setup() {
    // Physical safety rule: force relay LOW before configuring pinMode OUTPUT.
    digitalWrite(PIN_GARAGE_RELAY, RELAY_INACTIVE_LEVEL);
    pinMode(PIN_GARAGE_RELAY, OUTPUT);
    digitalWrite(PIN_GARAGE_RELAY, RELAY_INACTIVE_LEVEL);

    pinMode(PIN_DOOR_SENSOR, INPUT_PULLUP);
    pinMode(PIN_STATUS_LED, OUTPUT);
    digitalWrite(PIN_STATUS_LED, STATUS_LED_OFF);

    Serial.begin(115200);
    delay(50);
    Serial.println();
    Serial.printf("[boot] Garage Door Controller v%s (resetReason=%d)\n",
                  FIRMWARE_VERSION,
                  static_cast<int>(esp_reset_reason()));

    relay_controller_init(&gRelay, RELAY_DEFAULT_PULSE_MS, RELAY_DEFAULT_COOLDOWN_MS);

    gConfigStore.begin();
    const DeviceConfig &cfg = gConfigStore.config();

    door_sensor_init(&gDoorSensor, DOOR_SENSOR_DEFAULT_DEBOUNCE_MS, cfg.sensorInverted);
    factory_reset_init(&gResetButton,
                       FACTORY_RESET_KEEP_WIFI_MS,
                       FACTORY_RESET_ALL_MS,
                       FACTORY_RESET_MAX_HOLD_MS,
                       FACTORY_RESET_RELEASE_MS);
    reset_pad_init(&gResetPad);

    Serial.printf("[boot] deviceId=%s name='%s' sensorInverted=%s\n",
                  cfg.deviceId.c_str(),
                  cfg.name.c_str(),
                  cfg.sensorInverted ? "true" : "false");
#ifdef BENCH_PRINT_SECRETS
    Serial.printf("[boot] AP SSID=GarageDoor-%s AP Password=%s\n",
                  cfg.deviceId.c_str(),
                  cfg.apPassword.c_str());
    Serial.printf("[boot] setupSecret=%s\n", cfg.localSecret.c_str());
#else
    if (!gConfigStore.isEnrolled()) {
        Serial.printf("[boot] AP SSID=GarageDoor-%s AP Password=%s (unenrolled setup)\n",
                      cfg.deviceId.c_str(),
                      cfg.apPassword.c_str());
    } else {
        Serial.printf("[boot] AP SSID=GarageDoor-%s (secrets redacted; build with -DBENCH_PRINT_SECRETS to print)\n",
                      cfg.deviceId.c_str());
    }
#endif
    Serial.printf("[boot] freeHeap=%lu maxAlloc=%lu psram=%lu\n",
                  static_cast<unsigned long>(ESP.getFreeHeap()),
                  static_cast<unsigned long>(ESP.getMaxAllocHeap()),
                  static_cast<unsigned long>(ESP.getPsramSize()));

    gWifi.begin(&gConfigStore);
    gLocalApi.begin(&gConfigStore, &gWifi, &gRelay, &gDoorSensor);
    // Pinned Root CAs (root_certs.h) shared by CloudClient and OtaUpdater; never setInsecure().
    gCloud.begin(&gConfigStore, &gWifi, &gRelay, &gDoorSensor, ROOT_CA_BUNDLE_PEM);
    gOta.begin(ROOT_CA_BUNDLE_PEM);

    esp_task_wdt_init(LOOP_WDT_TIMEOUT_SEC, true);
    esp_task_wdt_add(nullptr);
}

void loop() {
    esp_task_wdt_reset();
    uint32_t nowMs = millis();

    // 1. Relay state machine (non-blocking 300 ms pulse + 300 ms cooldown).
    syncRelayOutput(nowMs);

    // 2. Debounced door reed sensor.
    bool rawHigh = (digitalRead(PIN_DOOR_SENSOR) == HIGH);
    if (door_sensor_update(&gDoorSensor, rawHigh, nowMs)) {
        Serial.printf("[sensor] Door state changed -> %s\n",
                      door_sensor_state_str(door_sensor_state(&gDoorSensor)));
        gCloud.onDoorStateChanged();
    }

    // 3. WiFi STA / AP fallback + mDNS (defer blocking rescue scans while relay is pulsing). The setup
    //    AP also runs next to STA while the device has no Firebase login.
    gWifi.setSetupApWanted(!gConfigStore.isEnrolled());
    gWifi.loop(relay_controller_is_energized(&gRelay));

    // 4. Local HMAC-authenticated JSON REST API.
    gLocalApi.setFirebaseConnected(gCloud.isConnected());
    gLocalApi.loop();

    if (gLocalApi.consumeDoorStateChanged()) {
        Serial.printf("[sensor] Door polarity updated -> %s\n",
                      door_sensor_state_str(door_sensor_state(&gDoorSensor)));
        gCloud.onDoorStateChanged();
    }
    if (gLocalApi.consumeMetaChanged()) {
        gCloud.onMetaChanged();
    }
    if (gLocalApi.consumeCloudCredentialsChanged()) {
        gCloud.onCredentialsChanged();
    }
    {
        String from;
        String uid;
        bool executed = false;
        if (gLocalApi.consumeLocalToggle(from, uid, executed)) {
            gCloud.onLocalToggle(from, uid, executed);
        }
    }

    // 5. Firebase Cloud sync (NTP + Email/Password auth + RTDB command stream).
    gCloud.loop();

    // Sync relay pin immediately if local API or cloud command just triggered a pulse.
    syncRelayOutput(millis());

    // 6. Verified OTA trigger (only when relay is NOT actively pulsing).
    if (!relay_controller_is_energized(&gRelay) &&
        (gLocalApi.consumeOtaRequested() || gCloud.consumeOtaRequested())) {
        runVerifiedOta();
    }

    // 7. Cloud-requested clean reboot or remote factory reset (only when relay is idle).
    if (!relay_controller_is_energized(&gRelay)) {
        bool keepWifi = true;
        if (gCloud.consumeFactoryResetRequested(keepWifi)) {
            Serial.printf("[reset] Remote factory reset executing (%s)\n", keepWifi ? "keep WiFi" : "everything");
            digitalWrite(PIN_GARAGE_RELAY, RELAY_INACTIVE_LEVEL);
            gCloud.stop();
            gConfigStore.factoryReset(keepWifi);
            Serial.flush();
            delay(100);
            ESP.restart();
        }
        if (gCloud.consumeRebootRequested() || gLocalApi.consumeRebootRequested()) {
            digitalWrite(PIN_GARAGE_RELAY, RELAY_INACTIVE_LEVEL);
            gCloud.stop();
            Serial.println(F("[boot] Restarting per reboot/recovery request..."));
            Serial.flush();
            delay(100);
            ESP.restart();
        }
    }

    // 8. Factory-reset touch pad (acts on release; reboots after a reset).
    serviceFactoryReset(millis());

    // 9. Status LED feedback.
    updateStatusLed(nowMs);
}
