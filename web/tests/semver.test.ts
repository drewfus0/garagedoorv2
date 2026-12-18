// Run with `npm test` (Node's built-in runner; Node 22.18+/23.6+ runs .ts directly).
// Cases mirror ota_compare_semver() in firmware/src/command_guard.c and FirmwareVersionsTest.kt.
import assert from "node:assert/strict";
import { test } from "node:test";
import { availableFirmwareUpdate } from "../src/firmwareUpdates.ts";
import { compareSemver } from "../src/semver.ts";

const ascending: [string, string][] = [
  ["2.0.0-alpha.8", "2.0.0"],
  ["2.1.0-alpha.9", "2.1.0-alpha.10"],
  ["2.1.0-alpha.6", "2.1.0-alpha.7"],
  ["2.1.0-alpha.7", "2.1.0-beta.1"],
  ["2.1.0-alpha", "2.1.0-alpha.1"],
  ["2.1.0-1", "2.1.0-alpha"],
  ["1.9.9", "2.0.0"],
  ["2.0.9", "2.1.0"],
  ["2.1.0", "2.1.1"],
  ["2.1.0", "10.0.0"],
  ["not-a-version", "0.0.1"],
];

test("orders versions the way the firmware does", () => {
  for (const [lo, hi] of ascending) {
    assert.equal(compareSemver(lo, hi), -1, `${lo} < ${hi}`);
    assert.equal(compareSemver(hi, lo), 1, `${hi} > ${lo}`);
  }
});

test("treats equivalent spellings as equal", () => {
  assert.equal(compareSemver("2.1.0", "v2.1.0"), 0);
  assert.equal(compareSemver("2.1.0+build.5", "2.1.0"), 0);
  assert.equal(compareSemver("2.1.0-alpha.07", "2.1.0-alpha.7"), 0);
  assert.equal(compareSemver("junk", ""), 0);
});

test("rejects malformed versions", () => {
  for (const bad of ["2.1", "2.1.0-", "2.1.0-+x", "2.1.0x", "a.b.c", ""]) {
    assert.equal(compareSemver(bad, "0.0.0"), -1, bad);
  }
});

test("offers an update only when the published version is newer", () => {
  assert.equal(availableFirmwareUpdate("2.1.0-alpha.6", "2.1.0-alpha.7"), "2.1.0-alpha.7");
  assert.equal(availableFirmwareUpdate("2.1.0-alpha.7", "2.1.0-alpha.7"), null);
  assert.equal(availableFirmwareUpdate("2.1.0", "2.1.0-alpha.9"), null);
  assert.equal(availableFirmwareUpdate(undefined, "2.1.0"), null);
  assert.equal(availableFirmwareUpdate("2.1.0", null), null);
});
