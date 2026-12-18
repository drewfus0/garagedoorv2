#!/usr/bin/env bash
set -euo pipefail

# Runs cross-stack verification gates across Git hygiene, Firebase RTDB rules,
# ESP32 firmware native tests + lolin_d32_pro build, Web PWA build, and Android JUnit + lint.
# Works in Git Bash on Windows as well as Linux/macOS.
#
# Usage:
#   ./.agents/skills/garage-release-checklist/scripts/verify-all.sh \
#     [--skip-firebase-emulator] [--skip-firmware-build] [--skip-android]
#
# JDK split (see README "Prerequisites"):
#   - Firebase emulators need JDK 25+ as `java` on PATH.
#   - Gradle 8.13 needs JDK 17 or 21 in JAVA_HOME.

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/../../../.." && pwd)"
SKIP_FIREBASE=false
SKIP_FIRMWARE_BUILD=false
SKIP_ANDROID=false

while [[ $# -gt 0 ]]; do
  case "$1" in
    --skip-firebase-emulator) SKIP_FIREBASE=true; shift ;;
    --skip-firmware-build) SKIP_FIRMWARE_BUILD=true; shift ;;
    --skip-android) SKIP_ANDROID=true; shift ;;
    *) echo "Unknown argument: $1" >&2; exit 1 ;;
  esac
done

fail() { echo "ERROR: $*" >&2; exit 1; }

# Prints the major version of the given java executable (e.g. 21, 25), or nothing.
java_major() {
  "$1" -version 2>&1 | sed -n 's/.*version "\([0-9][0-9]*\).*/\1/p' | head -n1
}

echo "==> [0/5] Checking toolchain..."
command -v node >/dev/null || fail "node not found on PATH."
command -v npm >/dev/null || fail "npm not found on PATH."
command -v pio >/dev/null || fail "pio (PlatformIO Core) not found on PATH."
command -v gcc >/dev/null || fail "gcc not found on PATH (needed by 'pio test -e native'; on Windows install MinGW-w64)."
if [[ "$SKIP_FIREBASE" != "true" ]]; then
  command -v java >/dev/null || fail "java not found on PATH (Firebase emulators need JDK 25+)."
  PATH_JAVA_MAJOR="$(java_major java)"
  [[ -n "$PATH_JAVA_MAJOR" && "$PATH_JAVA_MAJOR" -ge 25 ]] \
    || fail "Firebase emulators need JDK 25+ as 'java' on PATH (found: ${PATH_JAVA_MAJOR:-unknown}). Or pass --skip-firebase-emulator."
fi
if [[ "$SKIP_ANDROID" != "true" ]]; then
  [[ -n "${JAVA_HOME:-}" && -x "${JAVA_HOME}/bin/java" ]] \
    || fail "JAVA_HOME must point at JDK 17 or 21 for Gradle 8.13. Or pass --skip-android."
  GRADLE_JAVA_MAJOR="$(java_major "${JAVA_HOME}/bin/java")"
  [[ "$GRADLE_JAVA_MAJOR" == "17" || "$GRADLE_JAVA_MAJOR" == "21" ]] \
    || fail "JAVA_HOME is JDK ${GRADLE_JAVA_MAJOR:-unknown}; Gradle 8.13 needs JDK 17 or 21."
  [[ -n "${ANDROID_HOME:-}${ANDROID_SDK_ROOT:-}" || -f "$ROOT_DIR/android/local.properties" ]] \
    || fail "Android SDK not configured: set ANDROID_HOME or sdk.dir in android/local.properties."
  [[ -f "$ROOT_DIR/android/app/google-services.json" ]] \
    || fail "android/app/google-services.json is missing (gitignored; see README step 5)."
fi
echo "    Toolchain OK."

echo "==> [1/5] Checking secret & security hygiene..."
SECRET_PATHS=(
  'firmware/include/secrets.h'
  'web/.env'
  'android/app/google-services.json'
  'android/local.properties'
  'android/signing.properties'
  '*.jks' '*.keystore' '*-adminsdk-*.json'
)
TRACKED_SECRETS="$(git -C "$ROOT_DIR" ls-files -- "${SECRET_PATHS[@]}" || true)"
[[ -z "$TRACKED_SECRETS" ]] || fail "Forbidden secret files are tracked in Git:"$'\n'"$TRACKED_SECRETS"

STAGED_SECRETS="$(git -C "$ROOT_DIR" diff --cached --name-only -- "${SECRET_PATHS[@]}" || true)"
[[ -z "$STAGED_SECRETS" ]] || fail "Forbidden secret files are staged in Git:"$'\n'"$STAGED_SECRETS"

if grep -rnE "innerHTML|outerHTML|insertAdjacentHTML" "$ROOT_DIR/web/src/"; then
  fail "Unsafe HTML injection sink found in web/src/ (use textContent/DOM APIs only)."
fi

if grep -rn "setInsecure(" "$ROOT_DIR/firmware/src/" | grep -vE ':[0-9]+:\s*//' ; then
  fail "setInsecure() found in firmware/src/ (use the pinned Root CAs in root_certs.h via setCACert)."
fi
echo "    Hygiene OK."

echo "==> [2/5] Running Firebase RTDB security rules tests..."
if [[ "$SKIP_FIREBASE" == "true" ]]; then
  echo "    Skipped (--skip-firebase-emulator)."
else
  (cd "$ROOT_DIR/firebase/tests" && { [[ -d node_modules ]] || npm ci; } && npm run test:emulators)
fi

echo "==> [3/5] Running firmware native C11 unit tests and lolin_d32_pro build..."
(cd "$ROOT_DIR/firmware" && pio test -e native)
if [[ "$SKIP_FIRMWARE_BUILD" == "true" ]]; then
  echo "    lolin_d32_pro build skipped (--skip-firmware-build)."
else
  (cd "$ROOT_DIR/firmware" && pio run -e lolin_d32_pro)
fi

echo "==> [4/5] Running Web PWA unit tests, TypeScript check and Vite build..."
(cd "$ROOT_DIR/web" && { [[ -d node_modules ]] || npm ci; } && npm test && npm run build)

echo "==> [5/5] Running Android JUnit unit tests and Lint..."
if [[ "$SKIP_ANDROID" == "true" ]]; then
  echo "    Skipped (--skip-android)."
else
  echo "    Using JAVA_HOME=${JAVA_HOME} (JDK ${GRADLE_JAVA_MAJOR})"
  (cd "$ROOT_DIR/android" && ./gradlew :app:testDebugUnitTest :app:lintDebug --no-daemon)
fi

echo "ALL VERIFICATION GATES PASSED"
