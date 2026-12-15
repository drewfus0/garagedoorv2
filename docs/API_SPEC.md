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
      "<adminUid>": true,
      "<structuredAdminUid>": {
        "role": "admin",
        "email": "admin@example.com",
        "displayName": "Owner",
        "addedAtMs": 1730000000000,
        "addedBy": "<adminUid>"
      },
      "<memberUid>": {
        "role": "member",
        "email": "member@example.com",
        "displayName": "Family Member",
        "addedAtMs": 1730000000000,
        "addedBy": "<adminUid>",
        "devices": {
          "<deviceId>": "toggle"
        }
      }
    },
    "managers": {
      "<managerUid>": {
        "<deviceId>": true
      }
    },
    "devices": {
      "<deviceUid>": "<deviceId>"
    }
  },
  "deviceDirectory": {
    "<deviceId>": {
      "name": "Main Garage"
    }
  },
  "accessRequests": {
    "<requesterUid>": {
      "email": "requester@example.com",
      "displayName": "Guest",
      "requestedDeviceId": "<deviceId>",
      "requestedLevel": "toggle",
      "note": "Optional note",
      "requestedAtMs": 1730000100000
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
        "ssid": "HomeWiFi",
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
- `/accessControl` root and `/accessControl/devices` are non-readable and non-writable by all clients (device UID mappings are managed via Firebase Console / Admin SDK only).
- **Global Admins** (`accessControl/users/{uid} === true` or `role === "admin"`) can read all `/devices` (including `localSecret`), write any command to `/devices/{deviceId}/command`, manage all users in `/accessControl/users` (except self-deletion/self-demotion), and manage `/accessRequests`.
- **Per-Device Members** (`accessControl/users/{uid}/role === "member"`) have a hierarchical access level per device under `devices/{deviceId}`:
  - `"toggle"`: read device `meta`, `state`, `command`, `commandAck`, and write `action: "toggle"` to `/devices/{deviceId}/command` (cannot read `localSecret`).
  - `"ota_reboot"`: everything in `"toggle"`, plus read `localSecret` and write `action: "ota_update" | "reboot"`.
  - `"manage_users"`: everything in `"ota_reboot"`, plus (with synchronized `/accessControl/managers/{uid}/{deviceId}: true`) read `/accessControl/users` & `/accessRequests`, onboard/edit non-admin `member` levels on managed devices, and delete handled `/accessRequests/{uid}`.
- **Authenticated non-allowlisted users** can read their own `/accessControl/users/{uid}` and create/update/delete their own `/accessRequests/{uid}`.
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
| `GET` | `/api/v1/status` | HMAC | `{ doorState, uptimeSec, freeHeap, rssi, ssid, ip, firebaseConnected, sensorInverted, relayActive, cooldownRemainingMs }` |
| `POST` | `/api/v1/toggle` | HMAC | Triggers 300 ms relay pulse. Returns `200` `{ status: "triggered" }` or `429` `{ error: "cooldown", cooldownRemainingMs }`. |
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
  "version": "2.0.0-alpha.7",
  "size": 575552,
  "sha256": "<64-char-lowercase-hex-sha256>",
  "path": "firmware-2.0.0-alpha.7.bin",
  "builtAtUtc": "2026-12-11T00:34:29Z"
}
```

- Verified via pinned Root CA (`BearSSL::X509List` in `PROGMEM`, never `setInsecure()`).
- Binary fetched in 2 KB HTTP Range slices (`206 Partial Content`) over a reused Keep-Alive TLS session with a 4 KB BearSSL RX buffer; exact byte count and streaming SHA-256 digest must match before `Update.end(true)` and reboot.
