#!/usr/bin/env bash
set -euo pipefail

# Bumps FIRMWARE_VERSION in firmware/include/version.h. Devices only install an OTA image whose version
# is newer (ota_compare_semver), so every firmware release needs a bump.
#
# Usage:
#   ./scripts/bump-firmware-version.sh [prerelease|patch|minor|major|X.Y.Z[-pre]]
#
#   (none)      prerelease if the current version has one (2.1.0-alpha.7 -> 2.1.0-alpha.8), else patch
#   prerelease  bump the last number of the prerelease tag (alpha.7 -> alpha.8, beta -> beta.1)
#   patch       2.1.3 -> 2.1.4 (drops any prerelease tag)
#   minor       2.1.3 -> 2.2.0
#   major       2.1.3 -> 3.0.0
#   X.Y.Z[-pre] explicit, e.g. 2.1.0 to finish the 2.1.0 alphas or 2.2.0-alpha.1 to start the next series

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
VERSION_H="${ROOT_DIR}/firmware/include/version.h"
# shellcheck source=lib/semver.sh
source "${ROOT_DIR}/scripts/lib/semver.sh"

fail() { echo "ERROR: $*" >&2; exit 1; }

CURRENT="$(sed -nE 's/^#define[[:space:]]+FIRMWARE_VERSION[[:space:]]+"([^"]+)".*/\1/p' "$VERSION_H" | head -n 1)"
SEMVER_RE='^([0-9]+)\.([0-9]+)\.([0-9]+)(-([0-9A-Za-z.-]+))?$'
[[ "$CURRENT" =~ $SEMVER_RE ]] || fail "FIRMWARE_VERSION '${CURRENT}' in ${VERSION_H} is not X.Y.Z[-pre]"
MAJOR="${BASH_REMATCH[1]}" MINOR="${BASH_REMATCH[2]}" PATCH="${BASH_REMATCH[3]}" PRE="${BASH_REMATCH[5]}"

KIND="${1:-auto}"
if [[ "$KIND" == "auto" ]]; then
  if [[ -n "$PRE" ]]; then KIND="prerelease"; else KIND="patch"; fi
fi

case "$KIND" in
  prerelease)
    [[ -n "$PRE" ]] || fail "${CURRENT} has no prerelease tag; use patch/minor/major or an explicit version."
    if [[ "$PRE" =~ ^(.*[.])?([0-9]+)$ ]]; then
      NEXT="${MAJOR}.${MINOR}.${PATCH}-${BASH_REMATCH[1]}$(( 10#${BASH_REMATCH[2]} + 1 ))"
    else
      NEXT="${MAJOR}.${MINOR}.${PATCH}-${PRE}.1"
    fi ;;
  patch) NEXT="${MAJOR}.${MINOR}.$(( PATCH + 1 ))" ;;
  minor) NEXT="${MAJOR}.$(( MINOR + 1 )).0" ;;
  major) NEXT="$(( MAJOR + 1 )).0.0" ;;
  *)
    [[ "$KIND" =~ $SEMVER_RE ]] || fail "Unknown bump '${KIND}' (prerelease|patch|minor|major|X.Y.Z[-pre])"
    NEXT="$KIND" ;;
esac

CMP="$(semver_compare "$NEXT" "$CURRENT")" || exit 1
[[ "$CMP" == "1" ]] || fail "${NEXT} is not newer than ${CURRENT}; devices would never install it."

sed -i -E "s/^(#define[[:space:]]+FIRMWARE_VERSION[[:space:]]+)\"[^\"]+\"/\1\"${NEXT}\"/" "$VERSION_H"
grep -q "\"${NEXT}\"" "$VERSION_H" || fail "Failed to write ${NEXT} to ${VERSION_H}"
echo "==> FIRMWARE_VERSION ${CURRENT} -> ${NEXT}"
