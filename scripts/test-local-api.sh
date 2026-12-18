#!/usr/bin/env bash
set -euo pipefail

# Bench-test helper for the controller Local JSON REST API (/api/v1/*) with HMAC-SHA256.
# Usage:
#   ./scripts/test-local-api.sh <host_or_ip> <local_secret> [method] [path] [json_body]
# Examples:
#   ./scripts/test-local-api.sh 192.168.4.1 "$SECRET" GET /api/v1/status
#   ./scripts/test-local-api.sh garage-a1b2c3.local "$SECRET" POST /api/v1/toggle '{}'

if [[ $# -lt 2 ]]; then
  echo "Usage: $0 <host_or_ip> <local_secret> [METHOD] [PATH] [BODY]" >&2
  exit 1
fi

HOST="$1"
SECRET="$2"
METHOD="${3:-GET}"
PATH_URI="${4:-/api/v1/status}"
BODY="${5:-}"

CHALLENGE_JSON="$(curl -fsS "http://${HOST}/api/v1/challenge")"
NONCE="$(node -e 'console.log(JSON.parse(process.argv[1]).nonce)' "$CHALLENGE_JSON")"

CANONICAL="${METHOD}"$'\n'"${PATH_URI}"$'\n'"${NONCE}"$'\n'"${BODY}"
SIGNATURE="$(printf '%s' "$CANONICAL" | openssl dgst -sha256 -hmac "$SECRET" | awk '{print $NF}')"

if [[ "$METHOD" == "GET" ]]; then
  curl -i -sS -X GET \
    -H "X-Nonce: ${NONCE}" \
    -H "X-Signature: ${SIGNATURE}" \
    "http://${HOST}${PATH_URI}"
else
  curl -i -sS -X "$METHOD" \
    -H "Content-Type: application/json" \
    -H "X-Nonce: ${NONCE}" \
    -H "X-Signature: ${SIGNATURE}" \
    --data "$BODY" \
    "http://${HOST}${PATH_URI}"
fi
echo
