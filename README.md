# Garage Door Controller v2

Clean-slate rebuild of the Garage Door Controller (ESP32, LOLIN D32 PRO) featuring strict Firebase Auth + RTDB security rules, HMAC-SHA256 local LAN control, mDNS discovery, verified OTA updates, a Vite + TypeScript PWA, and a Jetpack Compose Android app with Android Auto support.

## Architecture Overview

- **Firmware (`firmware/`)**: PlatformIO project targeting the LOLIN D32 PRO (`lolin_d32_pro`, ESP32) with a `native` unit-test environment.
  - Non-blocking 300 ms relay pulse + cooldown state machine (`GPIO26`, Panasonic AQY212EH solid-state relay).
  - Debounced door reed sensor with configurable polarity (`GPIO4`).
  - LittleFS JSON configuration store (`/config.json`).
  - Multi-SSID WiFi STA + unique-password Captive AP fallback + periodic STA recovery.
  - Local JSON REST API (`/api/v1/*`) secured with single-use challenge-response HMAC-SHA256 and mDNS advertisement (`_garagedoor._tcp`).
- **Firebase (`firebase/`)**:
  - Strict UID-based Realtime Database security rules (`database.rules.json`) with default deny and separated `command` / `commandAck` channels.
  - Automated rules test suite using `@firebase/rules-unit-testing`.
- **Web App (`web/`)**: Vanilla TypeScript + Vite PWA hosted on Firebase Hosting (Phase 3).
- **Android App (`android/`)**: Kotlin + Jetpack Compose + Android Auto with LAN-first control and Firebase fallback (Phase 4).

## Documentation

- [Hardware Specification & Bench Testing](docs/HARDWARE.md)
- [API & Realtime Database Specification](docs/API_SPEC.md)
- [Rebuild Blueprint](REBUILD_BLUEPRINT.md)
- [Follow-Up Review Backlog](docs/FOLLOWUP_REVIEW.md)
- [ESP32 Bench & Firmware Workflow Skill](.agents/skills/esp32-bench-workflow/SKILL.md)
- [Cross-Stack Release & Verification Skill](.agents/skills/garage-release-checklist/SKILL.md)

## Prerequisites

