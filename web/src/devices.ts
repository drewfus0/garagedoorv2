import { get, onValue, ref, serverTimestamp, set, update, type Unsubscribe } from "firebase/database";
import { db } from "./firebase";
import { type DoorColor, type DoorIcon } from "./doorTheme";
import { type CurrentUserAccess, type DeviceAccessLevel, type UserAccessRecord } from "./users";

export type DoorState = "open" | "closed" | "unknown";
export type DeviceAction =
  | "toggle"
  | "ota_update"
  | "reboot"
  | "lan_recheck"
  | "factory_reset_keep_wifi"
  | "factory_reset";

export interface DeviceMeta {
  name?: string;
  firmwareVersion?: string;
  /** OTA channel (OTA_BOARD); absent on current firmware, which is all lolin_d32_pro. */
  board?: string;
  ip?: string;
  mac?: string;
  bootAtSec?: number;
}

export interface DeviceState {
  door?: DoorState;
  updatedAtSec?: number;
  rssi?: number;
  ssid?: string;
  uptimeSec?: number;
}

export interface DeviceCommandAck {
  id?: string;
  status?: string;
  handledAtSec?: number;
}

export interface DeviceCommand {
  id?: string;
  action?: string;
  requestedBy?: string;
}

/** Latest toggle the device received over its LAN API (written by the device). */
export interface DeviceLocalToggle {
  status?: "executed" | "cooldown";
  from?: string;
  atSec?: number;
}

/** Latest relay pulse that really happened, from either path (written by the device). */
export interface DeviceLastToggle {
  atSec?: number;
  source?: "cloud" | "lan";
  uid?: string;
  from?: string;
}

/** The latest presence ping from any viewer (see presence.ts). */
export interface DevicePing {
  id?: string;
  requestedBy?: string;
}

/** The device's answer to the latest presence ping (see presence.ts). */
export interface DevicePong {
  id?: string;
  atSec?: number;
}

export interface DeviceUi {
  color?: DoorColor;
  icon?: DoorIcon;
}

export interface DeviceRecord {
  id: string;
  meta?: DeviceMeta;
  state?: DeviceState;
  ui?: DeviceUi;
  commandAck?: DeviceCommandAck;
  command?: DeviceCommand;
  localToggle?: DeviceLocalToggle;
  lastToggle?: DeviceLastToggle;
  ping?: DevicePing;
  pong?: DevicePong;
  accessLevel: DeviceAccessLevel;
}

export interface DevicesSubscriptionCallbacks {
  onData: (devices: DeviceRecord[]) => void;
  onPermissionDenied: () => void;
  onError: (message: string) => void;
}

