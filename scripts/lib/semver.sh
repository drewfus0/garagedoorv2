# shellcheck shell=bash
# Sourced by firmware release scripts. Compares versions with web/src/semver.ts, the port of the device's
# ota_compare_semver(), so scripts order versions exactly as devices do. Needs Node 22.18+ (runs .ts directly).

_SEMVER_WEB_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/../../web" && pwd)"

# Prints -1, 0 or 1 for <a> vs <b>; exits non-zero if Node can't run the comparison.
semver_compare() {
  local out
  out="$(cd "$_SEMVER_WEB_DIR" && node --input-type=module -e \
    'import { compareSemver } from "./src/semver.ts"; console.log(compareSemver(process.argv[1], process.argv[2]));' \
    "$1" "$2" 2>/dev/null)" || true
  if [[ "$out" != "-1" && "$out" != "0" && "$out" != "1" ]]; then
    echo "ERROR: could not compare versions with web/src/semver.ts (needs Node 22.18+ on PATH)." >&2
    return 1
  fi
  echo "$out"
}
