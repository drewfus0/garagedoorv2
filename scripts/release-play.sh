#!/usr/bin/env bash
set -euo pipefail

# Builds, signs, verifies, and publishes the Android Play App Bundle (`play` build type)
# directly to Google Play Console via Gradle Play Publisher (`com.github.triplet.play`).
#
# Service account JSON lookup order (same as android/app/build.gradle.kts):
#   1. $PLAY_SERVICE_ACCOUNT_JSON (path to JSON file)
#   2. android/play-publisher.json (gitignored)
#   3. ~/.garagedoor/play-publisher.json
#
# Usage:
#   ./scripts/release-play.sh [--bump [patch|minor|major|X.Y.Z|--code-only]]
#                             [--track internal|alpha|beta|production]
#                             [--project <firebase-project-id>] [--no-rtdb]
#                             [--dry-run] [--allow-dirty]

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
ANDROID_DIR="${ROOT_DIR}/android"
GRADLE_FILE="${ANDROID_DIR}/app/build.gradle.kts"
GRADLE_REL="android/app/build.gradle.kts"
FIREBASE_TOOLS="firebase-tools@16.0.0"

BUMP=""
TRACK="internal"
PROJECT_ID="rainbowgarage-v2"
UPDATE_RTDB=true
DRY_RUN=false
ALLOW_DIRTY=false

while [[ $# -gt 0 ]]; do
  case "$1" in
    --bump)
      BUMP="patch"; shift
      if [[ $# -gt 0 && ("$1" == "--code-only" || "$1" != --*) ]]; then BUMP="$1"; shift; fi ;;
    --track) TRACK="$2"; shift 2 ;;
    --project) PROJECT_ID="$2"; shift 2 ;;
    --no-rtdb) UPDATE_RTDB=false; shift ;;
    --dry-run) DRY_RUN=true; shift ;;
    --allow-dirty) ALLOW_DIRTY=true; shift ;;
    *) echo "Unknown argument: $1" >&2; exit 1 ;;
  esac
done

fail() { echo "ERROR: $*" >&2; exit 1; }

# --- Working tree check -------------------------------------------------------------------------
DIRTY="$(git -C "$ROOT_DIR" status --porcelain -- android ":(exclude)${GRADLE_REL}")"
if [[ -n "$DIRTY" && "$ALLOW_DIRTY" != "true" ]]; then
  echo "$DIRTY" >&2
  fail "android/ has uncommitted changes. Commit them, or pass --allow-dirty."
fi

# --- Play credentials preflight -----------------------------------------------------------------
if [[ "$DRY_RUN" != "true" ]]; then
  CREDS=""
  for candidate in "${PLAY_SERVICE_ACCOUNT_JSON:-}" "${ANDROID_DIR}/play-publisher.json" "${HOME}/.garagedoor/play-publisher.json"; do
    if [[ -n "$candidate" && -f "$candidate" ]]; then
      CREDS="$candidate"
      break
    fi
  done
  [[ -n "$CREDS" ]] || fail "Google Play service account JSON not found. Place it at ~/.garagedoor/play-publisher.json or set PLAY_SERVICE_ACCOUNT_JSON."
  echo "==> Using Play credentials: ${CREDS}"
fi

# --- Optional version bump ----------------------------------------------------------------------
if [[ -n "$BUMP" ]]; then
  [[ -z "$(git -C "$ROOT_DIR" status --porcelain -- "$GRADLE_REL")" ]] \
    || fail "${GRADLE_REL} has uncommitted changes; --bump would commit them with the version."
  bash "${ROOT_DIR}/scripts/bump-android-version.sh" "$BUMP"
fi

VERSION_NAME="$(sed -nE 's/^[[:space:]]*versionName[[:space:]]*=[[:space:]]*"([^"]+)".*/\1/p' "$GRADLE_FILE" | head -n 1)"
VERSION_CODE="$(sed -nE 's/^[[:space:]]*versionCode[[:space:]]*=[[:space:]]*([0-9]+).*/\1/p' "$GRADLE_FILE" | head -n 1)"
[[ -n "$VERSION_NAME" && -n "$VERSION_CODE" ]] || fail "Could not read versionName/versionCode from ${GRADLE_FILE}"

# Prefer JDK 17/21 if default java is newer (Gradle 8.13 doesn't run on JDK 25+).
if [[ -z "${JAVA_HOME:-}" && -d "${HOME}/.jdks/temurin-17" ]]; then
  export JAVA_HOME="${HOME}/.jdks/temurin-17"
fi

# --- Verify + build (+ publish) -----------------------------------------------------------------
if [[ "$DRY_RUN" == "true" ]]; then
  echo "==> Dry run: testing, linting, and building Play AAB v${VERSION_NAME} (${VERSION_CODE})..."
  (cd "$ANDROID_DIR" && ./gradlew :app:testReleaseUnitTest :app:lintRelease :app:bundlePlay --no-daemon)
  echo "==> Built: ${ANDROID_DIR}/app/build/outputs/bundle/play/app-play.aab"
  [[ -z "$BUMP" ]] || echo "==> ${GRADLE_REL} was bumped to v${VERSION_NAME} (${VERSION_CODE}) but not committed (--dry-run)."
else
  echo "==> Testing, linting, and publishing v${VERSION_NAME} (${VERSION_CODE}) to Play track '${TRACK}'..."
  (cd "$ANDROID_DIR" && ./gradlew :app:testReleaseUnitTest :app:lintRelease :app:publishPlayBundle "-PplayTrack=${TRACK}" --no-daemon)
  if [[ "$UPDATE_RTDB" == "true" ]]; then
    echo "==> Updating /appConfig/android (versionName=${VERSION_NAME}, versionCode=${VERSION_CODE}) in '${PROJECT_ID}'..."
    if ! npx -y "$FIREBASE_TOOLS" database:update /appConfig/android \
      --data "{\"versionName\":\"${VERSION_NAME}\",\"versionCode\":${VERSION_CODE}}" \
      --project "$PROJECT_ID" --force --non-interactive; then
      echo "WARNING: Play publish succeeded, but updating /appConfig/android failed." >&2
    fi
  fi
  if [[ -n "$BUMP" ]]; then
    echo "==> Committing and pushing version bump..."
    git -C "$ROOT_DIR" commit -q -m "chore(android): release v${VERSION_NAME} (code ${VERSION_CODE}) to Play ${TRACK}" -- "$GRADLE_REL"
    git -C "$ROOT_DIR" push -q origin HEAD:main
  fi
  echo "==> Published v${VERSION_NAME} (${VERSION_CODE}) to Google Play (${TRACK})."
fi
