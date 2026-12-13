# Follow-Up Review Backlog

Items identified during the project review that were deferred from the initial High Priority + documentation pass.

## Medium Priority

- [ ] **Android mDNS resolution edge cases** (`android/app/src/main/java/com/garagedoor/v2/local/NsdDiscoveryManager.kt`)
  - **Impact:** On Android 14+ (API 34+), `info.hostAddresses.firstOrNull()` can return an IPv6 link-local address (`fe80::...%wlan0`), breaking OkHttp LAN calls against ESP8266. On Android 8–13 (API 26–33), concurrent `NsdManager.resolveService()` calls on multi-door LANs can fail with `FAILURE_ALREADY_ACTIVE`. Also, active `ServiceInfoCallback` instances should be tracked and unregistered in `stop()`.
  - **Recommended fix:** Prefer `Inet4Address` when selecting from `hostAddresses`, track/unregister registered callbacks on `stop()`, and serialize legacy `resolveService()` calls through a sequential queue.

- [ ] **Android `DeviceConfigScreen` stale state & `saveManualSecret` race** (`android/app/src/main/java/com/garagedoor/v2/ui/DeviceConfigScreen.kt`, `android/app/src/main/java/com/garagedoor/v2/ui/GarageViewModel.kt`)
  - **Impact:** `nameInput` and `sensorInverted` use `rememberSaveable(device.id)` without syncing when async `refreshLanStatus()` updates `device.sensorInverted`, so saving a name change can unintentionally overwrite `sensorInverted` to `false`. Additionally, `saveManualSecret()` calls `refreshDeviceConfig(deviceId)` synchronously before `observeMergedDevices()` emits the updated secret into `_uiState`, causing an early return.
  - **Recommended fix:** Sync local form state when `device.sensorInverted` / `device.name` changes (until edited) or lift form state into `GarageViewModel`, and pass the saved secret or wait for state propagation before refreshing config.

- [ ] **Firmware `/api/v1/device` runtime updates & WiFi reconnect sync to `CloudClient`** (`firmware/src/local_api.cpp`, `firmware/src/cloud_client.cpp`)
  - **Impact:** Changing `sensorInverted` via `/api/v1/device` does not call `gCloud.onDoorStateChanged()`, leaving Firebase stale until the next 5-minute heartbeat. Updating `name` or Firebase credentials while `CloudClient` is running does not republish or re-authenticate until reboot, and WiFi reconnects with a new DHCP IP leave `meta.ip` and the SSE stream stale.
  - **Recommended fix:** Notify `CloudClient` on `sensorInverted` / `name` / credential changes (`onDoorStateChanged()`, `publishMeta()`, or restart `CloudClient`), and reset `streamStarted_` / refresh `meta.ip` whenever `WifiService` reconnects after losing STA.

- [ ] **Non-atomic `/config.json` replacement window** (`firmware/src/config_store.cpp`)
  - **Impact:** `ConfigStore::save()` deletes `/config.json` before renaming `/config.tmp`. A power cut between `LittleFS.remove()` and `LittleFS.rename()` loses saved WiFi/Firebase config and regenerates `localSecret`.
  - **Recommended fix:** In `ConfigStore::load()`, fall back to `/config.tmp` if `/config.json` is missing and promote it cleanly.

- [ ] **Hosting `/ota/` deploy fragility & binary accumulation** (`web/package.json`, `scripts/release-firmware.sh`)
  - **Impact:** Because `web/public/ota/` is gitignored, running `cd web && npm run deploy` from a fresh clone wipes `/ota/` on Firebase Hosting. Conversely, `release-firmware.sh` retains all prior `firmware-*.bin` files and an unversioned `firmware.bin` in `firebase/public/ota/`, re-deploying stale binaries on every release.
  - **Recommended fix:** Keep only the current release binary (or a small N-latest retention window) in `release-firmware.sh`, and warn or fetch/preserve live `/ota/` artifacts if `web/public/ota/` is absent during `web` deploys.

## Low Priority

- [ ] **Gate UART boot secret logging behind debug flag** (`firmware/src/main.cpp`)
  - **Impact:** `apPassword` and `localSecret` are printed to UART on every boot, which is useful on the bench but exposes secrets over physical serial after installation.
  - **Recommended fix:** Gate those `Serial.printf` lines behind a compile-time macro (e.g. `#ifdef BENCH_PRINT_SECRETS`).

- [ ] **Keystore-backed encryption for local secrets on Android** (`android/app/src/main/java/com/garagedoor/v2/data/PrefsSecretStore.kt`)
  - **Impact:** `localSecret` values are stored in plaintext `SharedPreferences` (mitigated by `android:allowBackup="false"`, so this is defense-in-depth).
  - **Recommended fix:** Wrap `SharedPreferences` with Android Keystore AES-GCM encryption (or `EncryptedSharedPreferences` / Tink).

- [ ] **Remove hardcoded Firebase config defaults from tracked script** (`scripts/configure-device-cloud.sh`)
  - **Impact:** Tracked script embeds the Firebase Web API key and RTDB URL as fallback defaults instead of reading them from untracked config/env.
  - **Recommended fix:** Require explicit arguments or read defaults from `web/.env` / environment variables.

- [ ] **Web PWA focus preservation & modal heading semantics** (`web/src/ui.ts`, `web/index.html`)
  - **Impact:** `renderDevices()` calls `container.replaceChildren()` on every RTDB update and 30 s timer tick, dropping keyboard focus on active buttons. `index.html` also uses a second `<h1>` inside `<dialog id="confirm-dialog">`.
  - **Recommended fix:** Key/patch existing device cards in place (or update only telemetry/button text nodes) and change `<h1 id="confirm-title">` to `<h2>`.
