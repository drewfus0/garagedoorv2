import type { DeviceAction, DeviceRecord } from "./devices";

const ONLINE_THRESHOLD_SEC = 10 * 60; // Heartbeat is every 5 min; mark offline if > 10 min stale.

const timeFormatter = new Intl.DateTimeFormat(undefined, {
  dateStyle: "short",
  timeStyle: "medium",
});

export interface DeviceCardActions {
  onToggle: (deviceId: string) => Promise<void>;
  onConfirmedAction: (deviceId: string, deviceName: string, action: Exclude<DeviceAction, "toggle">) => void;
  onCopySecret: (secret: string, deviceName: string) => void;
}

function el<K extends keyof HTMLElementTagNameMap>(
  tag: K,
  className?: string,
  text?: string
): HTMLElementTagNameMap[K] {
  const node = document.createElement(tag);
  if (className) {
    node.className = className;
  }
  if (text !== undefined) {
    node.textContent = text;
  }
  return node;
}

function formatUpdated(updatedAtSec?: number): { label: string; isOnline: boolean } {
  if (!updatedAtSec || updatedAtSec <= 0) {
    return { label: "Never", isOnline: false };
  }
  const nowSec = Math.floor(Date.now() / 1000);
  const ageSec = Math.max(0, nowSec - updatedAtSec);
  const isOnline = ageSec <= ONLINE_THRESHOLD_SEC;

  let rel: string;
  if (ageSec < 60) {
    rel = `${ageSec}s ago`;
  } else if (ageSec < 3600) {
    rel = `${Math.floor(ageSec / 60)}m ago`;
  } else {
    rel = `${Math.floor(ageSec / 3600)}h ago`;
  }

  return {
    label: `${rel} (${timeFormatter.format(new Date(updatedAtSec * 1000))})`,
    isOnline,
  };
}

function doorBadgeInfo(door?: string): { cls: string; text: string; cue: string } {
  switch (door) {
    case "closed":
      return { cls: "door-banner door-closed", text: "CLOSED", cue: "● Secured" };
    case "open":
      return { cls: "door-banner door-open", text: "OPEN", cue: "▲ Door Open" };
    default:
      return { cls: "door-banner door-unknown", text: "UNKNOWN", cue: "? No reading" };
  }
}

export function renderDevices(
  container: HTMLElement,
  emptyEl: HTMLElement,
  devices: DeviceRecord[],
  cooldownUntilByDevice: Map<string, number>,
  actions: DeviceCardActions
): void {
  container.replaceChildren();

  if (devices.length === 0) {
    emptyEl.hidden = false;
    return;
  }
  emptyEl.hidden = true;

  const nowMs = Date.now();

  for (const device of devices) {
    const name = device.meta?.name || `Garage ${device.id}`;
    const card = el("article", "card device-card");

    // Top row: Name + ID + Online/Offline pill
    const top = el("div", "device-top");
    const titleWrap = el("div");
    titleWrap.append(
      el("h3", "device-name", name),
      el("div", "device-id", `ID: ${device.id}`)
    );

    const updated = formatUpdated(device.state?.updatedAtSec);
    const presence = el(
      "span",
      `presence-badge ${updated.isOnline ? "presence-online" : "presence-offline"}`,
      updated.isOnline ? "Online" : "Offline"
    );
    top.append(titleWrap, presence);

    // Door state banner (color + text cue for accessibility)
    const door = doorBadgeInfo(device.state?.door);
    const doorBanner = el("div", door.cls);
    doorBanner.append(el("span", undefined, door.text), el("span", undefined, door.cue));

    // Telemetry metadata list
    const dl = el("dl", "meta-list");
    const addMeta = (term: string, val: string) => {
      dl.append(el("dt", undefined, term), el("dd", undefined, val));
    };
    addMeta("Last seen", updated.label);
    addMeta("Firmware", device.meta?.firmwareVersion ? `v${device.meta.firmwareVersion}` : "—");
    addMeta("Local IP", device.meta?.ip || "—");
    addMeta("WiFi RSSI", device.state?.rssi !== undefined ? `${device.state.rssi} dBm` : "—");
    if (device.commandAck?.status) {
      const ackTime = device.commandAck.handledAtSec
        ? timeFormatter.format(new Date(device.commandAck.handledAtSec * 1000))
        : "";
      addMeta("Last Ack", `${device.commandAck.status}${ackTime ? ` (${ackTime})` : ""}`);
    }

    // Primary Toggle button (respects 300ms cooldown after 300ms pulse)
    const actionsWrap = el("div", "device-actions");
    const toggleBtn = el("button", "btn btn-primary btn-full", "Toggle Garage Door");
    toggleBtn.type = "button";
    const cooldownUntil = cooldownUntilByDevice.get(device.id) || 0;
    if (cooldownUntil > nowMs) {
      toggleBtn.disabled = true;
      toggleBtn.textContent = "Cooling down…";
    }
    toggleBtn.addEventListener("click", () => {
      toggleBtn.disabled = true;
      toggleBtn.textContent = "Sending…";
      void actions.onToggle(device.id);
    });

    // Secondary actions row
    const secondary = el("div", "secondary-actions");

    const otaBtn = el("button", "btn btn-secondary btn-sm", "Check OTA Update");
    otaBtn.type = "button";
    otaBtn.addEventListener("click", () => {
      actions.onConfirmedAction(device.id, name, "ota_update");
    });

    const rebootBtn = el("button", "btn btn-secondary btn-sm", "Reboot");
    rebootBtn.type = "button";
    rebootBtn.addEventListener("click", () => {
      actions.onConfirmedAction(device.id, name, "reboot");
    });

    secondary.append(otaBtn, rebootBtn);

    if (device.localSecret) {
      const secret = device.localSecret;
      const copyBtn = el("button", "btn btn-secondary btn-sm", "Copy Local Secret");
      copyBtn.type = "button";
      copyBtn.addEventListener("click", () => {
        actions.onCopySecret(secret, name);
      });
      secondary.append(copyBtn);
    }

    actionsWrap.append(toggleBtn, secondary);
    card.append(top, doorBanner, dl, actionsWrap);
    container.append(card);
  }
}

export function openConfirmDialog(
  dialog: HTMLDialogElement,
  titleEl: HTMLElement,
  messageEl: HTMLElement,
  submitBtn: HTMLButtonElement,
  options: { title: string; message: string; confirmLabel: string }
): Promise<boolean> {
  titleEl.textContent = options.title;
  messageEl.textContent = options.message;
  submitBtn.textContent = options.confirmLabel;

  return new Promise((resolve) => {
    const onClose = () => {
      const confirmed = dialog.returnValue === "confirm";
      // Reset returnValue so stale values never leak on Esc dismissal.
      dialog.returnValue = "";
      resolve(confirmed);
    };
    dialog.addEventListener("close", onClose, { once: true });
    dialog.showModal();
  });
}
