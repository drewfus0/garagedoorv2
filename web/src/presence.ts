/**
 * Presence pings, shared by everyone watching a device. An app writes /devices/<id>/ping (a slot of its
 * own, so it never replaces or delays a toggle in /command) and the device answers on /pong.
 *
 * Suppression: every viewer sees every ping and pong. Any new one resets each viewer's timer to
 * PING_INTERVAL_MS plus a random 0..PING_JITTER_MS, so whoever's timer runs out first pings for
 * everyone and the rest just listen: about one ping per interval however many people are watching.
 * Someone else's unanswered ping marks the device offline for every viewer, with no ping of their own.
 *
 * Any new pong counts as the reply to the outstanding ping, whoever sent either, so device/app clock
 * skew doesn't matter. Kept free of Firebase so it can be unit-tested; keep it in sync with Android's
 * DevicePresence.kt.
 */

/** No new pong this long after a ping: the device is offline. */
export const PING_TIMEOUT_MS = 10_000;
/** Base time between pings for a device, shared by all its viewers. */
export const PING_INTERVAL_MS = 60_000;
/** Random extra wait on top of the interval, so viewers' timers don't fire together. */
export const PING_JITTER_MS = 20_000;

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
}

interface DeviceTrack {
  /** Ids already seen, so a snapshot repeating them isn't a new ping or pong. */
  seenPingId: string | undefined;
  seenPongId: string | undefined;
  /** Whether the ids above came from a first snapshot (history), not a live change. */
  primed: boolean;
  probe: Probe | undefined;
  /** Outcome of the previous probe, shown while the current one is still out. */
  previousOnline: boolean | undefined;
  nextDueAtMs: number;
}

export class PresenceTracker {
  private readonly devices = new Map<string, DeviceTrack>();

  private readonly random: () => number;

  /** `random` returns [0, 1); injectable for tests. */
  constructor(random: () => number = Math.random) {
    this.random = random;
  }

  private track(deviceId: string): DeviceTrack {
    let t = this.devices.get(deviceId);
    if (!t) {
      t = {
        seenPingId: undefined,
        seenPongId: undefined,
        primed: false,
        probe: undefined,
        previousOnline: undefined,
        nextDueAtMs: 0, // a newly seen device is pinged right away
      };
      this.devices.set(deviceId, t);
    }
    return t;
  }

  private outcome(probe: Probe | undefined, nowMs: number): boolean | undefined {
    if (!probe) return undefined;
    if (probe.repliedAtMs !== undefined) return true;
    return nowMs - probe.sentAtMs >= PING_TIMEOUT_MS ? false : undefined;
  }

  private startProbe(t: DeviceTrack, nowMs: number): void {
    t.previousOnline = this.outcome(t.probe, nowMs) ?? t.previousOnline;
    t.probe = { sentAtMs: nowMs, baselinePongId: t.seenPongId, repliedAtMs: undefined };
    this.resetTimer(t, nowMs);
  }

  private resetTimer(t: DeviceTrack, nowMs: number): void {
    t.nextDueAtMs = nowMs + PING_INTERVAL_MS + Math.floor(this.random() * PING_JITTER_MS);
  }

  /**
   * Feeds the device's current ping and pong ids (from every RTDB update). The first call per device
   * only records them: they are history from before this session. After that, a new ping id (someone
   * else's, or ours echoing back) starts or joins a probe, and a new pong id answers it. Either one
   * resets this viewer's timer, which is what keeps the others from pinging.
   */
  observe(deviceId: string, pingId: string | undefined, pongId: string | undefined, nowMs: number): void {
    const t = this.track(deviceId);
    if (!t.primed) {
      t.primed = true;
      t.seenPingId = pingId;
      t.seenPongId = pongId;
      return;
    }
    if (pingId && pingId !== t.seenPingId) {
      t.seenPingId = pingId;
      // Our own ping already opened a probe in noteSent(); someone else's opens one now.
      const ownOutstanding = t.probe !== undefined && t.probe.repliedAtMs === undefined && nowMs - t.probe.sentAtMs < PING_TIMEOUT_MS;
      if (!ownOutstanding) this.startProbe(t, nowMs);
    }
    if (pongId && pongId !== t.seenPongId) {
      t.seenPongId = pongId;
      if (!t.probe || t.probe.repliedAtMs !== undefined) {
        // A pong with no ping we saw (e.g. it landed before our listener): still proof of life.
        t.previousOnline = this.outcome(t.probe, nowMs) ?? t.previousOnline;
        t.probe = { sentAtMs: nowMs, baselinePongId: undefined, repliedAtMs: nowMs };
      } else {
        t.probe.repliedAtMs = nowMs;
      }
      this.resetTimer(t, nowMs);
    }
  }

  /** Records our own ping, written at `nowMs` with id `pingId`. */
  noteSent(deviceId: string, pingId: string, nowMs: number): void {
    const t = this.track(deviceId);
    t.primed = true;
    t.seenPingId = pingId;
    this.startProbe(t, nowMs);
  }

  /** Whether this viewer should ping now: nobody has pinged or answered within its randomized interval. */
  isDue(deviceId: string, nowMs: number): boolean {
    return nowMs >= this.track(deviceId).nextDueAtMs;
  }

  /** Our ping failed to send: undo it so the heartbeat decides, and retry after a full interval. */
  forget(deviceId: string, nowMs: number): void {
    const t = this.track(deviceId);
    t.probe = undefined;
    t.previousOnline = undefined;
    this.resetTimer(t, nowMs);
  }

  /**
   * Presence from the latest probe (ours or anyone's), falling back to the heartbeat when there is
   * none yet, or when the device has never answered a ping (`everPonged` false: firmware older than the
   * ping feature, which must not be shown offline just for staying silent).
   */
  presence(deviceId: string, heartbeatOnline: boolean, everPonged: boolean, nowMs: number): Presence {
    const t = this.devices.get(deviceId);
    const probe = t?.probe;
    if (!t || !probe || !everPonged) return { online: heartbeatOnline, checking: false, source: "heartbeat" };
    const result = this.outcome(probe, nowMs);
    if (result !== undefined) return { online: result, checking: false, source: "ping" };
    if (t.previousOnline !== undefined) return { online: t.previousOnline, checking: true, source: "ping" };
    return { online: heartbeatOnline, checking: true, source: "heartbeat" };
  }
}
