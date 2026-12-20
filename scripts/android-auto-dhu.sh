#!/usr/bin/env bash
set -euo pipefail

# Launches Google's Android Auto Desktop Head Unit (DHU): a car screen on this computer, driven by a
# phone plugged in over USB. Use it to test or demo the app's Android Auto screen without a car.
#
# Before running, on the phone:
#   1. USB debugging on and allowed for this computer.
#   2. Android Auto settings -> tap Version 10x for developer mode (once), then
#      the three-dot menu -> "Start head unit server" (each time; it stops when Android Auto restarts).
# The app only shows in Android Auto when installed from Google Play (README "Google Play build").
#
# Usage:
#   ./scripts/android-auto-dhu.sh [wide|1080p|720p|6in|<config.ini>]   (default: wide)
#
# Installs the DHU into the Android SDK (extras/google/auto) on first run. Grants Android Auto
# notification access over adb if it's missing: its setup asks for it and the phone may not let you
# tap the switch while projecting.
#
# Careful: the app's toggle works the real garage door if the phone can reach the controller.

DHU_REV="02.0"
fail() { echo "ERROR: $*" >&2; exit 1; }

# --- Locate the SDK, adb and the DHU ---------------------------------------------------------------
SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
if [[ -z "$SDK" ]]; then
  for d in "${LOCALAPPDATA:-}/Android/Sdk" "$HOME/Android/Sdk" "$HOME/Library/Android/sdk"; do
    [[ -d "$d" ]] && SDK="$d" && break
  done
fi
[[ -n "$SDK" && -d "$SDK" ]] || fail "Android SDK not found; set ANDROID_HOME."

case "$(uname -s)" in
  MINGW*|MSYS*|CYGWIN*) HOST="windows-x64"; EXE=".exe" ;;
  Darwin) [[ "$(uname -m)" == "arm64" ]] && HOST="darwin-aarch64" || HOST="darwin-x64"; EXE="" ;;
  *) HOST="linux-x64"; EXE="" ;;
esac

ADB="$SDK/platform-tools/adb$EXE"
[[ -x "$ADB" ]] || fail "adb not found at $ADB (install SDK platform-tools)."
DHU_DIR="$SDK/extras/google/auto"
DHU="$DHU_DIR/desktop-head-unit$EXE"

if [[ ! -x "$DHU" ]]; then
  echo "Installing the Desktop Head Unit r$DHU_REV into $DHU_DIR ..."
  command -v unzip >/dev/null || fail "unzip is needed to install the DHU."
  tmp="$(mktemp -d)"
  trap 'rm -rf "$tmp"' EXIT
  curl -fsSL -o "$tmp/dhu.zip" "https://dl.google.com/android/repository/desktop-head-unit-${HOST}_r${DHU_REV}.zip"
  mkdir -p "$DHU_DIR"
  unzip -q -o "$tmp/dhu.zip" -d "$DHU_DIR"
  [[ -n "$EXE" ]] || chmod +x "$DHU"
fi

# --- Pick the screen config -------------------------------------------------------------------------
case "${1:-wide}" in
  wide)   CONFIG="config/default_wide.ini" ;;   # closest to a wide in-car screen like the Enyaq's
  1080p)  CONFIG="config/default_1080p.ini" ;;
  720p)   CONFIG="config/default_720p.ini" ;;
  6in)    CONFIG="config/default_6in.ini" ;;
  -h|--help) sed -n '3,21p' "$0"; exit 0 ;;
  *)      CONFIG="$1" ;;
esac
[[ -f "$DHU_DIR/$CONFIG" || -f "$CONFIG" ]] || fail "Config not found: $CONFIG"

# --- Check the phone --------------------------------------------------------------------------------
devices="$("$ADB" devices | tr -d '\r' | awk 'NR>1 && $2=="device"{print $1}')"
[[ -n "$devices" ]] || fail "No phone found by adb. Plug it in, allow USB debugging, and check 'adb devices'."
[[ "$(wc -l <<<"$devices")" -eq 1 ]] || fail "More than one device connected; set ANDROID_SERIAL to pick one."

# The head unit server listens on 5277 (0x149D). State 0A = LISTEN, 01 = ESTABLISHED.
sockets="$("$ADB" shell 'cat /proc/net/tcp /proc/net/tcp6 2>/dev/null' | tr -d '\r' | awk 'toupper($2) ~ /:149D$/ {print $4}')"
grep -q '^0A$' <<<"$sockets" ||
  fail "Head unit server isn't running. On the phone: Android Auto settings -> three-dot menu -> Start head unit server."
if grep -q '^01$' <<<"$sockets"; then
  echo "WARNING: the head unit server already has a connection (an earlier DHU window?)." >&2
  echo "         If the DHU sticks on 'Waiting for phone', close other DHU windows, force-stop Android Auto" >&2
  echo "         ($ADB shell am force-stop com.google.android.projection.gearhead), start the server again, and rerun." >&2
fi

# Android Auto's setup needs notification access; grant it if it's missing.
LISTENER='com.google.android.projection.gearhead/com.google.android.gearhead.notifications.SharedNotificationListenerManager$ListenerService'
if ! "$ADB" shell settings get secure enabled_notification_listeners | tr -d '\r' | tr ':' '\n' | grep -qxF "$LISTENER"; then
  echo "Granting Android Auto notification access ..."
  "$ADB" shell "cmd notification allow_listener '$LISTENER'"
fi

# --- Launch -----------------------------------------------------------------------------------------
"$ADB" forward tcp:5277 tcp:5277 >/dev/null
echo "Starting the Desktop Head Unit ($CONFIG). Close its window (or type 'quit' here) to stop."
echo "Keep the phone unlocked the first time in case Android Auto shows a setup prompt."
cd "$DHU_DIR"
exec "./desktop-head-unit$EXE" -c "$CONFIG"
