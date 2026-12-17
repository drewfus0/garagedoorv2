---
name: esp8266-bench-workflow
description: >-
  Builds, unit-tests, flashes, monitors, and bench-tests the ESP8266 (WeMos D1
  Mini Pro) firmware in `firmware/`. Use when modifying firmware source files,
  running PlatformIO native unit tests, flashing over USB (COMx on Windows,
  /dev/ttyUSB* on Linux), capturing serial logs, testing the local HMAC-SHA256
  REST API (`/api/v1/*`), or troubleshooting BearSSL TLS and heap usage.
---

# ESP8266 Bench & Firmware Workflow

Runbook for safely developing, testing, flashing, and bench-verifying the WeMos D1 Mini Pro (`d1_mini_pro`) firmware.
Toolchain setup (PlatformIO, host `gcc`, serial permissions) is in the README "Prerequisites" section.

## 1. Critical Hardware & Memory Rules

Read [esp8266-constraints.md](./references/esp8266-constraints.md) before editing `firmware/src/` (especially `cloud_client`, `ota_updater`, `relay_controller`, or `platformio.ini`).

Top non-negotiables:
1. **Pure C11 for Native-Tested Core Logic:** The `native` test environment compiles only `relay_controller.c`, `door_sensor.c`, `hmac_auth.c`, and `command_guard.c` with `-std=c11 -Werror`. Keep safety and protocol logic in these pure C modules (`extern "C"` headers, no Arduino types) so it stays unit-testable on the host.
2. **Relay Boot & Pulse Safety:** Force `GPIO5` (`PIN_GARAGE_RELAY`) `LOW` before `pinMode(..., OUTPUT)` at the start of `setup()`. Never run blocking BearSSL TLS handshakes, WiFi scans, or flash writes while `relay_controller_is_energized()` is `true`.
3. **One Press Per Request:** The relay moves a real door. A second pulse stops or reverses it. Never add a retry, fallback, or replay path that could pulse again when an earlier request may already have been executed.
4. **Single-Active-TLS Ceiling (~80 KB DRAM):** Never keep `restSsl` and `streamSsl` open concurrently, and never call `setInsecure()`. Use `BearSSL::X509List` with the pinned Root CAs in `firmware/src/root_certs.h`.
5. **4 KB Stack Limit:** Never allocate buffers larger than `512` bytes on the ESP8266 `cont` loop stack; keep HTML/CA bundles in `PROGMEM` and large temporary buffers heap-allocated.

## 2. Standard Workflows

### Native Unit Tests
Run before every commit or hardware upload (needs a host `gcc`; MinGW-w64 on Windows):
```bash
cd firmware && pio test -e native
```

### Firmware Compile & Memory Check
Verify the build compiles cleanly and check static DRAM usage in the build summary (keep static RAM ≤ 48% so post-boot `freeHeap` stays ≥ 36 KB):
```bash
cd firmware && pio run -e d1_mini_pro
```
The first build downloads the ESP8266 toolchain into `~/.platformio`.

### USB Flashing
1. Find the board's serial port (works on Windows, Linux, and macOS):
   ```bash
   pio device list
   ```
   Look for a CH340 / CP210x / FTDI entry (`COMx` on Windows, `/dev/ttyUSB*` on Linux). If the port is busy, close any open serial monitor first; on Linux `fuser -v /dev/ttyUSB*` shows the holder. Report unknown holders to the user rather than killing them.
2. Ensure `firmware/include/secrets.h` exists (copied from `firmware/include/secrets.h.example`, gitignored). Without it the build falls back to the empty example values (no WiFi/Firebase bootstrap, OTA disabled).
3. Upload at the `upload_speed` from `platformio.ini` (`460800`), substituting the detected port:
   ```bash
   cd firmware && pio run -e d1_mini_pro -t upload --upload-port COM5          # Windows
   cd firmware && pio run -e d1_mini_pro -t upload --upload-port /dev/ttyUSB0  # Linux
   ```
   Flashing preserves LittleFS (`/config.json`, WiFi, Firebase credentials, `localSecret`).

### Serial Log Capture
For interactive viewing: `cd firmware && pio device monitor` (115200 baud from `platformio.ini`).

For scripted capture with an early-exit marker, use [capture-serial.py](./scripts/capture-serial.py). It auto-detects a single attached board and uses the pyserial that PlatformIO installs:
```bash
python .agents/skills/esp8266-bench-workflow/scripts/capture-serial.py --list
python .agents/skills/esp8266-bench-workflow/scripts/capture-serial.py \
  --duration 20 --reset --until "Opened command SSE stream"
```
- Exit code `0` = marker seen (or no marker requested), `2` = marker not seen before `--duration`, `1` = port error.
- Use `--reset` only when a clean boot log is needed (it pulses `RTS` with `DTR` released). Without it, opening the port does not reset the board.

### Local LAN HMAC API Testing
Test `/api/v1/*` endpoints over mDNS or the AP IP (`192.168.4.1`) with [scripts/test-local-api.sh](../../../scripts/test-local-api.sh) (needs `curl`, `node`, and `openssl`; all present in Git Bash):
```bash
./scripts/test-local-api.sh garage-<deviceId>.local "<localSecret>" GET /api/v1/status
./scripts/test-local-api.sh garage-<deviceId>.local "<localSecret>" POST /api/v1/toggle '{}'
```
`POST /api/v1/toggle` pulses the real relay. Confirm with the user before toggling a door that is installed.

### Cloud Credential Provisioning
Push Firebase device credentials to an ESP8266 over LAN without reflashing:
```bash
./scripts/configure-device-cloud.sh garage-<deviceId>.local "<localSecret>" "<deviceEmail>" "<devicePassword>"
```

## 3. Validation Checkpoints

- `pio test -e native` reports all test cases `PASSED`.
- `pio run -e d1_mini_pro` succeeds with static RAM ≤ 48%.
- Boot serial log shows `freeHeap` ≥ 36 KB before WiFi/TLS, `NTP synced`, `event (authTask): ready`, and `Opened command SSE stream`.
- `GET /api/v1/status` returns `200 OK` with `"firebaseConnected":true`, and an unsigned `POST /api/v1/toggle` returns `401 Unauthorized`.

## 4. Finishing Up

When firmware behaviour changes, bump `FIRMWARE_VERSION` in `firmware/include/version.h`, run the checks above, then commit and push to `main` (see `AGENTS.md`). Use the `garage-release-checklist` skill to publish an OTA release.
