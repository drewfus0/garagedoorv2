# Garage Door Controller v2 — Greenfield Build Blueprint

> **Hardware update (2.1.0):** the firmware now targets a LOLIN D32 PRO (ESP32) and ESP8266 support was removed.
> This blueprint is the original ESP8266-era design record; current wiring and constraints are in
> `docs/HARDWARE.md` and `.agents/skills/esp32-bench-workflow/references/esp32-constraints.md`.

A clean-slate architecture and implementation guide for rebuilding the ESP8266 Garage Door Controller from scratch.

**Core Objective:** Reuse the existing WeMos D1 Mini Pro (ESP8266) hardware and wiring while replacing all firmware, backend rules, web UI, and mobile app code with a reliable, testable, and properly secured system.

---

## 1. Goals & Requirements

### Functional Requirements
1. **Remote Control (Internet):** Open/close the garage door and monitor door state (`open` / `closed` / `unknown`) in real time from anywhere via a **Web App** and an **Android App** (with optional **Android Auto** support).
2. **Local Direct Network Control (LAN):** Control and configure the ESP8266 directly over the local network without requiring internet or cloud access, discoverable automatically via mDNS.
3. **Multi-Device Support:** Architecture supports 1 or more garage door controllers under a single user/household account.
4. **Provisioning & WiFi Recovery:** Captive AP setup mode when unconfigured or offline, multi-network WiFi fallback, and automatic recovery back to Station mode.
5. **Safe & Verified OTA Updates:** Remote firmware updates over verified TLS with integrity checking.

### Non-Functional & Security Requirements
* **Real Authentication & Authorization:** No shared hardcoded PINs, no Anonymous Auth write access, no legacy Firebase Database Secrets, and no secrets committed to Git.
* **Safe Physical Actuation:** Relay must stay de-energized across boot, reboot, OTA, and crashes. Stale or replayed cloud commands must never accidentally trigger the door after a power outage.
* **JSON APIs Everywhere:** No HTML scraping between the mobile app and ESP8266.
* **Automated Testing:** Security rules tests, firmware logic unit tests, and Android unit tests from day one.

---

## 2. Carry-Forward Hardware Specification

Reuse the existing hardware and wiring as-is.

### Microcontroller & Build Target
| Property | Value |
| :--- | :--- |
| **Board** | WeMos D1 Mini Pro (ESP8266EX) |
| **PlatformIO Board** | `d1_mini_pro` (`espressif8266`, Arduino framework) |
| **Flash Size & Layout** | 16 MB (`eagle.flash.16m14m.ld`, `dio` mode) — ample space for LittleFS + OTA |
| **CPU / Flash Freq** | 80 MHz CPU / 40 MHz Flash |
| **Serial / Upload** | Monitor `115200` baud, Upload `921600` baud, `nodemcu` reset method |

### GPIO Pinout & Wiring
| Function | GPIO | D1 Mini Label | Mode | Behavior / Polarity |
| :--- | :---: | :---: | :--- | :--- |
| **Garage Relay** | `GPIO5` | `D1` | `OUTPUT` | Idle `LOW`. Pulse `HIGH` for `500 ms`, then `LOW` (dry-contact momentary button press). |
| **Door Reed Sensor** | `GPIO4` | `D2` | `INPUT_PULLUP` | 50 ms software debounce. Existing wiring: `HIGH` = **Closed**, `LOW` = **Open** (make polarity configurable in device config). |
| **Status LED** | `GPIO2` | `D4` | `OUTPUT` | `LED_BUILTIN` (active `LOW`). Use for AP mode / WiFi / OTA blink patterns. |

> **Hardware Note:** `GPIO5` (`D1`) and `GPIO4` (`D2`) are the two safest general-purpose pins on the ESP8266 — neither is a boot-strapping pin and neither pulses `HIGH` on reset. Keep these exact pins.

