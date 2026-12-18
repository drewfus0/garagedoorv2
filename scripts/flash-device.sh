#!/usr/bin/env bash
set -euo pipefail

# Flashes a LOLIN D32 PRO over USB and prints what the Android "Add device" flow needs:
# the device ID and its setup WiFi (GarageDoor-<id>) password. Write them on a sticker on the board.
#
# The bench D32 PRO only enters download mode with GPIO0 jumpered to GND: fit the jumper and press
# RESET before running this, then remove the jumper and press RESET afterwards.
#
# Usage:
#   ./scripts/flash-device.sh [--port COM21]      # flash, then print the setup details
#   ./scripts/flash-device.sh --mac b4:e6:2d:9c:ba:9d   # only print the details for a known MAC
#
# The setup password is HMAC-SHA256(key = FACTORY_AP_SALT, msg = deviceId), first 16 hex chars,
# matching ConfigStore::deriveApPassword(). It needs firmware/include/secrets.h (gitignored).

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
FIRMWARE_DIR="${ROOT_DIR}/firmware"
SECRETS_H="${FIRMWARE_DIR}/include/secrets.h"
PIO_ENV="lolin_d32_pro"

PORT=""
MAC=""
while [[ $# -gt 0 ]]; do
  case "$1" in
    --port) PORT="$2"; shift 2 ;;
    --mac) MAC="$2"; shift 2 ;;
    *) echo "Unknown argument: $1" >&2; exit 1 ;;
  esac
done

fail() { echo "ERROR: $*" >&2; exit 1; }

[[ -f "$SECRETS_H" ]] || fail "firmware/include/secrets.h is missing (copy secrets.h.example and set FACTORY_AP_SALT)."
SALT="$(grep -E '^#define[[:space:]]+FACTORY_AP_SALT[[:space:]]' "$SECRETS_H" | sed -E 's/^[^"]*"(.*)"[^"]*$/\1/')"
[[ -n "$SALT" ]] || fail "FACTORY_AP_SALT is empty in $SECRETS_H."

if [[ -z "$MAC" ]]; then
  UPLOAD_ARGS=(run -e "$PIO_ENV" -t upload)
  [[ -n "$PORT" ]] && UPLOAD_ARGS+=(--upload-port "$PORT")
  LOG="$(mktemp)"
  trap 'rm -f "$LOG"' EXIT
  echo "==> Flashing ${PIO_ENV} (GPIO0 jumper on, board reset into download mode)..."
  if ! (cd "$FIRMWARE_DIR" && pio "${UPLOAD_ARGS[@]}") 2>&1 | tee "$LOG"; then
    fail "Upload failed. Is GPIO0 jumpered to GND and was RESET pressed?"
  fi
  grep -q '\[SUCCESS\]' "$LOG" || fail "Upload did not report SUCCESS."
  MAC="$(grep -oiE 'MAC: *([0-9a-f]{2}:){5}[0-9a-f]{2}' "$LOG" | head -n1 | sed -E 's/^MAC: *//I')"
  [[ -n "$MAC" ]] || fail "Could not find the board's MAC in the upload output."
fi

MAC="$(echo "$MAC" | tr 'A-F' 'a-f')"
[[ "$MAC" =~ ^([0-9a-f]{2}:){5}[0-9a-f]{2}$ ]] || fail "Invalid MAC: $MAC"
# deviceId = last 3 bytes of the factory MAC (ConfigStore::deriveDefaultDeviceId).
DEVICE_ID="$(echo "$MAC" | awk -F: '{print $4 $5 $6}')"
AP_PASSWORD="$(printf '%s' "$DEVICE_ID" | openssl dgst -sha256 -hmac "$SALT" | awk '{print $NF}' | cut -c1-16)"

cat <<EOF

==> Device setup details (write these on a sticker on the board)
    Device ID:       ${DEVICE_ID}
    Setup WiFi:      GarageDoor-${DEVICE_ID}
    Setup password:  ${AP_PASSWORD}

Remove the GPIO0 jumper and press RESET. Then, in the Android app (admin), tap "Add device".
EOF
