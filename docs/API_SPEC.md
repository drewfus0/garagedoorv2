# API & Realtime Database Specification

## Timestamp Convention

- `*Sec`: Unix epoch seconds (used by the controller's NTP / uptime telemetry).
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
    },
    "deviceOwners": {
      "<deviceId>": "<deviceUid>"
    }
  },
  "deviceDirectory": {
    "<deviceId>": {
      "name": "Main Garage"
    }
  },
  "adoptionInvites": {
    "<deviceId>": { "expiresAtMs": 1730003600000, "createdBy": "<adminUid>" }
  },
  "pendingAdoptions": {
    "<deviceId>": {
      "uid": "<self-registered device uid>",
      "proof": "<64-hex HMAC of the sticker password>",
      "createdAtMs": 1730000400000,
      "ip": "192.168.1.130",
      "firmwareVersion": "2.1.0-alpha.11"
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
      "localToggle": {
        "status": "executed",
        "from": "192.168.1.42",
        "atSec": 1730000200,
        "uid": "<userUid, when a per-user LAN key was used>"
      },
      "lastToggle": {
        "atSec": 1730000200,
        "source": "lan",
        "uid": "<userUid, when known>",
        "from": "192.168.1.42"
      },
      "ping": {
        "id": "7d0f3c1e-5d0b-4f0e-9f53-2b7a8f1c0a11",
        "requestedAtMs": 1730000400000,
        "requestedBy": "<userUid>"
      },
      "pong": {
        "id": "7d0f3c1e-5d0b-4f0e-9f53-2b7a8f1c0a11",
        "atSec": 1730000401
      },
      "lanKeyRequests": {
        "<userUid>": 1730000300000
      },
      "lanKeys": {
        "<userUid>": "<64-char-hex per-user key>"
      }
    }
  }
}
```

### Security Invariants
- `/accessControl` root and `/accessControl/devices` are non-readable by all clients. Global admins may **create** a mapping `/accessControl/devices/{deviceUid}: "<6 lowercase hex device ID>"` (device enrollment) or **delete** one (retiring a device), but never repoint an existing mapping. Nobody else can write there.
- **One account per device ID:** `/accessControl/deviceOwners/{deviceId}: "<deviceUid>"` is the reverse index, readable and writable only by global admins. A mapping can only be created in the same update that makes its uid the owner, and an owner entry must always point at a uid whose mapping is that device ID. So a second account can't be mapped to an owned device ID. Re-enrolling a board swaps the owner in one update that also deletes the old account's mapping; retiring deletes the mapping and the owner together. Mappings created before this rule need their owner entry added once (console), or a duplicate could still be created for them.
- **Global Admins** (`accessControl/users/{uid} === true` or `role === "admin"`) can read all `/devices`, write any command to `/devices/{deviceId}/command`, manage all users in `/accessControl/users` (except self-deletion/self-demotion), and manage `/accessRequests`.
- **Per-Device Members** (`accessControl/users/{uid}/role === "member"`) have a hierarchical access level per device under `devices/{deviceId}`:
  - `"toggle"`: read device `meta`, `state`, `command`, `commandAck`, `localToggle`, `lastToggle`, `ping`, `pong`, write `action: "toggle"` to `/devices/{deviceId}/command`, and write `/devices/{deviceId}/ping`.
  - `"ota_reboot"`: everything in `"toggle"`, plus write `action: "ota_update" | "reboot"`.
  - `"manage_users"`: everything in `"ota_reboot"`, plus write `action: "lan_recheck"`, plus (with synchronized `/accessControl/managers/{uid}/{deviceId}: true`) read `/accessControl/users` & `/accessRequests`, onboard/edit non-admin `member` levels on managed devices, and delete handled `/accessRequests/{uid}`.
- **`/deviceDirectory`** is readable by any signed-in user on purpose: it lists device names so people can pick a door when requesting access. Rules only allow a `name` field there; nothing else about a device is exposed.
- **Manager index consistency:** a manager can only lower or remove someone's `manage_users` grant in the same update that deletes the matching `/accessControl/managers/{uid}/{deviceId}` entry, so no stale entry keeps read access to the user list. Admin writes aren't constrained this way (admins can read everything anyway), but both clients clean up the index.
- **Authenticated non-allowlisted users** can read their own `/accessControl/users/{uid}` and create/update/delete their own `/accessRequests/{uid}`.
- Allowlisted devices (`accessControl/devices/{uid} === $deviceId`) can read their own device subtrees and write only their own `meta`, `state`, `commandAck`, `localToggle`, `lastToggle`, `pong`, and `lanKeys` (plus delete `lanKeyRequests` and a leftover `localSecret`). They can also read any user's `/accessControl/users/{uid}/role` and that user's grant on themselves, to check LAN key access.
- **`localToggle`** is the latest toggle received over the LAN API (`POST /api/v1/toggle`), written by the device after the pulse: `status` (`executed` or `cooldown`), the requester's IP in `from`, `atSec`, and `uid` when the caller used a per-user LAN key (absent when an unenrolled device was toggled with its setup secret). A newer LAN toggle replaces it.
- **`lastToggle`** (firmware 2.1.0-alpha.18+) is the latest relay pulse that really happened, from either path, written by the device: `atSec`, `source` (`cloud` or `lan`), `uid` (the command's `requestedBy`, or the LAN key's owner) and, for LAN toggles, the caller's IP in `from`. Cooldown refusals and other commands never touch it, unlike `commandAck`, which every command overwrites. Apps show it as "Last toggled"; on older firmware they fall back to the newest of `commandAck` `executed` and `localToggle`.
- **`ping` / `pong`** (firmware 2.1.0-alpha.18+) confirm a device is online without the 5-minute heartbeat wait and without touching the command slot, so a ping can never replace, queue behind or delay a toggle. Any user with a grant on the device (or an admin) can write `ping` as `{id, requestedAtMs: now, requestedBy: self}` and read everyone's; the device answers with `pong` `{id, atSec}` and never moves the relay for it. It ignores duplicate ids and pings older than 30 s (e.g. replayed on reconnect), and sends at most one pong per 5 s (2.1.0-alpha.19+; a ping inside that window is answered when it ends, newest id wins). **Viewers share pings:** any new `ping` or `pong` resets every viewer's timer to 60 s plus a random 0–20 s, so whoever's timer runs out first pings for everyone and the others only listen (about one ping per minute however many people are watching). Any new `pong` after a ping, whoever sent it, means online; a ping with no new `pong` within 10 s means offline, for every viewer. A device that has never written `pong` (older firmware) is judged by the heartbeat alone. Logic: `web/src/presence.ts`, mirrored in Android's `DevicePresence.kt`.
- **`localSecret`** is retired (2.1.0-alpha.18). Older firmware published the shared LAN secret there; it can now only be deleted (by the device or an admin), and current firmware deletes any leftover copy when it connects. Only admins can read a copy that is still there.
- **`lanKeyRequests/{uid}`** can be written only by that user, only as `now`, and only with a grant on the device (or as an admin); the device reads and deletes them. **`lanKeys/{uid}`** is written only by the device (64 lowercase hex) and readable only by that uid (and admins). See "Per-User LAN Keys".

### Device Stream (firmware 2.1.0-alpha.17+)

The device keeps one SSE stream open on `/devices/{deviceId}` (earlier firmware: `/devices/{deviceId}/command`
only). Events are routed by path (`command_guard_stream_route()`):

| Path | Handling |
| :--- | :--- |
| `/` (put on every connect, or a patch) | each child below is routed the same way; a put also triggers a LAN key re-check |
| `/command` | a whole command object, checked by `command_guard_evaluate()` (duplicate id, 30 s staleness) as before |
| `/command/<field>` | ignored: commands are written whole and a partial one never runs |
| `/lanKeyRequests`, `/lanKeyRequests/<uid>` | queued for an access check (no polling) |
| `/ping` | a whole ping, checked by `command_guard_evaluate_ping()` (duplicate id, 30 s staleness); answered on `/pong` (2.1.0-alpha.18+) |
| anything else | the device's own writes echoing back; ignored |

Because every (re)connect delivers the whole node, nothing is missed while the stream is down; an old
`command` in it is rejected as stale exactly as before.

### Per-User LAN Keys (LAN API v2, firmware 2.1.0-alpha.9+)

Each user gets their own LAN key, issued by the device after it checks that user's access in
`/accessControl` itself. A stale or missing Firebase entry can only deny access, never grant it.

1. **Request.** The app writes `/devices/{deviceId}/lanKeyRequests/{uid}: <server timestamp>`. Rules allow
   this only for the user themselves, and only with a grant on that device or as a global admin.
2. **Check.** The request reaches the device as an event on its stream (see "Device Stream"); it then reads
   `/accessControl/users/{uid}/role` and `/accessControl/users/{uid}/devices/{deviceId}`. A device may
   read any user's `role` and any user's grant on *itself*, nothing else (no emails, no other devices).
   Level = `admin` if role is admin, else the grant. Legacy `true` admins have no `role`, so they get no
   key (none exist in production).
3. **Issue.** It stores `{uid, level, key}` in `/lan_keys.json` (up to 32 users), writes the key to
   `/devices/{deviceId}/lanKeys/{uid}` (readable only by that uid, and by admins through their read of
   `/devices`), and deletes the request.
4. **Re-check.** Every stored key is re-checked at boot, whenever the stream (re)connects, immediately on
   a `lan_recheck` command, and hourly as a safety net. No access any more: the key is deleted on the
   device and in RTDB. Lower or higher level: the stored level changes, the key stays. A read that fails
   keeps the current key and is retried 30 s later. Published keys the device no longer holds (e.g. after
   a factory reset) are deleted from `lanKeys` after each re-check.
5. **Revocation trigger.** Both apps send `lan_recheck` (admins and `manage_users` on that device) to
   every device where a change lowered someone's level or removed it, including admin demotion
   (`devicesNeedingLanRecheck` in `web/src/users.ts` and `AccessChange.kt`). The device acks
   `lan_rechecked`.

A factory reset (either hold) deletes every stored key.

### Self-Registering Adoption (firmware 2.1.0-alpha.11+)

A device built with the project's API key and database URL (`BOOTSTRAP_FIREBASE_API_KEY`/`_DB_URL` in
`secrets.h`) enrolls itself once an admin opens a window for it:

1. **Invite.** An admin writes `/adoptionInvites/{deviceId}: { expiresAtMs, createdBy }` (web: User
   Management > Adopt a Device; Android: Add device > "Or: adopt a device set up from its own page"). At
   most 24 h ahead; apps offer 15 min, 1 h (default), 4 h and 24 h.
2. **WiFi.** Anyone joins `GarageDoor-<id>` with the sticker password; the device's own page fills in its
   setup secret and saves the home WiFi.
3. **Register.** On the home WiFi, an unenrolled device generates an email/password login and creates the
   account with the Auth REST `signUp` call (`registered` flag in its config; `EMAIL_EXISTS` after a power
   cut means sign in instead).
4. **Pending record.** Every 30 s it tries to create `/pendingAdoptions/{deviceId}: { uid, proof,
   createdAtMs: now, ip, firmwareVersion }`. Rules allow this only while the invite is open, only as a new
   record, only with `uid === auth.uid`, and not from an account already mapped to a device.
   `proof = hex(HMAC-SHA256(setupWifiPassword, "adopt\n" + deviceId + "\n" + uid))`.
5. **Approve.** The admin's app recomputes the proof from the sticker password (kept only in that app's
   memory) and refuses to approve a mismatch. Approval is one update: `accessControl/devices/{uid}`,
   `accessControl/deviceOwners/{deviceId}` (replacing and unmapping a previous account for the same board),
   `deviceDirectory/{deviceId}: { name }`, `devices/{deviceId}/adoptedName` (same name), and the invite and
   record deleted. Reject deletes both.
6. **Live.** Every 10 s the device tries to read `/devices/{deviceId}/meta`; two successful reads in a row
   mean the admin has mapped it (a refused read, including an empty result, never counts). It takes its
   name from `adoptedName` and deletes that node, saves `adopted`, and starts normal cloud sync.
   `adoptedName` exists because admin apps copy each device's reported name into `deviceDirectory`, which
   would put the old name back before the device goes live. Admins write it; only that device deletes it.

Until adopted, the device counts as unenrolled: its setup network stays up and its setup secret keeps full
access. A login handed over by the app's own enrollment flow (`POST /api/v1/device`) counts as registered
and adopted. Admin apps delete expired invites and records older than a day when they load (no Cloud
Functions on the Spark plan).

### Access Changes (`lan_recheck`)
- When a change lowers a user's level on a device (removal, demotion from admin, or a lower grant), the web and Android user-management screens send `action: "lan_recheck"` to that device, which re-checks every LAN key now instead of at its hourly check (see "Per-User LAN Keys"). Each device card also has a "Re-check LAN Keys" button for admins and `manage_users`.
- The old `rotate_secret` command and its `secret_rotated` ack were removed with the shared secret in 2.1.0-alpha.18; the rules refuse both.
- The Android app deletes cached LAN keys for devices the user can no longer see, and every stored key on sign-out.

---

## Local Controller JSON REST API (`/api/v1/`)

All responses use `Content-Type: application/json`.

### HMAC-SHA256 Challenge-Response Authentication

1. Request a single-use nonce: `GET /api/v1/challenge` -> `{ "nonce": "<hex>", "expiresInSec": 15 }`
2. Compute canonical message:
   ```
   <METHOD>\n<PATH>\n<NONCE>\n<BODY>
   ```
   Where `<METHOD>` is uppercase (`GET`, `POST`, `DELETE`), `<PATH>` is the request URI path (e.g. `/api/v1/toggle`), `<NONCE>` is the issued nonce, and `<BODY>` is the exact raw HTTP request body (empty string `""` for requests without a body).
3. Compute `HMAC-SHA256(key = setup secret, message)` as lowercase hex (the v1 format, for an unenrolled device only; enrolled devices need a per-user key, below).
4. Send headers:
   - `X-Nonce: <nonce>`
   - `X-Signature: <hex-hmac>`
5. Nonces expire after 15 seconds and are consumed immediately upon verification.

**Per-user keys (API v2).** Add `X-User: <uid>` and sign with that user's key over
`<METHOD>\n<PATH>\n<NONCE>\n<UID>\n<BODY>`, so a signature can't be replayed under another uid. An
unknown uid gets the same `401` as a bad signature (the nonce is consumed either way). Without
`X-User`, the request is checked against the setup secret in the v1 format, and only while the device
is unenrolled.

**Access levels.** A call below the endpoint's level returns `403 insufficient_level`.

| Credential | Level |
| :--- | :--- |
| Per-user key | The user's level when the key was last checked: `toggle`, `ota_reboot`, `manage_users` or `admin` |
| Setup secret, device not enrolled (setup) | full access |
| Setup secret, device enrolled | refused (`401`) |

The setup secret is a random 64-hex value generated on first boot and replaced whenever the device is
enrolled (adoption or `POST /api/v1/device` with a login) and on a factory reset. It is never published
to Firebase. The device's own web page only knows the setup secret, so once enrolled it shows device
info only; use the apps for everything else. (Before 2.1.0-alpha.18 this was the shared `localSecret`,
published to Firebase and accepted at `ota_reboot` level after enrollment.)
6. Each nonce is bound to the IPv4 address that requested it; presenting it from another address fails without consuming it. The device holds 8 nonces, at most 2 per address. A host asking for more recycles its own oldest, so one host flooding `/api/v1/challenge` cannot evict other clients' nonces.

### Endpoints

| Method | Path | Auth | Description |
| :--- | :--- | :---: | :--- |
| `GET` | `/api/v1/info` | No | `{ deviceId, name, firmwareVersion, apiVersion, mode, enrolled }` (`enrolled`: has a Firebase login; 2.1.0-alpha.3+) |
| `GET` | `/api/v1/setup/secret` | No | `{ deviceId, localSecret }` (the setup secret; the field keeps its old name), only to a client connected through the setup network (`GarageDoor-<id>`, the request arrives on `192.168.4.1`) of a device that is not enrolled. Otherwise `403 not_in_setup`. Trust on first use: joining the setup network needs its WPA2 password. |
| `GET` | `/api/v1/challenge` | No | `{ nonce, expiresInSec }` |
| `GET` | `/api/v1/status` | HMAC `toggle` | `{ doorState, uptimeSec, freeHeap, rssi, ssid, ip, firebaseConnected, sensorInverted, relayActive, cooldownRemainingMs }` |
| `POST` | `/api/v1/toggle` | HMAC `toggle` | Triggers 300 ms relay pulse. The caller's uid (user key) goes into `localToggle.uid`. Returns `200` `{ status: "triggered" }` or `429` `{ error: "cooldown", cooldownRemainingMs }`. |
| `GET` | `/api/v1/wifi/networks` | HMAC `manage_users` | `{ networks: [{ ssid, enabled }] }` (passwords omitted). |
| `GET` | `/api/v1/wifi/scan` | HMAC `manage_users` | `{ networks: [{ ssid, rssi, channel, encryption }] }` |
| `POST` | `/api/v1/wifi/networks` | HMAC `manage_users` | Body `{ ssid, password?, enabled? }`. Adds or updates saved WiFi network (empty password preserves existing password on update). |
| `DELETE` | `/api/v1/wifi/networks` | HMAC `manage_users` | Body `{ ssid }`. Deletes saved WiFi network. |
| `POST` | `/api/v1/device` | HMAC `manage_users` | Body `{ name?, sensorInverted?, firebaseEmail?, firebasePassword?, firebaseDbUrl?, firebaseApiKey? }`. All fields are validated (types, lengths, `https://` URL) before anything changes. If saving fails, nothing changes and it returns `500 save_failed`. |
| `POST` | `/api/v1/ota/update` | HMAC `ota_reboot` | Schedules verified OTA update from hardcoded manifest URL. |

