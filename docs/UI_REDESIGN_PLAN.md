# UI Redesign Implementation Plan (Web, Android, Android Auto)

**Target branch:** `ui-review-redesign` (baseline `bf27d12`)  
**Goal:** Unify navigation, visual language, door cards, settings, and status indicators across Web, Android, and Android Auto, while keeping the dashboard and Android Auto views simple and scannable.

---

## 1. Baseline Summary

Already completed on `ui-review-redesign` (`bf27d12`):
- Tighter door cards on Web and Android: transient "toggled by" status overlays the device ID line; OTA, Reboot, and Re-check LAN Keys are tucked behind a `Device tools` disclosure; relative timestamps with exact hover times on Web.
- Shorter, clearer Users page on Web and Android: empty Pending Requests section hides; Authorized Users moved up; Adopt a Device and Add by UID start collapsed on Web.
- Consistent sign-in and access-request copy across Web and Android.

Remaining scope covered by this plan:
1. Unified menu naming, placement, and page structure (`Doors`, `Android App`, `Account`).
2. RTDB-gated Play Store / Android app link (accepted users only).
3. Per-door **color** and **icon** synced across Web, Android, and Android Auto.
4. Simplified dashboard cards with **separate Cloud and Local statuses** (colored when active, dull/grey when inactive).
5. Unified **Door Settings** page consolidating configuration, diagnostics, and maintenance actions.
6. Clean, icon-colored **Android Auto** rows with offline awareness.

---

## 2. Design Decisions

### Navigation & Menu Structure
- **Web (top nav):**
  1. **Doors** — Main dashboard of garage door cards.
  2. **Android App** — Dedicated page describing the Android & Android Auto app, install instructions, and the Play Store / latest build link (loaded from RTDB, available only to signed-in accepted users).
  3. **Account** — Current user profile (name, email, UID with copy, role/door access summary, Request Door Access for non-admins, **Sign out**), plus **User Management** and **Adopt a Device** sections for admins/managers (with pending request badge on the `Account` tab).
- **Android (bottom navigation bar):**
  1. **Doors** — Main dashboard.
  2. **Account** — Current user profile, role/door access summary, Request Door Access, app version / update status, **Sign out**, and admin/manager links to **User Management** and **Add Device** (with pending request badge on `Account`).
- **Sign out** lives inside **Account** rather than occupying a top-level menu item.

### Door Color & Icon
- **Where color is applied:**
  - **Door icon badge** (tinted icon on a soft tinted pill/circle) + **subtle left accent border** on the door card.
  - Do **not** tint the full card background (preserves light/dark contrast and avoids clashing with OPEN/CLOSED state banners) and do **not** recolor the Toggle button.
- **Curated palette (8–10 accessible colors)** defined as named tokens (e.g. `blue`, `teal`, `green`, `amber`, `orange`, `red`, `purple`, `pink`, `slate`) with light-mode and dark-mode hex pairs so contrast stays readable in both themes and on Android Auto.
- **Curated icon set (6–8 vector icons)** shared identically between Web (inline SVG) and Android/Auto (vector drawables): e.g. `garage` (default), `car`, `home`, `warehouse`, `workshop`, `gate`, `bike`, `key`.

### Unified Semantic Status Colors
Standardize across Web and Android (light & dark):
- **Door State:**
  - `CLOSED` — Green
  - `OPEN` — Amber / Orange (warning)
  - `UNKNOWN` — Neutral grey
- **Connection / Boolean Statuses (Cloud, Local):**
  - Active / Online / Connected — Colored (e.g. Green for Cloud Online, Blue/Teal for Local LAN connected)
  - Inactive / Offline / Unavailable — Dull muted grey

### Door Settings: Dedicated Page
- Use a **dedicated Settings view** on both Android (`DeviceConfigScreen`) and Web (full view/route or wide slide-over panel), accessed from the gear icon on each door card.
- Move **OTA, Reboot, Re-check LAN Keys, Firmware version, Local IP, WiFi SSID/RSSI, and Last Ack** out of the dashboard card into Settings. Show a small badge/dot on the card's Settings gear when a firmware update is available.

---

