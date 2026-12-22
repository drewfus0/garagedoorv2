import { onValue, ref, remove, set, type Unsubscribe } from "firebase/database";
import { db } from "./firebase";

export interface AndroidAppConfig {
  playStoreUrl?: string;
  versionName?: string;
  notes?: string;
}

export const PLAY_STORE_URL_PATTERN = /^https:\/\/play\.google\.com\/.+/;

export function subscribeAndroidAppConfig(callbacks: {
  onConfig: (config: AndroidAppConfig | null) => void;
  onError: (message: string) => void;
}): Unsubscribe {
  const configRef = ref(db, "/appConfig/android");
  return onValue(
    configRef,
    (snapshot) => {
      const raw = snapshot.val() as Record<string, unknown> | null;
      if (!raw || typeof raw !== "object") {
        callbacks.onConfig(null);
        return;
      }
      const playStoreUrl =
        typeof raw.playStoreUrl === "string" && PLAY_STORE_URL_PATTERN.test(raw.playStoreUrl)
          ? raw.playStoreUrl
          : undefined;
      const versionName = typeof raw.versionName === "string" ? raw.versionName.trim() || undefined : undefined;
      const notes = typeof raw.notes === "string" ? raw.notes.trim() || undefined : undefined;
      callbacks.onConfig({ playStoreUrl, versionName, notes });
    },
    (error) => {
      callbacks.onError(error.message || "Failed to load Android app info.");
    }
  );
}

export async function saveAndroidAppConfig(input: {
  playStoreUrl: string;
  versionName: string;
  notes: string;
}): Promise<void> {
  const playStoreUrl = input.playStoreUrl.trim();
  const versionName = input.versionName.trim();
  const notes = input.notes.trim();

  if (!playStoreUrl) {
    await remove(ref(db, "/appConfig/android"));
    return;
  }
  if (!PLAY_STORE_URL_PATTERN.test(playStoreUrl)) {
    throw new Error("Play Store link must start with https://play.google.com/");
  }

  const payload: AndroidAppConfig = { playStoreUrl };
  if (versionName) payload.versionName = versionName.slice(0, 32);
  if (notes) payload.notes = notes.slice(0, 500);

  await set(ref(db, "/appConfig/android"), payload);
}
