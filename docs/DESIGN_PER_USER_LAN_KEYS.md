# Per-user LAN keys and self-service adoption

Design doc, 2026-12-18. Living copy: <https://claude.ai/artifact/FmMWcnEMqmVVJtXuFGzAJA>. Status: phases 1 to 3 done (firmware 2.1.0-alpha.17, Android 2.0.13, rules deployed); phase 4 (remove `localSecret`) next.

## Summary

Replace the single shared `localSecret` with a LAN key per user, minted by the device, and let a device register itself for adoption so either app can finish setup.

- **Per-user LAN keys.** The device issues each user their own key after checking their access in Firebase itself. Removing a user deletes only their key, with no secret rotation. `toggle` users gain LAN control, and the LAN API enforces access levels.
- **`localSecret` retired.** A one-time setup token covers the bootstrap, and a factory-reset touch pad covers recovery.
- **Self-service adoption.** The device creates its own Firebase account and posts a pending record during an admin-opened window. A proof keyed by the sticker's setup WiFi password lets the approving admin confirm the record came from the real device. Web or Android can then approve or resume it.

Constraints: Firebase Spark plan (no Cloud Functions), LOLIN D32 PRO firmware, and the relay rule that no change may send a second toggle when the first may have landed.

## Current design and its gaps

Each device has one 64-hex `localSecret`, shared by everyone allowed to use the LAN. The table below lists how that behaves today.

| Area | Behaviour today | Gap |
| --- | --- | --- |
| Who holds the secret | Admins plus `ota_reboot` and `manage_users` read `/devices/{id}/localSecret` | `toggle` users never get LAN control; the app always uses the cloud for them |
| LAN API permissions | Any valid HMAC unlocks every endpoint, including `POST /api/v1/device` and the WiFi endpoints | An `ota_reboot` user can change the device's Firebase login or WiFi over the LAN |
| Removing a user | Clients send `rotate_secret`; the device switches to a new secret immediately | Every other user's LAN calls return 401 until the new secret syncs |
| Audit | `localToggle.from` holds the caller's IP | No user identity on LAN toggles |
| Adoption | Android only (`AddDeviceViewModel.kt`): join setup AP, read secret, send WiFi, find on LAN, create the device's Firebase account, send it over the LAN | Progress lives in screen memory; abandoning it can orphan the account; the web app cannot help |
| After adoption | The adopting phone keeps the shared secret indefinitely | Nothing rotates it at the end of enrollment (fixed in phase 1) |
| Recovery | Reflash with `BENCH_PRINT_SECRETS` to read secrets over UART | No factory-reset path in firmware (fixed in phase 1) |
| Device mapping | `/accessControl/devices/{uid}` is create-only per uid | Two uids can map to the same deviceId (fixed in phase 1) |

The web app cannot do any LAN step: it is served over HTTPS, so browsers block requests to `http://192.168.x.x` (mixed content and private network access rules).

## Goals and non-goals

**Goals**

- Revoke one user's LAN access without touching anyone else's.
- Enforce the existing access levels on the LAN API, not only in Firebase.
- Give `toggle` users LAN control and record the uid on every LAN toggle.
- Let any phone or laptop start adoption from the device's setup page, and let web or Android finish or resume it.
- Accept pending-adoption writes only from the real device, during a window an admin opened.

**Non-goals**

- New role names. The device uses the existing levels: `toggle`, `ota_reboot`, `manage_users`, and global admin.
- Instant revocation while a device is offline. That isn't possible today either.
- Per-phone keys. A key belongs to a user, so all of one user's phones share it.
- TLS on the LAN. HMAC with single-use nonces stays the integrity and replay protection.
- Any change to how toggles are sent or retried.

## Proposal A: per-user LAN keys

The device creates and stores a random 32-byte key for each user who has access. Before issuing, changing or keeping a key, it checks that user's access in `/accessControl` itself. Each key is published where only that user can read it, and every LAN request names its user.

