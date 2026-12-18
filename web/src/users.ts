import type { User } from "firebase/auth";
import { onValue, ref, serverTimestamp, set, update, type Unsubscribe } from "firebase/database";
import { db } from "./firebase";

export type UserRole = "admin" | "member";
export type DeviceAccessLevel = "none" | "toggle" | "ota_reboot" | "manage_users";

export const DEVICE_ACCESS_LEVELS: ReadonlyArray<{ value: DeviceAccessLevel; label: string }> = [
  { value: "none", label: "No access" },
  { value: "toggle", label: "Toggle door" },
  { value: "ota_reboot", label: "OTA / Reboot (+ Toggle)" },
  { value: "manage_users", label: "Manage users (+ OTA / Toggle)" },
];

export interface UserAccessRecord {
  uid: string;
  role: UserRole;
  isLegacyBooleanAdmin: boolean;
  email: string;
  displayName: string;
  addedAtMs?: number;
  addedBy?: string;
  devices: Record<string, Exclude<DeviceAccessLevel, "none">>;
}

export interface DeviceDirectoryEntry {
  id: string;
  name: string;
}

export interface AccessRequestRecord {
  uid: string;
  email: string;
  displayName: string;
  requestedDeviceId?: string;
  requestedLevel?: Exclude<DeviceAccessLevel, "none">;
  note?: string;
  requestedAtMs?: number;
}

export interface CurrentUserAccess {
  uid: string;
  isAdmin: boolean;
  devices: Record<string, Exclude<DeviceAccessLevel, "none">>;
  record: UserAccessRecord;
}

export function canToggleLevel(level: DeviceAccessLevel | undefined): boolean {
  return level === "toggle" || level === "ota_reboot" || level === "manage_users";
}

export function canOtaRebootLevel(level: DeviceAccessLevel | undefined): boolean {
  return level === "ota_reboot" || level === "manage_users";
}

export function canManageUsersLevel(level: DeviceAccessLevel | undefined): boolean {
  return level === "manage_users";
}

/**
 * Devices whose localSecret this user can read (admins: every device; members: ota_reboot or
 * manage_users grants). Mirrors the `localSecret` read rule in database.rules.json.
 */
export function secretHolderDeviceIds(
  user: Pick<UserAccessRecord, "role" | "devices"> | null,
  allDeviceIds: Iterable<string>
): Set<string> {
  if (!user) return new Set();
  if (user.role === "admin") return new Set(allDeviceIds);
  return new Set(
    Object.entries(user.devices)
      .filter(([, level]) => canOtaRebootLevel(level))
      .map(([deviceId]) => deviceId)
  );
}

/**
 * Devices whose localSecret must be rotated after an access change: the user could read the
 * secret before and can't any more, so their copy has to stop working.
 */
export function devicesNeedingSecretRotation(
  before: Pick<UserAccessRecord, "role" | "devices"> | null,
  after: Pick<UserAccessRecord, "role" | "devices"> | null,
  allDeviceIds: Iterable<string>
): string[] {
  const ids = Array.from(allDeviceIds);
  const had = secretHolderDeviceIds(before, ids);
  const has = secretHolderDeviceIds(after, ids);
  return Array.from(had).filter((id) => !has.has(id)).sort();
}

const LEVEL_RANK: Record<DeviceAccessLevel, number> = { none: 0, toggle: 1, ota_reboot: 2, manage_users: 3 };

/** The user's effective level on one device for LAN keys: admins rank above every grant. */
export function lanRank(user: Pick<UserAccessRecord, "role" | "devices"> | null, deviceId: string): number {
  if (!user) return 0;
  if (user.role === "admin") return 4;
  return LEVEL_RANK[user.devices[deviceId] ?? "none"] ?? 0;
}

/**
 * Devices where the user's level went down (including to no access, or losing admin). Each gets a
 * lan_recheck command so the device revokes or downgrades that user's LAN key now rather than at
 * its next 5-minute check. Mirrors `devicesNeedingLanRecheck` in Android's SecretRotation.kt.
 */
