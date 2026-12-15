#!/usr/bin/env bash
set -euo pipefail

# Builds ESP8266 firmware.bin, computes SHA-256 + exact byte size, generates version.json,
# stages files into web/public/ota/ (and web/dist/ota/), and optionally deploys Firebase Hosting.
#
# Usage:
#   ./scripts/release-firmware.sh [--no-deploy] [--project <project-id>]

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
FIRMWARE_DIR="${ROOT_DIR}/firmware"
FIREBASE_DIR="${ROOT_DIR}/firebase"
BIN_SRC="${FIRMWARE_DIR}/.pio/build/d1_mini_pro/firmware.bin"
VERSION_H="${FIRMWARE_DIR}/include/version.h"

DEPLOY=true
PROJECT_ID="rainbowgarage-v2"

while [[ $# -gt 0 ]]; do
  case "$1" in
    --no-deploy) DEPLOY=false; shift ;;
    --project) PROJECT_ID="$2"; shift 2 ;;
    *) echo "Unknown argument: $1" >&2; exit 1 ;;
  esac
done

VERSION="$(grep -E '^#define[[:space:]]+FIRMWARE_VERSION' "$VERSION_H" | sed -E 's/.*"([^"]+)".*/\1/')"
if [[ -z "$VERSION" ]]; then
  echo "Failed to extract FIRMWARE_VERSION from $VERSION_H" >&2
  exit 1
fi

echo "==> Building firmware v${VERSION} (d1_mini_pro)..."
(cd "$FIRMWARE_DIR" && pio run -e d1_mini_pro)

if [[ ! -f "$BIN_SRC" ]]; then
  echo "Expected binary not found at $BIN_SRC" >&2
  exit 1
fi

SHA256="$(sha256sum "$BIN_SRC" | awk '{print $1}')"
SIZE="$(stat -c '%s' "$BIN_SRC")"
BUILT_AT="$(date -u +%Y-%m-%dT%H:%M:%SZ)"

# Ensure web PWA dist exists before staging into firebase/public.
if [[ ! -f "${ROOT_DIR}/web/dist/index.html" && -f "${ROOT_DIR}/web/package.json" ]]; then
  echo "==> Building Web PWA before staging OTA..."
  (cd "${ROOT_DIR}/web" && npm run build)
fi

HOSTING_PUBLIC="${FIREBASE_DIR}/public"
rm -rf "$HOSTING_PUBLIC"
mkdir -p "$HOSTING_PUBLIC"
if [[ -d "${ROOT_DIR}/web/dist" ]]; then
  cp -a "${ROOT_DIR}/web/dist/." "$HOSTING_PUBLIC/"
fi

BIN_NAME="firmware-${VERSION}.bin"
for OUT_DIR in "${ROOT_DIR}/web/public/ota" "${ROOT_DIR}/web/dist/ota" "${HOSTING_PUBLIC}/ota"; do
  # Keep only the current release binary + version.json (prevents stale firmware-*.bin accumulation).
  rm -rf "$OUT_DIR"
  mkdir -p "$OUT_DIR"
  cp "$BIN_SRC" "${OUT_DIR}/${BIN_NAME}"
  cat > "${OUT_DIR}/version.json" <<EOF
{
  "version": "${VERSION}",
  "size": ${SIZE},
  "sha256": "${SHA256}",
  "path": "${BIN_NAME}",
  "builtAtUtc": "${BUILT_AT}"
}
EOF
done

echo "==> Staged OTA artifact:"
cat "${ROOT_DIR}/web/dist/ota/version.json"

if [[ "$DEPLOY" == "true" ]]; then
  echo "==> Deploying Firebase Hosting to project '${PROJECT_ID}'..."
  (cd "$FIREBASE_DIR" && npx -y firebase-tools@latest deploy --only hosting --project "$PROJECT_ID" --non-interactive)
else
  echo "==> Skipping Firebase Hosting deploy (--no-deploy)."
fi