An earlier draft had the apps keep a `lanGrants` mirror of the grants in sync. That was dropped: database rules skip validation on deletes, so they can't force the mirror to shrink when access is removed. A buggy or old client could then leave a removed user with a working key. With the device reading the source itself, a missing or stale entry can only deny access.

### Data model

| Path | Writer | Reader | Content |
| --- | --- | --- | --- |
| `/devices/{id}/lanKeyRequests/{uid}` | That user, with a grant on the device or as admin | The device (deletes it once handled) | Server timestamp |
| `/devices/{id}/lanKeys/{uid}` | The device | That uid only (admins see all of `/devices`) | 64-hex key |
| `/accessControl/users/{uid}/role` | Unchanged | Admins, managers, that user, and any device | `admin` / `member` |
| `/accessControl/users/{uid}/devices/{id}` | Unchanged | As before, plus device `{id}` | That user's grant on this device |

The device can read a user's role and that user's grant on itself, but not emails or grants on other devices.

### Device behaviour

1. Key requests arrive as events on the device's stream, which covers `/devices/{id}` since 2.1.0-alpha.17 (earlier builds polled every 30 s). For each uid, read its role and its grant on this device. The level is `admin` for an admin role, otherwise the grant.
2. If there's no access, delete any stored key, both on the device and in `lanKeys`. With access and no key, generate one, save `{uid, level, key}` to flash, publish it, and delete the request. With access and an existing key, update the stored level if it changed, and republish the key if the user asked for it.
3. Re-check every stored key at boot, whenever the stream reconnects, immediately on a `lan_recheck` command, and hourly as a safety net. A failed read keeps the current key, so a network blip doesn't lock anyone out, and is retried 30 s later.
4. A failed flash write rolls back that one entry in memory, so a key never works unless it is on flash. A factory reset deletes every key.

Up to 32 users fit; the table takes about 6 KB of RAM and a small file in LittleFS.

### Revocation

When an app lowers or removes someone's access, including demoting an admin, it sends `lan_recheck` to each affected device. The device revokes or downgrades that user's key within seconds. If the command is lost, the next stream reconnect or the hourly re-check catches it. This is the same pattern as `rotate_secret` today, and both commands are sent where both apply.

### LAN request format

The challenge and nonce flow stays as it is. Requests add one header, and the HMAC covers it:

```
X-User: <uid>
X-Nonce: <nonce>
X-Signature: HMAC-SHA256(key[uid], METHOD\nPATH\nNONCE\nUID\nBODY)
```

Including the uid in the signed message stops one user's signature being replayed under another uid. An unknown uid gets the same `401` as a bad signature.

### Level checks on the LAN API

| Endpoint | Minimum level |
| --- | --- |
| `GET /api/v1/status`, `POST /api/v1/toggle` | `toggle` |
| `POST /api/v1/ota/update` | `ota_reboot` |
| `GET/POST/DELETE /api/v1/wifi/*`, `POST /api/v1/device` | `manage_users` |

A call below the required level returns `403 insufficient_level`. During the migration, the shared `localSecret` still works: it has full access while the device is unenrolled (setup), and counts as `ota_reboot` once enrolled. That already closes the gap where any secret holder could repoint the device's Firebase login. After a LAN toggle, the device writes the caller's uid to `localToggle` alongside the IP.

### Client behaviour

- Android reads `/devices/{id}/lanKeys/{uid}`, caches it in the Keystore-backed `PrefsSecretStore`, and prefers it over the shared secret. A key the device revokes disappears from Firebase, and the cached copy is dropped too.
- When the app sees a device without a key for this user, it writes a key request once per session.
- `toggle` users get LAN control for the first time.
- A `401` on the LAN still falls back to the cloud, and so does a `403`, since the device rejected the request before acting. An unknown outcome is never retried.
- The web app has no LAN access; it only sends `lan_recheck` after access changes.

