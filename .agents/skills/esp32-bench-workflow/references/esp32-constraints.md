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

- **Static RAM:** ~37.7 KB (`~46.1%` at 2.0.0-alpha.9) across `.bss` (~27.3 KB), `.rodata` (~7.9 KB), and `.data` (~1.6 KB). Keep HTML UI and Root CA PEM bundles in `PROGMEM`, never DRAM.
- **Dynamic Heap Stages:**
  - After `setup()`: **~37.8 KB** free
  - After WiFi STA + mDNS + `FirebaseClient` init: **~24.7 KB** free
  - While `streamSsl` SSE is open: **~9.0–9.5 KB** free
  - During OTA after `gCloud.stop()`: **~33 KB** free

## 3. CloudClient Single-Active-TLS & Rapid-Tap Design

- ESP8266 cannot hold both `streamSsl` (SSE) and `restSsl` (HTTPS writes) concurrently because a second BearSSL handshake requires ~14–16 KB of contiguous heap.
- `CloudClient` pauses `streamSsl` before `restSsl` writes or token refresh, and uses `BearSSL::Session` resumption on both clients (`setBufferSizes(2048, 1024)` for `restSsl`, `(2048, 512)` for `streamSsl`).
- **Debounced `commandAck`:** Toggle/cooldown/stale acks wait `2500 ms` (`ACK_DEBOUNCE_MS`) of quiet time before pausing SSE, keeping the SSE stream continuously hot during rapid ~1 s cloud taps. (`ota_scheduled` and `rebooting` acks flush immediately.)
- **Config durability:** `ConfigStore::save()` writes `/config.tmp`, moves the current `/config.json` to `/config.bak`, then promotes the temp file. `load()` tries `/config.json`, `/config.tmp`, then `/config.bak`; only if all are unreadable does it keep the broken file as `/config.corrupt` and start from defaults (which generates a new `localSecret`). Config mutations roll back in memory when the save fails (`saveOrRollback`).
- **Anti-Replay Persistence:** `ConfigStore::saveLastHandledCommandId` writes only `/last_cmd.txt` instead of re-serializing all of `/config.json` on every toggle.
- **Real-Time Relay Guard:** `CloudClient::loop()` returns immediately while `relay_controller_is_energized()` is `true`, so no new TLS handshake starts during a pulse and the pulse is never stretched.
- **Full-length pulse:** `relay_controller_trigger()` only *arms* the pulse. Its timer starts on the first `relay_controller_tick()`, which is the call in `syncRelayOutput()` that drives `GPIO5` `HIGH`, so work between the command and the pin write delays the pulse but never shortens it. Only `syncRelayOutput()` may call `relay_controller_tick()` (`handleWifiScan` deliberately doesn't).

## 4. Verified OTA over Firebase Hosting (Fastly CDN)

- `firebase/firebase.json` serves `/ota/version.json` with `Cache-Control: no-cache, no-store, must-revalidate` and `/ota/*.bin` (`firmware-<ver>.bin`) with `Cache-Control: public, max-age=31536000, immutable` so Fastly honors HTTP `Range` (`206 Partial Content` + exact `Content-Length`).
- `OtaUpdater::checkAndUpdate()`:
  1. Runs only after `gCloud.stop()` frees ~33 KB heap and while the relay is idle.
  2. Pre-allocates its `2048`-byte `sliceBuf` on the heap **before** `BearSSL::WiFiClientSecure` and `Update.begin()` to prevent heap fragmentation.
  3. Fetches `version.json` and binary `2 KB` `Range` slices over a reused `4096/1024` Keep-Alive TLS session (so 16 KB CDN TLS records cannot overflow BearSSL).
  4. Hashes streamed bytes with BearSSL SHA-256 and aborts (`Update.end(false)`) without rebooting on any length, version, or constant-time hash mismatch.
- **Signed images:** `checkAndUpdate()` installs a BearSSL `HashSHA256` + `SigningVerifier` (RSA-2048 public key from `include/ota_signing_key.h`, copied from PROGMEM to heap only during the attempt) before `Update.begin()`. `Update.end()` verifies the trailing signature over the whole image and refuses unsigned or tampered firmware (`OtaResult::SIGNATURE_INVALID`). The manifest SHA-256 stays as an early integrity check.
