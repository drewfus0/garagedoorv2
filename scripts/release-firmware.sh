#!/usr/bin/env bash
set -euo pipefail

# Builds the ESP32 (LOLIN D32 PRO) firmware.bin, signs it with the OTA release key, computes SHA-256
# + exact byte size, generates <board>/version.json, rebuilds the Web PWA, stages everything into firebase/public/
# (keeping the Android update manifest /apk/latest.json), and optionally deploys Firebase Hosting.
#
# Usage:
#   ./scripts/release-firmware.sh [--no-deploy] [--project <project-id>]
#
# Signing key: $OTA_SIGNING_KEY, or ~/.garagedoor/ota_signing_private.pem by default.
# Devices refuse images that are not signed by the key whose public half is in
# firmware/include/ota_signing_key.h.
#
# OTA files are published per board under ota/<OTA_BOARD>/ (OTA_BOARD from version.h); devices
# fetch only their own board's channel and check the manifest's "board" field.

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
FIRMWARE_DIR="${ROOT_DIR}/firmware"
FIREBASE_DIR="${ROOT_DIR}/firebase"
PIO_ENV="lolin_d32_pro"
BIN_SRC="${FIRMWARE_DIR}/.pio/build/${PIO_ENV}/firmware.bin"
VERSION_H="${FIRMWARE_DIR}/include/version.h"
PUBKEY_H="${FIRMWARE_DIR}/include/ota_signing_key.h"
FIREBASE_TOOLS="firebase-tools@16.0.0"
SIGNING_KEY="${OTA_SIGNING_KEY:-$HOME/.garagedoor/ota_signing_private.pem}"
# shellcheck source=lib/apk-manifest.sh
source "${ROOT_DIR}/scripts/lib/apk-manifest.sh"

DEPLOY=true
PROJECT_ID="rainbowgarage-v2"

while [[ $# -gt 0 ]]; do
  case "$1" in
    --no-deploy) DEPLOY=false; shift ;;
    --project) PROJECT_ID="$2"; shift 2 ;;
    *) echo "Unknown argument: $1" >&2; exit 1 ;;
  esac
done

fail() { echo "ERROR: $*" >&2; exit 1; }

file_size() { wc -c < "$1" | tr -d '[:space:]'; }
sha256_hex() { openssl dgst -sha256 "$1" | awk '{print $NF}'; }

# Writes a uint32 as 4 little-endian bytes.
write_u32_le() {
  local n="$1" i
  for i in 0 8 16 24; do
    # shellcheck disable=SC2059
    printf "\\$(printf '%03o' $(( (n >> i) & 255 )))"
  done
}

