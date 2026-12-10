#include <Arduino.h>

#include "config_store.h"
#include "door_sensor.h"
#include "local_api.h"
#include "pins.h"
#include "relay_controller.h"
#include "version.h"
#include "wifi_service.h"

namespace {
ConfigStore gConfigStore;
WifiService gWifi;
LocalApi gLocalApi;
RelayController gRelay;
DoorSensor gDoorSensor;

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

    // Connected STA: brief heartbeat flash every 5 seconds.
    bool on = (nowMs % 5000U) < 60U;
    digitalWrite(PIN_STATUS_LED, on ? STATUS_LED_ON : STATUS_LED_OFF);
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
    Serial.printf("[boot] AP SSID=GarageDoor-%s AP Password=%s\n",
                  cfg.deviceId.c_str(),
                  cfg.apPassword.c_str());
    Serial.printf("[boot] localSecret=%s\n", cfg.localSecret.c_str());

    gWifi.begin(&gConfigStore);
    gLocalApi.begin(&gConfigStore, &gWifi, &gRelay, &gDoorSensor);
}

void loop() {
    uint32_t nowMs = millis();

    // 1. Relay state machine (non-blocking 500 ms pulse + 3000 ms cooldown).
    bool energize = relay_controller_tick(&gRelay, nowMs);
    digitalWrite(PIN_GARAGE_RELAY, energize ? RELAY_ACTIVE_LEVEL : RELAY_INACTIVE_LEVEL);

    // 2. Debounced door reed sensor.
    bool rawHigh = (digitalRead(PIN_DOOR_SENSOR) == HIGH);
    if (door_sensor_update(&gDoorSensor, rawHigh, nowMs)) {
        Serial.printf("[sensor] Door state changed -> %s\n",
                      door_sensor_state_str(door_sensor_state(&gDoorSensor)));
    }

    // 3. WiFi STA / AP fallback + mDNS.
    gWifi.loop();

    // 4. Local HMAC-authenticated JSON REST API.
    gLocalApi.loop();

    // 5. Phase 2 OTA hook placeholder.
    if (gLocalApi.consumeOtaRequested()) {
        Serial.println(F("[ota] OTA update requested (verified OTA runner will be wired in Phase 2)"));
    }

    // 6. Status LED feedback.
    updateStatusLed(nowMs);
}
