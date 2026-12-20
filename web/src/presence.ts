/**
 * Presence pings. The app writes /devices/<id>/ping (a slot of its own, so it never replaces or delays
 * a toggle in /command) and the device answers on /devices/<id>/pong. Any new pong after our ping
 * counts as a reply, even one answering someone else's newer ping, so two viewers pinging at once
 * don't mark each other's device offline, and device/app clock skew doesn't matter.
 *
 * Kept free of Firebase so it can be unit-tested; keep it in sync with Android's DevicePresence.kt.
 */

/** No new pong this long after a ping: the device is offline. */
export const PING_TIMEOUT_MS = 10_000;
/** How often to re-ping while the dashboard is visible. */
export const PING_INTERVAL_MS = 60_000;

export type PresenceSource = "ping" | "heartbeat";

export interface Presence {
  online: boolean;
  /** A ping is out and still inside its timeout. */
  checking: boolean;
  source: PresenceSource;
}

interface Probe {
  sentAtMs: number;
  baselinePongId: string | undefined;
  repliedAtMs: number | undefined;
  /** Outcome of the previous ping, shown while this one is still out (undefined: none). */
  previousOnline: boolean | undefined;
}

export class PresenceTracker {
  private readonly probes = new Map<string, Probe>();

  /** Records a ping sent at `nowMs`; `currentPongId` is the pong already in RTDB (the baseline). */
  noteSent(deviceId: string, currentPongId: string | undefined, nowMs: number): void {
    const previous = this.probes.get(deviceId);
    const previousOnline =
      previous === undefined
        ? undefined
        : previous.repliedAtMs !== undefined
          ? true
          : nowMs - previous.sentAtMs >= PING_TIMEOUT_MS
            ? false
            : previous.previousOnline;
    this.probes.set(deviceId, { sentAtMs: nowMs, baselinePongId: currentPongId, repliedAtMs: undefined, previousOnline });
  }

  /** Feeds the device's current pong id; returns true if it is the reply to the outstanding ping. */
  observe(deviceId: string, pongId: string | undefined, nowMs: number): boolean {
    const probe = this.probes.get(deviceId);
    if (!probe || probe.repliedAtMs !== undefined || !pongId || pongId === probe.baselinePongId) return false;
    probe.repliedAtMs = nowMs;
    return true;
  }

  /** Whether a new ping is due (none yet, or the last one is PING_INTERVAL_MS old). */
  isDue(deviceId: string, nowMs: number): boolean {
    const probe = this.probes.get(deviceId);
    return !probe || nowMs - probe.sentAtMs >= PING_INTERVAL_MS;
  }

  forget(deviceId: string): void {
    this.probes.delete(deviceId);
  }

  /**
   * Presence from the latest ping, falling back to the heartbeat (`state.updatedAtSec`) when no ping
   * has been sent, or when the device has never answered one (`everPonged` false: firmware older than
   * the ping feature, which must not be shown offline just for staying silent).
   */
  presence(deviceId: string, heartbeatOnline: boolean, everPonged: boolean, nowMs: number): Presence {
    const probe = this.probes.get(deviceId);
    if (!probe || !everPonged) return { online: heartbeatOnline, checking: false, source: "heartbeat" };
    if (probe.repliedAtMs !== undefined) return { online: true, checking: false, source: "ping" };
    if (nowMs - probe.sentAtMs < PING_TIMEOUT_MS) {
      if (probe.previousOnline !== undefined) return { online: probe.previousOnline, checking: true, source: "ping" };
      return { online: heartbeatOnline, checking: true, source: "heartbeat" };
    }
    return { online: false, checking: false, source: "ping" };
  }
}