export function devicesNeedingLanRecheck(
  before: Pick<UserAccessRecord, "role" | "devices"> | null,
  after: Pick<UserAccessRecord, "role" | "devices"> | null,
  allDeviceIds: Iterable<string>
): string[] {
  if (!before) return [];
  const candidates = new Set([...allDeviceIds, ...Object.keys(before.devices)]);
  return Array.from(candidates)
    .filter((id) => lanRank(after, id) < lanRank(before, id))
    .sort();
}

/** Applies a device-grant edit (as written by the user-management forms) to a record. */
export function applyDeviceGrants(
  devices: UserAccessRecord["devices"],
  grants: Record<string, DeviceAccessLevel>
): UserAccessRecord["devices"] {
  const next = { ...devices };
  for (const [deviceId, level] of Object.entries(grants)) {
    if (level === "none") delete next[deviceId];
    else next[deviceId] = level;
  }
  return next;
}

export function normalizeAccessLevel(raw: unknown): DeviceAccessLevel {
  if (raw === "toggle" || raw === "ota_reboot" || raw === "manage_users") {
    return raw;
  }
  return "none";
}

export function normalizeUserRecord(uid: string, raw: unknown): UserAccessRecord | null {
  if (raw === true) {
    return {
      uid,
      role: "admin",
      isLegacyBooleanAdmin: true,
      email: "",
      displayName: "Admin",
      devices: {},
    };
  }
  if (!raw || typeof raw !== "object") {
    return null;
  }
  const obj = raw as Record<string, unknown>;
  const role: UserRole = obj.role === "admin" ? "admin" : "member";
  const devicesRaw = obj.devices;
  const devices: Record<string, Exclude<DeviceAccessLevel, "none">> = {};
  if (devicesRaw && typeof devicesRaw === "object") {
    for (const [deviceId, levelVal] of Object.entries(devicesRaw as Record<string, unknown>)) {
      const level = normalizeAccessLevel(levelVal);
      if (level !== "none") {
        devices[deviceId] = level;
      }
    }
  }
  return {
    uid,
    role,
    isLegacyBooleanAdmin: false,
    email: typeof obj.email === "string" ? obj.email : "",
    displayName: typeof obj.displayName === "string" ? obj.displayName : "",
    addedAtMs: typeof obj.addedAtMs === "number" ? obj.addedAtMs : undefined,
    addedBy: typeof obj.addedBy === "string" ? obj.addedBy : undefined,
    devices,
  };
}

export function getManagedDeviceIds(access: CurrentUserAccess | null, allDeviceIds: string[]): string[] {
  if (!access) return [];
  if (access.isAdmin) {
    return [...allDeviceIds].sort();
  }
  return Object.entries(access.devices)
    .filter(([, level]) => canManageUsersLevel(level))
    .map(([id]) => id)
    .sort();
}

export function subscribeSelfAccess(
  user: User,
  callbacks: {
    onAccess: (access: CurrentUserAccess | null) => void;
    onError: (message: string) => void;
  }
): Unsubscribe {
  const userRef = ref(db, `/accessControl/users/${user.uid}`);
  return onValue(
    userRef,
    (snapshot) => {
      const raw = snapshot.val();
      if (raw === true) {
        const upgraded = {
          role: "admin",
          email: user.email || "",
          displayName: user.displayName || user.email || "Admin",
          addedAtMs: serverTimestamp(),
          addedBy: user.uid,
        };
        void set(userRef, upgraded).catch(() => {});
      }
      const record = normalizeUserRecord(user.uid, raw);
      if (!record) {
        callbacks.onAccess(null);
        return;
      }
      const isAdmin = record.role === "admin";
      if (!isAdmin && Object.keys(record.devices).length === 0) {
        callbacks.onAccess(null);
        return;
      }
      callbacks.onAccess({
        uid: user.uid,
        isAdmin,
        devices: record.devices,
        record,
      });
    },
    (err) => {
      callbacks.onError(err.message || "Failed to read your access permissions.");
    }
  );
}