### Setup Network

- The WPA2 setup AP `GarageDoor-<deviceId>` (`192.168.4.1`, captive portal) runs in AP fallback, as before, and
  also **next to the home WiFi while the device is not enrolled** (no complete Firebase login). That lets a board
  that was reset with "keep WiFi", or whose enrollment was abandoned, be adopted again. It stops as soon as the
  device has a Firebase login.
- `enrolled` in `/api/v1/info` and the setup AP use the same test: API key, database URL, email and password all set.

### Factory Reset (touch pad, GPIO13)

| Hold | LED while holding | On release |
| :--- | :--- | :--- |
| < 3 s | normal | nothing |
| 3 to 10 s | solid | Forget the Firebase login and LAN keys, generate a new setup secret, keep WiFi, name and sensor polarity; reboot |
| 10 to 30 s | fast blink | Delete every config file (WiFi, secrets, settings); reboot to defaults |
| > 30 s | off | nothing (treated as a stuck or wet pad) |

Bench builds refill empty values from the `BOOTSTRAP_*` settings in `secrets.h` on the next boot. The old Firebase
account stays mapped until the board is enrolled again (which replaces it) or an admin retires it.

### mDNS Service Advertisement

- **Service Type:** `_garagedoor._tcp` (port `80`)
- **Hostname:** `garage-<deviceId>.local`
- **TXT Records:** `id=<deviceId>`, `ver=<firmwareVersion>`, `api=<LOCAL_API_VERSION>` (2 from 2.1.0-alpha.9: per-user keys)