### Physical Safety Design Rules
* **Boot State:** Set `digitalWrite(GARAGE_DOOR_PIN, LOW)` immediately before `pinMode(GARAGE_DOOR_PIN, OUTPUT)` at the very start of `setup()`.
* **Non-Blocking Pulse & Cooldown:** Implement the 500 ms relay pulse as a non-blocking state machine in `loop()` (never `delay(500)` inside callbacks) with a **minimum cooldown** (e.g., 2–3 seconds) between triggers to prevent accidental double-presses.
* **Command Freshness (Anti-Replay):** Every remote toggle command must carry a unique `commandId` and timestamp. On boot or reconnect, the ESP8266 must **ignore** any pending command older than 30 seconds or already processed so a power restore never unexpectedly opens the garage door.

---

## 3. System Architecture

```mermaid
flowchart TB
    subgraph Clients
        Web["Web App (PWA)\nFirebase Hosting"]
        Android["Android App\n(+ Android Auto)"]
    end

    subgraph Cloud["Cloud Backend (Firebase Free Tier)"]
        Auth["Firebase Auth\n(Email/Password or Google)"]
        RTDB["Firebase Realtime Database\n(Strict UID Security Rules)"]
        Hosting["Firebase Hosting\n(Web App + Signed OTA Manifest)"]
    end

    subgraph LAN["Home Local Network"]
        ESP["ESP8266 (WeMos D1 Mini Pro)\n• Relay (GPIO5) + Reed Sensor (GPIO4)\n• Local JSON REST API + HMAC Auth\n• mDNS (_garagedoor._tcp)\n• Captive AP Mode Fallback"]
    end

    Web -->|"HTTPS + ID Token"| Auth
    Web <-->|"TLS WebSocket"| RTDB
    Android -->|"HTTPS + ID Token"| Auth
    Android <-->|"TLS WebSocket (Remote)"| RTDB
    Android <-->|"HTTP JSON + HMAC-SHA256\n(Local Direct Control)"| ESP
    ESP -->|"HTTPS + Device Email/Pass Token"| Auth
    ESP <-->|"TLS Stream"| RTDB
    ESP -->|"TLS (CA Verified) + SHA-256 Check"| Hosting
```

### Why This Stack Fits Best
* **Firebase (Spark Free Tier):** Keeps zero monthly server cost, gives real-time push latency for door state and remote commands, and works cleanly within the ESP8266's ~40 KB RAM ceiling.
* **Local LAN Direct Path:** Works even if your internet or Firebase is down, supports initial WiFi/device configuration, and requires zero cloud dependency on the home WiFi.
* *(Optional Alternative)* If you already run **Home Assistant**, ESPHome + Home Assistant can replace Firebase entirely. This blueprint assumes a standalone Firebase + custom Web/Android stack matching your current setup.

---

## 4. Functional Security Architecture

This is the core foundation of the rebuild. Every layer enforces authentication independently.

### 4.1 Cloud Authentication (Users & Devices)
1. **Disable Anonymous Auth completely** in Firebase Console.
2. **Human Users (Web & Android):**
   * Authenticate with **Firebase Auth** (Email/Password with public sign-up disabled, or Google Sign-In).
   * Maintain an allowlist in RTDB at `/accessControl/users/{uid}: true` (edited only via Firebase Console or Admin script — never writable by clients).
3. **ESP8266 Devices (No Legacy Database Secret):**
   * Create one dedicated Firebase Email/Password account per device (e.g., `device-a1b2c3@yourdomain.internal`) with a strong random password stored only in the device's local LittleFS config (provisioned during setup, never committed to code).
   * Use the `mobizt/FirebaseClient` library's standard User Email/Password sign-in, which fetches and refreshes short-lived Firebase ID tokens automatically.
   * Map each device UID in RTDB at `/accessControl/devices/{deviceUid}: "{deviceId}"`.

### 4.2 Firebase Realtime Database Security Rules
Default deny everywhere. Users can read devices and write commands; devices can only update their own telemetry and command acknowledgments.