## 3. Phased Implementation Plan

### Phase 1: RTDB Schema & Security Rules
**Files:**
- `firebase/database.rules.json`
- `firebase/tests/database.rules.test.mjs`
- `docs/API_SPEC.md`

**Changes:**
1. **Per-door UI metadata (`/devices/$deviceId/ui`):**
   - Fields:
     - `color`: string enum (`blue | teal | green | amber | orange | red | purple | pink | slate`)
     - `icon`: string enum (`garage | car | home | warehouse | workshop | gate | bike | key`)
   - `.read`: any user with access to `$deviceId` (`toggle`, `ota_reboot`, `manage_users`, or global `admin`).
   - `.write`: global `admin` or user with `ota_reboot` / `manage_users` on `$deviceId`.
   - Storing UI appearance in RTDB (instead of ESP32 NVS) syncs instantly to Web, Android, and Auto without firmware changes or requiring LAN reachability.
2. **Gated Android App config (`/appConfig/android`):**
   - Fields:
     - `playStoreUrl`: string (`https://play.google.com/...`, max 512 chars)
     - `apkUrl`: optional string (`https://github.com/.../releases/download/...apk`, max 512 chars)
     - `versionName`: optional string (max 32 chars)
     - `notes`: optional string (max 500 chars)
   - `.read`: `auth != null && (root.child('accessControl/users').child(auth.uid).val() === true || root.child('accessControl/users').child(auth.uid).hasChildren(['role']))` (accepted users only; unallowlisted users cannot read it).
   - `.write`: global `admin` only.
3. **Tests:**
   - Add emulator rule tests in `firebase/tests/database.rules.test.mjs` covering:
     - Accepted users can read `/appConfig/android`; unauthenticated and non-allowlisted users are denied; only admins can write.
     - Members can read `/devices/$id/ui`; `ota_reboot`/`manage_users`/admins can write valid `color`/`icon`; invalid enum values are rejected; `toggle`-only users cannot write.

---

### Phase 2: Unified Menu & Pages (Web & Android)

#### Web
**Files:** `web/index.html`, `web/src/main.ts`, `web/src/ui.ts`, `web/src/styles.css`, new `web/src/appConfig.ts` (or in `users.ts`)
1. Consolidate header & nav:
   - Remove the `user-email`, `Android app` button, and `Sign out` button from `.user-bar`.
   - Primary nav tabs: `Doors`, `Android App`, `Account` (with pending-requests badge when actor can manage users).
2. **Android App page (`#view-android-app`):**
   - Replace the bottom `#android-download` card on the dashboard with a dedicated view.
   - Describe the Android app + Android Auto features (LAN direct control, cloud fallback, Android Auto integration).
   - Subscribe to `/appConfig/android` after the user is authorized; display the Play Store button (and optional direct APK link/version metadata if configured) and an admin-only collapsible editor to update the Play Store URL / release notes if desired.
   - Keep the Play Store link completely absent when signed out or not allowlisted.
3. **Account page (`#view-account`):**
   - Top section: **Your Account** card — display name, email, role (`Global Admin` / `Member`), UID + Copy button, summary of door permissions, **Request Door Access** button (for non-admins, with pending request banner), and **Sign out** button.
   - Below (for admins & device managers): existing **Pending Access Requests**, **Authorized Users**, **Adopt a Device** (admin), and **Add or Grant User by UID** sections (migrated from `#view-users`).

#### Android
**Files:** `android/app/src/main/java/com/garagedoor/v2/MainActivity.kt`, `DashboardScreen.kt`, `UserManagementScreen.kt`, new `AccountScreen.kt`, `GarageViewModel.kt`
1. Add a Material 3 `NavigationBar` (bottom bar) with two tabs when signed in & authorized:
   - **Doors** (garage/home icon)
   - **Account** (person icon, with `BadgedBox` for pending access requests when `canManageUsers`)
2. Clean up `DashboardScreen` top app bar:
   - Title: `Doors` (or `Doors (LAN)` in offline LAN mode).
   - Remove top-bar `+` (Request Door), `AddCircle` (Add Device), `Group` (Users), and `Sign out` actions — they move into `Account` (keep `Sign in` action when in Offline LAN mode).
