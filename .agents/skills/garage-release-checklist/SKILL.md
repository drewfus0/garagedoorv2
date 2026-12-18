---
name: garage-release-checklist
description: >-
  Runs cross-stack verification, secret hygiene checks, version bumps, Firebase
  Hosting and RTDB rules deployments, and SHA-256-verified ESP8266 OTA firmware
  releases across `firebase/`, `firmware/`, `web/`, and `android/`. Use before
  committing cross-cutting changes, deploying the Web PWA or RTDB rules,
  releasing a new OTA firmware version, or building Android release APKs.
---

# Cross-Stack Release & Verification Checklist

Standardized release and verification workflow covering Firebase RTDB rules, ESP8266 firmware/OTA, the Vite + TypeScript Web PWA, and the Kotlin Android app.
Toolchain setup is in the README "Prerequisites" section. This is a solo project: verified work is committed and pushed straight to `main` (see `AGENTS.md`).

## 1. Automated Full-Stack Verification

Run [verify-all.sh](./scripts/verify-all.sh) from the repository root (Git Bash on Windows, or any bash on Linux/macOS):
```bash
./.agents/skills/garage-release-checklist/scripts/verify-all.sh
```
Optional flags: `--skip-firebase-emulator`, `--skip-firmware-build`, `--skip-android`.

The script first checks the toolchain and fails fast with a clear message if anything is missing:
- `node`, `npm`, `pio`, and a host `gcc`.
- **JDK split:** `java` on `PATH` must be JDK 25+ (current `firebase-tools` refuses to start the emulators on older Java), and `JAVA_HOME` must be JDK 17 or 21 (Gradle 8.13 does not run on JDK 25).
- Android SDK (`ANDROID_HOME`, `ANDROID_SDK_ROOT`, or `android/local.properties`) and the gitignored `android/app/google-services.json`.

Then it runs five gates:
1. **Secret & Security Hygiene:** No tracked/staged secret files (`secrets.h`, `web/.env`, `google-services.json`, `local.properties`, `signing.properties`, `*.jks`, `*.keystore`, `*-adminsdk-*.json`), zero `innerHTML`/`outerHTML`/`insertAdjacentHTML` in `web/src/`, and zero `setInsecure(` in `firmware/src/`.
2. **Firebase RTDB Rules:** `cd firebase/tests && npm run test:emulators`. All rules tests must pass.
3. **Firmware:** `pio test -e native`, then `pio run -e d1_mini_pro` (the first build downloads the ESP8266 toolchain).
4. **Web PWA:** `cd web && npm run build` (TypeScript check + Vite bundle).
5. **Android:** `./gradlew :app:testDebugUnitTest :app:lintDebug --no-daemon`.

`npm ci` runs automatically in `firebase/tests/` and `web/` if `node_modules` is missing.

## 2. OTA Firmware + Hosting Release Procedure

1. Bump `FIRMWARE_VERSION` in `firmware/include/version.h` to a valid semver strictly greater than the deployed version. Devices skip anything that is not newer under `ota_compare_semver` (e.g. `2.0.0 > 2.0.0-alpha.8`, and `alpha.10 > alpha.9` numerically).
2. Run the full verification gate:
   ```bash
   ./.agents/skills/garage-release-checklist/scripts/verify-all.sh
   ```
3. Compile and sign `firmware.bin`, rebuild the web app, generate `firmware-<version>.bin` + SHA-256 `version.json`, and deploy Firebase Hosting:
   ```bash
   ./scripts/release-firmware.sh --project rainbowgarage-v2
   ```
4. Verify the live manifest and HTTP `Range` support on Firebase Hosting:
   ```bash
   curl -fsS https://rainbowgarage-v2.web.app/ota/version.json
   curl --http1.1 -fsS -H "Range: bytes=0-15" -D - -o /dev/null \
     "https://rainbowgarage-v2.web.app/ota/firmware-<version>.bin" | grep -iE "^(http/|content-length|content-range)"
   ```
   Confirm `version.json` reports the new version/SHA-256 and the binary responds with `HTTP/1.1 206 Partial Content`.
5. Commit the version bump and push to `main`.
6. Devices update only when asked: an `ota_update` command from the web/Android app, or `POST /api/v1/ota/update` over LAN.

**Signing:** `release-firmware.sh` signs the image with the RSA private key at `$OTA_SIGNING_KEY` (default `~/.garagedoor/ota_signing_private.pem`) and refuses to run if the key is missing or doesn't match `firmware/include/ota_signing_key.h`. Devices on 2.0.0-alpha.9+ reject anything not signed by that key. The private key is not in the repo: copy it to every machine that releases firmware, and keep a backup. Losing it means firmware can only be installed over USB from then on.

## 3. Web-Only Deploy Procedure

```bash
cd web && npm run deploy
```
This runs `scripts/deploy-web.sh`: it builds the PWA, copies `web/dist/` into `firebase/public/`, and restores the `/ota/` artifacts. It uses local `web/public/ota/` if present, otherwise it downloads the live ones and checks their SHA-256. It aborts rather than wiping `/ota/` unless `--allow-missing-ota` is passed. It also keeps the `/apk/` Android download the same way (local `web/public/apk/`, else the verified live copy; no APK is fine). It deploys Hosting only. Afterwards, check that `https://rainbowgarage-v2.web.app/ota/version.json` still returns `200 OK`.

**Security headers:** `firebase/firebase.json` sends `X-Frame-Options`, `nosniff`, `Referrer-Policy`, `Permissions-Policy`, and `Cross-Origin-Opener-Policy: same-origin-allow-popups` (needed for Google sign-in popups). The CSP is still `Content-Security-Policy-Report-Only`. After a deploy, sign in with email and with Google, toggle a door, and check the browser console for CSP report messages. Once it's clean, rename the header to `Content-Security-Policy` to enforce it.

## 4. RTDB Rules Deploy Procedure

No script deploys the rules. After the rules tests pass:
```bash
cd firebase && npx -y firebase-tools@16.0.0 deploy --only database --project rainbowgarage-v2
```
Rules changes affect every client and device immediately. Check that the web and Android apps still load devices afterwards.

## 5. Android Build & Signing Notes

- `JAVA_HOME` must point at JDK 17 or 21 (see README "Prerequisites" for running it alongside JDK 25).
- **Debug APK:** `./gradlew :app:assembleDebug` uses `~/.android/debug.keystore`. Each machine's debug keystore SHA-1/SHA-256 must be registered in `rainbowgarage-v2` (`npx -y firebase-tools@16.0.0 apps:android:sha:create`) or Google Sign-In fails on that build.
- **Release APK:** `./gradlew :app:assembleRelease` requires gitignored `android/signing.properties` (copied from `android/signing.properties.example`) or `KEYSTORE_FILE` / `KEYSTORE_PASSWORD` / `KEY_ALIAS` / `KEY_PASSWORD` env vars. It also requires registering the release keystore SHA-1 the same way and refreshing `android/app/google-services.json`.
- **Publishing the APK on the website:** `./scripts/release-android.sh [--debug] [--no-deploy]` builds the APK, stages it with `latest.json` (version, SHA-256) in `web/public/apk/`, and runs `deploy-web.sh`. The web app shows an "Android app" button to signed-in users when `/apk/latest.json` exists. Bump `versionCode` first and always sign with the same keystore.
