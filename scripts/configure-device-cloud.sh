#!/usr/bin/env bash
set -euo pipefail

# Provisions Firebase device account credentials onto an ESP8266 over its
# HMAC-authenticated Local API (/api/v1/device).
#
# Usage:
#   ./scripts/configure-device-cloud.sh <host_or_ip> <local_secret> <device_email> <device_password> [api_key] [db_url]

if [[ $# -lt 4 ]]; then
  echo "Usage: $0 <host_or_ip> <local_secret> <device_email> <device_password> [api_key] [db_url]" >&2
  exit 1
fi

HOST="$1"
SECRET="$2"
EMAIL="$3"
PASSWORD="$4"
API_KEY="${5:-AIzaSyBY7QzDpwURszbXKcvht84tNpi9GthaNF0}"
DB_URL="${6:-https://rainbowgarage-v2-default-rtdb.asia-southeast1.firebasedatabase.app}"

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"

BODY="$(node -e 'console.log(JSON.stringify({
  firebaseApiKey: process.argv[1],
  firebaseDbUrl: process.argv[2],
  firebaseEmail: process.argv[3],
  firebasePassword: process.argv[4]
}))' "$API_KEY" "$DB_URL" "$EMAIL" "$PASSWORD")"

"${SCRIPT_DIR}/test-local-api.sh" "$HOST" "$SECRET" POST /api/v1/device "$BODY"