---

## Verified OTA Manifest (`/ota/<board>/version.json`)

Served over HTTPS from the hardcoded Firebase Hosting origin, one channel per board (`OTA_BOARD` in
`firmware/include/version.h`), e.g. `https://rainbowgarage-v2.web.app/ota/lolin_d32_pro/`:

```json
{
  "version": "2.1.0-alpha.1",
  "board": "lolin_d32_pro",
  "size": 1178832,
  "sha256": "<64-char-lowercase-hex-sha256 of the signed file>",
  "path": "firmware-2.1.0-alpha.1.bin",
  "signed": true,
  "builtAtUtc": "2026-12-17T15:40:44Z"
}
```

- Verified via pinned Root CAs (`setCACert` with `root_certs.h`, mbedTLS; never `setInsecure()`).
- The device rejects a manifest whose `board` is not its own `OTA_BOARD`.
- Binary fetched in 16 KB HTTP Range slices (`206 Partial Content`) over a reused Keep-Alive TLS session into the inactive OTA slot; exact byte count and streaming SHA-256 digest must match.
- **Signed images:** the file is `image || RSA-2048 PKCS#1 v1.5 SHA-256 signature (256 B) || uint32_le(256)`. The firmware verifies the signature over the image with mbedTLS against the public key in `firmware/include/ota_signing_key.h` before `Update.end(true)` makes the slot bootable, and refuses an unsigned or tampered image (`signature_invalid`). `scripts/release-firmware.sh` signs with the private key from `$OTA_SIGNING_KEY` or `~/.garagedoor/ota_signing_private.pem` (never in the repo).
