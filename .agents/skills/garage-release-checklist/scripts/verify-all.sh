#!/usr/bin/env bash
set -euo pipefail

# Runs cross-stack verification gates across Git hygiene, Firebase RTDB rules,
# ESP8266 firmware native tests + build, Web PWA build, and Android JUnit + lint.
#
# Usage:
#   ./.agents/skills/garage-release-checklist/scripts/verify-all.sh [--skip-firebase-emulator] [--skip-android]

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/../../../.." && pwd)"
SKIP_FIREBASE=false
SKIP_ANDROID=false

while [[ $# -gt 0 ]]; do
  case "$1" in
    --skip-firebase-emulator) SKIP_FIREBASE=true; shift ;;
    --skip-android) SKIP_ANDROID=true; shift ;;
    *) echo "Unknown argument: $1" >&2; exit 1 ;;
  esac
done

echo "==> [1/5] Checking secret & security hygiene..."
TRACKED_SECRETS="$(git -C "$ROOT_DIR" ls-files -- \
  'firmware/include/secrets.h' \
  'web/.env' \
  'android/app/google-services.json' \
  'android/local.properties' \
  'android/signing.properties' \
  '*.jks' '*.keystore' '*-adminsdk-*.json' || true)"
if [[ -n "$TRACKED_SECRETS" ]]; then
  echo "ERROR: Forbidden secret files are tracked in Git:" >&2
  echo "$TRACKED_SECRETS" >&2
  exit 1
fi

STAGED_SECRETS="$(git -C "$ROOT_DIR" diff --cached --name-only -- \
  'firmware/include/secrets.h' \
  'web/.env' \
  'android/app/google-services.json' \
  'android/local.properties' \
  'android/signing.properties' \
  '*.jks' '*.keystore' '*-adminsdk-*.json' || true)"
if [[ -n "$STAGED_SECRETS" ]]; then
  echo "ERROR: Forbidden secret files are staged in Git:" >&2
  echo "$STAGED_SECRETS" >&2
  exit 1
fi

if grep -rnE "innerHTML|outerHTML|insertAdjacentHTML" "$ROOT_DIR/web/src/"; then
  echo "ERROR: Unsafe HTML injection sink found in web/src/ (use textContent/DOM APIs only)." >&2
  exit 1
fi

if grep -rn "setInsecure(" "$ROOT_DIR/firmware/src/" | grep -vE ':[0-9]+:\s*//' ; then
  echo "ERROR: setInsecure() found in firmware/src/ (use pinned Root CAs via BearSSL::X509List)." >&2
  exit 1
fi
echo "    Hygiene OK."

echo "==> [2/5] Running Firebase RTDB security rules tests..."
if [[ "$SKIP_FIREBASE" == "true" ]]; then
  echo "    Skipped (--skip-firebase-emulator)."
else
  (cd "$ROOT_DIR/firebase/tests" && npm run test:emulators)
fi

echo "==> [3/5] Running ESP8266 native C11 unit tests and d1_mini_pro build..."
(cd "$ROOT_DIR/firmware" && pio test -e native && pio run -e d1_mini_pro)

echo "==> [4/5] Running Web PWA TypeScript check and Vite build..."
(cd "$ROOT_DIR/web" && npm run build)

echo "==> [5/5] Running Android JUnit unit tests and Lint..."
if [[ "$SKIP_ANDROID" == "true" ]]; then
  echo "    Skipped (--skip-android)."
else
  if [[ -z "${JAVA_HOME:-}" || ! -x "${JAVA_HOME}/bin/javac" ]]; then
    if [[ -x "$HOME/.jdks/temurin-17/bin/javac" ]]; then
      export JAVA_HOME="$HOME/.jdks/temurin-17"
    elif [[ -x "/usr/lib/jvm/java-17-openjdk/bin/javac" ]]; then
      export JAVA_HOME="/usr/lib/jvm/java-17-openjdk"
    else
      echo "ERROR: No JDK 17 with javac found (checked \$JAVA_HOME and ~/.jdks/temurin-17)." >&2
      exit 1
    fi
  fi
  export PATH="${JAVA_HOME}/bin:${PATH}"
  echo "    Using JAVA_HOME=${JAVA_HOME}"
  (cd "$ROOT_DIR/android" && ./gradlew :app:testDebugUnitTest :app:lintDebug --no-daemon)
fi

echo "ALL VERIFICATION GATES PASSED"