## Proposal B: retire localSecret

Once per-user keys exist, `localSecret` loses its permanent job as the LAN credential. Two smaller jobs remain, and each gets a narrower replacement.

| Job | Today | Replacement |
| --- | --- | --- |
| Setup bootstrap | The unenrolled device serves `localSecret` at `/api/v1/setup/secret` to setup-AP clients; it stays valid forever | A setup token with the same AP-only, unenrolled-only gate. It works only for the WiFi and setup endpoints and is erased when the device issues its first per-user key |
| Recovery and offline installs | Reflash with `BENCH_PRINT_SECRETS` and read over UART | A capacitive touch pad on GPIO13 (the board has no BOOT button). Hold 3 s: forget the Firebase login and keys, keep WiFi. Hold 10 s: also forget WiFi and settings. Acts on release; a hold over 30 s is ignored |

The trust anchor doesn't change. Only someone who knows the sticker's setup WiFi password, derived from `FACTORY_AP_SALT`, can join the setup network of an unenrolled device.

GPIO13 (touch channel T4) is the only touch pin that is not a strapping pin, the door sensor or on the TFT connector. Touch sensing only reports the current state, so firmware samples it every 50 ms and times the hold. An unenrolled device keeps its setup network up next to the home WiFi, so a board reset with "keep WiFi" can be adopted again.

Until Proposal A lands, Android rotates `localSecret` automatically when enrollment completes, so the secret handed out over the setup network stops working.

## Proposal C: self-registering adoption

The device creates its own Firebase account and posts a pending record, but only during a window an admin opened for that device ID. Every step after WiFi setup is a Firebase write, so web or Android can approve it or resume it.

```mermaid
sequenceDiagram
    participant S as Setup page
    participant A as Admin app
    participant F as Firebase RTDB
    participant D as Device
    A->>F: 1 open invite window
    S->>D: 2 home WiFi over setup AP
    D->>F: 3 sign up, get uid
    D->>F: 4 pending record + proof
    A->>F: 5 check proof, approve (writes mapping)
    F->>D: 6 mapping now readable; device goes live
```

The admin does steps 1 and 5; the device does 3, 4 and 6 by itself. Step 5 is where the sticker password proves the pending record came from the real device.

### Steps

1. **Admin opens a window.** In either app, the admin enters the device ID and setup WiFi password from the sticker. The password stays on the admin's device and is never written to Firebase. That writes `/adoptionInvites/{deviceId}: {expiresAtMs}`, 1 hour ahead by default (configurable), admin-only.
2. **WiFi from the setup page.** Any phone or laptop joins the setup AP through normal OS WiFi settings. The captive-portal page collects the home WiFi details. The device joins the home network.
3. **Device registers itself.** It calls the Firebase Auth REST `signUp` endpoint with an API key and database URL compiled into firmware. Both values are public config. Email/password sign-up is already enabled, because the Android app creates device accounts client-side.
4. **Device posts a pending record.** `/pendingAdoptions/{deviceId}: {uid, ip, fw, proof, status, createdAtMs}`.
5. **Admin approves.** The app checks `proof`, the admin names the device, and one multi-path update writes `accessControl/devices/{uid}`, `accessControl/deviceOwners/{deviceId}` and `deviceDirectory/{deviceId}`, and deletes the invite and the pending record.
6. **Device goes live.** The device notices it can read `/devices/{id}` and starts normal operation. Apps then request LAN keys as in Proposal A.

### Proof of the real device

```
proof = HMAC-SHA256(setupWifiPassword, "adopt\n" + deviceId + "\n" + uid)
```

The admin's app derives the expected value from the sticker password the admin typed in step 1 and compares it. The password is 16 hex characters (64 bits), so the proof can't be brute-forced offline. Without this check, anyone who knows the project's public API key could post a record for your device ID during the window. If approved, their account could write fake door state and read your command history.

### Rules

