#include <Arduino.h>
#include <WiFiClientSecure.h>

#include "cloud_client.h"
#include "config_store.h"
#include "door_sensor.h"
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
bool gLastRelayState = false;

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

    // Connected STA: brief heartbeat flash every 5 seconds (double-blip if Firebase connected).
    uint32_t phase = nowMs % 5000U;
    bool on = (phase < 60U) || (gCloud.isConnected() && phase >= 160U && phase < 220U);
    digitalWrite(PIN_STATUS_LED, on ? STATUS_LED_ON : STATUS_LED_OFF);
}

void runVerifiedOta() {
    // Ensure relay is idle and de-energized before starting OTA.
    digitalWrite(PIN_GARAGE_RELAY, RELAY_INACTIVE_LEVEL);

    // Close the Firebase TLS sessions so the OTA download is the only network work in flight.
    gCloud.stop();
    delay(50);

    OtaResult res = gOta.checkAndUpdate();
    Serial.printf("[ota] Result: %s\n", OtaUpdater::resultStr(res));

    // If OTA did not reboot (already up-to-date or aborted safely), resume cloud sync.
    gCloud.resume();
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
    Serial.printf("[boot] Garage Door Controller v%s\n", FIRMWARE_VERSION);

    relay_controller_init(&gRelay, RELAY_DEFAULT_PULSE_MS, RELAY_DEFAULT_COOLDOWN_MS);

    gConfigStore.begin();
    const DeviceConfig &cfg = gConfigStore.config();

    door_sensor_init(&gDoorSensor, DOOR_SENSOR_DEFAULT_DEBOUNCE_MS, cfg.sensorInverted);

    Serial.printf("[boot] deviceId=%s name='%s' sensorInverted=%s\n",
                  cfg.deviceId.c_str(),
                  cfg.name.c_str(),
                  cfg.sensorInverted ? "true" : "false");
#ifdef BENCH_PRINT_SECRETS
    Serial.printf("[boot] AP SSID=GarageDoor-%s AP Password=%s\n",
                  cfg.deviceId.c_str(),
                  cfg.apPassword.c_str());
    Serial.printf("[boot] localSecret=%s\n", cfg.localSecret.c_str());
#else
    Serial.printf("[boot] AP SSID=GarageDoor-%s (secrets redacted; build with -DBENCH_PRINT_SECRETS to print)\n",
                  cfg.deviceId.c_str());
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
}

void loop() {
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

    // 3. WiFi STA / AP fallback + mDNS (defer blocking rescue scans while relay is pulsing).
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
        bool executed = false;
        if (gLocalApi.consumeLocalToggle(from, executed)) {
            gCloud.onLocalToggle(from, executed);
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

    // 7. Cloud-requested clean reboot (only when relay is idle).
    if (!relay_controller_is_energized(&gRelay) && gCloud.consumeRebootRequested()) {
        digitalWrite(PIN_GARAGE_RELAY, RELAY_INACTIVE_LEVEL);
        Serial.println(F("[boot] Restarting per cloud reboot command..."));
        Serial.flush();
        delay(100);
        ESP.restart();
    }

    // 8. Status LED feedback.
    updateStatusLed(nowMs);
}