3. Create `AccountScreen.kt`:
   - Current user card: display name, email, role, UID with copy-to-clipboard button, door access summary.
   - Non-admins: **Request Door Access** button + pending request card (moved from Dashboard).
   - Admins/managers: cards/rows to open **User Management** (showing pending request count) and **Add Device** (admin only).
   - App info section: installed version (`BuildConfig.VERSION_NAME`), Play vs sideload build indicator.
   - **Sign out** button.

---

### Phase 3: Simplified Door Cards & Separate Cloud / Local Statuses

#### Shared Card Layout (Web & Android)
Each door card displays only:
1. **Left color accent stripe** (door's chosen color).
2. **Header row:**
   - **Colored door icon badge** + **Door Name** (and transient `✓ Toggled by …` overlay on the subtitle line).
   - **Settings gear button** (visible to users who can configure/maintain, or read-only diagnostics for all; shows a subtle accent dot when a firmware update is available).
3. **Door State banner:** `OPEN`, `CLOSED`, or `UNKNOWN` using the unified semantic colors.
4. **Status row (colored when active, dull/grey when inactive):**
   - **Cloud** pill:
     - Active (green): `Cloud` — device is online via cloud (answered ping or fresh heartbeat).
     - Inactive (grey): `Cloud` — offline / unreachable via cloud (plus `…` while ping is in flight).
   - **Local** pill:
     - On Android: Active (blue/teal) when `device.canUseLan` (mDNS discovered + valid LAN key); Inactive (grey) when not on local LAN / no LAN key.
     - On Web: Omit `Local` pill (Web cannot use LAN direct) or show only `Cloud` + `Last seen`. *(Recommended: show `Cloud` + `Last seen` on Web; show `Cloud` + `Local` + `Last seen` on Android.)*
   - **Last seen:** compact relative time (e.g. `2m ago`, exact timestamp on hover on Web).
5. **Last toggled:** single compact muted line (e.g. `Last toggled 14m ago by Drew via LAN`).
6. **Primary Toggle button:** full-width `Toggle Garage Door` (with cooldown state).

#### Files to Update
- **Web:** `web/src/devices.ts` (parse `ui: { color, icon }` + add `updateDeviceUi()`), `web/src/ui.ts`, `web/src/styles.css`, new `web/src/doorTheme.ts` (shared color tokens + SVG icons).
- **Android:** `GarageModels.kt` (add `DoorColor`, `DoorIcon`, `ui` fields on `CloudDeviceSnapshot` and `GarageDevice`), `FirebaseDataSource.kt` (read/write `/devices/$id/ui`), `GarageRepository.kt` (merge & cache `color`/`icon` locally in `SharedPreferences` for Offline LAN mode), `DashboardScreen.kt`, `res/drawable/ic_door_*.xml` (vector icons).
- Update Android `DevicePresence` / `DashboardScreen` so Cloud online status is evaluated independently from `device.lanEndpoint != null` (currently `lanEndpoint != null` overrides cloud presence).

---

### Phase 4: Unified Door Settings Page (Web & Android)

#### Android (`DeviceConfigScreen.kt` + `GarageViewModel.kt`)
Expand `DeviceConfigScreen` into the single Settings screen for a door:
1. **Appearance card** (cloud-synced, works even off-LAN):
   - **Color picker** (row of selectable color swatches).
   - **Icon picker** (grid/row of selectable door icons).
   - Saves directly to `/devices/$id/ui`.
2. **Device Info card** (moved off dashboard):
   - Device ID, Firmware version (with update badge if newer available), Local IP, WiFi SSID & RSSI, Last Ack.
3. **Maintenance / Actions card** (moved from dashboard `Device tools`):
   - **OTA Update** (`Update to vX.Y.Z` / `Check OTA`), **Reboot**, **Re-check LAN Keys** (gated by `canOtaReboot` / `canManageUsers`, with confirmation dialogs).
4. **Local LAN Authentication card** (existing):
   - mDNS discovery status, LAN key status (colored badge when active, grey when missing), **Refresh** button.
5. **Device Settings card** (existing, LAN-only):
   - Friendly Name, Invert Reed Sensor Polarity, Save.
6. **WiFi Networks card** (existing, LAN-only):
   - Saved networks list + delete, Scan nearby networks, Add/Save WiFi.

#### Web (new `#view-device-settings` view in `web/index.html`, `web/src/ui.ts`, `web/src/main.ts`)
Add a dedicated Settings page accessed from each door card's gear button (with a Back to Doors button):
1. **Appearance card:** Color swatch picker + Icon picker (saves to `/devices/$id/ui`, gated by `canOtaReboot` or `canManageUsers`).
2. **Device Info card:** Device ID, Firmware version, Local IP, WiFi SSID & RSSI, Last Ack, Last seen.
3. **Maintenance card:** OTA Update, Reboot, Re-check LAN Keys (moved from `Device tools`, preserving confirmation modal).
4. **Local-only Settings note:** Clear muted notice explaining that LAN keys, Friendly Name, Sensor Polarity, and WiFi networks are configured from the Android app while on home WiFi.

---

### Phase 5: Android Auto Redesign
**Files:**
- `android/app/src/main/java/com/garagedoor/v2/car/GarageCarAppService.kt`
- `android/app/src/main/res/drawable/ic_door_*.xml`

**Changes:**
1. **Row icon with door color:**
   - Build a `CarIcon` from the door's chosen vector drawable (`ic_door_*`) tinted with `CarColor.createCustom(lightArgb, darkArgb)` from `DoorColor`, set via `Row.Builder().setImage(carIcon, Row.IMAGE_TYPE_ICON)`.
2. **Clean status line:**
   - Compute online state (`device.canUseLan || device.isOnline()`).
   - Format concisely:
     - Online + toggleable: `"OPEN · Local"` or `"CLOSED · Cloud"`
     - Offline: `"Offline · Last: CLOSED"` (or `"Offline"`)
     - View-only: append `" · View only"`
3. **Simple action:**
   - Keep tap-on-row to toggle (`setOnClickListener { triggerToggle(device) }`) so every row stays uncluttered and works across all Car App Library host API levels.
   - Ensure `GarageRepository` supplies cached `color`/`icon` so Android Auto displays them immediately even before cloud sync finishes.

---

## 4. Verification Checklist

- **Firebase Rules:**
  - `cd firebase/tests && npm test` (emulator tests for `/devices/$id/ui` and `/appConfig/android`).
- **Web:**
  - `cd web && npm test` (unit tests) and `npm run build` (TypeScript + Vite build).
  - Manual check in light & dark mode at desktop and mobile widths:
    - Signed-out & non-allowlisted users cannot see or fetch the Play Store link.
    - Accepted user sees `Doors`, `Android App`, `Account`; admin sees User Management & Adopt a Device under `Account`.
    - Color & icon changes persist and reflect immediately on cards.
    - Status pills show colored when active and grey when inactive.
- **Android:**
  - `cd android && ./gradlew testDebugUnitTest assembleDebug lintDebug`
  - Verify bottom nav (`Doors`, `Account`), separate `Cloud` and `Local` status pills, Settings page (appearance + maintenance + LAN/WiFi), and Offline LAN mode caching of color/icon.
- **Android Auto:**
  - Test with Desktop Head Unit (`scripts/android-auto-dhu.sh`): verify colored door icons, clean status line (online/offline, Local/Cloud), and tap-to-toggle.

---

## 5. Open Decisions to Confirm Before Implementing

1. **APK / `latest.json` visibility:** The Android sideload self-updater currently reads public `/apk/latest.json`. Should `/appConfig/android` store only the gated **Play Store testing link** (leaving `/apk/latest.json` for self-updates), or should direct APK links also be gated behind RTDB?
2. **Web device rename:** Friendly Name is currently changed only over the ESP32 LAN API (`DeviceConfigScreen`). Is keeping device rename LAN-only (Android app on home WiFi) okay for now, or should we add a cloud-synced rename path later?
3. **Who can edit Door Color & Icon:** Proposal is `ota_reboot`, `manage_users`, and `admin` (same tier as Settings). Confirm if `toggle`-only users should stay read-only.
