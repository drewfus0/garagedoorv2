import { get, onValue, ref, remove, set, update, type Unsubscribe } from "firebase/database";
import { db } from "./firebase";

/** An admin-opened adoption window for one device ID (/adoptionInvites/<deviceId>). */
export interface AdoptionInvite {
  deviceId: string;
  expiresAtMs: number;
  createdBy: string;
}

/** A record a self-registered device posted (/pendingAdoptions/<deviceId>). */
export interface PendingAdoption {
  deviceId: string;
  uid: string;
  proof: string;
  createdAtMs: number;
  ip?: string;
  firmwareVersion?: string;
}

export const ADOPTION_WINDOWS: ReadonlyArray<{ minutes: number; label: string }> = [
  { minutes: 15, label: "15 minutes" },
  { minutes: 60, label: "1 hour" },
  { minutes: 240, label: "4 hours" },
  { minutes: 1440, label: "24 hours" },
];
export const DEFAULT_ADOPTION_WINDOW_MINUTES = 60;
/** Pending records older than this are cleared by admin clients (no Cloud Functions on Spark). */
const STALE_PENDING_MS = 24 * 60 * 60 * 1000;

export function subscribeAdoptions(callbacks: {
  onInvites: (invites: AdoptionInvite[]) => void;
  onPending: (pending: PendingAdoption[]) => void;
  onError: (message: string) => void;
}): Unsubscribe {
  const unsubInvites = onValue(
    ref(db, "/adoptionInvites"),
    (snap) => {
      const out: AdoptionInvite[] = [];
      snap.forEach((child) => {
        const v = child.val() as Partial<AdoptionInvite> | null;
        if (child.key && typeof v?.expiresAtMs === "number") {
          out.push({ deviceId: child.key, expiresAtMs: v.expiresAtMs, createdBy: String(v.createdBy ?? "") });
        }
      });
      callbacks.onInvites(out);
    },
    (err) => callbacks.onError(err.message)
  );
  const unsubPending = onValue(
    ref(db, "/pendingAdoptions"),
    (snap) => {
      const out: PendingAdoption[] = [];
      snap.forEach((child) => {
        const v = child.val() as Partial<PendingAdoption> | null;
        if (child.key && typeof v?.uid === "string" && typeof v.proof === "string") {
          out.push({
            deviceId: child.key,
            uid: v.uid,
            proof: v.proof,
            createdAtMs: typeof v.createdAtMs === "number" ? v.createdAtMs : 0,
            ip: typeof v.ip === "string" ? v.ip : undefined,
            firmwareVersion: typeof v.firmwareVersion === "string" ? v.firmwareVersion : undefined,
          });
        }
      });
      callbacks.onPending(out);
    },
    (err) => callbacks.onError(err.message)
  );
  return () => {
    unsubInvites();
    unsubPending();
  };
}

export async function openAdoptionInvite(deviceId: string, minutes: number, adminUid: string): Promise<void> {
  await set(ref(db, `/adoptionInvites/${deviceId}`), {
    expiresAtMs: Date.now() + minutes * 60 * 1000,
    createdBy: adminUid,
  });
}

/** Closes the window and drops any record the device posted (reject / cancel). */
export async function closeAdoption(deviceId: string): Promise<void> {
  await update(ref(db, "/"), {
    [`adoptionInvites/${deviceId}`]: null,
    [`pendingAdoptions/${deviceId}`]: null,
  });
}

/**
 * Adopts a verified pending record in one update: the device mapping and its owner entry (replacing
 * a previous account for the same board), the directory name, and the invite and record cleared.
 */
export async function approveAdoption(pending: PendingAdoption, name: string): Promise<void> {
  const owner = (await get(ref(db, `/accessControl/deviceOwners/${pending.deviceId}`))).val() as string | null;
  const cleanName = name.trim().slice(0, 64) || "Garage Door";
  const updates: Record<string, unknown> = {
    [`deviceDirectory/${pending.deviceId}`]: { name: cleanName },
    // The device reads this once adopted. deviceDirectory alone isn't enough: admin apps copy each
    // device's reported (still old) name back into the directory before the device goes live.
    [`devices/${pending.deviceId}/adoptedName`]: cleanName,
    [`adoptionInvites/${pending.deviceId}`]: null,
    [`pendingAdoptions/${pending.deviceId}`]: null,
  };
  if (owner !== pending.uid) {
    updates[`accessControl/devices/${pending.uid}`] = pending.deviceId;
    updates[`accessControl/deviceOwners/${pending.deviceId}`] = pending.uid;
    if (owner) updates[`accessControl/devices/${owner}`] = null;
  }
  await update(ref(db, "/"), updates);
}

/** Admin housekeeping: expired invites, and pending records left for over a day. */
export async function cleanupAdoptions(invites: AdoptionInvite[], pending: PendingAdoption[]): Promise<void> {
  const now = Date.now();
  const ops: Promise<void>[] = [];
  for (const inv of invites) {
    if (inv.expiresAtMs < now && !pending.some((p) => p.deviceId === inv.deviceId)) {
      ops.push(remove(ref(db, `/adoptionInvites/${inv.deviceId}`)));
    }
  }
  for (const p of pending) {
    if (p.createdAtMs > 0 && now - p.createdAtMs > STALE_PENDING_MS) ops.push(closeAdoption(p.deviceId));
  }
  await Promise.allSettled(ops);
}
