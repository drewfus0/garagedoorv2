---
name: garage-release-checklist
description: >-
  Runs cross-stack verification, secret hygiene checks, version bumps, Firebase
  Hosting and RTDB rules deployments, and signed, SHA-256-verified ESP32 OTA firmware
  releases across `firebase/`, `firmware/`, `web/`, and `android/`. Use before
  committing cross-cutting changes, deploying the Web PWA or RTDB rules,
  releasing a new OTA firmware version, or building Android release APKs or Play bundles.
---

# Cross-Stack Release & Verification Checklist

Standardized release and verification workflow covering Firebase RTDB rules, ESP32 (LOLIN D32 PRO) firmware/OTA, the Vite + TypeScript Web PWA, and the Kotlin Android app.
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
3. **Firmware:** `pio test -e native`, then `pio run -e lolin_d32_pro` (the first build downloads the ESP32 toolchain).
4. **Web PWA:** `cd web && npm run build` (TypeScript check + Vite bundle).
5. **Android:** `./gradlew :app:testDebugUnitTest :app:lintDebug --no-daemon`.

`npm ci` runs automatically in `firebase/tests/` and `web/` if `node_modules` is missing.

## 2. OTA Firmware + Hosting Release Procedure

1. Commit all firmware changes first: the script refuses to build an image from uncommitted `firmware/` changes (override: `--allow-dirty`).
2. Run the full verification gate:
   ```bash
   ./.agents/skills/garage-release-checklist/scripts/verify-all.sh
   ```
3. Bump the version, compile and sign `firmware.bin`, rebuild the web app, generate `ota/<board>/firmware-<version>.bin` + SHA-256 `version.json` (board from `OTA_BOARD` in `version.h`), deploy Firebase Hosting, then commit and push the bump:
   ```bash
   ./scripts/release-firmware.sh --bump --project rainbowgarage-v2
   ```
   `--bump` runs `scripts/bump-firmware-version.sh`: by default the next prerelease (`2.1.0-alpha.7` -> `alpha.8`), else the next patch. Pass `patch`, `minor`, `major` or an explicit version (`--bump 2.1.0` to finish the alphas). Every release needs a bump: the script refuses a version that is not newer than the live one under `ota_compare_semver` (e.g. `2.0.0 > 2.0.0-alpha.8`, and `alpha.10 > alpha.9` numerically), because devices would skip it. It compares with `web/src/semver.ts` (a port of the firmware function), which needs Node 22.18+.
4. Verify the live manifest and HTTP `Range` support on Firebase Hosting:
   ```bash
   curl -fsS https://rainbowgarage-v2.web.app/ota/lolin_d32_pro/version.json
   curl --http1.1 -fsS -H "Range: bytes=0-15" -D - -o /dev/null \
     "https://rainbowgarage-v2.web.app/ota/lolin_d32_pro/firmware-<version>.bin" | grep -iE "^(http/|content-length|content-range)"
   ```
   Confirm `version.json` reports the new version/SHA-256 and the binary responds with `HTTP/1.1 206 Partial Content`.
5. Without `--bump` (version bumped by hand), commit `version.h` and push to `main` yourself.
6. Devices update only when asked: an `ota_update` command from the web/Android app, or `POST /api/v1/ota/update` over LAN.

**Signing:** `release-firmware.sh` signs the image with the RSA private key at `$OTA_SIGNING_KEY` (default `~/.garagedoor/ota_signing_private.pem`) and refuses to run if the key is missing or doesn't match `firmware/include/ota_signing_key.h`. Devices reject anything not signed by that key. The private key is not in the repo: copy it to every machine that releases firmware, and keep a backup. Losing it means firmware can only be installed over USB from then on.

## 3. Web-Only Deploy Procedure

