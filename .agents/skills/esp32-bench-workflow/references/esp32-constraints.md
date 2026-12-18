# ESP32 (LOLIN D32 PRO) Hardware, Memory, TLS & OTA Constraints

Reference notes for the LOLIN D32 PRO v2.0.0 (`lolin_d32_pro`) firmware. Wiring and pin rationale are in
`docs/HARDWARE.md`.

## 1. GPIO Pinout & Timing

| Function | GPIO | Mode | Behavior |
| :--- | :---: | :--- | :--- |
| **Garage Relay** (AQY212EH via 330 ohm) | `GPIO26` | `OUTPUT` | Idle `LOW`. Non-blocking `300 ms` `HIGH` pulse + `300 ms` `LOW` cooldown (`RELAY_DEFAULT_PULSE_MS`, `RELAY_DEFAULT_COOLDOWN_MS`). |
| **Door Reed Sensor** | `GPIO4` | `INPUT_PULLUP` | `50 ms` software debounce (board also has a 10k pull-up). Default `HIGH` = `closed`, `LOW` = `open` (configurable via `sensorInverted`). |
| **Status LED** | `GPIO5` | `OUTPUT` | Onboard `LED_BUILTIN` (active `LOW`). Double-blink in AP mode, fast blink connecting STA, heartbeat flash when connected. |
| **Reset touch pad** | `GPIO13` | touch `T4` | Sampled every 50 ms (skipped while the relay is energized). Hold 3 s: reset, keep WiFi; 10 s: reset all; > 30 s: ignored. Acts on release, then `ESP.restart()`. LED solid / fast blink / off while held. |

- `touch_pad_init` is an ESP-IDF driver symbol; the reset helpers are named `reset_pad_*` to avoid a link clash.
- `GPIO26` is not a strapping pin and is never driven during reset or by the boot ROM.
- `setup()` executes `digitalWrite(PIN_GARAGE_RELAY, LOW)` before `pinMode(PIN_GARAGE_RELAY, OUTPUT)`.
- Never move the relay to a strapping pin (`0/2/5/12/15`) or `GPIO16/17` (PSRAM). `GPIO5` toggles during boot.

## 2. Memory & Flash

- ~320 KB internal DRAM; static RAM is ~15.6 % at 2.1.0-alpha.1, so heap is no longer the tight constraint it was
  on the ESP8266. PSRAM (4 MB usable) is not used.
- The bench board has **4 MB** flash (the PlatformIO board default). `min_spiffs.csv`: two 1.9 MB OTA slots;
  firmware is ~1.2 MB, so watch growth. LittleFS (128 KB) mounts the `spiffs` data partition. A partition table
  bigger than the chip makes the bootloader reset in a silent loop (`rst:0x3 (SW_RESET)` right after `entry`).
- Changing the partition table needs a USB flash; OTA cannot move partitions.
- `loop()` runs in the Arduino loop task (8 KB stack): keep large buffers on the heap.
- Boot log prints `freeHeap`, `maxAlloc` and `psram`; `/api/v1/status` reports `freeHeap`.

## 3. CloudClient TLS & Rapid-Tap Design

- TLS is mbedTLS through `WiFiClientSecure` with the pinned Root CAs from `src/root_certs.h` (`setCACert`). Never call
  `setInsecure()`. Certificate validity is checked against the system clock, so nothing TLS starts before NTP sync.
- `setHandshakeTimeout(15)` bounds a stalled handshake (the core's default is 120 s, which would freeze `loop()`).
- **Two TLS sessions (since 2.1.0-alpha.4):** `streamSsl` holds the device SSE stream (`/devices/<id>`: commands and LAN key requests, routed by path since 2.1.0-alpha.17) open permanently while
  `restSsl` carries auth and all writes (~45 KB heap each). `app.loop()` services both; after a token refresh the
  library reconnects the stream with the new token by itself (`AsyncClientClass` compares `auth_ts`). The stream is
  only closed for OTA (`gCloud.stop()`) and on WiFi loss.
- **Immediate `commandAck`:** acks are written as soon as the relay pulse ends and the previous batch of writes has
  finished. A newer ack replaces one still queued (single slot), so rapid taps report the latest outcome.
- A command arriving inside `app.loop()` can be followed, in the same call, by I/O on the REST session before
  `syncRelayOutput()` drives the pin. That can delay a pulse but never shortens it (see "Full-length pulse").
- **Config durability:** `ConfigStore::save()` writes `/config.tmp`, moves the current `/config.json` to `/config.bak`, then promotes the temp file. `load()` tries `/config.json`, `/config.tmp`, then `/config.bak`; only if all are unreadable does it keep the broken file as `/config.corrupt` and start from defaults (which generates a new `localSecret`). Config mutations roll back in memory when the save fails (`saveOrRollback`).
- **Anti-Replay Persistence:** `ConfigStore::saveLastHandledCommandId` writes only `/last_cmd.txt` instead of re-serializing all of `/config.json` on every toggle.
- **Real-Time Relay Guard:** `CloudClient::loop()` returns immediately while `relay_controller_is_energized()` is `true`, so no new TLS handshake starts during a pulse and the pulse is never stretched.
- **Full-length pulse:** `relay_controller_trigger()` only *arms* the pulse. Its timer starts on the first `relay_controller_tick()`, which is the call in `syncRelayOutput()` that drives the relay pin `HIGH`, so work between the command and the pin write delays the pulse but never shortens it. Only `syncRelayOutput()` may call `relay_controller_tick()` (`handleWifiScan` deliberately doesn't).

## 4. Randomness & Identity

- `ConfigStore::fillRandomBytes()` uses `esp_fill_random()`. It is only a true RNG while the radio or the ADC noise
  source runs, so when WiFi is off (the first-boot `localSecret`) it wraps the call in
  `bootloader_random_enable()/disable()`.
- `deviceId` = last 3 bytes of the factory eFuse MAC as 6 lowercase hex chars (same scheme as the old ESP8266 chip
  ID). New hardware therefore means a new `deviceId` and a fresh provisioning.

## 5. Verified, Signed OTA over Firebase Hosting (Fastly CDN)

- Per-board channel: devices fetch `OTA_BASE_URL/<OTA_BOARD>/version.json` (`OTA_BOARD` = `lolin_d32_pro` in
  `include/version.h`) and refuse a manifest whose `"board"` differs.
- `firebase/firebase.json` serves `/ota/**/version.json` with `Cache-Control: no-cache, no-store, must-revalidate` and `/ota/**/*.bin` with `Cache-Control: public, max-age=31536000, immutable` so Fastly honors HTTP `Range` (`206 Partial Content` + exact `Content-Length`).
- `OtaUpdater::checkAndUpdate()`:
  1. Runs only after `gCloud.stop()` and while the relay is idle.
  2. Fetches the binary in `16 KB` `Range` slices over a kept-alive TLS session, buffering each whole slice before it touches flash or the hashes.
  3. Streams the app image into the inactive OTA slot (`Update.begin(imageSize)`); the 260-byte trailer (signature + length) is kept aside.
  4. Checks, in order: SHA-256 of the whole file against the manifest (constant time), trailer length `256`, the RSA-2048 PKCS#1 v1.5 signature over SHA-256(image) with the key in `include/ota_signing_key.h` (mbedTLS `mbedtls_pk_verify`), then `Update.end(true)` validates the ESP32 image and switches the boot slot. Any failure calls `Update.abort()` and the device keeps running the current slot.
- Arduino-ESP32 2.0.17's `Update` has no built-in signature support, which is why verification is done in
  `ota_updater.cpp`. Re-check this if the core is upgraded.
