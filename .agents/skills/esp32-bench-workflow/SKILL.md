---
name: esp32-bench-workflow
description: >-
  Builds, unit-tests, flashes, monitors, and bench-tests the ESP32 (LOLIN D32
  PRO) firmware in `firmware/`. Use when modifying firmware source files,
  running PlatformIO native unit tests, flashing over USB (COMx on Windows,
  /dev/ttyUSB* on Linux), capturing serial logs, testing the local HMAC-SHA256
  REST API (`/api/v1/*`), or troubleshooting mbedTLS, OTA, and heap usage.
---

# ESP32 Bench & Firmware Workflow

Runbook for safely developing, testing, flashing, and bench-verifying the LOLIN D32 PRO (`lolin_d32_pro`) firmware.
Toolchain setup (PlatformIO, host `gcc`, serial permissions) is in the README "Prerequisites" section.

## 1. Critical Hardware & Memory Rules

Read [esp32-constraints.md](./references/esp32-constraints.md) before editing `firmware/src/` (especially `cloud_client`, `ota_updater`, `relay_controller`, or `platformio.ini`).

Top non-negotiables:
1. **Pure C11 for Native-Tested Core Logic:** The `native` test environment compiles only `relay_controller.c`, `door_sensor.c`, `factory_reset.c`, `hmac_auth.c`, `lan_access.c`, and `command_guard.c` with `-std=c11 -Werror`. Keep safety and protocol logic in these pure C modules (`extern "C"` headers, no Arduino types) so it stays unit-testable on the host. `hmac_auth.c` has one portable SHA-256/HMAC used both on the device and in the tests.
2. **Relay Boot & Pulse Safety:** Force `GPIO26` (`PIN_GARAGE_RELAY`) `LOW` before `pinMode(..., OUTPUT)` at the start of `setup()`. Never run blocking TLS handshakes, WiFi scans, or flash writes while `relay_controller_is_energized()` is `true`. Never move the relay to a strapping pin.
3. **One Press Per Request:** The relay moves a real door. A second pulse stops or reverses it. Never add a retry, fallback, or replay path that could pulse again when an earlier request may already have been executed.
4. **Pinned TLS only:** Never call `setInsecure()`. Use `setCACert()` with the pinned Root CAs in `firmware/src/root_certs.h`, and keep the 15 s handshake timeout.
5. **Signed OTA only:** Never mark an OTA slot bootable (`Update.end(true)`) before the manifest SHA-256 and the RSA release signature have both been verified.

## 2. Standard Workflows

### Native Unit Tests
Run before every commit or hardware upload (needs a host `gcc`; MinGW-w64 on Windows):
```bash
cd firmware && pio test -e native
```

### Firmware Compile & Memory Check
Verify the build compiles without warnings and check the RAM/Flash summary:
```bash
cd firmware && pio run -e lolin_d32_pro
```
The first build downloads the ESP32 toolchain into `~/.platformio`. If it fails with `No module named 'intelhex'`, install it into the Python that runs PlatformIO (`pio system info` shows it): `python -m pip install --user intelhex`.

### USB Flashing
The bench D32 PRO does not enter download mode on its own: auto-reset restarts it (RTS works) but never pulls GPIO0
low, so esptool fails with `Wrong boot mode detected (0x37)` whatever the reset delay. The board has no BOOT button.
To flash: jumper GPIO0 to GND, press RESET, upload, then remove the jumper and press RESET to boot the new firmware.

1. Find the board's serial port (works on Windows, Linux, and macOS):
   ```bash
   pio device list
   ```
   Look for the CH340 entry (`COMx` on Windows, `/dev/ttyUSB*` on Linux). If the port is busy, close any open serial monitor first; on Linux `fuser -v /dev/ttyUSB*` shows the holder. Report unknown holders to the user rather than killing them.
