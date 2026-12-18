import assert from "node:assert/strict";
import { test } from "node:test";
import { adoptionProof, proofMatches } from "../src/adoptionProof.ts";

test("adoption proof matches the firmware vector", async () => {
  // Same vector as firmware/test/test_core/test_main.c (test_lan_adoption_proof_vector).
  const proof = await adoptionProof("0123456789abcdef", "9cba9d", "TJ6AhpeuHIZFVGP9gm7bWhzxiB03");
  assert.equal(proof, "044819a0229f6484d0b17c70a0378e65e71ea913e05313ce0cb9c79366f26190");
});

test("a different uid or password gives a different proof", async () => {
  const a = await adoptionProof("0123456789abcdef", "9cba9d", "uid-a");
  assert.notEqual(a, await adoptionProof("0123456789abcdef", "9cba9d", "uid-b"));
  assert.notEqual(a, await adoptionProof("fedcba9876543210", "9cba9d", "uid-a"));
  assert.ok(proofMatches(a, a));
  assert.ok(!proofMatches(a, a.replace(/.$/, "0") === a ? a.replace(/.$/, "1") : a.replace(/.$/, "0")));
  assert.ok(!proofMatches(a, a.slice(1)));
});