```json
{
  "rules": {
    ".read": false,
    ".write": false,

    "accessControl": {
      ".read": false,
      ".write": false
    },

    "devices": {
      ".read": "auth != null && root.child('accessControl/users').child(auth.uid).val() === true",

      "$deviceId": {
        "meta": {
          ".read": "auth != null && (root.child('accessControl/users').child(auth.uid).val() === true || root.child('accessControl/devices').child(auth.uid).val() === $deviceId)",
          ".write": "auth != null && root.child('accessControl/devices').child(auth.uid).val() === $deviceId"
        },
        "state": {
          ".read": "auth != null && (root.child('accessControl/users').child(auth.uid).val() === true || root.child('accessControl/devices').child(auth.uid).val() === $deviceId)",
          ".write": "auth != null && root.child('accessControl/devices').child(auth.uid).val() === $deviceId",
          "door": { ".validate": "newData.val() === 'open' || newData.val() === 'closed' || newData.val() === 'unknown'" },
          "updatedAtSec": { ".validate": "newData.isNumber()" }
        },
        "command": {
          ".read": "auth != null && (root.child('accessControl/users').child(auth.uid).val() === true || root.child('accessControl/devices').child(auth.uid).val() === $deviceId)",
          ".write": "auth != null && root.child('accessControl/users').child(auth.uid).val() === true",
          ".validate": "newData.hasChildren(['id', 'action', 'requestedAtMs', 'requestedBy'])",
          "id": { ".validate": "newData.isString() && newData.val().length >= 8 && newData.val().length <= 64" },
          "action": { ".validate": "newData.val() === 'toggle' || newData.val() === 'ota_update' || newData.val() === 'reboot'" },
          "requestedAtMs": { ".validate": "newData.val() === now" },
          "requestedBy": { ".validate": "newData.val() === auth.uid" }
        },
        "commandAck": {
          ".read": "auth != null && (root.child('accessControl/users').child(auth.uid).val() === true || root.child('accessControl/devices').child(auth.uid).val() === $deviceId)",
          ".write": "auth != null && root.child('accessControl/devices').child(auth.uid).val() === $deviceId",
          ".validate": "newData.hasChildren(['id', 'status', 'handledAtSec'])"
        },
        "localSecret": {
          ".read": "auth != null && (root.child('accessControl/users').child(auth.uid).val() === true || root.child('accessControl/devices').child(auth.uid).val() === $deviceId)",
          ".write": "auth != null && root.child('accessControl/devices').child(auth.uid).val() === $deviceId"
        }
      }
    }
  }
}
```

> **Why `command` + `commandAck` is much safer than `toggleFlag: true/false`:**
> Users only write to `command` (with `requestedAtMs: ServerValue.TIMESTAMP` validated as `now`), and the ESP8266 only writes to `commandAck`. The device tracks `lastHandledCommandId` in RAM/LittleFS and ignores commands whose ID matches or whose timestamp is stale (> 30 s old on boot). Neither side overwrites the other's node.

### 4.3 Local Direct Network Security (LAN HTTP + HMAC-SHA256)
Running an HTTPS server on an ESP8266 is slow, RAM-heavy, and causes self-signed certificate errors in mobile apps and browsers. Instead, secure local HTTP API calls with **HMAC-SHA256 Challenge-Response**:

