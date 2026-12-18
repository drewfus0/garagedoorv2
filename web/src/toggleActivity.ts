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
