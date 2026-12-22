import type { DeviceRecord } from "./devices";
import {
  createDoorIconSvg,
  createSettingsIconSvg,
  DOOR_COLORS,
  DOOR_ICONS,
  normalizeDoorColor,
  normalizeDoorIcon,
  type DoorColor,
  type DoorIcon,
} from "./doorTheme";
import { isFreshToggle, lastToggleSummary, latestToggle, TOGGLE_STATUS_SHOW_MS } from "./toggleActivity";
import type { Presence } from "./presence";
import { availableFirmwareUpdate, DEFAULT_OTA_BOARD } from "./firmwareUpdates";
import {
  canManageUsersLevel,
  canOtaRebootLevel,
  canToggleLevel,
  DEVICE_ACCESS_LEVELS,
  getManagedDeviceIds,
  type AccessRequestRecord,
  type CurrentUserAccess,
  type DeviceAccessLevel,
  type UserAccessRecord,
  type UserRole,
} from "./users";

const ONLINE_THRESHOLD_SEC = 10 * 60; // Heartbeat is every 5 min; mark offline if > 10 min stale.

const timeFormatter = new Intl.DateTimeFormat(undefined, {
  dateStyle: "short",
  timeStyle: "medium",
});

export interface DeviceCardActions {
  onToggle: (deviceId: string) => Promise<void>;
  onOpenSettings: (deviceId: string) => void;
}

export type ResetLevel = "device" | "device_wifi" | "device_wifi_revoke" | "revoke_now";

export interface PendingRevokeView {
  deviceId: string;
  remainingSec: number;
  acked: boolean;
}