1. **Per-Device Local Secret:** On first boot, the ESP8266 generates a 32-byte random hex `localSecret` (stored in LittleFS). Authorized users obtain it either during initial AP provisioning or automatically via Firebase (`/devices/{deviceId}/localSecret`, protected by Firebase Auth + TLS).
2. **All Mutating Endpoints Are `POST` / `DELETE` Only:** Never trigger physical actions (toggle, WiFi edit, OTA) on `GET` requests — eliminates CSRF and browser prefetch triggers.
3. **Challenge-Response Flow (Works Offline, Zero Clock-Sync Dependency):**
   * Client calls `GET /api/v1/challenge` -> ESP8266 returns a short-lived single-use random `nonce` (valid 15 seconds, stored in a small 4-slot ring buffer).
   * Client computes:
     `signature = HMAC_SHA256(localSecret, METHOD + "\n" + PATH + "\n" + nonce + "\n" + body)`
   * Client sends `POST /api/v1/toggle` with headers:
     * `X-Nonce: <nonce>`
     * `X-Signature: <hex-hmac>`
   * ESP8266 verifies the nonce exists & isn't expired, consumes (deletes) the nonce immediately, verifies the HMAC in constant time, and executes the action.
4. **Local Web UI:** The ESP8266 can serve a minimal local setup/control page that stores the device password/secret in `sessionStorage` and uses the Web Crypto API (`crypto.subtle`) to sign requests against the same `/api/v1/*` endpoints.

### 4.4 AP Provisioning Mode Security
* **SSID:** `GarageDoor-<ChipID>`
* **WPA2 Password:** Unique per device (generated from chip ID + factory salt or set at flash time via build-ignored `secrets.h` — never a well-known default like `1234567890` or `garage123`).
* **Auto-Exit:** When in AP fallback mode, periodically scan for saved WiFi networks (every 5–10 min). On successful STA connection, cleanly disable AP mode (`apMode = false`, `WiFi.mode(WIFI_STA)`).

### 4.5 Verified OTA Security
* **Pinned Trust Anchor:** Bundle the Firebase Hosting root CA certificate (Google Trust Services Root R1/R4 / ISRG Root X1) in `PROGMEM` and pass it to `BearSSL::X509List` — **never call `setInsecure()`**.
* **Fixed Trusted Host:** Hardcode the OTA manifest URL base in firmware; never accept arbitrary `url` parameters from HTTP or Firebase.
* **Integrity Verification:** `version.json` includes `version`, `sha256`, and `size`. The ESP8266 verifies HTTP `200 OK`, checks `Content-Length == size`, streams through BearSSL SHA-256 while writing to flash, and only calls `Update.end()` + `ESP.restart()` if the computed SHA-256 matches the manifest.

### 4.6 Secrets & Repository Hygiene
* **Never commit:** `firmware/include/secrets.h`, `android/app/google-services.json`, `*.jks` / `*.keystore`, `android/local.properties`, `android/signing.properties`, `*-adminsdk-*.json`, or `.env`.
* **Signing in Android:** Load keystore path and passwords from `android/signing.properties` (gitignored) or environment variables in CI.
* **Pre-commit Guard:** Add `gitleaks` or GitHub Secret Scanning to catch accidental commits before push.

---

## 5. Data Contracts

### Timestamp Convention
Standardize globally to eliminate unit mismatches:
* Suffix every timestamp field with its unit: `*Sec` (Unix epoch seconds) or `*Ms` (Unix epoch milliseconds).
* Use `*Ms` for Firebase `ServerValue.TIMESTAMP` fields; use `*Sec` for ESP8266 NTP epoch fields. Never mix units in the same field.

### Local ESP8266 JSON REST API (`/api/v1/`)
All responses return `application/json`. No HTML scraping.