2. Ensure `firmware/include/secrets.h` exists (copied from `firmware/include/secrets.h.example`, gitignored). Without it the build falls back to the empty example values (no WiFi/Firebase bootstrap, OTA disabled).
3. Upload with the GPIO0 jumper in place (see above):
   ```bash
   cd firmware && pio run -e lolin_d32_pro -t upload --upload-port COM5          # Windows
   cd firmware && pio run -e lolin_d32_pro -t upload --upload-port /dev/ttyUSB0  # Linux
   ```
   Flashing the app preserves LittleFS (`/config.json`, WiFi, Firebase credentials, setup secret, `/lan_keys.json`). `pio run -t erase` wipes everything, including the device's secrets.

### Serial Log Capture
For interactive viewing: `cd firmware && pio device monitor` (115200 baud, with the ESP32 exception decoder).

For scripted capture with an early-exit marker, use [capture-serial.py](./scripts/capture-serial.py). It auto-detects a single attached board and uses the pyserial that PlatformIO installs:
```bash
python .agents/skills/esp32-bench-workflow/scripts/capture-serial.py --list
python .agents/skills/esp32-bench-workflow/scripts/capture-serial.py \
  --duration 20 --reset --until "Opened device SSE stream"
```
- Exit code `0` = marker seen (or no marker requested), `2` = marker not seen before `--duration`, `1` = port error.
- Use `--reset` only when a clean boot log is needed (it pulses `RTS` with `DTR` released). Without it, opening the port does not reset the board.

### Local LAN HMAC API Testing
Test `/api/v1/*` endpoints over mDNS or the AP IP (`192.168.4.1`) with [scripts/test-local-api.sh](../../../scripts/test-local-api.sh) (needs `curl`, `node`, and `openssl`; all present in Git Bash):
```bash
# Enrolled device: your own LAN key from /devices/<deviceId>/lanKeys/<uid> (Firebase console or CLI)
LAN_UID="<uid>" ./scripts/test-local-api.sh garage-<deviceId>.local "<lanKey>" GET /api/v1/status
LAN_UID="<uid>" ./scripts/test-local-api.sh garage-<deviceId>.local "<lanKey>" POST /api/v1/toggle '{}'
# Unenrolled device: its setup secret, no LAN_UID
./scripts/test-local-api.sh 192.168.4.1 "<setupSecret>" GET /api/v1/status
```
An enrolled device answers `401` to the setup secret.
`POST /api/v1/toggle` pulses the real relay. Confirm with the user before toggling a door that is installed.
**Do not use device `9cba9d` for testing** — it is installed on a live garage door.

### Enrolling a New Controller
`./scripts/flash-device.sh --port COMx` flashes and prints the device ID and setup WiFi password; then use the
Android app's Add device flow (README "Add a New Controller"). An unenrolled device serves its setup
secret at `GET /api/v1/setup/secret` to setup-network clients only; it stops working once the device is enrolled.

### Cloud Credential Provisioning (manual fallback)
Push Firebase device credentials to the controller over LAN without reflashing:
```bash
./scripts/configure-device-cloud.sh garage-<deviceId>.local "<setupSecret>" "<deviceEmail>" "<devicePassword>"
```

## 3. Validation Checkpoints

- `pio test -e native` reports all test cases `PASSED`.
- `pio run -e lolin_d32_pro` succeeds with no warnings from `src/`.
- Boot serial log shows `freeHeap`, `NTP synced`, `event (authTask): ready`, and `Opened device SSE stream`.
- `GET /api/v1/status` returns `200 OK` with `"firebaseConnected":true`, and an unsigned `POST /api/v1/toggle` returns `401 Unauthorized`.
- The bench checklist in `docs/HARDWARE.md` passes before the board is connected to the opener.

## 4. Finishing Up

When firmware behaviour changes, run the checks above, then commit and push to `main` (see `AGENTS.md`). `FIRMWARE_VERSION` is bumped at release time by `scripts/release-firmware.sh --bump`; use the `garage-release-checklist` skill to publish an OTA release.