- `adoptionInvites/$deviceId`: admins write; `expiresAtMs` must be a number no more than 24 hours past `now`.
- `pendingAdoptions/$deviceId`: create only if `adoptionInvites/$deviceId` exists and hasn't expired, `newData.child('uid').val() === auth.uid`, and `createdAtMs === now`. Afterwards only the same `auth.uid` may change `status`. Admins may read and delete.
- Every field validated for type and length, with `$other: false`, as the existing rules do.
- `accessControl/deviceOwners` (added in phase 1) already refuses a second account for an owned device ID.

RTDB rules have no `numChildren()`, so a "max 4 outstanding" cap would need fixed slots and expiry. The invite window makes that unnecessary: outside a window no client can write at all.

### As built

- The device has no `status` field to update. It learns that it was approved by trying to read its own `/devices/{id}/meta` every 10 s; that read only works once the mapping exists. Pending records are create-only.
- After approval the device takes its name from `deviceDirectory/{id}` (the admin names it while approving) and starts normal cloud sync; apps then request LAN keys as in Proposal A.
- The sticker password stays in the admin app's memory. Resuming on another phone or in the web app asks for it again before the proof can be checked.
- The project's API key and database URL come from `BOOTSTRAP_FIREBASE_API_KEY`/`_DB_URL` in `secrets.h` (gitignored, like the rest of the release config).

### Resuming and cleanup

- The invite and the pending record live in Firebase, so either app can pick the flow up at any point.
- Without Cloud Functions there's no automatic expiry, so admin clients delete expired invites and pending records whenever they load.
- A device whose flash is wiped registers a new uid. Approving it replaces the old account's mapping in the same update, as phase 1's Android enrollment already does.

## Trade-offs

The gains come mostly from Proposal A; its main cost is two Firebase reads per user per check; with the stream there is no polling while nothing changes.

| Proposal | Pros | Cons |
| --- | --- | --- |
| A: per-user LAN keys | Revoking one user affects no one else; `toggle` users get LAN control; LAN API enforces levels; `localToggle` records the uid; the device checks access itself, so stale data can only deny; rotation logic in two clients goes away | More firmware (key table, stream routing, write-back); revocation waits for the device to be online (and up to an hour if a `lan_recheck` is lost); admins can read everyone's keys; legacy `true` admins get no key |
| B: retire localSecret | No long-lived shared credential; a real recovery path replaces UART reflashing | Factory reset is a physical attack surface (anyone at the board can wipe it, though not open the door); setup token is a second code path during migration |
| C: self-registering adoption | Web can adopt; any client can resume; no orphaned accounts; the device password never leaves the device; no writes outside an admin window | Firebase config compiled into firmware; device needs Auth REST sign-up code; sticker password must be typed into the app; a stale invite window is a short spoofing window that the proof check closes |

### Alternatives considered