| Method | Path | Auth Required | Purpose |
| :--- | :--- | :---: | :--- |
| `GET` | `/api/v1/info` | No | Discovery metadata: `deviceId`, `name`, `firmwareVersion`, `apiVersion`, `mode` (`sta`/`ap`). |
| `GET` | `/api/v1/challenge` | No | Returns `{ "nonce": "...", "expiresInSec": 15 }` for signing mutating requests. |
| `GET` | `/api/v1/status` | Yes (HMAC) | Returns `doorState`, `uptimeSec`, `freeHeap`, `rssi`, `ip`, `firebaseConnected`, `sensorPolarity`. |
| `POST` | `/api/v1/toggle` | Yes (HMAC) | Triggers 500 ms relay pulse (respects cooldown). Returns `200` or `429` if cooling down. |
| `GET` | `/api/v1/wifi/networks` | Yes (HMAC) | Lists saved SSIDs + `enabled` flags (never returns passwords). |
| `GET` | `/api/v1/wifi/scan` | Yes (HMAC) | Returns JSON array of `{ ssid, rssi, channel, encryption }`. |
| `POST` | `/api/v1/wifi/networks` | Yes (HMAC) | Add or update network `{ ssid, password, enabled }`. Empty password on update preserves existing password. |
| `DELETE` | `/api/v1/wifi/networks` | Yes (HMAC) | Delete saved network by `ssid`. |
| `POST` | `/api/v1/device` | Yes (HMAC) | Update friendly `name`, `sensorInverted`, or cloud credentials. |
| `POST` | `/api/v1/ota/update` | Yes (HMAC) | Schedules verified OTA update from the hardcoded manifest URL. |

### mDNS Service Advertisement
* **Service Type:** `_garagedoor._tcp` on port `80`
* **Hostname:** `garage-<deviceId>.local`
* **TXT Records:** `id=<deviceId>`, `ver=<firmwareVersion>`, `api=1`
* Enables instant zero-scan discovery on Android via `NsdManager` (replaces slow 254-IP brute-force subnet scanning).

---

## 6. Project Repository Structure

```text
garage-door-v2/
├── .gitignore                        # Ignores secrets, keystores, build outputs, local.properties
├── README.md                         # Setup, architecture overview, quickstart
├── docs/
│   ├── HARDWARE.md                   # Pinout, wiring diagram, bench-test procedure
│   └── API_SPEC.md                   # Exact RTDB schema + Local REST JSON schemas
├── firebase/
│   ├── firebase.json                 # Hosting + RTDB rules + Emulator config
│   ├── database.rules.json           # Strict UID-based security rules
│   └── tests/                        # RTDB rules unit tests (@firebase/rules-unit-testing)
├── firmware/                         # PlatformIO ESP8266 project
│   ├── platformio.ini                # env:d1_mini_pro + env:native (for unit tests)
│   ├── include/
│   │   ├── pins.h                    # GPIO5, GPIO4, LED_BUILTIN constants
│   │   └── secrets.h.example         # Template for dev/bootstrap secrets (real file gitignored)
│   ├── src/
│   │   ├── main.cpp                  # Thin orchestrator & cooperative loop
│   │   ├── config_store.{h,cpp}      # LittleFS JSON config (ArduinoJson) — replaces raw EEPROM
│   │   ├── relay_controller.{h,cpp}  # Non-blocking 500ms pulse + cooldown state machine
│   │   ├── door_sensor.{h,cpp}       # Debounced INPUT_PULLUP reader with configurable polarity
│   │   ├── wifi_service.{h,cpp}      # Multi-SSID STA + AP fallback + clean AP rescue exit
│   │   ├── hmac_auth.{h,cpp}         # Single-use nonce ring buffer + BearSSL HMAC-SHA256
│   │   ├── local_api.{h,cpp}         # /api/v1/* JSON endpoints + minimal setup UI
│   │   ├── cloud_client.{h,cpp}      # Firebase Email/Pass auth + RTDB command/ack stream
│   │   ├── ota_updater.{h,cpp}       # TLS root-CA verified + SHA-256 verified OTA
│   │   └── root_certs.h              # Pinned Root CAs in PROGMEM
│   └── test/                         # Native unit tests (relay state machine, debounce, HMAC)
├── web/                              # Modern static PWA (Vite + TypeScript)
│   ├── package.json
│   ├── index.html
│   └── src/
│       ├── firebase.ts               # Firebase App + Auth + RTDB setup (config from .env)
│       ├── auth.ts                   # Sign-in / Sign-out UI flow
│       ├── devices.ts                # RTDB subscriptions with proper listener cleanup
│       └── ui.ts                     # Safe DOM rendering (textContent only — no innerHTML)
├── android/                          # Kotlin Android App + optional Android Auto
│   ├── build.gradle.kts
│   ├── settings.gradle.kts
│   ├── signing.properties.example    # Template for release signing (real file gitignored)
│   └── app/
│       ├── build.gradle.kts          # Minify + R8 enabled, lint enabled, signing from properties
│       ├── proguard-rules.pro        # Keep rules for DTOs & CarAppService
│       └── src/
│           ├── main/
│           │   ├── AndroidManifest.xml       # templates_host required="false", scoped network_security_config
│           │   ├── res/xml/network_security_config.xml
│           │   └── java/com/garagedoor/v2/
│           │       ├── auth/         # Firebase Auth login screen
│           │       ├── data/         # Repository: Local-first (LAN) with Remote (Firebase) fallback
│           │       ├── local/        # NsdManager mDNS discovery + OkHttp HMAC client
│           │       ├── ui/           # Device list, control, WiFi/device config screens
│           │       └── car/          # Android Auto CarAppService with strict HostValidator
│           └── test/                 # JUnit tests (HMAC signing, DTO parsing, repo logic)
└── scripts/
    └── release-firmware.sh           # Builds firmware.bin, computes SHA-256, updates version.json, deploys
```

