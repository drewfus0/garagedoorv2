import { compareSemver } from "./semver.ts";

/** Board for devices whose meta has no "board" field (all current devices: LOLIN D32 PRO). */
export const DEFAULT_OTA_BOARD = "lolin_d32_pro";

const BOARD = /^[a-z0-9_]+$/;
const RECHECK_MS = 30 * 60_000; // the dashboard asks every 30 s; the network fetch happens at most this often

interface CachedManifest {
  fetchedAtMs: number;
  version: Promise<string | null>;
}

const cache = new Map<string, CachedManifest>();

/**
 * Latest published firmware version for a board, from /ota/<board>/version.json (written by
 * scripts/release-firmware.sh). Null when there is none or it can't be read. Cached for RECHECK_MS.
 */
export function latestFirmwareVersion(board: string): Promise<string | null> {
  if (!BOARD.test(board)) return Promise.resolve(null);
  const hit = cache.get(board);
  if (hit && Date.now() - hit.fetchedAtMs < RECHECK_MS) return hit.version;

  const version = fetch(`/ota/${board}/version.json`, { cache: "no-store" })
    .then(async (res) => {
      if (!res.ok) return null;
      const data = (await res.json()) as { version?: unknown; board?: unknown };
      if (typeof data.version !== "string" || data.board !== board) return null;
      return data.version;
    })
    .catch(() => null);
  cache.set(board, { fetchedAtMs: Date.now(), version });
  return version;
}

/** The newer published version if the device would install it on an OTA check, else null. */
export function availableFirmwareUpdate(installed: string | undefined, latest: string | null | undefined): string | null {
  if (!installed || !latest) return null;
  return compareSemver(latest, installed) > 0 ? latest : null;
}
