# Hardware Specification & Bench Test Procedure

## Microcontroller & Build Target

| Property | Value |
| :--- | :--- |
| **Board** | LOLIN D32 PRO (ESP32-WROVER, ESP32-D0WDQ6 rev 1.0, dual core 240 MHz) |
| **PlatformIO Env** | `lolin_d32_pro` (`espressif32@6.12.0` = Arduino-ESP32 core 2.0.17, ESP-IDF 4.4) |
| **Memory** | ~320 KB internal RAM, 4 MB PSRAM (unused), 4 MB flash. Some D32 PROs have 16 MB; `esptool.py flash_id` tells. |
| **Partitions** | `min_spiffs.csv`: two 1.9 MB OTA app slots + 128 KB LittleFS (`spiffs` label) |
| **USB / Serial** | Micro-USB, CH340C with auto-reset; monitor `115200` baud, upload `921600` baud |
| **Power** | 5 V USB. The LiPo connector is deliberately unused: with mains down the opener has no power either. |

Superseded hardware: the 2.0.x firmware ran on a WeMos D1 Mini Pro (ESP8266). From 2.1.0 the firmware targets
only the D32 PRO; ESP8266 support was removed.

## GPIO Pinout & Wiring

| Function | GPIO | Header label | Mode | Behavior / Polarity |
| :--- | :---: | :---: | :--- | :--- |
| **Garage Relay** | `GPIO26` | `26` (DAC_2) | `OUTPUT` | Idle `LOW`. Pulse `HIGH` for `300 ms`, then `LOW` (momentary contact across the opener's wall-button terminals). |
| **Door Reed Sensor** | `GPIO4` | `4` | `INPUT_PULLUP` | 50 ms software debounce. Default: `HIGH` = **Closed**, `LOW` = **Open** (configurable via `sensorInverted`). Reed switch to `GND`. |
| **Status LED** | `GPIO5` | onboard | `OUTPUT` | Onboard blue `LED_BUILTIN`, active `LOW`. Blink patterns for AP, WiFi and OTA. |
| **Reset touch pad** | `GPIO13` | `13` | touch `T4` | Bare wire, screw head or copper pad (no pull-up, nothing else on the pin). Hold 3 s: reset, keep WiFi. Hold 10 s: reset everything. Acts on release. |

### Relay: Panasonic AQY212EH PhotoMOS

- Opto-isolated solid-state relay (1 Form A, 60 V, 1.1 A AC/DC load), so the board needs no 5 V relay coil supply or
  flyback diode.
- Input LED wiring: `GPIO26 -> 330 ohm -> LED anode (pin 1)`, `LED cathode (pin 2) -> GND`. That gives roughly
  (3.3 V - 1.2 V) / 330 ohm = ~6 mA, comfortably above the ~3 mA maximum operate current and well inside the GPIO's
  drive limit.
- Output pins 3/4 go across the opener's wall-button terminals (no polarity for low-voltage DC/AC button circuits).

### Factory-reset touch pad

The board has no BOOT button, so factory reset uses the ESP32's capacitive touch sensing. Touch channels are on
GPIO0/2/4/12/13/14/15/27/32/33; GPIO13 (`T4`) is the only one that is not a strapping pin, not the door sensor, and
not on the TFT connector. Touch sensing only reports "touched now"; the firmware samples it every 50 ms and times
the hold itself (`firmware/src/factory_reset.c`), tracking the untouched baseline so slow drift isn't a touch.
A touch is a reading under 66 % of that baseline. With nothing connected to GPIO13 it never triggers.

Keep the lead short (under ~20 cm) and inside the enclosure, so a reset needs someone at the board. Full behaviour
is in `docs/API_SPEC.md` ("Factory Reset").

### Pin choices on this board

- `GPIO26` floats during reset/boot and is never driven by the boot ROM; the relay only turns on when firmware drives
  it `HIGH`. Its leakage cannot light the AQY212EH input LED.
- `GPIO4` is also the TF-card chip select and already has a 10k pull-up (R2) on the board. Leave the TF slot empty.
- Avoid: `GPIO0/2/12/15` (boot strapping; `GPIO12` selects the 1.8 V flash voltage), `GPIO16/17` (PSRAM, not on the
  header), `GPIO34-39` (input-only, no pull-ups), `GPIO14/27/32/33` (shared with the TFT connector).

## Physical Safety Guarantees

1. **Safe Boot State:** `digitalWrite(PIN_GARAGE_RELAY, LOW)` is executed before `pinMode(PIN_GARAGE_RELAY, OUTPUT)` at the very start of `setup()`.
2. **Non-Blocking Pulse & Cooldown:** The 300 ms relay pulse is driven by a non-blocking state machine in `loop()` with a 300 ms minimum cooldown between triggers.
3. **Anti-Replay:** Remote cloud commands include a unique `id` and server timestamp (`requestedAtMs`). Commands older than 30 s or matching `lastHandledCommandId` are ignored.
4. **OTA can't brick the controller:** a new image is written to the inactive OTA slot and only made bootable after its SHA-256, RSA release signature and ESP32 image checks all pass.

## Pre-Installation Bench Checklist

Verify every item on the bench with a multimeter or LED across the AQY212EH output before connecting to the garage
opener:

- [ ] **Cold power-on:** Relay output stays open (no glitch pulse).
- [ ] **Reset button / software reset / OTA reboot / USB flashing:** Relay output stays open.
- [ ] **Power cycle with an old `command` still in Firebase:** Relay does **not** trigger.
- [ ] **Rapid double-tap:** Cooldown returns `429` locally and prevents unintended double pulse.
- [ ] **WiFi router turned off:** Device enters AP mode (`GarageDoor-<deviceId>`), local HMAC control works, and device returns to STA mode automatically when WiFi returns.
- [ ] **Unauthenticated HTTP request to `/api/v1/toggle`:** Returns `401 Unauthorized`.
- [ ] **Replayed HMAC request with reused nonce:** Returns `401 Unauthorized`.
- [ ] **Reed switch open/closed transition:** Updates `/api/v1/status` and Firebase `state/door` within 1 second.
- [ ] **OTA with corrupted/mismatched SHA-256 binary:** Aborted cleanly without rebooting.
- [ ] **OTA with an unsigned or wrongly signed image:** `signature_invalid`, no reboot, still running the old version.
- [ ] **Touch pad tap (< 3 s):** nothing happens. **Hold 3 s:** LED solid; on release the device reboots unenrolled, rejoins the home WiFi, and also shows `GarageDoor-<deviceId>`. **Hold 10 s:** LED fast blinks; on release it reboots into AP setup mode with no WiFi saved. **Hold > 30 s:** LED off; release does nothing. Relay never pulses.
- [ ] **Unenrolled on home WiFi:** `/api/v1/setup/secret` returns `403` from the home LAN and the setup secret from the setup network; enrolling again stops the setup network, and the old setup secret then gets `401`.
