#!/usr/bin/env bash
set -euo pipefail

# Bench-test helper for the controller Local JSON REST API (/api/v1/*) with HMAC-SHA256.
# Usage:
#   ./scripts/test-local-api.sh <host_or_ip> <key> [method] [path] [json_body]
# <key> is either the setup secret of an unenrolled device (from GET /api/v1/setup/secret on its setup
# network), or, with LAN_UID set, that user's per-user LAN key from /devices/<id>/lanKeys/<uid>
# (LAN API v2: the uid is sent in X-User and signed). Enrolled devices only accept per-user keys.
# Examples:
#   ./scripts/test-local-api.sh 192.168.4.1 "$SETUP_SECRET" GET /api/v1/status
#   LAN_UID="$MY_UID" ./scripts/test-local-api.sh garage-a1b2c3.local "$MY_LAN_KEY" POST /api/v1/toggle '{}'

if [[ $# -lt 2 ]]; then
  echo "Usage: [LAN_UID=<uid>] $0 <host_or_ip> <key> [METHOD] [PATH] [BODY]" >&2
  exit 1
fi

HOST="$1"
SECRET="$2"
METHOD="${3:-GET}"
PATH_URI="${4:-/api/v1/status}"
BODY="${5:-}"

CHALLENGE_JSON="$(curl -fsS "http://${HOST}/api/v1/challenge")"
NONCE="$(node -e 'console.log(JSON.parse(process.argv[1]).nonce)' "$CHALLENGE_JSON")"

LAN_UID="${LAN_UID:-}"
USER_HEADER=()
if [[ -n "$LAN_UID" ]]; then
  CANONICAL="${METHOD}"$'\n'"${PATH_URI}"$'\n'"${NONCE}"$'\n'"${LAN_UID}"$'\n'"${BODY}"
  USER_HEADER=(-H "X-User: ${LAN_UID}")
else
  CANONICAL="${METHOD}"$'\n'"${PATH_URI}"$'\n'"${NONCE}"$'\n'"${BODY}"
fi
SIGNATURE="$(printf '%s' "$CANONICAL" | openssl dgst -sha256 -hmac "$SECRET" | awk '{print $NF}')"

if [[ "$METHOD" == "GET" ]]; then
  curl -i -sS -X GET \
    ${USER_HEADER[@]+"${USER_HEADER[@]}"} \
    -H "X-Nonce: ${NONCE}" \
    -H "X-Signature: ${SIGNATURE}" \
    "http://${HOST}${PATH_URI}"
else
  curl -i -sS -X "$METHOD" \
    -H "Content-Type: application/json" \
    ${USER_HEADER[@]+"${USER_HEADER[@]}"} \
    -H "X-Nonce: ${NONCE}" \
    -H "X-Signature: ${SIGNATURE}" \
    --data "$BODY" \
    "http://${HOST}${PATH_URI}"
fi
echo
