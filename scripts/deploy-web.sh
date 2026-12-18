#!/usr/bin/env bash
set -euo pipefail

# Builds the Web PWA, preserves live/staged /ota/ firmware artifacts and the /apk/latest.json Android
# update manifest so fresh-clone deploys never wipe them on Firebase Hosting, and deploys Hosting.
# OTA artifacts live per board under ota/<OTA_BOARD>/ (OTA_BOARD from firmware/include/version.h).
#
# Usage:
#   ./scripts/deploy-web.sh [--no-deploy] [--allow-missing-ota] [--project <project-id>]

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
WEB_DIR="${ROOT_DIR}/web"
FIREBASE_DIR="${ROOT_DIR}/firebase"
HOSTING_PUBLIC="${FIREBASE_DIR}/public"
BOARD="$(grep -E '^#define[[:space:]]+OTA_BOARD' "${ROOT_DIR}/firmware/include/version.h" | sed -E 's/.*"([^"]+)".*/\1/')"
[[ "$BOARD" =~ ^[a-z0-9_]+$ ]] || { echo "ERROR: could not read OTA_BOARD from firmware/include/version.h" >&2; exit 1; }
OTA_STAGE="${WEB_DIR}/public/ota/${BOARD}"

DEPLOY=true
ALLOW_MISSING_OTA=false
PROJECT_ID="rainbowgarage-v2"

while [[ $# -gt 0 ]]; do
  case "$1" in
    --no-deploy) DEPLOY=false; shift ;;
    --allow-missing-ota) ALLOW_MISSING_OTA=true; shift ;;
    --project) PROJECT_ID="$2"; shift 2 ;;
    *) echo "Unknown argument: $1" >&2; exit 1 ;;
  esac
done

restore_ota_from_dir() {
  local src_dir="$1"
  if [[ -f "${src_dir}/version.json" ]]; then
    local bin_path
    bin_path="$(sed -nE 's/.*"path"[[:space:]]*:[[:space:]]*"([^"]+)".*/\1/p' "${src_dir}/version.json" | head -n 1)"
    if [[ -n "$bin_path" && -f "${src_dir}/${bin_path}" ]]; then
      rm -rf "${WEB_DIR}/public/ota"
      mkdir -p "$OTA_STAGE"
      cp "${src_dir}/version.json" "${OTA_STAGE}/version.json"
      cp "${src_dir}/${bin_path}" "${OTA_STAGE}/${bin_path}"
      echo "==> Preserved local OTA artifact (${bin_path}) from ${src_dir}"
      return 0
    fi
  fi
  return 1
}

fetch_live_ota() {
  local base_url="https://${PROJECT_ID}.web.app/ota/${BOARD}"
  local tmp_dir
  tmp_dir="$(mktemp -d)"
  trap 'rm -rf "$tmp_dir"' RETURN

  echo "==> Local web/public/ota/${BOARD}/ missing; attempting to fetch live OTA manifest from ${base_url}/version.json..."
  if ! curl -fsSL "${base_url}/version.json" -o "${tmp_dir}/version.json"; then
    return 1
  fi

  local bin_path expected_sha
  bin_path="$(sed -nE 's/.*"path"[[:space:]]*:[[:space:]]*"([^"]+)".*/\1/p' "${tmp_dir}/version.json" | head -n 1)"
  expected_sha="$(sed -nE 's/.*"sha256"[[:space:]]*:[[:space:]]*"([^"]+)".*/\1/p' "${tmp_dir}/version.json" | head -n 1)"
  if [[ -z "$bin_path" || -z "$expected_sha" ]]; then
    echo "Live version.json is missing 'path' or 'sha256'" >&2
    return 1
  fi

  if ! curl -fsSL "${base_url}/${bin_path}" -o "${tmp_dir}/${bin_path}"; then
    return 1
  fi

  local actual_sha
  actual_sha="$(sha256sum "${tmp_dir}/${bin_path}" | awk '{print $1}')"
  if [[ "$actual_sha" != "$expected_sha" ]]; then
    echo "SHA-256 mismatch on fetched live OTA binary (${bin_path})" >&2
    return 1
  fi

  rm -rf "${WEB_DIR}/public/ota"
  mkdir -p "$OTA_STAGE"
  cp "${tmp_dir}/version.json" "${OTA_STAGE}/version.json"
  cp "${tmp_dir}/${bin_path}" "${OTA_STAGE}/${bin_path}"
  echo "==> Restored verified live OTA artifact (${bin_path}) into web/public/ota/${BOARD}/"
  return 0
}

if [[ ! -f "${OTA_STAGE}/version.json" ]]; then
  if ! restore_ota_from_dir "${HOSTING_PUBLIC}/ota/${BOARD}"; then
    if ! fetch_live_ota; then
      if [[ "$ALLOW_MISSING_OTA" == "true" ]]; then
        echo "WARNING: Proceeding without /ota/ artifacts (--allow-missing-ota)." >&2
      else
        echo "ERROR: web/public/ota/${BOARD}/version.json is missing and live /ota/${BOARD}/ could not be fetched." >&2
        echo "Deploying now would wipe /ota/ on Firebase Hosting." >&2
        echo "Run './scripts/release-firmware.sh --no-deploy' first, or pass '--allow-missing-ota' to override." >&2
        exit 1
      fi
    fi
  fi
fi

# --- /apk/latest.json (Android update manifest, written by scripts/release-android.sh) ----------
# The APK itself is a GitHub release asset; only the manifest lives on Hosting.
valid_apk_manifest() {
  grep -qE '"versionCode"[[:space:]]*:[[:space:]]*[0-9]+' "$1" && grep -qE '"url"[[:space:]]*:[[:space:]]*"https://' "$1"
}

stage_apk_manifest() {
  rm -rf "${WEB_DIR}/public/apk"
  mkdir -p "${WEB_DIR}/public/apk"
  cp "$1" "${WEB_DIR}/public/apk/latest.json"
}

if [[ ! -f "${WEB_DIR}/public/apk/latest.json" ]]; then
  APK_TMP="$(mktemp)"
  if [[ -f "${HOSTING_PUBLIC}/apk/latest.json" ]] && valid_apk_manifest "${HOSTING_PUBLIC}/apk/latest.json"; then
    stage_apk_manifest "${HOSTING_PUBLIC}/apk/latest.json"
    echo "==> Preserved local Android update manifest from ${HOSTING_PUBLIC}/apk"
  elif curl -fsSL "https://${PROJECT_ID}.web.app/apk/latest.json" -o "$APK_TMP" 2>/dev/null && valid_apk_manifest "$APK_TMP"; then
    stage_apk_manifest "$APK_TMP"
    echo "==> Restored live Android update manifest into web/public/apk/"
  else
    echo "NOTE: No Android release manifest; the web app will not offer an Android download." >&2
  fi
  rm -f "$APK_TMP"
fi

echo "==> Building Web PWA..."
(cd "$WEB_DIR" && npm run build)

rm -rf "$HOSTING_PUBLIC"
mkdir -p "$HOSTING_PUBLIC"
cp -a "${WEB_DIR}/dist/." "${HOSTING_PUBLIC}/"

if [[ "$DEPLOY" == "true" ]]; then
  echo "==> Deploying Firebase Hosting to project '${PROJECT_ID}'..."
  (cd "$FIREBASE_DIR" && npx -y firebase-tools@16.0.0 deploy --only hosting --project "$PROJECT_ID" --non-interactive)
else
  echo "==> Skipping Firebase Hosting deploy (--no-deploy)."
fi