---

## 7. Phased Build Plan

### Phase 0: Workspace, Firebase & Security Foundation
1. Create a brand-new Git repository with strict `.gitignore` from commit 1.
2. Create a clean Firebase project (or rotate all keys and wipe legacy rules/secrets if reusing).
   * Enable **Email/Password** (and optionally **Google**) in Firebase Auth. **Leave Anonymous Auth disabled.**
   * Create your user account(s) and one per-device account.
   * Populate `/accessControl/users/{uid}: true` and `/accessControl/devices/{deviceUid}: "{deviceId}"`.
3. Write `firebase/database.rules.json` and add emulator tests (`@firebase/rules-unit-testing`) verifying:
   * Unauthenticated reads/writes fail.
   * Non-allowlisted authenticated users fail.
   * Allowlisted user can read devices and write `command`, but cannot write `state` or `accessControl`.
   * Device UID can write its own `state`/`commandAck`, but cannot write to another device or `command`.

### Phase 1: ESP8266 Core & Local Control (Bench Only)
1. Set up PlatformIO (`d1_mini_pro` + `native` test env). Key libraries:
   * `bblanchon/ArduinoJson@^7` (JSON config + API payloads)
   * `mobizt/FirebaseClient` (v2 async/lightweight client supporting email/password auth)
2. Replace raw EEPROM offsets with **LittleFS JSON** (`/config.json`) via `config_store`.
3. Implement `relay_controller` (non-blocking 500 ms pulse + 3 s cooldown) and `door_sensor` (50 ms debounce + configurable polarity). Unit test both on `env:native`.
4. Implement `wifi_service` (multi-SSID priority list, clean AP fallback with unique password, clean transition back to `WIFI_STA` when rescuing).
5. Implement `hmac_auth` + `local_api` (`/api/v1/*` JSON endpoints) + mDNS `_garagedoor._tcp`.
6. **Milestone Check:** Discover device via mDNS on LAN, authenticate with HMAC challenge-response via `curl`/script, toggle relay LED on bench, read sensor state, add/edit/delete WiFi networks.

### Phase 2: ESP8266 Cloud Sync & Verified OTA
1. Implement `cloud_client`:
   * Sign in with device Email/Password account; auto-refresh ID token.
   * Publish `meta` on boot, publish `state` on debounced door sensor transitions.
   * Stream `/devices/{deviceId}/command`; ignore commands on initial sync that are older than 30 s or match `lastHandledCommandId`. Write result to `commandAck`.
