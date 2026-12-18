#!/usr/bin/env bash
set -euo pipefail

# Bumps the Android app version in android/app/build.gradle.kts.
# versionCode always goes up by one (Android only installs an update with a higher versionCode).
# versionName is bumped as semver, or set explicitly.
#
# Usage:
#   ./scripts/bump-android-version.sh [patch|minor|major|<X.Y.Z>]   (default: patch)
#   ./scripts/bump-android-version.sh --code-only                   (versionCode only)
#
# Commit the change afterwards so the other release machine picks it up:
#   git commit -am "chore(android): release vX.Y.Z" && git push

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
GRADLE_FILE="${ROOT_DIR}/android/app/build.gradle.kts"

fail() { echo "ERROR: $*" >&2; exit 1; }

KIND="${1:-patch}"

CODE="$(sed -nE 's/^[[:space:]]*versionCode[[:space:]]*=[[:space:]]*([0-9]+).*/\1/p' "$GRADLE_FILE" | head -n 1)"
NAME="$(sed -nE 's/^[[:space:]]*versionName[[:space:]]*=[[:space:]]*"([^"]+)".*/\1/p' "$GRADLE_FILE" | head -n 1)"
[[ -n "$CODE" && -n "$NAME" ]] || fail "Could not read versionCode/versionName from $GRADLE_FILE"

if [[ "$KIND" == "--code-only" ]]; then
  NEW_NAME="$NAME"
elif [[ "$KIND" =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]]; then
  NEW_NAME="$KIND"
else
  [[ "$NAME" =~ ^([0-9]+)\.([0-9]+)\.([0-9]+)$ ]] \
    || fail "versionName '$NAME' is not X.Y.Z; pass the new name explicitly."
  MAJ="${BASH_REMATCH[1]}" MIN="${BASH_REMATCH[2]}" PAT="${BASH_REMATCH[3]}"
  case "$KIND" in
    patch) NEW_NAME="${MAJ}.${MIN}.$((PAT + 1))" ;;
    minor) NEW_NAME="${MAJ}.$((MIN + 1)).0" ;;
    major) NEW_NAME="$((MAJ + 1)).0.0" ;;
    *) fail "Unknown bump '$KIND' (use patch, minor, major, X.Y.Z or --code-only)" ;;
  esac
fi
NEW_CODE=$((CODE + 1))

sed -i -E \
  -e "s/^([[:space:]]*versionCode[[:space:]]*=[[:space:]]*)[0-9]+/\1${NEW_CODE}/" \
  -e "s/^([[:space:]]*versionName[[:space:]]*=[[:space:]]*\")[^\"]+\"/\1${NEW_NAME}\"/" \
  "$GRADLE_FILE"

echo "Android version: ${NAME} (${CODE}) -> ${NEW_NAME} (${NEW_CODE})"