export function subscribeDeviceDirectory(callbacks: {
  onDirectory: (entries: DeviceDirectoryEntry[]) => void;
  onError: (message: string) => void;
}): Unsubscribe {
  const dirRef = ref(db, "/deviceDirectory");
  return onValue(
    dirRef,
    (snapshot) => {
      const raw = snapshot.val() as Record<string, { name?: unknown }> | null;
      if (!raw || typeof raw !== "object") {
        callbacks.onDirectory([]);
        return;
      }
      const list: DeviceDirectoryEntry[] = Object.entries(raw)
        .map(([id, val]) => ({
          id,
          name: typeof val?.name === "string" && val.name.trim() ? val.name.trim() : `Garage ${id}`,
        }))
        .sort((a, b) => a.name.localeCompare(b.name));
      callbacks.onDirectory(list);
    },
    (err) => {
      callbacks.onError(err.message || "Failed to load device directory.");
    }
  );
}

export async function syncDeviceDirectory(
  devices: Array<{ id: string; name: string }>,
  existingDirectory: DeviceDirectoryEntry[]
): Promise<void> {
  const existingMap = new Map(existingDirectory.map((d) => [d.id, d.name]));
  const updates: Record<string, unknown> = {};
  for (const dev of devices) {
    const cleanName = (dev.name.trim() || `Garage ${dev.id}`).slice(0, 64);
    if (existingMap.get(dev.id) !== cleanName) {
      updates[`deviceDirectory/${dev.id}`] = { name: cleanName };
    }
  }
  if (Object.keys(updates).length > 0) {
    await update(ref(db, "/"), updates);
  }
}

export function subscribeSelfAccessRequest(
  uid: string,
  callbacks: {
    onRequest: (req: AccessRequestRecord | null) => void;
    onError: (message: string) => void;
  }
): Unsubscribe {
  const reqRef = ref(db, `/accessRequests/${uid}`);
  return onValue(
    reqRef,
    (snapshot) => {
      const raw = snapshot.val() as Record<string, unknown> | null;
      if (!raw || typeof raw !== "object") {
        callbacks.onRequest(null);
        return;
      }
      const reqLevel = normalizeAccessLevel(raw.requestedLevel);
      callbacks.onRequest({
        uid,
        email: typeof raw.email === "string" ? raw.email : "",
        displayName: typeof raw.displayName === "string" ? raw.displayName : "",
        requestedDeviceId: typeof raw.requestedDeviceId === "string" ? raw.requestedDeviceId : undefined,
        requestedLevel: reqLevel !== "none" ? reqLevel : undefined,
        note: typeof raw.note === "string" ? raw.note : undefined,
        requestedAtMs: typeof raw.requestedAtMs === "number" ? raw.requestedAtMs : undefined,
      });
    },
    (err) => {
      callbacks.onError(err.message || "Failed to read access request.");
    }
  );
}

export function subscribeAllUsers(callbacks: {
  onUsers: (users: UserAccessRecord[]) => void;
  onError: (message: string) => void;
}): Unsubscribe {
  const usersRef = ref(db, "/accessControl/users");
  return onValue(
    usersRef,
    (snapshot) => {
      const raw = snapshot.val() as Record<string, unknown> | null;
      if (!raw || typeof raw !== "object") {
        callbacks.onUsers([]);
        return;
      }
      const list: UserAccessRecord[] = [];
      for (const [uid, value] of Object.entries(raw)) {
        const normalized = normalizeUserRecord(uid, value);
        if (normalized) {
          list.push(normalized);
        }
      }
      list.sort((a, b) => {
        if (a.role !== b.role) return a.role === "admin" ? -1 : 1;
        const labelA = (a.displayName || a.email || a.uid).toLowerCase();
        const labelB = (b.displayName || b.email || b.uid).toLowerCase();
        return labelA.localeCompare(labelB);
      });
      callbacks.onUsers(list);
    },
    (err) => {
      callbacks.onError(err.message || "Failed to load users.");
    }
  );
}

