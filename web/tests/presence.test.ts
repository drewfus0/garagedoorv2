// Run with `npm test`. Mirrors android/app/src/test/.../DevicePresenceTest.kt.
import assert from "node:assert/strict";
import { test } from "node:test";
import { PING_INTERVAL_MS, PING_JITTER_MS, PING_TIMEOUT_MS, PresenceTracker } from "../src/presence.ts";

const fixed = (r: number) => () => r;

test("a new device is due at once; the heartbeat decides until a probe exists", () => {
  const t = new PresenceTracker(fixed(0));
  assert.equal(t.isDue("d", 0), true);
  assert.deepEqual(t.presence("d", true, true, 0), { online: true, checking: false, source: "heartbeat" });
});

test("the first snapshot is history: it starts no probe and doesn't delay our ping", () => {
  const t = new PresenceTracker(fixed(0));
  t.observe("d", "old-ping", "old-pong", 0);
  assert.equal(t.isDue("d", 0), true);
  assert.equal(t.presence("d", false, true, 0).source, "heartbeat");
});

test("our ping: any new pong answers it; no pong within the timeout is offline", () => {
  const t = new PresenceTracker(fixed(0));
  t.observe("d", "p0", "q0", 0);
  t.noteSent("d", "mine", 1_000);
  t.observe("d", "mine", "q0", 1_200); // our own ping echoing back
  assert.equal(t.presence("d", false, true, 2_000).checking, true);
  t.observe("d", "mine", "q1", 2_000);
  assert.deepEqual(t.presence("d", false, true, 2_000), { online: true, checking: false, source: "ping" });

  const u = new PresenceTracker(fixed(0));
  u.observe("d", "p0", "q0", 0);
  u.noteSent("d", "mine", 0);
  assert.deepEqual(u.presence("d", true, true, PING_TIMEOUT_MS), { online: false, checking: false, source: "ping" });
  u.observe("d", "mine", "late", PING_TIMEOUT_MS + 3_000); // a late reply still counts
  assert.equal(u.presence("d", false, true, PING_TIMEOUT_MS + 3_000).online, true);
});

test("someone else's ping and pong suppress our ping and set our status", () => {
  const t = new PresenceTracker(fixed(0.5));
  t.observe("d", "p0", "q0", 0);
  t.observe("d", "theirs", "q0", 5_000);
  assert.equal(t.isDue("d", 5_000), false);
  assert.equal(t.presence("d", false, true, 6_000).checking, true);
  t.observe("d", "theirs", "q1", 6_000);
  assert.equal(t.presence("d", false, true, 6_000).online, true);
  const due = 6_000 + PING_INTERVAL_MS + PING_JITTER_MS / 2;
  assert.equal(t.isDue("d", due - 1), false);
  assert.equal(t.isDue("d", due), true);
});

test("someone else's unanswered ping marks the device offline without a ping of our own", () => {
  const t = new PresenceTracker(fixed(0));
  t.observe("d", "p0", "q0", 0);
  t.observe("d", "theirs", "q0", 1_000);
  assert.deepEqual(t.presence("d", true, true, 1_000 + PING_TIMEOUT_MS), { online: false, checking: false, source: "ping" });
  assert.equal(t.isDue("d", 1_000 + PING_TIMEOUT_MS), false);
});

test("jitter spreads viewers' timers", () => {
  const early = new PresenceTracker(fixed(0));
  const late = new PresenceTracker(fixed(0.99));
  for (const t of [early, late]) {
    t.observe("d", "p0", "q0", 0);
    t.noteSent("d", "x", 0);
  }
  assert.equal(early.isDue("d", PING_INTERVAL_MS), true);
  assert.equal(late.isDue("d", PING_INTERVAL_MS), false);
});

test("firmware that has never answered a ping falls back to the heartbeat", () => {
  const t = new PresenceTracker(fixed(0));
  t.observe("d", undefined, undefined, 0);
  t.noteSent("d", "x", 0);
  assert.deepEqual(t.presence("d", true, false, PING_TIMEOUT_MS * 3), { online: true, checking: false, source: "heartbeat" });
});

test("while a new probe is out, the previous outcome is shown", () => {
  const t = new PresenceTracker(fixed(0));
  t.observe("d", "p0", "q0", 0);
  t.noteSent("d", "a", 0);
  t.observe("d", "a", "q1", 500);
  t.noteSent("d", "b", PING_INTERVAL_MS);
  assert.deepEqual(t.presence("d", false, true, PING_INTERVAL_MS + 100), { online: true, checking: true, source: "ping" });
});

test("a failed send falls back to the heartbeat and waits a full interval", () => {
  const t = new PresenceTracker(fixed(0));
  t.noteSent("d", "a", 0);
  t.forget("d", 0);
  assert.equal(t.presence("d", true, true, PING_TIMEOUT_MS).source, "heartbeat");
  assert.equal(t.isDue("d", PING_INTERVAL_MS - 1), false);
});

import { lastToggleSummary } from "../src/toggleActivity.ts";

test("lastToggleSummary prefers the device's lastToggle record", () => {
  const names = new Map([["u2", "Sam"]]);
  const device = {
    id: "d",
    accessLevel: "toggle" as const,
    lastToggle: { atSec: 100, source: "lan" as const, uid: "u2", from: "192.168.1.9" },
    commandAck: { id: "c1", status: "executed", handledAtSec: 200 },
  };
  assert.deepEqual(lastToggleSummary(device, "u1", names), { atSec: 100, by: "Sam", via: "LAN" });
  assert.deepEqual(
    lastToggleSummary({ ...device, lastToggle: { atSec: 300, source: "cloud", uid: "u1" } }, "u1", names),
    { atSec: 300, by: "you", via: "app" }
  );
});

test("lastToggleSummary falls back to commandAck/localToggle on older firmware", () => {
  const device = {
    id: "d",
    accessLevel: "toggle" as const,
    command: { id: "c1", requestedBy: "u1" },
    commandAck: { id: "c1", status: "executed", handledAtSec: 200 },
    localToggle: { status: "executed" as const, atSec: 150, from: "192.168.1.9" },
  };
  assert.deepEqual(lastToggleSummary(device, "u1", new Map()), { atSec: 200, by: "you", via: "app" });
  assert.equal(lastToggleSummary({ id: "d", accessLevel: "toggle" }, "u1", new Map()), null);
  // A non-toggle ack (e.g. lan_rechecked) is not a toggle.
  assert.equal(
    lastToggleSummary({ id: "d", accessLevel: "toggle", commandAck: { id: "c2", status: "lan_rechecked", handledAtSec: 9 } }, "u1", new Map()),
    null
  );
});