export function subscribeDevicesForAccess(
  access: CurrentUserAccess,
  callbacks: DevicesSubscriptionCallbacks
): Unsubscribe {
  if (access.isAdmin) {
    const devicesRef = ref(db, "/devices");
    return onValue(
      devicesRef,
      (snapshot) => {
        const raw = snapshot.val() as Record<string, Omit<DeviceRecord, "id" | "accessLevel">> | null;
        if (!raw || typeof raw !== "object") {
          callbacks.onData([]);
          return;
        }
        const list: DeviceRecord[] = Object.entries(raw)
          .map(([id, value]) => ({
            id,
            meta: value?.meta,
            state: value?.state,
            ui: value?.ui,
            commandAck: value?.commandAck,
            command: value?.command,
            localToggle: value?.localToggle,
            lastToggle: value?.lastToggle,
            ping: value?.ping,
            pong: value?.pong,
            accessLevel: "manage_users" as DeviceAccessLevel,
          }))
          .sort((a, b) => (a.meta?.name || a.id).localeCompare(b.meta?.name || b.id));
        callbacks.onData(list);
      },
      (error) => {
        const msg = error.message || "";
        if (msg.toLowerCase().includes("permission_denied") || msg.toLowerCase().includes("permission denied")) {
          callbacks.onPermissionDenied();
        } else {
          callbacks.onError(msg || "Failed to read devices from Firebase.");
        }
      }
    );
  }

  const entries = Object.entries(access.devices);
  if (entries.length === 0) {
    callbacks.onData([]);
    return () => {};
  }

  const deviceMap = new Map<string, DeviceRecord>();
  const unsubs: Unsubscribe[] = [];

  const emit = () => {
    const list = Array.from(deviceMap.values()).sort((a, b) =>
      (a.meta?.name || a.id).localeCompare(b.meta?.name || b.id)
    );
    callbacks.onData(list);
  };

  const handleErr = (error: Error) => {
    const msg = error.message || "";
    if (msg.toLowerCase().includes("permission_denied") || msg.toLowerCase().includes("permission denied")) {
      callbacks.onPermissionDenied();
    } else {
      callbacks.onError(msg || "Failed to read device data from Firebase.");
    }
  };

  for (const [deviceId, level] of entries) {
    deviceMap.set(deviceId, {
      id: deviceId,
      accessLevel: level,
    });

    const updateField = (apply: (cur: DeviceRecord) => DeviceRecord) => {
      const existing = deviceMap.get(deviceId) || { id: deviceId, accessLevel: level };
      deviceMap.set(deviceId, apply(existing));
      emit();
    };

    unsubs.push(
      onValue(
        ref(db, `/devices/${deviceId}/meta`),
        (snap) => {
          const val = (snap.val() as DeviceMeta | null) ?? undefined;
          updateField((cur) => ({ ...cur, meta: val }));
        },
        handleErr
      )
    );

    unsubs.push(
      onValue(
        ref(db, `/devices/${deviceId}/state`),
        (snap) => {
          const val = (snap.val() as DeviceState | null) ?? undefined;
          updateField((cur) => ({ ...cur, state: val }));
        },
        handleErr
      )
    );

    unsubs.push(
      onValue(
        ref(db, `/devices/${deviceId}/ui`),
        (snap) => {
          const val = (snap.val() as DeviceUi | null) ?? undefined;
          updateField((cur) => ({ ...cur, ui: val }));
        },
        handleErr
      )
    );

    unsubs.push(
      onValue(
        ref(db, `/devices/${deviceId}/commandAck`),
        (snap) => {
          const val = (snap.val() as DeviceCommandAck | null) ?? undefined;
          updateField((cur) => ({ ...cur, commandAck: val }));
        },
        handleErr
      )
    );

    unsubs.push(
      onValue(
        ref(db, `/devices/${deviceId}/command`),
        (snap) => {
          const val = (snap.val() as DeviceCommand | null) ?? undefined;
          updateField((cur) => ({ ...cur, command: val }));
        },
        handleErr
      )
    );

    unsubs.push(
      onValue(
        ref(db, `/devices/${deviceId}/localToggle`),
        (snap) => {
          const val = (snap.val() as DeviceLocalToggle | null) ?? undefined;
          updateField((cur) => ({ ...cur, localToggle: val }));
        },
        handleErr
      )
    );

    unsubs.push(
      onValue(
        ref(db, `/devices/${deviceId}/lastToggle`),
        (snap) => {
          const val = (snap.val() as DeviceLastToggle | null) ?? undefined;
          updateField((cur) => ({ ...cur, lastToggle: val }));
        },
        handleErr
      )
    );

    unsubs.push(
      onValue(
        ref(db, `/devices/${deviceId}/ping`),
        (snap) => {
          const val = (snap.val() as DevicePing | null) ?? undefined;
          updateField((cur) => ({ ...cur, ping: val }));
        },
        handleErr
      )
    );

    unsubs.push(
      onValue(
        ref(db, `/devices/${deviceId}/pong`),
        (snap) => {
          const val = (snap.val() as DevicePong | null) ?? undefined;
          updateField((cur) => ({ ...cur, pong: val }));
        },
        handleErr
      )
    );
  }

  return () => {
    for (const unsub of unsubs) {
      unsub();
    }
    deviceMap.clear();
  };
}

export async function sendDeviceCommand(
  deviceId: string,
  action: DeviceAction,
  userUid: string
): Promise<string> {
  const commandId = crypto.randomUUID();
  const commandRef = ref(db, `/devices/${deviceId}/command`);
  await set(commandRef, {
    id: commandId,
    action,
    requestedAtMs: serverTimestamp(),
    requestedBy: userUid,
  });
  return commandId;
}

/**
 * Presence ping with id `pingId` (from newPingId(), recorded before sending so its echo is known as
 * ours): its own slot next to /command, so it never replaces or delays a toggle. The device answers
 * on /devices/<id>/pong.
 */
export async function sendDevicePing(deviceId: string, userUid: string, pingId: string): Promise<void> {
  await set(ref(db, `/devices/${deviceId}/ping`), {
    id: pingId,
    requestedAtMs: serverTimestamp(),
    requestedBy: userUid,
  });
}

export function newPingId(): string {
  return crypto.randomUUID();
}

export async function updateDeviceUi(deviceId: string, ui: { color: DoorColor; icon: DoorIcon }): Promise<void> {
  await set(ref(db, `/devices/${deviceId}/ui`), {
    color: ui.color,
    icon: ui.icon,
  });
}

/**
 * Global Admin only: revokes a device's Firebase mapping and removes its RTDB node, directory entry,
 * pending adoption records, and any per-device member/manager grants in one atomic update.
 */
export async function revokeAndRemoveDevice(deviceId: string, users: UserAccessRecord[]): Promise<void> {
  const ownerSnap = await get(ref(db, `/accessControl/deviceOwners/${deviceId}`));
  const ownerUid = typeof ownerSnap.val() === "string" ? (ownerSnap.val() as string) : null;

  const updates: Record<string, null> = {
    [`deviceDirectory/${deviceId}`]: null,
    [`devices/${deviceId}`]: null,
    [`adoptionInvites/${deviceId}`]: null,
    [`pendingAdoptions/${deviceId}`]: null,
  };
  if (ownerUid) {
    updates[`accessControl/devices/${ownerUid}`] = null;
    updates[`accessControl/deviceOwners/${deviceId}`] = null;
  }
  for (const u of users) {
    if (u.role !== "admin" && u.devices[deviceId]) {
      updates[`accessControl/users/${u.uid}/devices/${deviceId}`] = null;
      updates[`accessControl/managers/${u.uid}/${deviceId}`] = null;
    }
  }
  await update(ref(db, "/"), updates);
}
