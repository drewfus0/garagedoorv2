# shellcheck shell=bash
# Sourced by deploy-web.sh and release-firmware.sh. Both rebuild Firebase Hosting from web/dist, so the
# Android update manifest (/apk/latest.json, written by release-android.sh) must be staged into
# web/public/apk/ before the web build or a deploy would drop it. The APK itself is a GitHub release asset.

valid_apk_manifest() {
  grep -qE '"versionCode"[[:space:]]*:[[:space:]]*[0-9]+' "$1" && grep -qE '"url"[[:space:]]*:[[:space:]]*"https://' "$1"
}

# Usage: preserve_apk_manifest <root-dir> <firebase-project-id>
# Keeps web/public/apk/latest.json if present; otherwise restores it from firebase/public/apk or the live site.
preserve_apk_manifest() {
  local root_dir="$1" project_id="$2"
  local stage_dir="${root_dir}/web/public/apk"
  local hosting_copy="${root_dir}/firebase/public/apk/latest.json"
  local src="" tmp

  [[ -f "${stage_dir}/latest.json" ]] && return 0

  tmp="$(mktemp)"
  if [[ -f "$hosting_copy" ]] && valid_apk_manifest "$hosting_copy"; then
    src="$hosting_copy"
    echo "==> Preserved local Android update manifest from firebase/public/apk"
  elif curl -fsSL "https://${project_id}.web.app/apk/latest.json" -o "$tmp" 2>/dev/null && valid_apk_manifest "$tmp"; then
    src="$tmp"
    echo "==> Restored live Android update manifest into web/public/apk/"
  else
    echo "NOTE: No Android release manifest; the web app will not offer an Android download." >&2
  fi

  if [[ -n "$src" ]]; then
    rm -rf "$stage_dir"
    mkdir -p "$stage_dir"
    cp "$src" "${stage_dir}/latest.json"
  fi
  rm -f "$tmp"
}
