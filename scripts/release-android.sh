#!/usr/bin/env bash
set -euo pipefail

# Builds the Android APK, stages it with a SHA-256 manifest into web/public/apk/, and redeploys
# Firebase Hosting (via deploy-web.sh) so signed-in web users get an "Android app" download button.
#
# Usage:
#   ./scripts/release-android.sh [--bump [patch|minor|major|X.Y.Z]] [--debug] [--no-deploy] [--project <id>]
#
#   --bump    Run bump-android-version.sh first (default: patch). Commit the result afterwards.
#   --debug   Ship the debug build (signed with this machine's ~/.android/debug.keystore) instead of
#             the release build. Use it until a release keystore is set up.
#
# Refuses to publish unless versionCode is higher than the one live on the website, because installed
# apps only offer (and Android only installs) an update with a higher versionCode.
#
# Release builds need ~/.garagedoor/android-signing.properties (scripts/create-android-keystore.sh),
# android/signing.properties, or KEYSTORE_FILE / KEYSTORE_PASSWORD / KEY_ALIAS / KEY_PASSWORD.
# Whichever keystore signs the APK must have its SHA-1 registered in Firebase or Google Sign-In fails
# in the installed app. Keep using the same keystore: Android refuses to update an installed app with
# an APK signed by a different key.
#
# JAVA_HOME must point at JDK 17 or 21 (Gradle 8.13 does not run on JDK 25).

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
ANDROID_DIR="${ROOT_DIR}/android"
APK_STAGE="${ROOT_DIR}/web/public/apk"
GRADLE_FILE="${ANDROID_DIR}/app/build.gradle.kts"

VARIANT="release"
DEPLOY_ARGS=()
PROJECT_ID="rainbowgarage-v2"
BUMP=""

while [[ $# -gt 0 ]]; do
  case "$1" in
    --bump)
      BUMP="patch"; shift
      if [[ $# -gt 0 && "$1" != --* ]]; then BUMP="$1"; shift; fi ;;
    --debug) VARIANT="debug"; shift ;;
    --no-deploy) DEPLOY_ARGS+=("--no-deploy"); shift ;;
    --project) PROJECT_ID="$2"; DEPLOY_ARGS+=("--project" "$2"); shift 2 ;;
    *) echo "Unknown argument: $1" >&2; exit 1 ;;
  esac
done

fail() { echo "ERROR: $*" >&2; exit 1; }

if [[ -n "$BUMP" ]]; then
  "${ROOT_DIR}/scripts/bump-android-version.sh" "$BUMP"
fi

VERSION_NAME="$(sed -nE 's/^[[:space:]]*versionName[[:space:]]*=[[:space:]]*"([^"]+)".*/\1/p' "$GRADLE_FILE" | head -n 1)"
VERSION_CODE="$(sed -nE 's/^[[:space:]]*versionCode[[:space:]]*=[[:space:]]*([0-9]+).*/\1/p' "$GRADLE_FILE" | head -n 1)"
[[ -n "$VERSION_NAME" && -n "$VERSION_CODE" ]] || fail "Could not read versionName/versionCode from $GRADLE_FILE"
[[ "$VERSION_NAME" =~ ^[A-Za-z0-9._-]+$ ]] || fail "versionName '$VERSION_NAME' is not safe to use in a file name"

# --- versionCode must beat the live release -------------------------------------------------
LIVE_JSON="$(curl -fsSL "https://${PROJECT_ID}.web.app/apk/latest.json" 2>/dev/null || true)"
LIVE_CODE="$(printf '%s' "$LIVE_JSON" | sed -nE 's/.*"versionCode"[[:space:]]*:[[:space:]]*([0-9]+).*/\1/p' | head -n 1)"
if [[ -n "$LIVE_CODE" ]]; then
  if (( VERSION_CODE <= LIVE_CODE )); then
    fail "versionCode ${VERSION_CODE} is not higher than the live release (${LIVE_CODE}). Run with --bump, or ./scripts/bump-android-version.sh."
  fi
  echo "==> Live release has versionCode ${LIVE_CODE}; publishing ${VERSION_CODE}."
else
  echo "==> No live APK found (first release, or offline); skipping the versionCode check."
fi

[[ -f "${ANDROID_DIR}/app/google-services.json" ]] || fail "android/app/google-services.json is missing (see README)."

if [[ "$VARIANT" == "release" ]]; then
  if [[ ! -f "${ANDROID_DIR}/signing.properties" && ! -f "${HOME}/.garagedoor/android-signing.properties" \
        && -z "${KEYSTORE_FILE:-}" ]]; then
    fail "No release signing config. Run ./scripts/create-android-keystore.sh (first machine) or copy ~/.garagedoor/ from the other machine, or pass --debug."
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

if [[ -n "$(git -C "$ROOT_DIR" status --porcelain -- android/app/build.gradle.kts)" ]]; then
  echo
  echo "Reminder: commit and push the version bump so the other machine builds from it:"
  echo "  git commit -m \"chore(android): release v${VERSION_NAME}\" -- android/app/build.gradle.kts && git push"
fi