export function subscribeAccessRequests(callbacks: {
  onRequests: (requests: AccessRequestRecord[]) => void;
  onError: (message: string) => void;
}): Unsubscribe {
  const reqsRef = ref(db, "/accessRequests");
  return onValue(
    reqsRef,
    (snapshot) => {
      const raw = snapshot.val() as Record<string, Record<string, unknown>> | null;
      if (!raw || typeof raw !== "object") {
        callbacks.onRequests([]);
        return;
      }
      const list: AccessRequestRecord[] = Object.entries(raw)
        .filter(([, val]) => val && typeof val === "object")
        .map(([uid, val]) => {
          const reqLevel = normalizeAccessLevel(val.requestedLevel);
          return {
            uid,
            email: typeof val.email === "string" ? val.email : "",
            displayName: typeof val.displayName === "string" ? val.displayName : "",
            requestedDeviceId: typeof val.requestedDeviceId === "string" ? val.requestedDeviceId : undefined,
            requestedLevel: reqLevel !== "none" ? reqLevel : undefined,
            note: typeof val.note === "string" ? val.note : undefined,
            requestedAtMs: typeof val.requestedAtMs === "number" ? val.requestedAtMs : undefined,
          };
        })
        .sort((a, b) => (b.requestedAtMs || 0) - (a.requestedAtMs || 0));
      callbacks.onRequests(list);
    },
    (err) => {
      callbacks.onError(err.message || "Failed to load access requests.");
    }
  );
}

export async function submitAccessRequest(
  uid: string,
  email: string,
  displayName: string,
  note: string,
  requestedDeviceId?: string,
  requestedLevel?: Exclude<DeviceAccessLevel, "none">
): Promise<void> {
  const payload: Record<string, unknown> = {
    email: email.trim().slice(0, 128),
    displayName: displayName.trim().slice(0, 64),
    requestedAtMs: serverTimestamp(),
  };
  const trimmedDevice = requestedDeviceId?.trim();
  if (trimmedDevice) {
    payload.requestedDeviceId = trimmedDevice.slice(0, 64);
  }
  if (requestedLevel) {
    payload.requestedLevel = requestedLevel;
  }
  const trimmedNote = note.trim();
  if (trimmedNote) {
    payload.note = trimmedNote.slice(0, 200);
  }
  await set(ref(db, `/accessRequests/${uid}`), payload);
}

export async function cancelAccessRequest(uid: string): Promise<void> {
  await set(ref(db, `/accessRequests/${uid}`), null);
}

export async function denyAccessRequest(uid: string): Promise<void> {
  await set(ref(db, `/accessRequests/${uid}`), null);
}

export async function approveAccessRequest(
  actorUid: string,
  req: AccessRequestRecord,
  role: UserRole,
  deviceGrants: Record<string, DeviceAccessLevel>,
  existingUser: UserAccessRecord | null = null
): Promise<void> {
  const updates: Record<string, unknown> = {};

  if (existingUser) {
    if (role === "admin") {
      updates[`accessControl/users/${req.uid}/role`] = "admin";
      updates[`accessControl/managers/${req.uid}`] = null;
    } else {
      let grantedCount = 0;
      for (const [deviceId, level] of Object.entries(deviceGrants)) {
        if (level !== "none") {
          grantedCount++;
          updates[`accessControl/users/${req.uid}/devices/${deviceId}`] = level;
          updates[`accessControl/managers/${req.uid}/${deviceId}`] =
            level === "manage_users" ? true : null;
        }
      }
      if (grantedCount === 0) {
        throw new Error("Select an access level for at least one device when approving.");
      }
    }
  } else {
    const userObj: Record<string, unknown> = {
      role,
      email: req.email.slice(0, 128),
      displayName: (req.displayName || req.email || req.uid).slice(0, 64),
      addedAtMs: serverTimestamp(),
      addedBy: actorUid,
    };

    if (role === "admin") {
      updates[`accessControl/users/${req.uid}`] = userObj;
      updates[`accessControl/managers/${req.uid}`] = null;
    } else {
      const cleanDevices: Record<string, Exclude<DeviceAccessLevel, "none">> = {};
      for (const [deviceId, level] of Object.entries(deviceGrants)) {
        if (level !== "none") {
          cleanDevices[deviceId] = level;
          if (level === "manage_users") {
            updates[`accessControl/managers/${req.uid}/${deviceId}`] = true;
          }
        }
      }
      if (Object.keys(cleanDevices).length === 0) {
        throw new Error("Select an access level for at least one device when approving a member.");
      }
      userObj.devices = cleanDevices;
      updates[`accessControl/users/${req.uid}`] = userObj;
    }
  }

  updates[`accessRequests/${req.uid}`] = null;
  await update(ref(db, "/"), updates);
}

