#!/usr/bin/env bash
set -euo pipefail

# Builds the Android APK, publishes it as a GitHub release (tag android-vX.Y.Z), then deploys
# /apk/latest.json (version, SHA-256, download URL) to Firebase Hosting via deploy-web.sh. Signed-in
# web users get an "Android app" button and installed apps offer the update.
# Firebase Hosting on the Spark plan refuses .apk files, hence GitHub for the APK itself.
#
# With a deploy, the script commits the version bump in android/app/build.gradle.kts and pushes main
# so the release tag points at it. --no-deploy builds and stages only (no commit, push or release).
#
# Usage:
#   ./scripts/release-android.sh [--bump [patch|minor|major|X.Y.Z]] [--debug] [--no-deploy] [--project <id>]
#
#   --bump    Run bump-android-version.sh first (default: patch).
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
DEPLOY=true
DEPLOY_ARGS=()
PROJECT_ID="rainbowgarage-v2"
BUMP=""

while [[ $# -gt 0 ]]; do
  case "$1" in
    --bump)
      BUMP="patch"; shift
      if [[ $# -gt 0 && "$1" != --* ]]; then BUMP="$1"; shift; fi ;;
    --debug) VARIANT="debug"; shift ;;
    --no-deploy) DEPLOY=false; DEPLOY_ARGS+=("--no-deploy"); shift ;;
    --project) PROJECT_ID="$2"; DEPLOY_ARGS+=("--project" "$2"); shift 2 ;;
    *) echo "Unknown argument: $1" >&2; exit 1 ;;
  esac
done

fail() { echo "ERROR: $*" >&2; exit 1; }

WORK_DIR="$(mktemp -d)"
trap 'rm -rf "$WORK_DIR"' EXIT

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
TAG="android-v${VERSION_NAME}${SUFFIX}"
SHA256="$(sha256sum "$APK_SRC" | awk '{print $1}')"
SIZE="$(wc -c < "$APK_SRC" | tr -d '[:space:]')"
BUILT_AT="$(date -u +%Y-%m-%dT%H:%M:%SZ)"

# --- APK -> GitHub release (Firebase Hosting on the Spark plan rejects .apk files) -------------
command -v gh >/dev/null || fail "GitHub CLI (gh) not found; it publishes the APK as a GitHub release."
REPO="$(cd "$ROOT_DIR" && gh repo view --json nameWithOwner -q .nameWithOwner)" || fail "gh could not resolve the GitHub repo (gh auth login?)."
DOWNLOAD_URL="https://github.com/${REPO}/releases/download/${TAG}/${APK_NAME}"

if [[ "$DEPLOY" == "true" ]]; then
  (cd "$ROOT_DIR" && gh release view "$TAG" >/dev/null 2>&1) && fail "GitHub release ${TAG} already exists. Bump the version (--bump)."

  # The release tag must point at a pushed commit that contains this version.
  if [[ -n "$(git -C "$ROOT_DIR" status --porcelain -- android/app/build.gradle.kts)" ]]; then
    echo "==> Committing the version bump..."
    git -C "$ROOT_DIR" commit -q -m "chore(android): release v${VERSION_NAME}" -- android/app/build.gradle.kts
  fi
  git -C "$ROOT_DIR" push -q origin HEAD:main
  TARGET="$(git -C "$ROOT_DIR" rev-parse HEAD)"

  echo "==> Creating GitHub release ${TAG}..."
  RELEASE_FLAGS=()
  [[ "$VARIANT" == "debug" ]] && RELEASE_FLAGS+=("--prerelease")
  cp "$APK_SRC" "${WORK_DIR}/${APK_NAME}"
  (cd "$ROOT_DIR" && gh release create "$TAG" "${WORK_DIR}/${APK_NAME}" \
      --target "$TARGET" --title "Android v${VERSION_NAME}${SUFFIX}" \
      --notes "Android app v${VERSION_NAME} (versionCode ${VERSION_CODE}, ${VARIANT}). SHA-256: ${SHA256}" \
      "${RELEASE_FLAGS[@]+"${RELEASE_FLAGS[@]}"}")

  # Make sure the asset is downloadable before pointing apps at it.
  curl -fsSLI -o /dev/null "$DOWNLOAD_URL" || fail "Release created but ${DOWNLOAD_URL} is not downloadable yet."
fi

# --- latest.json -> Firebase Hosting ----------------------------------------------------------
rm -rf "$APK_STAGE"
mkdir -p "$APK_STAGE"
cat > "${APK_STAGE}/latest.json" <<EOF
{
  "versionName": "${VERSION_NAME}",
  "versionCode": ${VERSION_CODE},
  "variant": "${VARIANT}",
  "url": "${DOWNLOAD_URL}",
  "size": ${SIZE},
  "sha256": "${SHA256}",
  "builtAtUtc": "${BUILT_AT}"
}
EOF

echo "==> Staged APK manifest:"
cat "${APK_STAGE}/latest.json"

"${ROOT_DIR}/scripts/deploy-web.sh" "${DEPLOY_ARGS[@]+"${DEPLOY_ARGS[@]}"}"