VERSION="$(grep -E '^#define[[:space:]]+FIRMWARE_VERSION' "$VERSION_H" | sed -E 's/.*"([^"]+)".*/\1/')"
[[ -n "$VERSION" ]] || fail "Failed to extract FIRMWARE_VERSION from $VERSION_H"
BOARD="$(grep -E '^#define[[:space:]]+OTA_BOARD' "$VERSION_H" | sed -E 's/.*"([^"]+)".*/\1/')"
[[ "$BOARD" =~ ^[a-z0-9_]+$ ]] || fail "Failed to extract a valid OTA_BOARD from $VERSION_H"

# --- Bootstrap credential preflight ------------------------------------------------------------
# OTA images are publicly downloadable from Hosting, and secrets.h is compiled into them. Bootstrap
# WiFi/Firebase logins are for USB-flashing a bench board only; provision a device over LAN instead
# (scripts/configure-device-cloud.sh), which stores the login on the device, not in the image.
SECRETS_H="${FIRMWARE_DIR}/include/secrets.h"
if [[ -f "$SECRETS_H" ]]; then
  for key in BOOTSTRAP_WIFI_SSID BOOTSTRAP_WIFI_PASSWORD BOOTSTRAP_FIREBASE_EMAIL BOOTSTRAP_FIREBASE_PASSWORD; do
    if grep -qE "^#define[[:space:]]+${key}[[:space:]]+\"[^\"]+\"" "$SECRETS_H"; then
      fail "${key} is set in firmware/include/secrets.h; it would be published inside the public OTA image. Set it to \"\" (devices keep their stored login)."
    fi
  done
fi

# --- Signing key preflight -------------------------------------------------------------------
[[ -f "$SIGNING_KEY" ]] || fail "OTA signing key not found at $SIGNING_KEY (set OTA_SIGNING_KEY). Without it devices reject the update."
WORK_DIR="$(mktemp -d)"
trap 'rm -rf "$WORK_DIR"' EXIT

openssl rsa -in "$SIGNING_KEY" -pubout -out "${WORK_DIR}/derived_pub.pem" 2>/dev/null \
  || fail "Could not read the RSA private key at $SIGNING_KEY"
sed -n '/-----BEGIN PUBLIC KEY-----/,/-----END PUBLIC KEY-----/p' "$PUBKEY_H" > "${WORK_DIR}/embedded_pub.pem"
if ! diff -q <(tr -d '\r\n ' < "${WORK_DIR}/derived_pub.pem") <(tr -d '\r\n ' < "${WORK_DIR}/embedded_pub.pem") >/dev/null; then
  fail "Signing key does not match the public key in ${PUBKEY_H}; devices would reject this image."
fi

# --- Build + sign firmware -------------------------------------------------------------------
echo "==> Building firmware v${VERSION} (${PIO_ENV}, board ${BOARD})..."
(cd "$FIRMWARE_DIR" && pio run -e "$PIO_ENV")
[[ -f "$BIN_SRC" ]] || fail "Expected binary not found at $BIN_SRC"

echo "==> Signing firmware with ${SIGNING_KEY}..."
SIGNED_BIN="${WORK_DIR}/firmware-signed.bin"
openssl dgst -sha256 -sign "$SIGNING_KEY" -out "${WORK_DIR}/sig.bin" "$BIN_SRC"
openssl dgst -sha256 -verify "${WORK_DIR}/embedded_pub.pem" -signature "${WORK_DIR}/sig.bin" "$BIN_SRC" >/dev/null \
  || fail "Signature self-check failed."
SIG_LEN="$(file_size "${WORK_DIR}/sig.bin")"
[[ "$SIG_LEN" == "256" ]] || fail "Unexpected RSA signature length ${SIG_LEN} (expected 256 for RSA-2048)."
# Signed format checked by firmware/src/ota_updater.cpp: image || signature || uint32_le(signature length)
{ cat "$BIN_SRC" "${WORK_DIR}/sig.bin"; write_u32_le "$SIG_LEN"; } > "$SIGNED_BIN"

SHA256="$(sha256_hex "$SIGNED_BIN")"
SIZE="$(file_size "$SIGNED_BIN")"
BUILT_AT="$(date -u +%Y-%m-%dT%H:%M:%SZ)"

# --- Web PWA (always rebuilt so a release never ships a stale web/dist) ------------------------
# Stage /apk/latest.json first: Hosting is rebuilt from web/dist below.
preserve_apk_manifest "$ROOT_DIR" "$PROJECT_ID"
echo "==> Building Web PWA..."
(cd "${ROOT_DIR}/web" && { [[ -d node_modules ]] || npm ci; } && npm run build)

HOSTING_PUBLIC="${FIREBASE_DIR}/public"
rm -rf "$HOSTING_PUBLIC"
mkdir -p "$HOSTING_PUBLIC"
cp -a "${ROOT_DIR}/web/dist/." "$HOSTING_PUBLIC/"

BIN_NAME="firmware-${VERSION}.bin"
for OTA_ROOT in "${ROOT_DIR}/web/public/ota" "${ROOT_DIR}/web/dist/ota" "${HOSTING_PUBLIC}/ota"; do
  # Keep only the current release binary + version.json (prevents stale firmware-*.bin accumulation).
  # Wiping the whole ota/ tree also retires the old top-level ota/version.json of the ESP8266 build.
  rm -rf "$OTA_ROOT"
  OUT_DIR="${OTA_ROOT}/${BOARD}"
  mkdir -p "$OUT_DIR"
  cp "$SIGNED_BIN" "${OUT_DIR}/${BIN_NAME}"
  cat > "${OUT_DIR}/version.json" <<EOF
{
  "version": "${VERSION}",
  "board": "${BOARD}",
  "size": ${SIZE},
  "sha256": "${SHA256}",
  "path": "${BIN_NAME}",
  "signed": true,
  "builtAtUtc": "${BUILT_AT}"
}
EOF
done

echo "==> Staged signed OTA artifact:"
cat "${ROOT_DIR}/web/dist/ota/${BOARD}/version.json"

if [[ "$DEPLOY" == "true" ]]; then
  echo "==> Deploying Firebase Hosting to project '${PROJECT_ID}'..."
  (cd "$FIREBASE_DIR" && npx -y "$FIREBASE_TOOLS" deploy --only hosting --project "$PROJECT_ID" --non-interactive)
else
  echo "==> Skipping Firebase Hosting deploy (--no-deploy)."
fi
