#!/usr/bin/env bash
set -euo pipefail

# Builds the Android APK, stages it with a SHA-256 manifest into web/public/apk/, and redeploys
# Firebase Hosting (via deploy-web.sh) so signed-in web users get an "Android app" download button.
#
# Usage:
#   ./scripts/release-android.sh [--debug] [--no-deploy] [--project <project-id>]
#
#   --debug   Ship the debug build (signed with this machine's ~/.android/debug.keystore) instead of
#             the release build. Use it until a release keystore is set up.
#
# Release builds need android/signing.properties or KEYSTORE_FILE / KEYSTORE_PASSWORD / KEY_ALIAS /
# KEY_PASSWORD. Whichever keystore signs the APK must have its SHA-1 registered in Firebase or Google
# Sign-In fails in the installed app. Keep using the same keystore: Android refuses to update an
# installed app with an APK signed by a different key.
#
# JAVA_HOME must point at JDK 17 or 21 (Gradle 8.13 does not run on JDK 25).

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
ANDROID_DIR="${ROOT_DIR}/android"
APK_STAGE="${ROOT_DIR}/web/public/apk"
GRADLE_FILE="${ANDROID_DIR}/app/build.gradle.kts"

VARIANT="release"
DEPLOY_ARGS=()

while [[ $# -gt 0 ]]; do
  case "$1" in
    --debug) VARIANT="debug"; shift ;;
    --no-deploy) DEPLOY_ARGS+=("--no-deploy"); shift ;;
    --project) DEPLOY_ARGS+=("--project" "$2"); shift 2 ;;
    *) echo "Unknown argument: $1" >&2; exit 1 ;;
  esac
done

fail() { echo "ERROR: $*" >&2; exit 1; }

VERSION_NAME="$(sed -nE 's/^[[:space:]]*versionName[[:space:]]*=[[:space:]]*"([^"]+)".*/\1/p' "$GRADLE_FILE" | head -n 1)"
VERSION_CODE="$(sed -nE 's/^[[:space:]]*versionCode[[:space:]]*=[[:space:]]*([0-9]+).*/\1/p' "$GRADLE_FILE" | head -n 1)"
[[ -n "$VERSION_NAME" && -n "$VERSION_CODE" ]] || fail "Could not read versionName/versionCode from $GRADLE_FILE"
[[ "$VERSION_NAME" =~ ^[A-Za-z0-9._-]+$ ]] || fail "versionName '$VERSION_NAME' is not safe to use in a file name"

[[ -f "${ANDROID_DIR}/app/google-services.json" ]] || fail "android/app/google-services.json is missing (see README)."

if [[ "$VARIANT" == "release" ]]; then
  if [[ ! -f "${ANDROID_DIR}/signing.properties" && -z "${KEYSTORE_FILE:-}" ]]; then
    fail "No release signing config (android/signing.properties or KEYSTORE_* env vars). Set one up, or pass --debug."
  fi
fi

TASK="assemble${VARIANT^}"
echo "==> Building Android ${VARIANT} APK v${VERSION_NAME} (${VERSION_CODE})..."
(cd "$ANDROID_DIR" && ./gradlew ":app:${TASK}" --no-daemon)

APK_DIR="${ANDROID_DIR}/app/build/outputs/apk/${VARIANT}"
APK_SRC="${APK_DIR}/app-${VARIANT}.apk"
if [[ ! -f "$APK_SRC" ]]; then
  [[ -f "${APK_DIR}/app-${VARIANT}-unsigned.apk" ]] && fail "Gradle produced an unsigned APK; check the release signing config."
  fail "Expected APK not found at $APK_SRC"
fi

SUFFIX=""
[[ "$VARIANT" == "debug" ]] && SUFFIX="-debug"
APK_NAME="rainbowgarage-${VERSION_NAME}${SUFFIX}.apk"
SHA256="$(sha256sum "$APK_SRC" | awk '{print $1}')"
SIZE="$(wc -c < "$APK_SRC" | tr -d '[:space:]')"
BUILT_AT="$(date -u +%Y-%m-%dT%H:%M:%SZ)"

# Keep only the current APK so old builds don't pile up on Hosting.
rm -rf "$APK_STAGE"
mkdir -p "$APK_STAGE"
cp "$APK_SRC" "${APK_STAGE}/${APK_NAME}"
cat > "${APK_STAGE}/latest.json" <<EOF
{
  "versionName": "${VERSION_NAME}",
  "versionCode": ${VERSION_CODE},
  "variant": "${VARIANT}",
  "path": "${APK_NAME}",
  "size": ${SIZE},
  "sha256": "${SHA256}",
  "builtAtUtc": "${BUILT_AT}"
}
EOF

echo "==> Staged Android APK:"
cat "${APK_STAGE}/latest.json"

"${ROOT_DIR}/scripts/deploy-web.sh" "${DEPLOY_ARGS[@]+"${DEPLOY_ARGS[@]}"}"
