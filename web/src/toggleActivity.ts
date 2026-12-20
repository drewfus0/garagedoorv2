import type { DeviceRecord } from "./devices";

/** How long the "toggled by" status stays visible. */
export const TOGGLE_STATUS_SHOW_MS = 3000;
/** Events older than this (device NTP clock) are history and never flash on page load. */
const FRESH_WINDOW_SEC = 15;

export interface ToggleEvent {
  /** Identifies the event, so each one is shown once. */
  key: string;
  atSec: number;
  label: string;
}

/**
 * The latest successful toggle of a device: a cloud command (commandAck "executed", sender from
 * command.requestedBy when the command node still holds that command) or a LAN toggle (localToggle).
 * The web app never toggles over the LAN itself, so LAN toggles are always someone else's.
 */
export function latestToggle(
  device: DeviceRecord,
  myUid: string | undefined,
  userNames: Map<string, string>
): ToggleEvent | null {
  const events: ToggleEvent[] = [];
  const ack = device.commandAck;
  if (ack?.status === "executed" && ack.id && typeof ack.handledAtSec === "number") {
    const by = device.command?.id === ack.id ? device.command?.requestedBy : undefined;
    const label =
      by && by === myUid ? "Toggled by you" : `Toggled by ${(by && userNames.get(by)) || "another user"}`;
    events.push({ key: `cloud:${ack.id}`, atSec: ack.handledAtSec, label });
  }
  const lt = device.localToggle;
  if (lt?.status === "executed" && typeof lt.atSec === "number") {
    events.push({
      key: `lan:${lt.atSec}:${lt.from ?? ""}`,
      atSec: lt.atSec,
      label: `Toggled locally${lt.from ? ` (${lt.from})` : ""}`,
    });
  }
  if (events.length === 0) return null;
  return events.reduce((a, b) => (b.atSec > a.atSec ? b : a));
}

export function isFreshToggle(event: ToggleEvent, nowMs: number = Date.now()): boolean {
  return Math.abs(Math.floor(nowMs / 1000) - event.atSec) <= FRESH_WINDOW_SEC;
}

export interface LastToggleSummary {
  atSec: number;
  /** "you", a user's name, "another user", or undefined when the device didn't record who. */
  by: string | undefined;
  via: "app" | "LAN";
}

/**
 * The most recent relay pulse for the "Last toggled" row: the device's lastToggle record, or on
 * firmware that doesn't write one yet, the newest of commandAck "executed" and localToggle.
 */
export function lastToggleSummary(
  device: DeviceRecord,
  myUid: string | undefined,
  userNames: Map<string, string>
): LastToggleSummary | null {
  const name = (uid: string | undefined): string | undefined =>
    !uid ? undefined : uid === myUid ? "you" : (userNames.get(uid) ?? "another user");
  const lt = device.lastToggle;
  if (lt && typeof lt.atSec === "number" && lt.atSec > 0) {
    return { atSec: lt.atSec, by: name(lt.uid), via: lt.source === "lan" ? "LAN" : "app" };
  }
  const candidates: LastToggleSummary[] = [];
  const ack = device.commandAck;
  if (ack?.status === "executed" && typeof ack.handledAtSec === "number") {
    const by = device.command?.id === ack.id ? device.command?.requestedBy : undefined;
    candidates.push({ atSec: ack.handledAtSec, by: name(by), via: "app" });
  }
  const local = device.localToggle;
  if (local?.status === "executed" && typeof local.atSec === "number") {
    candidates.push({ atSec: local.atSec, by: undefined, via: "LAN" });
  }
  if (candidates.length === 0) return null;
  return candidates.reduce((a, b) => (b.atSec > a.atSec ? b : a));
}