2. Implement `ota_updater`:
   * Use pinned Root CA (`BearSSL::X509List`) — no `setInsecure()`.
   * Fetch `version.json`, compare semver, verify HTTP `200 OK` + `Content-Length` + SHA-256 hash before finalizing flash.
   * Build `scripts/release-firmware.sh` to compile, compute `sha256sum`, generate `version.json`, and deploy to Firebase Hosting.
3. **Milestone Check:** Trigger toggle and OTA from Firebase Console, verify power-cycling the ESP8266 never re-triggers the last command.

### Phase 3: Web Application (PWA)
1. Scaffold `web/` with Vite + TypeScript (zero heavy framework needed, or lightweight Preact/React if preferred).
2. Implement Firebase Auth login screen (Email/Password or Google).
3. Subscribe to `/devices` with clean `onValue` / `off` lifecycle management.
4. Render device cards using safe DOM APIs (`textContent`, never `innerHTML`) showing door state, last updated time, online/offline indicator, Toggle button (writes `command` with `crypto.randomUUID()` and `ServerValue.TIMESTAMP`), and OTA Update button.
5. Deploy to Firebase Hosting (`firebase deploy --only hosting`).

### Phase 4: Android App (+ Optional Android Auto)
1. Scaffold Kotlin Android project (`minSdk 26`, `targetSdk 34+`, ViewBinding or Jetpack Compose).
2. **Auth:** Firebase Auth sign-in screen; persist session securely.
3. **Local Discovery & Control:**
   * Use Android `NsdManager` to discover `_garagedoor._tcp` devices on LAN (no 254-IP scan loop).
   * Use OkHttp with `HttpUrl.Builder` (proper URL encoding) and `.use { }` on every `Response` on `Dispatchers.IO`.
   * Sign local requests with `javax.crypto.Mac` (`HmacSHA256`) using the device's `localSecret` fetched from Firebase (or entered manually for fully offline setups).
   * Scope cleartext HTTP in `network_security_config.xml` to local private subnets/domains rather than globally if feasible.
4. **Hybrid Control Mode:** Prefer LAN direct call when on home WiFi for instant offline-capable actuation; automatically fall back to Firebase RTDB remote command when away from home.
5. **Android Auto (Optional):**
   * Declare `<uses-feature android:name="android.software.car.templates_host" android:required="false" />` so phones can install the app.
   * Configure `HostValidator` with the official allowlist (never `ALLOW_ALL_HOSTS_VALIDATOR` in release builds).
6. **Release Hardening:** Keep `minifyEnabled true` and `lint` enabled; annotate all Gson/JSON DTOs with `@Keep` + `@SerializedName`; load signing config from gitignored `signing.properties`.

---
## Phase 5: Validation and Review.
  Check over what we have done.
  - validate and calculate and estimate usage for data transfer and firebase usage compared to limits of the free spark plan.
Estimate power usage of the device.

## 8. Pre-Installation Hardware Bench Checklist

Before reconnecting the ESP8266 relay wires to the physical garage door motor, verify every item on the bench (using a multimeter/LED on `GPIO5`):

- [ ] **Cold power-on:** Relay stays `LOW` (no glitch pulse).
- [ ] **Software reset / watchdog reset / OTA reboot:** Relay stays `LOW`.
- [ ] **Power cycle with an old `command` still in Firebase:** Relay does **not** trigger.
- [ ] **Rapid double-tap on Web/App:** Cooldown prevents unintended double pulse.
- [ ] **WiFi router turned off:** Device enters AP mode cleanly, local LAN/AP HMAC control works, and device returns to STA mode automatically when WiFi comes back.
- [ ] **Unauthenticated HTTP request to `/api/v1/toggle`:** Returns `401 Unauthorized`.
- [ ] **Replayed HMAC request with reused nonce:** Returns `401 Unauthorized`.
- [ ] **Reed switch open/closed transition:** Correctly updates `/api/v1/status` and Firebase `state/door` within 1 second.
- [ ] **OTA with corrupted/mismatched SHA-256 binary:** Aborted cleanly without rebooting into bad firmware.
