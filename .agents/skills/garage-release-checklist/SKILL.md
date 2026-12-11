---
name: garage-release-checklist
description: >-
  Runs cross-stack verification, secret hygiene checks, version bumps, Firebase
  Hosting deployments, and signed ESP8266 OTA firmware releases across
  `firebase/`, `firmware/`, `web/`, and `android/`. Use before committing
  cross-cutting changes, deploying the Web PWA or RTDB rules, releasing a new
  OTA firmware version, or building Android release APKs.
---

# Cross-Stack Release & Verification Checklist

Standardized release and verification workflow covering Firebase RTDB rules, ESP8266 firmware/OTA, the Vite + TypeScript Web PWA, and the Kotlin Android app.

## 1. Automated Full-Stack Verification

Run [verify-all.sh](./scripts/verify-all.sh) from the repository root to execute all 5 verification gates in sequence:
```bash
./.agents/skills/garage-release-checklist/scripts/verify-all.sh
```
Optional flags for targeted runs: `--skip-firebase-emulator`, `--skip-android`.

The script verifies:
1. **Secret & Security Hygiene:** No tracked/staged secret files (`secrets.h`, `web/.env`, `google-services.json`, `local.properties`, `signing.properties`, `*.jks`, `*.keystore`, `*-adminsdk-*.json`), zero `innerHTML`/`outerHTML`/`insertAdjacentHTML` in `web/src/`, and zero `setInsecure(` in `firmware/src/`.
2. **Firebase RTDB Rules:** `cd firebase/tests && npm run test:emulators` (11 security rule tests).
3. **Firmware Native Tests & Build:** `cd firmware && pio test -e native && pio run -e d1_mini_pro`.
4. **Web PWA Typecheck & Build:** `cd web && npm run build`.
5. **Android JUnit & Lint:** `cd android && ./gradlew :app:testDebugUnitTest :app:lintDebug --no-daemon` using JDK 17.

## 2. OTA Firmware + Hosting Release Procedure

1. Bump `FIRMWARE_VERSION` in `firmware/include/version.h` to a valid semver strictly greater than the currently deployed version (remember `ota_compare_semver` ordering: `2.0.0 > 2.0.0-alpha.7`).
2. Run the full verification gate:
   ```bash
   ./.agents/skills/garage-release-checklist/scripts/verify-all.sh
   ```
3. Build `web/dist` (if needed), compile `firmware.bin`, generate `firmware-<version>.bin` + SHA-256 `version.json`, and deploy to Firebase Hosting:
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

## 3. Web-Only Deploy Procedure

```bash
cd web && npm run deploy
```
Note that `npm run deploy` copies `web/dist/` (including `web/public/ota/` if present) into `firebase/public/` and deploys Hosting. Verify afterward that `https://rainbowgarage-v2.web.app/ota/version.json` still returns `200 OK`.

## 4. Android Build & Signing Notes

- Always export `JAVA_HOME="$HOME/.jdks/temurin-17"` and prepend `$JAVA_HOME/bin` to `PATH` before invoking `./gradlew` (the system default JVM is Java 25 JRE-only, which Gradle 8.13 rejects).
- **Debug APK:** `./gradlew :app:assembleDebug` uses `~/.android/debug.keystore` (its SHA-1/SHA-256 are already registered in `rainbowgarage-v2` for Google Sign-In).
- **Release APK:** `./gradlew :app:assembleRelease` requires gitignored `android/signing.properties` (copied from `android/signing.properties.example`) or `KEYSTORE_FILE` / `KEYSTORE_PASSWORD` / `KEY_ALIAS` / `KEY_PASSWORD` env vars, plus registering the release keystore SHA-1 via `npx -y firebase-tools@latest apps:android:sha:create` and refreshing `android/app/google-services.json`.