```bash
cd web && npm run deploy
```
This runs `scripts/deploy-web.sh`: it builds the PWA, copies `web/dist/` into `firebase/public/`, and restores the `/ota/<board>/` artifacts. It uses local `web/public/ota/<board>/` if present, otherwise it downloads the live ones and checks their SHA-256. It aborts rather than wiping `/ota/` unless `--allow-missing-ota` is passed. It also keeps the Android update manifest `/apk/latest.json` (local copy, else the live one; none is fine). It deploys Hosting only. Afterwards, check that `https://rainbowgarage-v2.web.app/ota/lolin_d32_pro/version.json` still returns `200 OK`.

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
- **Release APK:** `./gradlew :app:assembleRelease` signs with the first of: gitignored `android/signing.properties`, `~/.garagedoor/android-signing.properties` (shared between release machines, created once by `scripts/create-android-keystore.sh`), or the `KEYSTORE_FILE` / `KEYSTORE_PASSWORD` / `KEY_ALIAS` / `KEY_PASSWORD` env vars. A relative `storeFile` resolves against the properties file's folder. The release key's SHA-1/SHA-256 must be registered in Firebase. Never create a second release key: installed apps can only update from APKs signed with the same key.
- **Play bundle:** `./gradlew :app:bundlePlay` builds the `play` build type (release minus the in-app updater and `REQUEST_INSTALL_PACKAGES`), signed with the same release key. Play App Signing holds a copy of that key, uploaded with `pepk`, so Play and GitHub builds are interchangeable.

## 6. Android App Release Procedure

1. Pull `main` first. Both machines bump the version, so starting from a stale checkout reuses a versionCode.
2. Bump and publish in one step:
   ```bash
   ./scripts/release-android.sh --bump            # or: --bump minor | major | X.Y.Z
   ```
   `--bump` runs `scripts/bump-android-version.sh`, which always increments `versionCode` and bumps `versionName`. The script refuses to publish if `versionCode` is not above the live `/apk/latest.json`. Then it commits and pushes the bump, uploads the APK as GitHub release `android-vX.Y.Z` (needs `gh auth login`), and deploys `latest.json` to Hosting. The APK isn't on Hosting because the Spark plan rejects `.apk` files. Without a release keystore, add `--debug`. If a run fails after the bump, rerun without `--bump`.
3. Check `curl -fsS https://rainbowgarage-v2.web.app/apk/latest.json` shows the new version.
4. Check the GitHub release exists: `gh release view android-vX.Y.Z`.
5. Installed apps check `/apk/latest.json` at launch (`update/UpdateChecker.kt`). They download the APK, verify the SHA-256 and install it in-app (`UpdateInstaller.kt`, `PackageInstaller`, with user confirmation). Signed-in web users see the header button and the download card. Only builds from 2.0.2 onward update themselves in-app. Earlier ones fall back to the browser.

## 7. Google Play Internal Testing Release (Android Auto)

Android Auto only lists the app when Google Play installed it, so phones used in the car get updates from the Play Console **Internal testing** track, not GitHub.

**Automated local release** (requires service account JSON at `~/.garagedoor/play-publisher.json` or `PLAY_SERVICE_ACCOUNT_JSON`):
```bash
./scripts/release-play.sh --bump               # bumps version, tests, lints, uploads to 'internal', commits & pushes
./scripts/release-play.sh --bump --dry-run     # builds & verifies AAB locally without uploading
```

**Automated GitHub Actions release (manual trigger):**
Run **Actions → Release Android to Google Play → Run workflow** (requires repository secrets `ANDROID_GOOGLE_SERVICES_JSON`, `ANDROID_KEYSTORE_BASE64`, `ANDROID_KEYSTORE_PASSWORD`, `ANDROID_KEY_ALIAS`, `ANDROID_KEY_PASSWORD`, and `PLAY_SERVICE_ACCOUNT_JSON`).

**Manual upload fallback:**
1. Pull `main`, then bump: `./scripts/bump-android-version.sh` (Play rejects a reused `versionCode`). Commit and push the bump.
2. Verify and build:
   ```bash
   cd android
   ./gradlew :app:testReleaseUnitTest :app:lintRelease :app:bundlePlay --no-daemon
   ```
3. Upload `android/app/build/outputs/bundle/play/app-play.aab` in Play Console: **Test and release → Testing → Internal testing → Create new release**, then **Review and roll out**.
4. On the phone, update from the Play Store. If it says "Can't download", clear the Play Store cache and retry.
5. Check that Google Sign-In works and that the app is still in Android Auto's **Customise launcher** list.

Play requires `targetSdk` 36 or higher. Never install a GitHub APK over the Play version on a car phone: the app drops out of Android Auto.
