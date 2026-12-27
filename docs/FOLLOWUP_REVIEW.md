# Follow-Up Review Backlog

Items identified during the project review that were deferred from the initial High Priority + documentation pass.

## Medium Priority

- [ ] **Firmware hardware watchdog & cloud-silence auto-reboot recovery** (`firmware/src/main.cpp`, `firmware/src/cloud_client.cpp`, `firmware/src/wifi_service.cpp`)
  - **Context:** Observed on live device `9cba9d` (2026-12-26 01:07 AEDT, after 57.7 h uptime): stopped sending 5-min heartbeats and aged off UniFi WiFi 15m 33s later without reconnecting.
  - **Idea:**
    - Enable the ESP32 Task Watchdog (`esp_task_wdt_init` / `esp_task_wdt_add(NULL)` + `esp_task_wdt_reset()` in `loop()`, timeout > `TLS_HANDSHAKE_TIMEOUT_SEC`, e.g. 30–60 s) so a hard hang in TLS/WiFi/FirebaseClient forces a clean reboot.
    - Add a `CloudClient` health timer: if WiFi STA is connected and the device is adopted, but no `setState` write succeeds (or `app.ready()` stays `false` / `restClient.taskCount()` stays non-zero) for e.g. 15 minutes, restart `CloudClient` (`stop()` + `resume()`); if still unrecovered after e.g. 30 minutes (and relay is idle, never during a pulse), call `ESP.restart()`.
    - Log `esp_reset_reason()` on boot (and optionally publish it in `/devices/<id>/meta`) so future unexpected resets or WDT trips are visible in Firebase without needing physical UART access.

- [x] **Android mDNS resolution edge cases** (`android/app/src/main/java/com/garagedoor/v2/local/NsdDiscoveryManager.kt`)
  - **Impact:** On Android 14+ (API 34+), `info.hostAddresses.firstOrNull()` can return an IPv6 link-local address (`fe80::...%wlan0`), breaking OkHttp LAN calls against ESP8266. On Android 8–13 (API 26–33), concurrent `NsdManager.resolveService()` calls on multi-door LANs can fail with `FAILURE_ALREADY_ACTIVE`. Also, active `ServiceInfoCallback` instances should be tracked and unregistered in `stop()`.
  - **Resolution:** Added `selectPreferredHostAddress()` (preferring IPv4 and skipping link-local IPv6), tracked and unregistered active `ServiceInfoCallback` instances in `stopDiscoveryInternal()`, serialized legacy `resolveService()` calls through a deduplicated queue, and added unit tests in `NsdDiscoveryManagerTest.kt`.

- [x] **Android `DeviceConfigScreen` stale state & `saveManualSecret` race** (`android/app/src/main/java/com/garagedoor/v2/ui/DeviceConfigScreen.kt`, `android/app/src/main/java/com/garagedoor/v2/ui/GarageViewModel.kt`)
  - **Impact:** `nameInput` and `sensorInverted` use `rememberSaveable(device.id)` without syncing when async `refreshLanStatus()` updates `device.sensorInverted`, so saving a name change can unintentionally overwrite `sensorInverted` to `false`. Additionally, `saveManualSecret()` calls `refreshDeviceConfig(deviceId)` synchronously before `observeMergedDevices()` emits the updated secret into `_uiState`, causing an early return.
  - **Resolution:** Added per-field dirty tracking (`secretDirty`, `nameDirty`, `sensorInvertedDirty`) synced via `LaunchedEffect` in `DeviceConfigScreen`, and added `secretOverride` to `GarageViewModel.refreshDeviceConfig()` so `saveManualSecret()` refreshes immediately using the newly saved secret.

- [x] **Firmware `/api/v1/device` runtime updates & WiFi reconnect sync to `CloudClient`** (`firmware/src/local_api.cpp`, `firmware/src/cloud_client.cpp`, `firmware/src/main.cpp`)
  - **Impact:** Changing `sensorInverted` via `/api/v1/device` does not call `gCloud.onDoorStateChanged()`, leaving Firebase stale until the next 5-minute heartbeat. Updating `name` or Firebase credentials while `CloudClient` is running does not republish or re-authenticate until reboot, and WiFi reconnects with a new DHCP IP leave `meta.ip` and the SSE stream stale.
  - **Resolution:** Added `consumeDoorStateChanged()`, `consumeMetaChanged()`, and `consumeCloudCredentialsChanged()` on `LocalApi` wired to `CloudClient::onDoorStateChanged()`, `onMetaChanged()`, and `onCredentialsChanged()` in `main.cpp`. Added STA disconnect/reconnect tracking in `CloudClient::loop()` to close stale TLS sockets, reopen SSE, and republish `meta` (on IP change) and `state`.

