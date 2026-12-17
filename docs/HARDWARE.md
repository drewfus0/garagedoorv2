# Hardware Specification & Bench Test Procedure

## Microcontroller & Build Target

| Property | Value |
| :--- | :--- |
| **Board** | WeMos D1 Mini Pro (ESP8266EX) |
| **PlatformIO Board** | `d1_mini_pro` (`espressif8266`, Arduino framework) |
| **Flash Size & Layout** | 16 MB (`eagle.flash.16m14m.ld`, `dio` mode) |
| **CPU / Flash Freq** | 160 MHz CPU / 40 MHz Flash (160 MHz since 2.0.0-alpha.9 to speed up BearSSL TLS) |
| **Serial / Upload** | Monitor `115200` baud, Upload `460800` baud, `nodemcu` reset method |

## GPIO Pinout & Wiring

| Function | GPIO | D1 Mini Label | Mode | Behavior / Polarity |
| :--- | :---: | :---: | :--- | :--- |
| **Garage Relay** | `GPIO5` | `D1` | `OUTPUT` | Idle `LOW`. Pulse `HIGH` for `300 ms`, then `LOW` (momentary dry-contact). |
| **Door Reed Sensor** | `GPIO4` | `D2` | `INPUT_PULLUP` | 50 ms software debounce. Default: `HIGH` = **Closed**, `LOW` = **Open** (configurable via `sensorInverted`). |
| **Status LED** | `GPIO2` | `D4` | `OUTPUT` | `LED_BUILTIN` (active `LOW`). Status blink patterns for AP, WiFi, and OTA. |

> `GPIO5` (`D1`) and `GPIO4` (`D2`) are not ESP8266 boot-strapping pins and do not glitch `HIGH` on power-on or reset.

## Physical Safety Guarantees

1. **Safe Boot State:** `digitalWrite(PIN_RELAY, LOW)` is executed before `pinMode(PIN_RELAY, OUTPUT)` at the very start of `setup()`.
2. **Non-Blocking Pulse & Cooldown:** The 300 ms relay pulse is driven by a non-blocking state machine in `loop()` with a 300 ms minimum cooldown between triggers.
3. **Anti-Replay:** Remote cloud commands include a unique `id` and server timestamp (`requestedAtMs`). Commands older than 30 s or matching `lastHandledCommandId` are ignored.

## Pre-Installation Bench Checklist

Verify every item on the bench with a multimeter or LED on `GPIO5` before connecting to the garage motor:

- [ ] **Cold power-on:** Relay stays `LOW` (no glitch pulse).
- [ ] **Software reset / watchdog reset / OTA reboot:** Relay stays `LOW`.
- [ ] **Power cycle with an old `command` still in Firebase:** Relay does **not** trigger.
- [ ] **Rapid double-tap:** Cooldown returns `429` locally and prevents unintended double pulse.
- [ ] **WiFi router turned off:** Device enters AP mode (`GarageDoor-<ChipID>`), local HMAC control works, and device returns to STA mode automatically when WiFi returns.
- [ ] **Unauthenticated HTTP request to `/api/v1/toggle`:** Returns `401 Unauthorized`.
- [ ] **Replayed HMAC request with reused nonce:** Returns `401 Unauthorized`.
- [ ] **Reed switch open/closed transition:** Updates `/api/v1/status` and Firebase `state/door` within 1 second.
- [ ] **OTA with corrupted/mismatched SHA-256 binary:** Aborted cleanly without rebooting.