export async function upsertUserByUid(
  actorUid: string,
  targetUid: string,
  profile: { email: string; displayName: string },
  role: UserRole,
  deviceGrants: Record<string, DeviceAccessLevel>,
  existingUser: UserAccessRecord | null
): Promise<void> {
  const uid = targetUid.trim();
  if (!uid) {
    throw new Error("User UID is required.");
  }
  const updates: Record<string, unknown> = {};

  if (!existingUser) {
    const userObj: Record<string, unknown> = {
      role,
      email: profile.email.trim().slice(0, 128),
      displayName: (profile.displayName.trim() || profile.email.trim() || uid).slice(0, 64),
      addedAtMs: serverTimestamp(),
      addedBy: actorUid,
    };
    if (role === "admin") {
      updates[`accessControl/users/${uid}`] = userObj;
      updates[`accessControl/managers/${uid}`] = null;
    } else {
      const cleanDevices: Record<string, Exclude<DeviceAccessLevel, "none">> = {};
      for (const [deviceId, level] of Object.entries(deviceGrants)) {
        if (level !== "none") {
          cleanDevices[deviceId] = level;
          if (level === "manage_users") {
            updates[`accessControl/managers/${uid}/${deviceId}`] = true;
          }
        }
      }
      if (Object.keys(cleanDevices).length === 0) {
        throw new Error("Grant an access level on at least one device for a member.");
      }
      userObj.devices = cleanDevices;
      updates[`accessControl/users/${uid}`] = userObj;
    }
  } else {
    if (role === "admin") {
      updates[`accessControl/users/${uid}/role`] = "admin";
      updates[`accessControl/managers/${uid}`] = null;
    } else {
      for (const [deviceId, level] of Object.entries(deviceGrants)) {
        updates[`accessControl/users/${uid}/devices/${deviceId}`] = level === "none" ? null : level;
        updates[`accessControl/managers/${uid}/${deviceId}`] = level === "manage_users" ? true : null;
      }
    }
    if (profile.email.trim()) {
      updates[`accessControl/users/${uid}/email`] = profile.email.trim().slice(0, 128);
    }
    if (profile.displayName.trim()) {
      updates[`accessControl/users/${uid}/displayName`] = profile.displayName.trim().slice(0, 64);
    }
  }

  updates[`accessRequests/${uid}`] = null;
  await update(ref(db, "/"), updates);
}

export async function updateUserRole(targetUid: string, newRole: UserRole): Promise<void> {
  const updates: Record<string, unknown> = {
    [`accessControl/users/${targetUid}/role`]: newRole,
  };
  if (newRole === "admin") {
    updates[`accessControl/managers/${targetUid}`] = null;
  }
  await update(ref(db, "/"), updates);
}

export async function updateUserDeviceLevel(
  targetUid: string,
  deviceId: string,
  level: DeviceAccessLevel
): Promise<void> {
  const updates: Record<string, unknown> = {
    [`accessControl/users/${targetUid}/devices/${deviceId}`]: level === "none" ? null : level,
    [`accessControl/managers/${targetUid}/${deviceId}`]: level === "manage_users" ? true : null,
  };
  await update(ref(db, "/"), updates);
}

export async function removeUser(targetUid: string): Promise<void> {
  const updates: Record<string, unknown> = {
    [`accessControl/users/${targetUid}`]: null,
    [`accessControl/managers/${targetUid}`]: null,
  };
  await update(ref(db, "/"), updates);
}