- [x] **Non-atomic `/config.json` replacement window** (`firmware/src/config_store.cpp`)
  - **Impact:** `ConfigStore::save()` deletes `/config.json` before renaming `/config.tmp`. A power cut between `LittleFS.remove()` and `LittleFS.rename()` loses saved WiFi/Firebase config and regenerates `localSecret`.
  - **Resolution:** Updated `ConfigStore::load()` to recover and promote `/config.tmp` to `/config.json` when `/config.json` is missing, and clean up leftover `/config.tmp` once `/config.json` parses cleanly.

- [x] **Hosting `/ota/` deploy fragility & binary accumulation** (`web/package.json`, `scripts/release-firmware.sh`, `scripts/deploy-web.sh`)
  - **Impact:** Because `web/public/ota/` is gitignored, running `cd web && npm run deploy` from a fresh clone wipes `/ota/` on Firebase Hosting. Conversely, `release-firmware.sh` retains all prior `firmware-*.bin` files and an unversioned `firmware.bin` in `firebase/public/ota/`, re-deploying stale binaries on every release.
  - **Resolution:** Updated `release-firmware.sh` to clean each `ota/` output directory before staging the current release binary + `version.json`, and routed `web/package.json` `deploy` through `scripts/deploy-web.sh`, which preserves local or SHA-256-verified live `/ota/` artifacts (or aborts safely unless `--allow-missing-ota` is passed).

## Low Priority

- [x] **Gate UART boot secret logging behind debug flag** (`firmware/src/main.cpp`)
  - **Impact:** `apPassword` and `localSecret` are printed to UART on every boot, which is useful on the bench but exposes secrets over physical serial after installation.
  - **Resolution:** Gated `apPassword` and `localSecret` serial logs behind `#ifdef BENCH_PRINT_SECRETS`, printing a redacted notice by default.
  - **Initial setup & recovery:**
    - *Normal setup:* Populate `firmware/include/secrets.h` with bootstrap WiFi + Firebase credentials so the ESP8266 connects on first boot and publishes `localSecret` to `/devices/<deviceId>/localSecret` (accessible via Web PWA **Copy Local Secret** or synced automatically to Android).
    - *Recovering `apPassword`:* Deterministically derived from `FACTORY_AP_SALT` (`secrets.h`) + `deviceId` (`HMAC-SHA256(salt, deviceId)[0..15]`).
    - *Offline / total-loss recovery:* Temporarily flash with `PLATFORMIO_BUILD_FLAGS="-DBENCH_PRINT_SECRETS" pio run -e d1_mini_pro -t upload` (preserves LittleFS `/config.json`), read the secrets over UART, then re-flash/OTA the normal release build.

- [x] **Keystore-backed encryption for local secrets on Android** (`android/app/src/main/java/com/garagedoor/v2/data/PrefsSecretStore.kt`)
  - **Impact:** `localSecret` values are stored in plaintext `SharedPreferences` (mitigated by `android:allowBackup="false"`, so this is defense-in-depth).
  - **Resolution:** Wrapped `PrefsSecretStore` with an Android Keystore AES-256-GCM key (`AesGcmSecretCipher`), with transparent on-read migration of legacy plaintext entries and JVM unit tests in `PrefsSecretStoreTest.kt`.

- [x] **Remove hardcoded Firebase config defaults from tracked script** (`scripts/configure-device-cloud.sh`)
  - **Impact:** Tracked script embeds the Firebase Web API key and RTDB URL as fallback defaults instead of reading them from untracked config/env.
  - **Resolution:** Removed hardcoded defaults; the script now resolves API key and RTDB URL from positional args, environment variables (`FIREBASE_API_KEY`/`FIREBASE_DB_URL` or `VITE_FIREBASE_*`), or untracked `web/.env`, exiting with an error if missing.

- [x] **Web PWA focus preservation & modal heading semantics** (`web/src/ui.ts`, `web/index.html`)
  - **Impact:** `renderDevices()` calls `container.replaceChildren()` on every RTDB update and 30 s timer tick, dropping keyboard focus on active buttons. `index.html` also uses a second `<h1>` inside `<dialog id="confirm-dialog">`.
  - **Resolution:** Refactored `renderDevices()` to key device cards by `data-device-id` and patch DOM nodes in place (preserving focus across updates), and changed modal dialog headings (`#confirm-title` and `#request-door-title`) from `<h1>` to `<h2>`.
