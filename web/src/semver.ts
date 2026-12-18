// Port of ota_compare_semver() in firmware/src/command_guard.c: devices install an OTA image only when this
// says it is newer, so the "update available" hint must order versions exactly the same way. Keep the
// Android copy (FirmwareVersions.kt) and both test suites in sync with the firmware.

interface SemVer {
  major: number;
  minor: number;
  patch: number;
  prerelease: string | null;
}

const SEMVER = /^[vV]?(\d+)\.(\d+)\.(\d+)(?:-([^+]+))?(?:\+.*)?$/;

function parseSemver(s: string | null | undefined): SemVer | null {
  const m = s ? SEMVER.exec(s) : null;
  if (!m) return null;
  return { major: Number(m[1]), minor: Number(m[2]), patch: Number(m[3]), prerelease: m[4] ?? null };
}

const DIGITS = /^\d+$/;

function compareNumeric(a: string, b: string): number {
  const x = a.replace(/^0+(?=\d)/, "");
  const y = b.replace(/^0+(?=\d)/, "");
  if (x.length !== y.length) return x.length < y.length ? -1 : 1;
  return x < y ? -1 : x > y ? 1 : 0;
}

function comparePrerelease(a: string, b: string): number {
  const as = a.split(".");
  const bs = b.split(".");
  for (let i = 0; i < Math.min(as.length, bs.length); i++) {
    const aNum = DIGITS.test(as[i]);
    const bNum = DIGITS.test(bs[i]);
    let cmp: number;
    if (aNum && bNum) cmp = compareNumeric(as[i], bs[i]);
    else if (aNum !== bNum) cmp = aNum ? -1 : 1; // numeric identifiers rank below alphanumeric ones
    else cmp = as[i] < bs[i] ? -1 : as[i] > bs[i] ? 1 : 0;
    if (cmp !== 0) return cmp;
  }
  return Math.sign(as.length - bs.length);
}

/** -1, 0 or 1. Unparseable versions sort below parseable ones, as on the device. */
export function compareSemver(a: string | null | undefined, b: string | null | undefined): number {
  const va = parseSemver(a);
  const vb = parseSemver(b);
  if (!va && !vb) return 0;
  if (!va) return -1;
  if (!vb) return 1;
  for (const key of ["major", "minor", "patch"] as const) {
    if (va[key] !== vb[key]) return va[key] < vb[key] ? -1 : 1;
  }
  if (va.prerelease === null && vb.prerelease === null) return 0;
  if (va.prerelease === null) return 1;
  if (vb.prerelease === null) return -1;
  return comparePrerelease(va.prerelease, vb.prerelease);
}
