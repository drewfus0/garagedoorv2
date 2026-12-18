#!/usr/bin/env bash
set -euo pipefail

# Builds the Web PWA, preserves live/staged /ota/ firmware artifacts and the /apk/ Android download
# so fresh-clone deploys never wipe them on Firebase Hosting, and deploys Firebase Hosting.
#
# Usage:
#   ./scripts/deploy-web.sh [--no-deploy] [--allow-missing-ota] [--project <project-id>]

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
WEB_DIR="${ROOT_DIR}/web"
FIREBASE_DIR="${ROOT_DIR}/firebase"
HOSTING_PUBLIC="${FIREBASE_DIR}/public"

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
      mkdir -p "${WEB_DIR}/public/ota"
      cp "${src_dir}/version.json" "${WEB_DIR}/public/ota/version.json"
      cp "${src_dir}/${bin_path}" "${WEB_DIR}/public/ota/${bin_path}"
      echo "==> Preserved local OTA artifact (${bin_path}) from ${src_dir}"
      return 0
    fi
  fi
  return 1
}

fetch_live_ota() {
  local base_url="https://${PROJECT_ID}.web.app/ota"
  local tmp_dir
  tmp_dir="$(mktemp -d)"
  trap 'rm -rf "$tmp_dir"' RETURN

  echo "==> Local web/public/ota/ missing; attempting to fetch live OTA manifest from ${base_url}/version.json..."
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
  mkdir -p "${WEB_DIR}/public/ota"
  cp "${tmp_dir}/version.json" "${WEB_DIR}/public/ota/version.json"
  cp "${tmp_dir}/${bin_path}" "${WEB_DIR}/public/ota/${bin_path}"
  echo "==> Restored verified live OTA artifact (${bin_path}) into web/public/ota/"
  return 0
}

if [[ ! -f "${WEB_DIR}/public/ota/version.json" ]]; then
  if ! restore_ota_from_dir "${HOSTING_PUBLIC}/ota"; then
    if ! fetch_live_ota; then
      if [[ "$ALLOW_MISSING_OTA" == "true" ]]; then
        echo "WARNING: Proceeding without /ota/ artifacts (--allow-missing-ota)." >&2
      else
        echo "ERROR: web/public/ota/version.json is missing and live /ota/ could not be fetched." >&2
        echo "Deploying now would wipe /ota/ on Firebase Hosting." >&2
        echo "Run './scripts/release-firmware.sh --no-deploy' first, or pass '--allow-missing-ota' to override." >&2
        exit 1
      fi
    fi
  fi
fi

# --- /apk/ (Android download, published by scripts/release-android.sh) -----------------------
apk_manifest_path() {
  sed -nE 's/.*"path"[[:space:]]*:[[:space:]]*"([^"]+)".*/\1/p' "$1" | head -n 1
}

restore_apk_from_dir() {
  local src_dir="$1"
  [[ -f "${src_dir}/latest.json" ]] || return 1
  local apk_path
  apk_path="$(apk_manifest_path "${src_dir}/latest.json")"
  [[ -n "$apk_path" && -f "${src_dir}/${apk_path}" ]] || return 1
  rm -rf "${WEB_DIR}/public/apk"
  mkdir -p "${WEB_DIR}/public/apk"
  cp "${src_dir}/latest.json" "${src_dir}/${apk_path}" "${WEB_DIR}/public/apk/"
  echo "==> Preserved local Android APK (${apk_path}) from ${src_dir}"
}

fetch_live_apk() {
  local base_url="https://${PROJECT_ID}.web.app/apk"
  local tmp_dir
  tmp_dir="$(mktemp -d)"
  trap 'rm -rf "$tmp_dir"' RETURN

  echo "==> Local web/public/apk/ missing; attempting to fetch live APK manifest from ${base_url}/latest.json..."
  # A 404 is normal until the first Android release.
  curl -fsSL "${base_url}/latest.json" -o "${tmp_dir}/latest.json" 2>/dev/null || return 1

  local apk_path expected_sha actual_sha
  apk_path="$(apk_manifest_path "${tmp_dir}/latest.json")"
  expected_sha="$(sed -nE 's/.*"sha256"[[:space:]]*:[[:space:]]*"([0-9a-fA-F]+)".*/\1/p' "${tmp_dir}/latest.json" | head -n 1)"
  [[ "$apk_path" =~ ^[A-Za-z0-9._-]+\.apk$ && -n "$expected_sha" ]] || { echo "Live latest.json is malformed" >&2; return 1; }

  curl -fsSL "${base_url}/${apk_path}" -o "${tmp_dir}/${apk_path}" || return 1
  actual_sha="$(sha256sum "${tmp_dir}/${apk_path}" | awk '{print $1}')"
  [[ "$actual_sha" == "$expected_sha" ]] || { echo "SHA-256 mismatch on fetched live APK (${apk_path})" >&2; return 1; }

  rm -rf "${WEB_DIR}/public/apk"
  mkdir -p "${WEB_DIR}/public/apk"
  cp "${tmp_dir}/latest.json" "${tmp_dir}/${apk_path}" "${WEB_DIR}/public/apk/"
  echo "==> Restored verified live Android APK (${apk_path}) into web/public/apk/"
}

if [[ ! -f "${WEB_DIR}/public/apk/latest.json" ]]; then
  if ! restore_apk_from_dir "${HOSTING_PUBLIC}/apk" && ! fetch_live_apk; then
    echo "NOTE: No Android APK to publish; the web app will not offer an Android download." >&2
  fi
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
