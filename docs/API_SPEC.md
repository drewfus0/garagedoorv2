# API & Realtime Database Specification

## Timestamp Convention

- `*Sec`: Unix epoch seconds (used by ESP8266 NTP / uptime telemetry).
- `*Ms`: Unix epoch milliseconds (used by Firebase `ServerValue.TIMESTAMP`).

---

## Firebase Realtime Database Schema

```json
{
  "accessControl": {
    "users": {
      "<userUid>": true
    },
    "devices": {
      "<deviceUid>": "<deviceId>"
    }
  },
  "devices": {
    "<deviceId>": {
      "meta": {
        "name": "Main Garage",
        "firmwareVersion": "2.0.0",
        "ip": "192.168.1.50",
        "bootAtSec": 1730000000
      },
      "state": {
        "door": "closed",
        "updatedAtSec": 1730000123,
        "rssi": -58,
        "uptimeSec": 123
      },
      "command": {
        "id": "550e8400-e29b-41d4-a716-446655440000",
        "action": "toggle",
        "requestedAtMs": 1730000125000,
        "requestedBy": "<userUid>"
      },
      "commandAck": {
        "id": "550e8400-e29b-41d4-a716-446655440000",
        "status": "executed",
        "handledAtSec": 1730000126
      },
      "localSecret": "<64-char-hex-secret>"
    }
  }
}
```

### Security Invariants
- `/accessControl` is non-readable and non-writable by all clients (managed via Firebase Console / Admin SDK only).
- Allowlisted users (`accessControl/users/{uid} === true`) can read `/devices` and write `/devices/{deviceId}/command` where `requestedBy === auth.uid` and `requestedAtMs === now`.
- Allowlisted devices (`accessControl/devices/{uid} === $deviceId`) can read their own device subtrees and write only their own `meta`, `state`, `commandAck`, and `localSecret`.

---

## Local ESP8266 JSON REST API (`/api/v1/`)

All responses use `Content-Type: application/json`.

### HMAC-SHA256 Challenge-Response Authentication

1. Request a single-use nonce: `GET /api/v1/challenge` -> `{ "nonce": "<hex>", "expiresInSec": 15 }`
2. Compute canonical message:
   ```
   <METHOD>\n<PATH>\n<NONCE>\n<BODY>
   ```
   Where `<METHOD>` is uppercase (`GET`, `POST`, `DELETE`), `<PATH>` is the request URI path (e.g. `/api/v1/toggle`), `<NONCE>` is the issued nonce, and `<BODY>` is the exact raw HTTP request body (empty string `""` for requests without a body).
3. Compute `HMAC-SHA256(key = localSecret, message)` as lowercase hex.
4. Send headers:
   - `X-Nonce: <nonce>`
   - `X-Signature: <hex-hmac>`
5. Nonces expire after 15 seconds and are consumed immediately upon verification (4-slot ring buffer).

### Endpoints

| Method | Path | Auth | Description |
| :--- | :--- | :---: | :--- |
| `GET` | `/api/v1/info` | No | `{ deviceId, name, firmwareVersion, apiVersion, mode }` |
| `GET` | `/api/v1/challenge` | No | `{ nonce, expiresInSec }` |
| `GET` | `/api/v1/status` | HMAC | `{ doorState, uptimeSec, freeHeap, rssi, ip, firebaseConnected, sensorInverted, relayActive, cooldownRemainingMs }` |
| `POST` | `/api/v1/toggle` | HMAC | Triggers 500 ms relay pulse. Returns `200` `{ status: "triggered" }` or `429` `{ error: "cooldown", cooldownRemainingMs }`. |
| `GET` | `/api/v1/wifi/networks` | HMAC | `{ networks: [{ ssid, enabled }] }` (passwords omitted). |
| `GET` | `/api/v1/wifi/scan` | HMAC | `{ networks: [{ ssid, rssi, channel, encryption }] }` |
| `POST` | `/api/v1/wifi/networks` | HMAC | Body `{ ssid, password?, enabled? }`. Adds or updates saved WiFi network (empty password preserves existing password on update). |
| `DELETE` | `/api/v1/wifi/networks` | HMAC | Body `{ ssid }`. Deletes saved WiFi network. |
| `POST` | `/api/v1/device` | HMAC | Body `{ name?, sensorInverted?, firebaseEmail?, firebasePassword?, firebaseDbUrl?, firebaseApiKey? }`. |
| `POST` | `/api/v1/ota/update` | HMAC | Schedules verified OTA update from hardcoded manifest URL. |

### mDNS Service Advertisement

- **Service Type:** `_garagedoor._tcp` (port `80`)
- **Hostname:** `garage-<deviceId>.local`
- **TXT Records:** `id=<deviceId>`, `ver=<firmwareVersion>`, `api=1`

---

## Verified OTA Manifest (`/ota/version.json`)

Served over HTTPS from the hardcoded Firebase Hosting origin (`https://rainbowgarage-v2.web.app/ota/`):

```json
{
  "version": "2.0.0-alpha.3",
  "size": 568128,
  "sha256": "<64-char-lowercase-hex-sha256>",
  "path": "firmware.bin",
  "builtAtUtc": "2026-12-10T23:09:13Z"
}
```

- Verified via pinned Root CA (`BearSSL::X509List` in `PROGMEM`, never `setInsecure()`).
- Binary fetched with HTTP/1.0 (unchunked stream) and full 16 KB BearSSL RX buffer; exact byte count and streaming SHA-256 digest must match before `Update.end(true)` and reboot.
