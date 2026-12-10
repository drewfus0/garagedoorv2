import { onValue, ref, serverTimestamp, set, type Unsubscribe } from "firebase/database";
import { db } from "./firebase";

export type DoorState = "open" | "closed" | "unknown";
export type DeviceAction = "toggle" | "ota_update" | "reboot";

export interface DeviceMeta {
  name?: string;
  firmwareVersion?: string;
  ip?: string;
  mac?: string;
  bootAtSec?: number;
}

export interface DeviceState {
  door?: DoorState;
  updatedAtSec?: number;
  rssi?: number;
  uptimeSec?: number;
}

export interface DeviceCommandAck {
  id?: string;
  status?: string;
  handledAtSec?: number;
}

export interface DeviceRecord {
  id: string;
  meta?: DeviceMeta;
  state?: DeviceState;
  commandAck?: DeviceCommandAck;
  localSecret?: string;
}

export interface DevicesSubscriptionCallbacks {
  onData: (devices: DeviceRecord[]) => void;
  onPermissionDenied: () => void;
  onError: (message: string) => void;
}

export function subscribeDevices(callbacks: DevicesSubscriptionCallbacks): Unsubscribe {
  const devicesRef = ref(db, "/devices");
  return onValue(
    devicesRef,
    (snapshot) => {
      const raw = snapshot.val() as Record<string, Omit<DeviceRecord, "id">> | null;
      if (!raw || typeof raw !== "object") {
        callbacks.onData([]);
        return;
      }
      const list: DeviceRecord[] = Object.entries(raw)
        .map(([id, value]) => ({
          id,
          meta: value?.meta,
          state: value?.state,
          commandAck: value?.commandAck,
          localSecret: value?.localSecret,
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
