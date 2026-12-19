#!/usr/bin/env bash
set -euo pipefail

# Provisions Firebase device account credentials onto the controller over its
# HMAC-authenticated Local API (/api/v1/device).
#
# Usage:
#   ./scripts/configure-device-cloud.sh <host_or_ip> <setup_secret> <device_email> <device_password> [api_key] [db_url]

if [[ $# -lt 4 ]]; then
  echo "Usage: $0 <host_or_ip> <setup_secret> <device_email> <device_password> [api_key] [db_url]" >&2
  exit 1
fi

HOST="$1"
SECRET="$2"
EMAIL="$3"
PASSWORD="$4"

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT_DIR="$(cd "${SCRIPT_DIR}/.." && pwd)"
WEB_ENV_FILE="${ROOT_DIR}/web/.env"

read_web_env() {
  local key="$1"
  if [[ -f "$WEB_ENV_FILE" ]]; then
    grep -E "^${key}=" "$WEB_ENV_FILE" | head -n 1 | cut -d'=' -f2- | sed -E 's/^["'\'']|["'\'']$//g'
  fi
}

API_KEY="${5:-${FIREBASE_API_KEY:-${VITE_FIREBASE_API_KEY:-$(read_web_env VITE_FIREBASE_API_KEY)}}}"
DB_URL="${6:-${FIREBASE_DB_URL:-${VITE_FIREBASE_DATABASE_URL:-$(read_web_env VITE_FIREBASE_DATABASE_URL)}}}"

if [[ -z "$API_KEY" || -z "$DB_URL" ]]; then
  echo "ERROR: Firebase API key and RTDB URL are required." >&2
  echo "Pass them as positional args [api_key] [db_url], set FIREBASE_API_KEY/FIREBASE_DB_URL, or populate web/.env." >&2
  exit 1
fi

BODY="$(node -e 'console.log(JSON.stringify({
  firebaseApiKey: process.argv[1],
  firebaseDbUrl: process.argv[2],
  firebaseEmail: process.argv[3],
  firebasePassword: process.argv[4]
}))' "$API_KEY" "$DB_URL" "$EMAIL" "$PASSWORD")"

"${SCRIPT_DIR}/test-local-api.sh" "$HOST" "$SECRET" POST /api/v1/device "$BODY"