| Tool | Needed for | Notes |
| :--- | :--- | :--- |
| **Node.js + npm** | Web app, Firebase rules tests, `firebase-tools` | Run `npm install` in `web/` and `firebase/tests/`, then `npx firebase-tools login` once. |
| **JDK 25+** | Firebase emulators (rules tests) | Current `firebase-tools` refuses to start the emulators on older Java. |
| **JDK 17 or 21** | Android Gradle build | Gradle 8.13 does **not** run on JDK 25. Point `JAVA_HOME` at JDK 17/21 (see below). |
| **Android SDK** | Android app | Set `ANDROID_HOME` (or `sdk.dir` in `android/local.properties`). Gradle installs missing build-tools on first run. |
| **`android/app/google-services.json`** | Android app | Gitignored; download it with the command in [step 5](#5-android-app--android-auto). The build fails without it, including unit tests. |
| **PlatformIO Core** (`pio`) | Firmware builds and native unit tests | e.g. `pip install platformio`. |
| **Host C compiler** (`gcc`) | `pio test -e native` | The native tests compile for your PC, not the ESP32. Windows: MinGW-w64 (e.g. `winget install BrechtSanders.WinLibs.POSIX.UCRT`). Linux/macOS: system gcc/clang. |
| **USB serial access** | Flashing / serial monitor | Linux: add yourself to the `dialout` group (`sudo usermod -aG dialout $USER`, then log out and back in) for `/dev/ttyUSB*`. |

### Running two JDKs side by side
The emulators need JDK 25+ while Gradle 8.13 needs JDK 17/21. Keep JDK 25 first on `PATH` (used by `firebase-tools`) and set `JAVA_HOME` to JDK 17/21 (Gradle prefers `JAVA_HOME` over `PATH`):

```powershell
# Windows (user-level; open a new terminal afterwards)
[Environment]::SetEnvironmentVariable('JAVA_HOME', 'C:\Program Files\Microsoft\jdk-21.0.1+12', 'User')
[Environment]::SetEnvironmentVariable('ANDROID_HOME', "$env:LOCALAPPDATA\Android\Sdk", 'User')
```

```bash
# Linux/macOS (~/.bashrc or ~/.zshrc)
export JAVA_HOME=/path/to/jdk-21
export ANDROID_HOME="$HOME/Android/Sdk"   # macOS: $HOME/Library/Android/sdk
```

Check with `java -version` (expect 25) and `./gradlew --version` in `android/` (expect "Launcher JVM: 17" or "21").

## Quickstart

### 1. Run Firebase Security Rules Tests
```bash
cd firebase/tests
npm install
npx -y firebase-tools@16.0.0 emulators:exec --only database --project demo-garagedoor-v2 "npm test"
```

### 2. Firmware Setup & Tests
Copy the secrets template (never commit `secrets.h`):
```bash
cp firmware/include/secrets.h.example firmware/include/secrets.h
```

Run native unit tests (relay controller, door sensor debounce, HMAC auth):
```bash
cd firmware
pio test -e native
```

Build for the LOLIN D32 PRO:
```bash
cd firmware
pio run -e lolin_d32_pro
```

### 3. Add a New Controller (Enrollment) & Verified OTA
1. **Flash it over USB** (bench D32 PRO: jumper GPIO0 to GND and press RESET first):
   ```bash
   ./scripts/flash-device.sh --port COM21
   ```
   It prints the device ID and the setup WiFi password (`GarageDoor-<id>`). Write them on a sticker on the board.
   Remove the jumper and press RESET.
2. **Enroll it from the Android app** (admins only): Dashboard > Add device (the circled +). The app joins the
   setup network, reads the device's LAN secret (an unenrolled device only shares it with setup-network clients),
   gives it your home WiFi, finds it on the LAN, creates a Firebase login for it with a generated password, maps
   the account to the device ID in `/accessControl/devices` (plus its `/accessControl/deviceOwners` entry), sends the
   login to the device, waits until it is online, and then rotates the LAN secret it handed out during setup. Then
   grant family members access under Manage Users.
3. **Re-enrolling or wiping a board:** hold the touch pad on GPIO13 (see `docs/HARDWARE.md`). Let go after 3 s (LED
   solid) to forget the Firebase login and LAN secret but keep WiFi; the device keeps its setup network up next to
   the home WiFi until it is enrolled again. Let go after 10 s (LED fast blink) to wipe everything. Enrolling the same
   board again replaces its old Firebase account's mapping.

**Or let the device enroll itself** (firmware built with `BOOTSTRAP_FIREBASE_API_KEY`/`_DB_URL` set): open
an adoption window for its device ID and sticker password (web: User Management > Adopt a Device; Android:
Add device > "Or: adopt a device set up from its own page"), join `GarageDoor-<id>` from any phone or laptop,
save your home WiFi on the page that opens, then approve the device when it appears. This works from the web
app too, because every step after WiFi goes through Firebase. Details: `docs/API_SPEC.md` ("Self-Registering
Adoption").

The Android flow above talks to the device directly, which an HTTPS web page can't do.

Manual fallback (no Android): create the account in the Firebase console, add `/accessControl/devices/<uid>` =
`"<deviceId>"` and `/accessControl/deviceOwners/<deviceId>` = `"<uid>"`, and push the login over the LAN with
the device's setup secret (from `GET http://192.168.4.1/api/v1/setup/secret` while joined to its setup network;
it only works until the device is enrolled):
```bash
./scripts/configure-device-cloud.sh garage-<deviceId>.local "<setupSecret>" "<deviceEmail>" "<devicePassword>"
```

Bump `FIRMWARE_VERSION`, build and sign `firmware.bin`, generate SHA-256 `version.json`, rebuild the web app, deploy to
Firebase Hosting, and commit the bump:
```bash
./scripts/release-firmware.sh --bump --project rainbowgarage-v2
```
Every release needs a newer version (devices skip anything else), so the script refuses one that isn't newer than the live
release. It also refuses uncommitted `firmware/` changes. The web and Android apps show "update available" on a device
whose firmware is older than the published one.
Devices only install images signed with the OTA release key, published per board under `ota/<board>/`. The script reads the RSA private key from `$OTA_SIGNING_KEY` or `~/.garagedoor/ota_signing_private.pem`; its public half is `firmware/include/ota_signing_key.h`. The private key is not in the repo. Copy it to each machine you release from and keep a backup: without it, firmware can only be updated over USB.

### 4. Web App (PWA)
Copy `web/.env.example` to `web/.env` (gitignored) and run:
```bash
cd web
npm install
npm run dev      # local Vite dev server
npm run build    # TypeScript check + production bundle
npm run deploy   # build + deploy to Firebase Hosting
```

### 5. Android App (+ Android Auto)
Download `android/app/google-services.json` (gitignored) via Firebase CLI:
```bash
npx -y firebase-tools@16.0.0 apps:sdkconfig ANDROID <APP_ID> --project rainbowgarage-v2 --out android/app/google-services.json
```
Run unit tests, lint, and build debug/release APKs (JDK 17 required):
```bash
cd android
./gradlew :app:testDebugUnitTest :app:lintDebug :app:assembleDebug
```
For signed release builds, copy `android/signing.properties.example` to `android/signing.properties` (gitignored) or set `KEYSTORE_FILE`, `KEYSTORE_PASSWORD`, `KEY_ALIAS`, `KEY_PASSWORD` in CI, then run `./gradlew :app:assembleRelease`.

#### Release keystore (shared by both release machines)
Create it once, on one machine:
```bash
./scripts/create-android-keystore.sh
```
This writes `~/.garagedoor/rainbowgarage-release.jks` and `~/.garagedoor/android-signing.properties`, next to the OTA signing key. Gradle finds them on its own. `storeFile` is a relative path, so the same folder works on Windows and Linux. Then:
1. Register the printed SHA-1 and SHA-256 in Firebase (Project settings → Your apps → Android → Add fingerprint), or run `npx -y firebase-tools@16.0.0 apps:android:sha:create <APP_ID> <SHA>`. Then re-download `google-services.json` on both machines.
2. Copy `~/.garagedoor/` to the other machine over a channel you trust, for example `scp -r ~/.garagedoor fedora-host:~/` and then `chmod 700 ~/.garagedoor && chmod 600 ~/.garagedoor/*` there. A password-manager file attachment or an encrypted USB stick also works.
3. Keep an offline backup. If you lose the key, installed apps can't take updates: everyone has to uninstall and reinstall.

#### Publishing the APK and in-app updates
```bash
./scripts/release-android.sh --bump            # patch bump + release build + deploy
./scripts/release-android.sh --bump minor      # or major, or an explicit X.Y.Z
./scripts/release-android.sh --debug           # debug build, until a release keystore exists
./scripts/bump-android-version.sh [patch|minor|major|X.Y.Z|--code-only]   # bump only
```
The release script refuses to publish unless `versionCode` is higher than the live one. It commits and pushes the version bump, then uploads the APK as a GitHub release (tag `android-vX.Y.Z`, needs an authenticated `gh`). Last, it deploys `/apk/latest.json` (version, SHA-256, download URL) to Hosting. The APK can't go on Hosting itself, because the Spark plan rejects executable files. Signed-in web users see an **Android app** button in the header and a download card with the version and size. The app checks `/apk/latest.json` at launch. When it finds a newer version, it downloads the APK, checks the SHA-256, and installs it through Android's installer. Android asks the user to confirm. The first time, the user also has to allow "install unknown apps" for this app. It falls back to the browser download when the manifest has no checksum or the build type differs. `deploy-web.sh` keeps the live manifest on later web deploys. The repo is public, so anyone can download the APK from GitHub. The button only appears after sign-in, and the app itself still requires sign-in.

#### Google Play build (needed for Android Auto)
Android Auto only lists Car App Library apps that Google Play installed. Android Auto's "Unknown sources" setting doesn't cover them, and `adb install -i com.android.vending` doesn't work either, because Android Auto checks which app started the install. For the app to show up in the car, install it from Play: the app is on a private **Internal testing** track in Play Console (`com.garagedoor.v2`).

```bash
./scripts/bump-android-version.sh            # every Play upload needs a new versionCode
git commit -am "chore(android): release vX.Y.Z" && git push
cd android && ./gradlew :app:testReleaseUnitTest :app:lintRelease :app:bundlePlay
# upload android/app/build/outputs/bundle/play/app-play.aab to Internal testing
```

- `bundlePlay` builds the `play` build type: the release build without the in-app updater (`BuildConfig.SELF_UPDATE = false`) and without `REQUEST_INSTALL_PACKAGES` (removed in `src/play/AndroidManifest.xml`). Play doesn't allow apps to update themselves.
- Play App Signing uses the existing release key (uploaded once with Play's `pepk` tool), so Play installs, GitHub APKs and Google Sign-In all share one key. If Play ever asks again, choose "Provide a copy of your app signing key", never a Google-generated key.
- Play requires `targetSdk` 36 or higher for uploads.
- Don't install a GitHub APK on a phone that has the Play version: it replaces it and the app drops out of Android Auto until Play reinstalls it.
- If the Play Store says "Can't download" for a new test release, clear the Play Store's cache and retry.

#### Testing Android Auto without a car
`./scripts/android-auto-dhu.sh` opens Google's Desktop Head Unit, a car screen on your computer driven by the phone over USB. It installs the DHU into the SDK on first run. Before running it, turn on USB debugging, enable Android Auto developer mode (tap **Version** 10 times in Android Auto settings), then choose **⋮ → Start head unit server**. Pass `1080p`, `720p` or `6in` for other screen sizes. The door toggle in it works the real door.
