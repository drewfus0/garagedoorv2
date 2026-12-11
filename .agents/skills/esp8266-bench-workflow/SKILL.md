---
name: esp8266-bench-workflow
description: >-
  Builds, unit-tests, flashes, monitors, and bench-tests the ESP8266 (WeMos D1
  Mini Pro) firmware in `firmware/`. Use when modifying firmware source files,
  running PlatformIO native unit tests, flashing over USB (`/dev/ttyUSB*`),
  capturing serial logs, testing the local HMAC-SHA256 REST API (`/api/v1/*`),
  or troubleshooting BearSSL TLS and heap usage.
---

# ESP8266 Bench & Firmware Workflow

Runbook for safely developing, testing, flashing, and bench-verifying the WeMos D1 Mini Pro (`d1_mini_pro`) firmware.

## 1. Critical Hardware & Memory Rules

Read [esp8266-constraints.md](./references/esp8266-constraints.md) before editing `firmware/src/` (especially `cloud_client`, `ota_updater`, `relay_controller`, or `platformio.ini`).

Top non-negotiables:
1. **Pure C11 for Native-Tested Core Logic:** Keep core safety and protocol modules (`relay_controller`, `door_sensor`, `hmac_auth`, `command_guard`) in pure C11 (`.c`/`.h` with `extern "C"`). The host toolchain has `gcc` only (no `g++`).
2. **Relay Boot & Pulse Safety:** Force `GPIO5` (`PIN_GARAGE_RELAY`) `LOW` before `pinMode(..., OUTPUT)` at the start of `setup()`. Never run blocking BearSSL TLS handshakes while `relay_controller_is_energized()` is `true`.
3. **Single-Active-TLS Ceiling (~80 KB DRAM):** Never keep `restSsl` and `streamSsl` open concurrently, and never call `setInsecure()`. Use `BearSSL::X509List` with the pinned Root CAs in `firmware/src/root_certs.h`.
4. **4 KB Stack Limit:** Never allocate buffers larger than `512` bytes on the ESP8266 `cont` loop stack; keep HTML/CA bundles in `PROGMEM` and large temporary buffers heap-allocated cleanly.

## 2. Standard Workflows

### Native Unit Tests
Run before every commit or hardware upload (compiles with `-std=c11 -Wall -Wextra -Werror`):
```bash
cd firmware && pio test -e native
```

### Firmware Compile & Memory Check
Verify the build compiles cleanly and check static DRAM usage (keep static RAM ≤ 48% so post-boot `freeHeap` stays ≥ 36 KB):
```bash
cd firmware && pio run -e d1_mini_pro
```

### USB Flashing (`/dev/ttyUSB*`)
1. Identify the connected CH340/CP210x serial port and verify no other process holds it open:
   ```bash
   ls -la /dev/serial/by-id/ /dev/ttyUSB* 2>/dev/null || true
   fuser -v /dev/ttyUSB* 2>&1 || true
   ```
   If another process holds the port open, report it to the user rather than killing unknown services.
2. Ensure `firmware/include/secrets.h` exists (copied from `firmware/include/secrets.h.example`, gitignored).
3. Upload at `460800` baud (substitute the detected port if different):
   ```bash
   cd firmware && pio run -e d1_mini_pro -t upload --upload-port /dev/ttyUSB1
   ```

### Serial Log Capture
Use [capture-serial.py](./scripts/capture-serial.py) (uses PlatformIO's Python + `pyserial`):
```bash
./.agents/skills/esp8266-bench-workflow/scripts/capture-serial.py \
  --port /dev/ttyUSB1 --duration 20 --reset --until "Opened command SSE stream"
```
Use `--reset` only when a clean boot log is needed (it pulses `RTS` with `DTR=False`).

### Local LAN HMAC API Testing
Test `/api/v1/*` endpoints over mDNS or AP IP using `../../scripts/test-local-api.sh`:
```bash
./scripts/test-local-api.sh garage-<deviceId>.local "<localSecret>" GET /api/v1/status
./scripts/test-local-api.sh garage-<deviceId>.local "<localSecret>" POST /api/v1/toggle '{}'
```

### Cloud Credential Provisioning
Push Firebase device credentials to an ESP8266 over LAN without reflashing:
```bash
./scripts/configure-device-cloud.sh garage-<deviceId>.local "<localSecret>" "<deviceEmail>" "<devicePassword>"
```

## 3. Validation Checkpoints

- `pio test -e native` reports all test cases `PASSED`.
- `pio run -e d1_mini_pro` succeeds with static RAM ≤ 48%.
- Boot serial log shows `freeHeap` ≥ 36 KB before WiFi/TLS, `NTP synced`, `event (authTask): ready`, and `Opened command SSE stream`.
- `GET /api/v1/status` returns `200 OK` with `"firebaseConnected":true` and unauthenticated `POST /api/v1/toggle` returns `401 Unauthorized`.