| Alternative | Why not |
| --- | --- |
| Device verifies Firebase ID tokens locally | Tokens expire after 1 hour and need internet to refresh, which breaks offline LAN control. They are bearer tokens over plain HTTP, so a sniffed token can be replayed for up to an hour |
| Key derived as `HMAC(master, uid)` with no storage | Still needs the grant list for levels and revocation, so it saves little; random stored keys are simpler to reason about |
| Public pending writes capped at 4 fixed slots | Rules can't count children, so slots plus expiry are needed. A spammer can keep all slots full. The invite window blocks unsolicited writes instead |
| Admin creates the device account (today's flow) with Firebase tracking progress | The login must still reach the device over the LAN, which the web app can't do |
| Keep one shared secret but add per-endpoint checks | Fixes the escalation but still revokes everyone at once and still keeps `toggle` users off the LAN |
| Apps keep a `lanGrants` mirror the device reads | Rules can't force the mirror to shrink on deletes, so a buggy write could leave a removed user with LAN access; the device reading `/accessControl` can only fail closed |

## Rollout

Ship in four phases, each releasable alone; the quick wins in phase 1 don't depend on the redesign.

1. **Quick wins (done 2026-12-18).** Add the factory-reset touch pad, the `deviceOwners` rule refusing a second uid for a mapped deviceId, and an automatic `rotate_secret` when enrollment completes. Level checks on the LAN API have to wait for phase 2: a shared secret carries no identity, so the device can't tell an `ota_reboot` caller from an admin.
2. **Per-user keys alongside `localSecret` (done 2026-12-18).** Add key requests, `lanKeys`, device-side access checks, `lan_recheck`, the `X-User` header and level checks, and bump `apiVersion` to 2. The device accepts both credentials. Android prefers the user key whenever the device has issued one.
3. **Self-registering adoption (done 2026-12-19).** Add invites, pending records, the proof check, and the captive-portal WiFi page. Keep the current Android flow as a fallback until the new one has been bench-tested.
4. **Remove `localSecret`.** Once user keys are confirmed working on the bench device, drop the shared secret, its rules node, `rotate_secret`, and the rotation code in `web/src/users.ts` and `SecretRotation.kt`.

Phase 1 was verified on the bench device: OTA to 2.1.0-alpha.8, a 3 s touch-pad reset (device came back unenrolled on the home WiFi), re-enrollment from Android 2.0.8 (the old account's mapping was replaced atomically and `deviceOwners` updated), and `rotate_secret` acknowledged as `secret_rotated`. The 10 s full reset has not been bench-tested yet.

Phase 2 was verified on the bench device with firmware 2.1.0-alpha.10 and Android 2.0.9: the app requested a key and the device issued it after reading the admin role; the key read status and the WiFi list (`200`), the same key under another uid got `401`, the shared secret got `403` on the WiFi list, and a LAN toggle recorded the caller's uid in `localToggle`. 2.1.0-alpha.9 shipped with a bug (the role arrived unquoted from FirebaseClient and failed JSON parsing, so no admin got a key); 2.1.0-alpha.10 fixed it with a regression test. Revocation of a toggle-level user has not been bench-tested yet.

Phase 3 was verified on the bench device with firmware 2.1.0-alpha.16/17 and the web app: after a factory reset the device created its own account, posted a pending record while the admin's window was open, the web app verified the sticker proof, and approval brought it online under the chosen name ("Garage Door temp5"), replacing the previous account's mapping. Bugs found and fixed on the way: 2.1.0-alpha.11 to 13 took a refused (401) read as approval, because FirebaseClient reports an empty result before the error (fixed in alpha.15 with two clean probes required); admin apps overwrote the approved name with the device's old one (fixed in alpha.16 with `adoptedName`); and the web app's page was cached for an hour, so a browser kept running old code after a deploy (now `no-cache`). In 2.1.0-alpha.17 the device stream moved to `/devices/{id}`, replacing the 30 s key-request poll; cloud and LAN toggles, cooldown on rapid taps, and a restart with an old command in Firebase were re-tested.

Each phase follows the usual release path: native tests, rules tests on the emulator, `scripts/verify-all.sh`, then a signed firmware release with a version bump.

## Decisions

| Question | Decision |
| --- | --- |
| Factory-reset input | Capacitive touch pad on GPIO13 (T4). Touch sensing only reports the current state; firmware times the hold |
| What a reset clears | Hold 3 s: reset and keep WiFi. Hold 10 s or more: reset everything, including WiFi |
| Firebase sign-up quota for bench re-enrollments | Not a concern; it happens only a few times |
| Adoption window length | Configurable, default 1 hour |
| Global admins in `lanGrants` | Superseded: there is no mirror; the device reads each user's role, so admins get a key on every device they ask |
| Notify the device when grants change | Yes: apps send `lan_recheck` to each device where someone's access went down |
| When to drop `localSecret` | After user keys are confirmed working on the bench device, the only installed device |
