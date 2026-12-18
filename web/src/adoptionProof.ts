/**
 * Adoption proof (design phase 3): lowercase hex HMAC-SHA256 keyed with the device's setup WiFi
 * password (from its sticker) over "adopt\n" + deviceId + "\n" + uid. A pending adoption record is
 * only trusted when this matches its `proof`. Mirrors lan_adoption_proof() in firmware/src/lan_access.c.
 */
export async function adoptionProof(setupPassword: string, deviceId: string, uid: string): Promise<string> {
  const enc = new TextEncoder();
  const key = await crypto.subtle.importKey("raw", enc.encode(setupPassword), { name: "HMAC", hash: "SHA-256" }, false, [
    "sign",
  ]);
  const mac = await crypto.subtle.sign("HMAC", key, enc.encode(`adopt\n${deviceId}\n${uid}`));
  return Array.from(new Uint8Array(mac), (b) => b.toString(16).padStart(2, "0")).join("");
}

export const DEVICE_ID_PATTERN = /^[0-9a-f]{6}$/;
/** The sticker's setup WiFi password: 16 lowercase hex characters (scripts/flash-device.sh). */
export const SETUP_PASSWORD_PATTERN = /^[0-9a-f]{16}$/;

/** Constant-time-ish comparison for two hex strings of equal length. */
export function proofMatches(expected: string, actual: string): boolean {
  if (expected.length !== actual.length) return false;
  let diff = 0;
  for (let i = 0; i < expected.length; i++) diff |= expected.charCodeAt(i) ^ actual.charCodeAt(i);
  return diff === 0;
}
