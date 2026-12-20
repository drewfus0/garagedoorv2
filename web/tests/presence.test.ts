// Run with `npm test`. Mirrors android/app/src/test/.../DevicePresenceTest.kt.
import assert from "node:assert/strict";
import { test } from "node:test";
import { PING_INTERVAL_MS, PING_TIMEOUT_MS, PresenceTracker } from "../src/presence.ts";

test("no ping yet: heartbeat decides", () => {
  const t = new PresenceTracker();
  assert.deepEqual(t.presence("d", true, true, 0), { online: true, checking: false, source: "heartbeat" });
  assert.equal(t.isDue("d", 0), true);
});

test("a new pong after the ping marks the device online", () => {
  const t = new PresenceTracker();
  t.noteSent("d", "old", 1000);
  assert.equal(t.presence("d", false, true, 2000).checking, true);
  assert.equal(t.observe("d", "old", 2000), false, "the baseline pong is not a reply");
  assert.equal(t.observe("d", "someone-elses-ping", 3000), true, "any newer pong is a reply");
  assert.deepEqual(t.presence("d", false, true, 3000), { online: true, checking: false, source: "ping" });
});

test("no reply within the timeout marks it offline, even with a fresh heartbeat", () => {
  const t = new PresenceTracker();
  t.noteSent("d", "old", 0);
  assert.deepEqual(t.presence("d", true, true, PING_TIMEOUT_MS), { online: false, checking: false, source: "ping" });
  // A late reply still counts.
  assert.equal(t.observe("d", "new", PING_TIMEOUT_MS + 5000), true);
  assert.equal(t.presence("d", false, true, PING_TIMEOUT_MS + 5000).online, true);
});

test("first pong ever (no baseline) is a reply", () => {
  const t = new PresenceTracker();
  t.noteSent("d", undefined, 0);
  assert.equal(t.observe("d", "first", 100), true);
});

test("firmware that has never answered a ping falls back to the heartbeat", () => {
  const t = new PresenceTracker();
  t.noteSent("d", undefined, 0);
  assert.deepEqual(t.presence("d", true, false, PING_TIMEOUT_MS * 3), { online: true, checking: false, source: "heartbeat" });
});

test("while a re-ping is out, the previous outcome is kept", () => {
  const t = new PresenceTracker();
  t.noteSent("d", "a", 0);
  t.observe("d", "b", 500);
  assert.equal(t.isDue("d", PING_INTERVAL_MS - 1), false);
  assert.equal(t.isDue("d", PING_INTERVAL_MS), true);
  t.noteSent("d", "b", PING_INTERVAL_MS);
  assert.deepEqual(t.presence("d", false, true, PING_INTERVAL_MS + 100), { online: true, checking: true, source: "ping" });
  // Timed-out previous ping: shown offline while the next one is out.
  t.noteSent("d", "b", PING_INTERVAL_MS + PING_TIMEOUT_MS + 1);
  assert.equal(t.presence("d", true, true, PING_INTERVAL_MS + PING_TIMEOUT_MS + 2).online, false);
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
