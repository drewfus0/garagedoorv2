# Notes for coding agents

## Git workflow
- This is a personal DIY project with a single owner; nobody else reviews or contributes.
- Commit directly to `main` and push to `origin main`. No feature branches, no pull requests.
- Keep commits small and focused with conventional prefixes (`fix(android):`, `feat:`, `docs:`, `chore:`).
- Run the relevant test suites before pushing (see README "Prerequisites" and "Quickstart").

## Workflow skills
Project runbooks live in `.agents/skills/` (not auto-loaded by every agent, so read them directly):
- `esp32-bench-workflow/SKILL.md`: firmware edits, native tests, flashing, serial capture, LAN API bench tests.
  Read `references/esp32-constraints.md` before touching `firmware/src/`. Hardware is a LOLIN D32 PRO (ESP32);
  ESP8266 support was removed in 2.1.0.
- `garage-release-checklist/SKILL.md`: full verification (`scripts/verify-all.sh`), OTA releases, web and rules deploys.

## Local toolchain gotchas
- Firebase emulators (rules tests) need JDK 25+; Gradle 8.13 (Android) only runs on JDK 17/21.
  Keep JDK 25 on `PATH` and point `JAVA_HOME` at JDK 17/21. Details in README "Prerequisites".
- `android/app/google-services.json` and `firmware/include/secrets.h` are gitignored and must never be committed.
- `pio test -e native` needs a host `gcc` (MinGW-w64 on Windows).

## Release keys and pins
- OTA images must be signed. The RSA private key lives outside the repo at `~/.garagedoor/ota_signing_private.pem`
  (or `$OTA_SIGNING_KEY`); the public half is `firmware/include/ota_signing_key.h`. Never commit the private key.
- The Android release keystore also lives in `~/.garagedoor/` (`rainbowgarage-release.jks` + `android-signing.properties`),
  copied to both release machines. Never create a second one: installed apps can't update across keys.
- Android releases bump `versionCode` every time: `scripts/release-android.sh --bump` (commits the bump, publishes
  the APK as a GitHub release; Spark-plan Hosting refuses .apk files, so only `latest.json` lives there).
- Firmware releases bump `FIRMWARE_VERSION` every time: `scripts/release-firmware.sh --bump` (refuses a version that
  isn't newer than the live one and uncommitted `firmware/` changes; commits the bump after deploying). The web
  (`web/src/semver.ts`) and Android (`FirmwareVersions.kt`) ports of `ota_compare_semver` must stay in sync with the firmware.
- `firebase-tools` is pinned to `16.0.0` everywhere (`git grep firebase-tools@`). Bump all occurrences together and
  rerun the rules tests.
- The web `@grpc/grpc-js` npm override upgrades a vulnerable dependency of Firestore, which the app doesn't use.
  Drop it once `firebase` ships a patched dependency.

## Safety-critical code
- The relay drives a real garage door. Never add retries or fallbacks that could send a second toggle
  when the first may already have reached the device (see `LocalCallResult.Error.outcomeUnknown`).
- **Installed live devices — DO NOT use for testing:**
  - `9cba9d`: installed on a real garage door. Never target it with test toggles, reboots, factory resets,
    experimental OTA updates, or LAN API tests.
- Only `syncRelayOutput()` in `firmware/src/main.cpp` may call `relay_controller_tick()`; it starts the pulse timer
  in the same call that drives the pin.
- When a change reduces someone's access, send `lan_recheck` to the affected devices so they revoke or
  downgrade that user's LAN key now; keep the web (`web/src/users.ts`) and Android (`AccessChange.kt`) logic in sync.
  There is no shared LAN secret any more: enrolled devices only accept per-user keys.