export interface DeviceSettingsActions {
  onUpdateUi: (deviceId: string, color: DoorColor, icon: DoorIcon) => Promise<void>;
  onConfirmedAction: (deviceId: string, deviceName: string, action: "ota_update" | "reboot" | "lan_recheck") => void;
  onResetDevice: (deviceId: string, deviceName: string, level: ResetLevel) => void;
  onRevokeNow: (deviceId: string, deviceName: string) => void;
  onCancelPendingRevoke: () => void;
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

/** Relative age only ("3h ago"); the exact time goes in the element's title via exactTime(). */
function formatAgo(atSec: number): string {
  const ageSec = Math.max(0, Math.floor(Date.now() / 1000) - atSec);
  let rel: string;
  if (ageSec < 60) {
    rel = `${ageSec}s ago`;
  } else if (ageSec < 3600) {
    rel = `${Math.floor(ageSec / 60)}m ago`;
  } else if (ageSec < 2 * 86400) {
    rel = `${Math.floor(ageSec / 3600)}h ago`;
  } else {
    rel = `${Math.floor(ageSec / 86400)}d ago`;
  }
  return rel;
}

function exactTime(atSec: number | undefined): string {
  return atSec && atSec > 0 ? timeFormatter.format(new Date(atSec * 1000)) : "";
}

function setText(node: HTMLElement, text: string, title = ""): void {
  if (node.textContent !== text) node.textContent = text;
  if (node.title !== title) node.title = title;
}

function formatUpdated(updatedAtSec?: number): { label: string; isOnline: boolean } {
  if (!updatedAtSec || updatedAtSec <= 0) {
    return { label: "Never", isOnline: false };
  }
  const ageSec = Math.max(0, Math.floor(Date.now() / 1000) - updatedAtSec);
  return { label: formatAgo(updatedAtSec), isOnline: ageSec <= ONLINE_THRESHOLD_SEC };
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

interface DeviceCardHandle {
  card: HTMLElement;
  iconBadgeEl: HTMLElement;
  currentIcon: DoorIcon;
  nameEl: HTMLElement;
  toggleStatusEl: HTMLElement;
  /** Toggle events already handled, so each "toggled by" status shows once. */
  shownToggleKeys: Set<string>;
  toggleStatusTimer: number | undefined;
  settingsBtn: HTMLButtonElement;
  settingsUpdateDot: HTMLElement;
  doorBannerEl: HTMLElement;
  doorTextEl: HTMLElement;
  doorCueEl: HTMLElement;
  cloudPillEl: HTMLElement;
  cloudPillTextEl: HTMLElement;
  lastSeenEl: HTMLElement;
  lastToggleEl: HTMLElement;
  actionsWrap: HTMLElement;
  toggleBtn: HTMLButtonElement;
  deviceId: string;
  deviceName: string;
  actions: DeviceCardActions;
}

const deviceCardHandles = new WeakMap<HTMLElement, DeviceCardHandle>();

function createDeviceCard(deviceId: string, actions: DeviceCardActions): DeviceCardHandle {
  const card = el("article", "card device-card");
  card.dataset.deviceId = deviceId;

  const top = el("div", "device-top");
  const heading = el("div", "device-heading");
  const iconBadgeEl = el("div", "door-icon-badge");
  const defaultIcon: DoorIcon = "garage";
  iconBadgeEl.append(createDoorIconSvg(defaultIcon));

  const titleWrap = el("div", "device-title");
  const nameEl = el("h3", "device-name", "");
  // The "toggled by" status briefly takes the ID line's place, so it never needs space of its own.
  const subLine = el("div", "device-subline");
  const toggleStatusEl = el("div", "toggle-status", "\u00a0");
  toggleStatusEl.setAttribute("role", "status");
  subLine.append(el("div", "device-id", `ID: ${deviceId}`), toggleStatusEl);
  titleWrap.append(nameEl, subLine);
  heading.append(iconBadgeEl, titleWrap);

  const settingsBtn = el("button", "settings-icon-btn");
  settingsBtn.type = "button";
  settingsBtn.setAttribute("aria-label", `Settings for ${deviceId}`);
  const settingsUpdateDot = el("span", "settings-update-dot");
  settingsUpdateDot.hidden = true;
  settingsBtn.append(createSettingsIconSvg(), settingsUpdateDot);
  top.append(heading, settingsBtn);

  const doorBannerEl = el("div", "door-banner door-unknown");
  const doorTextEl = el("span", undefined, "UNKNOWN");
  const doorCueEl = el("span", undefined, "? No reading");
  doorBannerEl.append(doorTextEl, doorCueEl);

  const statusRow = el("div", "status-row");
  const cloudPillEl = el("span", "status-pill status-pill-inactive");
  const cloudDot = el("span", "status-pill-dot");
  const cloudPillTextEl = el("span", undefined, "Cloud");
  cloudPillEl.append(cloudDot, cloudPillTextEl);
  const lastSeenEl = el("span", "status-last-seen", "Last seen —");
  statusRow.append(cloudPillEl, lastSeenEl);

  const lastToggleEl = el("p", "last-toggle-line", "Last toggled —");

  const actionsWrap = el("div", "device-actions");
  const toggleBtn = el("button", "btn btn-primary btn-full", "Toggle Garage Door");
  toggleBtn.type = "button";
  actionsWrap.append(toggleBtn);

  card.append(top, doorBannerEl, statusRow, lastToggleEl, actionsWrap);

  const handle: DeviceCardHandle = {
    card,
    iconBadgeEl,
    currentIcon: defaultIcon,
    nameEl,
    toggleStatusEl,
    shownToggleKeys: new Set<string>(),
    toggleStatusTimer: undefined,
    settingsBtn,
    settingsUpdateDot,
    doorBannerEl,
    doorTextEl,
    doorCueEl,
    cloudPillEl,
    cloudPillTextEl,
    lastSeenEl,
    lastToggleEl,
    actionsWrap,
    toggleBtn,
    deviceId,
    deviceName: `Garage ${deviceId}`,
    actions,
  };

  toggleBtn.addEventListener("click", () => {
    toggleBtn.disabled = true;
    toggleBtn.textContent = "Sending…";
    void handle.actions.onToggle(handle.deviceId);
  });
  settingsBtn.addEventListener("click", () => {
    handle.actions.onOpenSettings(handle.deviceId);
  });

  deviceCardHandles.set(card, handle);
  return handle;
}

export interface ToggleStatusContext {
  myUid: string | undefined;
  /** uid -> name, for viewers allowed to list users (admins, managers). */
  userNames: Map<string, string>;
  /** Ping-based presence (presence.ts); without it the heartbeat alone decides. */
  presence?: (device: DeviceRecord, heartbeatOnline: boolean) => Presence;
}

/** Shows who toggled the door for TOGGLE_STATUS_SHOW_MS after each new, just-now successful toggle. */
function patchToggleStatus(handle: DeviceCardHandle, device: DeviceRecord, ctx: ToggleStatusContext, nowMs: number): void {
  const event = latestToggle(device, ctx.myUid, ctx.userNames);
  if (!event || handle.shownToggleKeys.has(event.key)) return;
  handle.shownToggleKeys.add(event.key);
  if (!isFreshToggle(event, nowMs)) return;
  handle.toggleStatusEl.textContent = `✓ ${event.label}`;
  handle.toggleStatusEl.classList.add("is-visible");
  window.clearTimeout(handle.toggleStatusTimer);
  handle.toggleStatusTimer = window.setTimeout(() => {
    handle.toggleStatusEl.classList.remove("is-visible");
  }, TOGGLE_STATUS_SHOW_MS);
}

function patchDeviceCard(
  handle: DeviceCardHandle,
  device: DeviceRecord,
  cooldownUntilByDevice: Map<string, number>,
  actions: DeviceCardActions,
  nowMs: number,
  toggleCtx: ToggleStatusContext,
  latestFirmware: ReadonlyMap<string, string | null>
): void {
  const name = device.meta?.name || `Garage ${device.id}`;
  handle.deviceName = name;
  handle.actions = actions;

  const doorColor = normalizeDoorColor(device.ui?.color);
  if (handle.card.dataset.doorColor !== doorColor) {
    handle.card.dataset.doorColor = doorColor;
  }
  const doorIcon = normalizeDoorIcon(device.ui?.icon);
  if (handle.currentIcon !== doorIcon) {
    handle.currentIcon = doorIcon;
    handle.iconBadgeEl.replaceChildren(createDoorIconSvg(doorIcon));
  }

  if (handle.nameEl.textContent !== name) {
    handle.nameEl.textContent = name;
  }
  const settingsAria = `Settings for ${name}`;
  if (handle.settingsBtn.getAttribute("aria-label") !== settingsAria) {
    handle.settingsBtn.setAttribute("aria-label", settingsAria);
  }

  const updated = formatUpdated(device.state?.updatedAtSec);
  const presence = toggleCtx.presence?.(device, updated.isOnline) ?? {
    online: updated.isOnline,
    checking: false,
    source: "heartbeat" as const,
  };
  const isOffline = !presence.online;
  handle.card.classList.toggle("device-card-offline", isOffline);

  const cloudCls = `status-pill ${presence.online ? "status-pill-active" : "status-pill-inactive"}`;
  const cloudText = (presence.online ? "Cloud Online" : "Cloud Offline") + (presence.checking ? " …" : "");
  const cloudTitle = presence.checking
    ? "Checking cloud connection (ping sent)"
    : presence.source === "ping"
      ? presence.online
        ? "Answered the latest ping"
        : "No answer to the latest ping"
      : "From the 5-minute heartbeat";
  if (handle.cloudPillEl.title !== cloudTitle) handle.cloudPillEl.title = cloudTitle;
  if (handle.cloudPillEl.className !== cloudCls) handle.cloudPillEl.className = cloudCls;
  if (handle.cloudPillTextEl.textContent !== cloudText) handle.cloudPillTextEl.textContent = cloudText;

  setText(handle.lastSeenEl, `Seen ${updated.label}`, exactTime(device.state?.updatedAtSec));

  const door = doorBadgeInfo(device.state?.door);
  const bannerCls = isOffline ? "door-banner door-offline" : door.cls;
  const bannerCue = isOffline ? "Offline (last known)" : door.cue;
  if (handle.doorBannerEl.className !== bannerCls) {
    handle.doorBannerEl.className = bannerCls;
  }
  if (handle.doorTextEl.textContent !== door.text) {
    handle.doorTextEl.textContent = door.text;
  }
  if (handle.doorCueEl.textContent !== bannerCue) {
    handle.doorCueEl.textContent = bannerCue;
  }

  const showOtaReboot = canOtaRebootLevel(device.accessLevel);
  const fwUpdate = showOtaReboot
    ? availableFirmwareUpdate(device.meta?.firmwareVersion, latestFirmware.get(device.meta?.board ?? DEFAULT_OTA_BOARD))
    : null;
  handle.settingsUpdateDot.hidden = fwUpdate === null;
  handle.settingsBtn.title = fwUpdate ? `Settings (firmware v${fwUpdate} available)` : "Door settings";

  const lt = lastToggleSummary(device, toggleCtx.myUid, toggleCtx.userNames);
  const ltText = lt ? `Last toggled ${formatAgo(lt.atSec)}${lt.by ? ` by ${lt.by}` : ""} via ${lt.via}` : "";
  handle.lastToggleEl.hidden = !lt;
  setText(handle.lastToggleEl, ltText, exactTime(lt?.atSec));

  patchToggleStatus(handle, device, toggleCtx, nowMs);

  const showToggle = canToggleLevel(device.accessLevel);
  handle.toggleBtn.hidden = !showToggle;
  handle.actionsWrap.hidden = !showToggle;
  if (showToggle) {
    const cooldownUntil = cooldownUntilByDevice.get(device.id) || 0;
    const coolingDown = cooldownUntil > nowMs;
    handle.toggleBtn.disabled = coolingDown || isOffline;
    const nextLabel = isOffline
      ? "Device Offline"
      : coolingDown
        ? "Cooling down…"
        : "Toggle Garage Door";
    if (handle.toggleBtn.textContent !== nextLabel) {
      handle.toggleBtn.textContent = nextLabel;
    }
  }
}

export function renderDeviceSettings(
  container: HTMLElement,
  titleEl: HTMLElement,
  device: DeviceRecord,
  latestFirmware: ReadonlyMap<string, string | null>,
  actions: DeviceSettingsActions,
  isGlobalAdmin = false,
  pendingRevoke: PendingRevokeView | null = null
): void {
  const name = device.meta?.name || `Garage ${device.id}`;
  titleEl.textContent = `${name} Settings`;
  container.replaceChildren();

  const currentColor = normalizeDoorColor(device.ui?.color);
  const currentIcon = normalizeDoorIcon(device.ui?.icon);
  const canEditAppearance = canOtaRebootLevel(device.accessLevel);

  // 1. Appearance (Color & Icon)
  const appearanceCard = el("article", "card");
  appearanceCard.dataset.doorColor = currentColor;
  appearanceCard.append(el("h3", "subsection-title", "Appearance"));
  if (!canEditAppearance) {
    appearanceCard.append(el("p", "muted", "Ask an admin or device manager to change this door's color or icon."));
  }

  appearanceCard.append(el("p", "picker-label", "Color"));
  const colorGrid = el("div", "color-swatch-grid");
  for (const spec of DOOR_COLORS) {
    const btn = el("button", "color-swatch");
    btn.type = "button";
    btn.style.setProperty("--swatch-color", spec.light);
    btn.setAttribute("aria-label", spec.label);
    btn.title = spec.label;
    btn.setAttribute("aria-pressed", String(spec.id === currentColor));
    btn.disabled = !canEditAppearance;
    btn.addEventListener("click", () => {
      if (spec.id === currentColor) return;
      void actions.onUpdateUi(device.id, spec.id, currentIcon);
    });
    colorGrid.append(btn);
  }
  appearanceCard.append(colorGrid);

  appearanceCard.append(el("p", "picker-label", "Icon"));
  const iconGrid = el("div", "icon-picker-grid");
  for (const icon of DOOR_ICONS) {
    const btn = el("button", "icon-option");
    btn.type = "button";
    btn.setAttribute("aria-pressed", String(icon.id === currentIcon));
    btn.disabled = !canEditAppearance;
    btn.append(createDoorIconSvg(icon.id), el("span", undefined, icon.label));
    btn.addEventListener("click", () => {
      if (icon.id === currentIcon) return;
      void actions.onUpdateUi(device.id, currentColor, icon.id);
    });
    iconGrid.append(btn);
  }
  appearanceCard.append(iconGrid);
  container.append(appearanceCard);

  // 2. Maintenance actions (OTA, Reboot, Re-check LAN Keys)
  const showOtaReboot = canOtaRebootLevel(device.accessLevel);
  const showRecheck = canManageUsersLevel(device.accessLevel);
  const fwUpdate = showOtaReboot
    ? availableFirmwareUpdate(device.meta?.firmwareVersion, latestFirmware.get(device.meta?.board ?? DEFAULT_OTA_BOARD))
    : null;

  if (showOtaReboot || showRecheck) {
    const maintCard = el("article", "card");
    maintCard.append(el("h3", "subsection-title", "Maintenance"));
    const btnRow = el("div", "row");
    if (showOtaReboot) {
      const otaBtn = el(
        "button",
        fwUpdate ? "btn btn-primary btn-sm" : "btn btn-secondary btn-sm",
        fwUpdate ? `Update to v${fwUpdate}` : "Check OTA Update"
      );
      otaBtn.type = "button";
      otaBtn.addEventListener("click", () => actions.onConfirmedAction(device.id, name, "ota_update"));

      const rebootBtn = el("button", "btn btn-secondary btn-sm", "Reboot");
      rebootBtn.type = "button";
      rebootBtn.addEventListener("click", () => actions.onConfirmedAction(device.id, name, "reboot"));
      btnRow.append(otaBtn, rebootBtn);
    }
    if (showRecheck) {
      const recheckBtn = el("button", "btn btn-secondary btn-sm", "Re-check LAN Keys");
      recheckBtn.type = "button";
      recheckBtn.addEventListener("click", () => actions.onConfirmedAction(device.id, name, "lan_recheck"));
      btnRow.append(recheckBtn);
    }
    maintCard.append(btnRow);
    container.append(maintCard);
  }

  // 3. Device Info / Diagnostics
  const infoCard = el("article", "card");
  infoCard.append(el("h3", "subsection-title", "Device Info"));
  const dl = el("dl", "meta-list");
  const updated = formatUpdated(device.state?.updatedAtSec);
  const fwBase = device.meta?.firmwareVersion ? `v${device.meta.firmwareVersion}` : "—";
  const fwText = fwUpdate ? `${fwBase} (v${fwUpdate} available)` : fwBase;
  const fwDd = el("dd", fwUpdate ? "fw-update-available" : undefined, fwText);
  const ssid = device.state?.ssid?.trim();
  const rssiPart = device.state?.rssi !== undefined ? `${device.state.rssi} dBm` : undefined;
  const wifi = ssid && rssiPart ? `${ssid} (${rssiPart})` : (ssid ?? rssiPart ?? "—");
  const lastSeenDd = el("dd", undefined, updated.label);
  lastSeenDd.title = exactTime(device.state?.updatedAtSec);

  dl.append(
    el("dt", undefined, "Device ID"),
    el("dd", "mono", device.id),
    el("dt", undefined, "Last seen"),
    lastSeenDd,
    el("dt", undefined, "Firmware"),
    fwDd,
    el("dt", undefined, "Local IP"),
    el("dd", undefined, device.meta?.ip || "—"),
    el("dt", undefined, "WiFi"),
    el("dd", undefined, wifi)
  );
  if (device.commandAck?.status) {
    const ackTime = device.commandAck.handledAtSec
      ? timeFormatter.format(new Date(device.commandAck.handledAtSec * 1000))
      : "";
    dl.append(
      el("dt", undefined, "Last Ack"),
      el("dd", undefined, `${device.commandAck.status}${ackTime ? ` (${ackTime})` : ""}`)
    );
  }
  infoCard.append(dl);
  container.append(infoCard);

  // 4. Local-only settings note
  const lanCard = el("article", "card");
  lanCard.append(
    el("h3", "subsection-title", "Local Network Settings"),
    el(
      "p",
      "muted",
      "Device rename, WiFi network scan/management, reed sensor polarity, and local LAN key status are configured in the Android app while connected to home WiFi."
    )
  );
  container.append(lanCard);

  // 5. Reset / Revoke Device (Global Admin only)
  if (isGlobalAdmin) {
    const dangerCard = el("article", "card");
    dangerCard.append(el("h3", "subsection-title", "Reset / Revoke Device"));

    if (pendingRevoke && pendingRevoke.deviceId === device.id) {
      const box = el("div", "request-status-box");
      box.append(
        el(
          "p",
          "request-status-title",
          pendingRevoke.acked ? "Device acknowledged factory reset" : "Waiting for device to receive reset…"
        ),
        el(
          "p",
          "muted",
          pendingRevoke.acked
            ? "Ready to revoke and remove this device from Firebase."
            : `Revoke confirmation will open in ${pendingRevoke.remainingSec}s (or click Revoke Now).`
        )
      );
      const row = el("div", "row");
      const revokeNowBtn = el("button", "btn btn-danger btn-sm", "Revoke Now");
      revokeNowBtn.type = "button";
      revokeNowBtn.addEventListener("click", () => actions.onRevokeNow(device.id, name));
      const cancelBtn = el("button", "btn btn-secondary btn-sm", "Cancel Revoke");
      cancelBtn.type = "button";
      cancelBtn.addEventListener("click", () => actions.onCancelPendingRevoke());
      row.append(revokeNowBtn, cancelBtn);
      box.append(row);
      dangerCard.append(box);
    } else {
      const descriptions: Record<ResetLevel, string> = {
        device: "Wipes adoption, Firebase login, and LAN keys on the controller while keeping saved WiFi networks.",
        device_wifi: "Wipes everything on the controller including saved WiFi; it restarts into setup AP mode.",
        device_wifi_revoke:
          "Sends a full device + WiFi reset, waits briefly for the controller to receive it, then asks to confirm revoking and removing it from Firebase.",
        revoke_now:
          "Immediately revokes Firebase access and removes this door without waiting for the controller (use for offline or retired hardware).",
      };

      const field = el("div", "field");
      const label = document.createElement("label");
      label.htmlFor = "reset-level-select";
      label.textContent = "Reset level";
      const select = document.createElement("select");
      select.id = "reset-level-select";
      select.className = "level-select";
      const options: Array<[ResetLevel, string]> = [
        ["device", "Reset device (keep WiFi)"],
        ["device_wifi", "Reset device + WiFi"],
        ["device_wifi_revoke", "Reset device + WiFi + Revoke from cloud"],
        ["revoke_now", "Revoke from cloud now (no wait)"],
      ];
      for (const [val, text] of options) {
        const opt = document.createElement("option");
        opt.value = val;
        opt.textContent = text;
        select.append(opt);
      }
      field.append(label, select);

      const desc = el("p", "muted", descriptions.device);
      select.addEventListener("change", () => {
        desc.textContent = descriptions[select.value as ResetLevel];
      });

      const runBtn = el("button", "btn btn-danger btn-sm", "Continue");
      runBtn.type = "button";
      runBtn.addEventListener("click", () => {
        actions.onResetDevice(device.id, name, select.value as ResetLevel);
      });

      dangerCard.append(field, desc, runBtn);
    }
    container.append(dangerCard);
  }
}

export function renderDevices(
  container: HTMLElement,
  emptyEl: HTMLElement,
  devices: DeviceRecord[],
  cooldownUntilByDevice: Map<string, number>,
  actions: DeviceCardActions,
  toggleCtx: ToggleStatusContext = { myUid: undefined, userNames: new Map() },
  latestFirmware: ReadonlyMap<string, string | null> = new Map()
): void {
  if (devices.length === 0) {
    container.replaceChildren();
    emptyEl.hidden = false;
    return;
  }
  emptyEl.hidden = true;

  const existingById = new Map<string, DeviceCardHandle>();
  for (const child of Array.from(container.children)) {
    const elNode = child as HTMLElement;
    const id = elNode.dataset.deviceId;
    const handle = deviceCardHandles.get(elNode);
    if (id && handle) {
      existingById.set(id, handle);
    } else {
      elNode.remove();
    }
  }

  const incomingIds = new Set(devices.map((d) => d.id));
  for (const [id, handle] of existingById.entries()) {
    if (!incomingIds.has(id)) {
      handle.card.remove();
      existingById.delete(id);
    }
  }

  const nowMs = Date.now();
  devices.forEach((device, index) => {
    const handle = existingById.get(device.id) ?? createDeviceCard(device.id, actions);
    patchDeviceCard(handle, device, cooldownUntilByDevice, actions, nowMs, toggleCtx, latestFirmware);

    const currentAtIndex = container.children[index] as HTMLElement | undefined;
    if (currentAtIndex !== handle.card) {
      container.insertBefore(handle.card, currentAtIndex ?? null);
    }
  });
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

export interface UsersViewActions {
  onApproveRequest: (
    req: AccessRequestRecord,
    role: UserRole,
    grants: Record<string, DeviceAccessLevel>,
    existingUser: UserAccessRecord | null
  ) => Promise<void>;
  onDenyRequest: (req: AccessRequestRecord) => Promise<void>;
  onChangeRole: (user: UserAccessRecord, newRole: UserRole) => Promise<void>;
  onChangeDeviceLevel: (
    user: UserAccessRecord,
    deviceId: string,
    level: DeviceAccessLevel
  ) => Promise<void>;
  onRemoveUser: (user: UserAccessRecord) => Promise<void>;
}

function buildLevelSelect(
  id: string,
  value: DeviceAccessLevel,
  disabled: boolean,
  onChange?: (next: DeviceAccessLevel) => void
): HTMLSelectElement {
  const select = document.createElement("select");
  select.id = id;
  select.className = "level-select";
  select.disabled = disabled;
  for (const opt of DEVICE_ACCESS_LEVELS) {
    const option = document.createElement("option");
    option.value = opt.value;
    option.textContent = opt.label;
    option.selected = opt.value === value;
    select.append(option);
  }
  if (onChange) {
    select.addEventListener("change", () => {
      onChange(select.value as DeviceAccessLevel);
    });
  }
  return select;
}

/** Door name with its ID underneath in small muted text. */
function fillDeviceLabel(label: HTMLElement, deviceLabels: Map<string, string>, deviceId: string): void {
  const name = deviceLabels.get(deviceId);
  label.replaceChildren(name || deviceId);
  if (name) label.append(el("span", "perm-device-id", deviceId));
}

export function renderDeviceLevelSelects(
  container: HTMLElement,
  idPrefix: string,
  deviceLabels: Map<string, string>,
  managedDeviceIds: string[],
  initialByDevice: Record<string, DeviceAccessLevel> = {}
): Map<string, HTMLSelectElement> {
  container.replaceChildren();
  const controls = new Map<string, HTMLSelectElement>();

  if (managedDeviceIds.length === 0) {
    container.append(el("p", "muted", "No devices available to configure."));
    return controls;
  }

  for (const deviceId of managedDeviceIds) {
    const row = el("div", "perm-device-row");
    const selectId = `${idPrefix}-${deviceId}`;
    const label = document.createElement("label");
    label.htmlFor = selectId;
    label.className = "perm-device-title";
    fillDeviceLabel(label, deviceLabels, deviceId);

    const current = initialByDevice[deviceId] || "none";
    const select = buildLevelSelect(selectId, current, false);

    row.append(label, select);
    container.append(row);
    controls.set(deviceId, select);
  }

  return controls;
}

export function readDeviceLevelSelects(
  controls: Map<string, HTMLSelectElement>
): Record<string, DeviceAccessLevel> {
  const grants: Record<string, DeviceAccessLevel> = {};
  for (const [deviceId, select] of controls.entries()) {
    grants[deviceId] = select.value as DeviceAccessLevel;
  }
  return grants;
}

export function renderUsersView(
  requestsContainer: HTMLElement,
  requestsEmptyEl: HTMLElement,
  usersContainer: HTMLElement,
  usersEmptyEl: HTMLElement,
  actor: CurrentUserAccess,
  devices: DeviceRecord[],
  requests: AccessRequestRecord[],
  users: UserAccessRecord[],
  actions: UsersViewActions
): void {
  const deviceLabels = new Map<string, string>();
  for (const d of devices) {
    deviceLabels.set(d.id, d.meta?.name || `Garage ${d.id}`);
  }
  const allDeviceIds = devices.map((d) => d.id);
  const managedIds = getManagedDeviceIds(actor, allDeviceIds);

  const usersById = new Map<string, UserAccessRecord>(users.map((u) => [u.uid, u]));
  const levelLabel = (lvl: DeviceAccessLevel | undefined): string =>
    DEVICE_ACCESS_LEVELS.find((o) => o.value === lvl)?.label || String(lvl || "");

  // 1. Render pending access requests (the whole section hides when there are none)
  requestsContainer.replaceChildren();
  requestsEmptyEl.hidden = requests.length > 0;
  const requestsSection = requestsContainer.closest("section");
  if (requestsSection) requestsSection.hidden = requests.length === 0;

  for (const req of requests) {
    const existingUser = usersById.get(req.uid) || null;
    const card = el("article", "card user-card");
    const header = el("div", "user-card-header");
    const titleWrap = el("div");
    titleWrap.append(
      el("h4", "user-card-title", req.displayName || req.email || req.uid),
      el("div", "user-card-sub", `${req.email ? `${req.email} • ` : ""}UID: ${req.uid}`)
    );
    if (req.requestedDeviceId || req.requestedLevel) {
      const devName = req.requestedDeviceId
        ? `${deviceLabels.get(req.requestedDeviceId) || req.requestedDeviceId} (${req.requestedDeviceId})`
        : "Any door";
      const lvlText = req.requestedLevel ? levelLabel(req.requestedLevel) : "Toggle door";
      titleWrap.append(el("div", "user-card-sub", `Requested: ${devName} — ${lvlText}`));
    }
    if (req.requestedAtMs) {
      titleWrap.append(
        el("div", "user-card-sub", `Submitted: ${timeFormatter.format(new Date(req.requestedAtMs))}`)
      );
    }
    if (req.note) {
      titleWrap.append(el("div", "user-card-sub", `Note: ${req.note}`));
    }
    const kindPill = el(
      "span",
      `role-pill ${existingUser ? "role-pill-admin" : "role-pill-member"}`,
      existingUser ? "Existing Member" : "New User"
    );
    header.append(titleWrap, kindPill);
    card.append(header);

    let adminCheckbox: HTMLInputElement | null = null;
    const permGrid = el("div", "perm-device-grid");
    const defaultGrants: Record<string, DeviceAccessLevel> = {};
    for (const id of managedIds) {
      if (req.requestedDeviceId) {
        if (id === req.requestedDeviceId) {
          defaultGrants[id] = req.requestedLevel || "toggle";
        } else {
          defaultGrants[id] = existingUser?.devices[id] || "none";
        }
      } else {
        defaultGrants[id] = existingUser?.devices[id] || req.requestedLevel || "toggle";
      }
    }
    const controls = renderDeviceLevelSelects(
      permGrid,
      `req-lvl-${req.uid}`,
      deviceLabels,
      managedIds,
      defaultGrants
    );

    if (actor.isAdmin) {
      const adminRow = el("div", "checkbox-row");
      const cb = document.createElement("input");
      cb.type = "checkbox";
      cb.id = `req-admin-${req.uid}`;
      const lbl = document.createElement("label");
      lbl.htmlFor = cb.id;
      lbl.textContent = "Approve as Global Admin (full access to all devices & users)";
      cb.addEventListener("change", () => {
        permGrid.hidden = cb.checked;
      });
      adminRow.append(cb, lbl);
      card.append(adminRow);
      adminCheckbox = cb;
    }

    card.append(permGrid);

    const row = el("div", "row");
    const approveBtn = el("button", "btn btn-primary btn-sm", "Approve");
    approveBtn.type = "button";
    approveBtn.addEventListener("click", () => {
      const role: UserRole = adminCheckbox?.checked ? "admin" : "member";
      const grants = readDeviceLevelSelects(controls);
      approveBtn.disabled = true;
      void actions.onApproveRequest(req, role, grants, existingUser).finally(() => {
        approveBtn.disabled = false;
      });
    });

    const denyBtn = el("button", "btn btn-danger btn-sm", "Deny");
    denyBtn.type = "button";
    denyBtn.addEventListener("click", () => {
      void actions.onDenyRequest(req);
    });

    row.append(approveBtn, denyBtn);
    card.append(row);
    requestsContainer.append(card);
  }

  // 2. Render current authorized users
  usersContainer.replaceChildren();
  usersEmptyEl.hidden = users.length > 0;

  for (const user of users) {
    const isSelf = user.uid === actor.uid;
    const isTargetAdmin = user.role === "admin";

    const card = el("article", "card user-card");
    const header = el("div", "user-card-header");
    const titleWrap = el("div");
    const displayLabel = user.displayName || user.email || user.uid;
    titleWrap.append(
      el("h4", "user-card-title", isSelf ? `${displayLabel} (You)` : displayLabel),
      el("div", "user-card-sub", `${user.email ? `${user.email} • ` : ""}UID: ${user.uid}`)
    );

    const rolePill = el(
      "span",
      `role-pill ${isTargetAdmin ? "role-pill-admin" : "role-pill-member"}`,
      isTargetAdmin ? "Global Admin" : "Member"
    );
    header.append(titleWrap, rolePill);
    card.append(header);

    if (isTargetAdmin) {
      card.append(el("p", "hint", "Full control over all garage doors, OTA/reboot, and user management."));
    } else {
      const permGrid = el("div", "perm-device-grid");
      const userDeviceIds = actor.isAdmin
        ? Array.from(new Set([...managedIds, ...Object.keys(user.devices)])).sort()
        : managedIds;

      if (userDeviceIds.length === 0) {
        permGrid.append(el("p", "muted", "No manageable devices."));
      } else {
        for (const deviceId of userDeviceIds) {
          const curLevel: DeviceAccessLevel = user.devices[deviceId] || "none";
          const row = el("div", "perm-device-row");
          const selectId = `usr-lvl-${user.uid}-${deviceId}`;
          const label = document.createElement("label");
          label.htmlFor = selectId;
          label.className = "perm-device-title";
          fillDeviceLabel(label, deviceLabels, deviceId);

          const canEditThisDevice =
            (actor.isAdmin || actor.devices[deviceId] === "manage_users") && !isSelf;

          const select = buildLevelSelect(selectId, curLevel, !canEditThisDevice, (nextLevel) => {
            void actions.onChangeDeviceLevel(user, deviceId, nextLevel);
          });

          row.append(label, select);
          permGrid.append(row);
        }
      }
      card.append(permGrid);
    }

    if (actor.isAdmin && !isSelf) {
      const row = el("div", "row");
      const roleBtn = el(
        "button",
        "btn btn-secondary btn-sm",
        isTargetAdmin ? "Demote to Member" : "Promote to Global Admin"
      );
      roleBtn.type = "button";
      roleBtn.addEventListener("click", () => {
        void actions.onChangeRole(user, isTargetAdmin ? "member" : "admin");
      });

      const removeBtn = el("button", "btn btn-danger btn-sm", "Remove User");
      removeBtn.type = "button";
      removeBtn.addEventListener("click", () => {
        void actions.onRemoveUser(user);
      });

      row.append(roleBtn, removeBtn);
      card.append(row);
    }

    usersContainer.append(card);
  }
}
