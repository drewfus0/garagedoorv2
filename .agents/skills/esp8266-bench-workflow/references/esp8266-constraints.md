# ESP8266 Hardware, Memory, TLS & OTA Constraints

Reference notes captured from live WeMos D1 Mini Pro (`d1_mini_pro`) bench testing.

## 1. GPIO Pinout & Timing

| Function | GPIO | Label | Mode | Behavior |
| :--- | :---: | :---: | :--- | :--- |
| **Garage Relay** | `GPIO5` | `D1` | `OUTPUT` | Idle `LOW`. Non-blocking `300 ms` `HIGH` pulse + `300 ms` `LOW` cooldown (`RELAY_DEFAULT_PULSE_MS`, `RELAY_DEFAULT_COOLDOWN_MS`). |
| **Door Reed Sensor** | `GPIO4` | `D2` | `INPUT_PULLUP` | `50 ms` software debounce. Default `HIGH` = `closed`, `LOW` = `open` (configurable via `sensorInverted`). |
| **Status LED** | `GPIO2` | `D4` | `OUTPUT` | `LED_BUILTIN` (active `LOW`). Double-blink in AP mode, fast blink connecting STA, heartbeat flash when connected. |

- `GPIO5` and `GPIO4` are not boot-strapping pins and do not glitch `HIGH` on power-on or reset.
- `setup()` executes `digitalWrite(PIN_GARAGE_RELAY, LOW)` before `pinMode(PIN_GARAGE_RELAY, OUTPUT)`.

## 2. DRAM Budget (81,920 B Total)

- **Static RAM:** ~36.8 KB (`~44.9%`) across `.bss` (~27.3 KB), `.rodata` (~7.9 KB), and `.data` (~1.6 KB). Keep HTML UI and Root CA PEM bundles in `PROGMEM`, never DRAM.
- **Dynamic Heap Stages:**
  - After `setup()`: **~37.8 KB** free
  - After WiFi STA + mDNS + `FirebaseClient` init: **~24.7 KB** free
  - While `streamSsl` SSE is open: **~9.0–9.5 KB** free
  - During OTA after `gCloud.stop()`: **~33 KB** free

## 3. CloudClient Single-Active-TLS & Rapid-Tap Design

- ESP8266 cannot hold both `streamSsl` (SSE) and `restSsl` (HTTPS writes) concurrently because a second BearSSL handshake requires ~14–16 KB of contiguous heap.
- `CloudClient` pauses `streamSsl` before `restSsl` writes or token refresh, and uses `BearSSL::Session` resumption on both clients (`setBufferSizes(2048, 1024)` for `restSsl`, `(2048, 512)` for `streamSsl`).
- **Debounced `commandAck`:** Toggle/cooldown/stale acks wait `2500 ms` (`ACK_DEBOUNCE_MS`) of quiet time before pausing SSE, keeping the SSE stream continuously hot during rapid ~1 s cloud taps. (`ota_scheduled` and `rebooting` acks flush immediately.)
- **Anti-Replay Persistence:** `ConfigStore::saveLastHandledCommandId` writes only `/last_cmd.txt` instead of re-serializing all of `/config.json` on every toggle.
- **Real-Time Relay Guard:** `CloudClient::loop()` returns immediately while `relay_controller_is_energized()` is `true`, so no new TLS handshake starts during a pulse and the pulse is never stretched.
- **Known gap: pulse can be shortened.** `relay_controller_trigger()` records the pulse start time when the command arrives, but `GPIO5` only goes `HIGH` at the next `syncRelayOutput()` in `loop()`. Any work between the two (the rest of `app.loop()` after an SSE command, or sending the HTTP reply for a LAN toggle) is subtracted from the 300 ms. If that work takes ≥ 300 ms the pin never goes `HIGH` while the command is still acked `executed`. Fix by driving the pin inside the trigger path or starting the timer on the first tick.

## 4. Verified OTA over Firebase Hosting (Fastly CDN)

- `firebase/firebase.json` serves `/ota/version.json` with `Cache-Control: no-cache, no-store, must-revalidate` and `/ota/*.bin` (`firmware-<ver>.bin`) with `Cache-Control: public, max-age=31536000, immutable` so Fastly honors HTTP `Range` (`206 Partial Content` + exact `Content-Length`).
- `OtaUpdater::checkAndUpdate()`:
  1. Runs only after `gCloud.stop()` frees ~33 KB heap and while the relay is idle.
  2. Pre-allocates its `2048`-byte `sliceBuf` on the heap **before** `BearSSL::WiFiClientSecure` and `Update.begin()` to prevent heap fragmentation.
  3. Fetches `version.json` and binary `2 KB` `Range` slices over a reused `4096/1024` Keep-Alive TLS session (so 16 KB CDN TLS records cannot overflow BearSSL).
  4. Hashes streamed bytes with BearSSL SHA-256 and aborts (`Update.end(false)`) without rebooting on any length, version, or constant-time hash mismatch.
- **Integrity, not authenticity:** the SHA-256 comes from `version.json` on the same Hosting origin as the binary, so it catches corruption but not a malicious upload. Anyone who can deploy to Hosting can ship firmware. The images are not signed (the ESP8266 core's `Update.installSignature` RSA signing is not used).
