import type { DeviceAction, DeviceRecord } from "./devices";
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
  onConfirmedAction: (deviceId: string, deviceName: string, action: Exclude<DeviceAction, "toggle">) => void;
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
  nameEl: HTMLElement;
  presenceEl: HTMLElement;
  doorBannerEl: HTMLElement;
  doorTextEl: HTMLElement;
  doorCueEl: HTMLElement;
  toggleStatusEl: HTMLElement;
  /** Toggle events already handled, so each "toggled by" status shows once. */
  shownToggleKeys: Set<string>;
  toggleStatusTimer: number | undefined;
  lastSeenDd: HTMLElement;
  lastToggleDd: HTMLElement;
  firmwareDd: HTMLElement;
  ipDd: HTMLElement;
  rssiDd: HTMLElement;
  ackDt: HTMLElement;
  ackDd: HTMLElement;
  actionsWrap: HTMLElement;
  toggleBtn: HTMLButtonElement;
  secondaryWrap: HTMLDetailsElement;
  toolsSummary: HTMLElement;
  otaBtn: HTMLButtonElement;
  rebootBtn: HTMLButtonElement;
  recheckBtn: HTMLButtonElement;
  deviceId: string;
  deviceName: string;
  actions: DeviceCardActions;
}

const deviceCardHandles = new WeakMap<HTMLElement, DeviceCardHandle>();

function createDeviceCard(deviceId: string, actions: DeviceCardActions): DeviceCardHandle {
  const card = el("article", "card device-card");
  card.dataset.deviceId = deviceId;

  const top = el("div", "device-top");
  const titleWrap = el("div", "device-title");
  const nameEl = el("h3", "device-name", "");
  // The "toggled by" status briefly takes the ID line's place, so it never needs space of its own.
  const subLine = el("div", "device-subline");
  const toggleStatusEl = el("div", "toggle-status", "\u00a0");
  toggleStatusEl.setAttribute("role", "status");
  subLine.append(el("div", "device-id", `ID: ${deviceId}`), toggleStatusEl);
  titleWrap.append(nameEl, subLine);

  const presenceEl = el("span", "presence-badge presence-offline", "Offline");
  top.append(titleWrap, presenceEl);

  const doorBannerEl = el("div", "door-banner door-unknown");
  const doorTextEl = el("span", undefined, "UNKNOWN");
  const doorCueEl = el("span", undefined, "? No reading");
  doorBannerEl.append(doorTextEl, doorCueEl);

  const dl = el("dl", "meta-list");
  const lastSeenDd = el("dd", undefined, "—");
  const lastToggleDd = el("dd", undefined, "—");
  const firmwareDd = el("dd", undefined, "—");
  const ipDd = el("dd", undefined, "—");
  const rssiDd = el("dd", undefined, "—");
  const ackDt = el("dt", undefined, "Last Ack");
  const ackDd = el("dd", undefined, "");
  ackDt.hidden = true;
  ackDd.hidden = true;
  dl.append(
    el("dt", undefined, "Last seen"),
    lastSeenDd,
    el("dt", undefined, "Last toggled"),
    lastToggleDd,
    el("dt", undefined, "Firmware"),
    firmwareDd,
    el("dt", undefined, "Local IP"),
    ipDd,
    el("dt", undefined, "WiFi"),
    rssiDd,
    ackDt,
    ackDd
  );

  const actionsWrap = el("div", "device-actions");
  const toggleBtn = el("button", "btn btn-primary btn-full", "Toggle Garage Door");
  toggleBtn.type = "button";

  // Maintenance actions sit behind a disclosure so the toggle stays the one obvious button.
  const secondaryWrap = el("details", "device-tools");
  const toolsSummary = el("summary", undefined, "Device tools");
  const toolsBody = el("div", "secondary-actions");
  const otaBtn = el("button", "btn btn-secondary btn-sm", "Check OTA Update");
  otaBtn.type = "button";
  const rebootBtn = el("button", "btn btn-secondary btn-sm", "Reboot");
  rebootBtn.type = "button";
  const recheckBtn = el("button", "btn btn-secondary btn-sm", "Re-check LAN Keys");
  recheckBtn.type = "button";

  toolsBody.append(otaBtn, rebootBtn, recheckBtn);
  secondaryWrap.append(toolsSummary, toolsBody);
  actionsWrap.append(toggleBtn, secondaryWrap);
  card.append(top, doorBannerEl, dl, actionsWrap);

  const handle: DeviceCardHandle = {
    card,
    nameEl,
    presenceEl,
    doorBannerEl,
    doorTextEl,
    doorCueEl,
    toggleStatusEl,
    shownToggleKeys: new Set<string>(),
    toggleStatusTimer: undefined,
    lastSeenDd,
    lastToggleDd,
    firmwareDd,
    ipDd,
    rssiDd,
    ackDt,
    ackDd,
    actionsWrap,
    toggleBtn,
    secondaryWrap,
    toolsSummary,
    otaBtn,
    rebootBtn,
    recheckBtn,
    deviceId,
    deviceName: `Garage ${deviceId}`,
    actions,
  };

  toggleBtn.addEventListener("click", () => {
    toggleBtn.disabled = true;
    toggleBtn.textContent = "Sending…";
    void handle.actions.onToggle(handle.deviceId);
  });
  otaBtn.addEventListener("click", () => {
    handle.actions.onConfirmedAction(handle.deviceId, handle.deviceName, "ota_update");
  });
  rebootBtn.addEventListener("click", () => {
    handle.actions.onConfirmedAction(handle.deviceId, handle.deviceName, "reboot");
  });
  recheckBtn.addEventListener("click", () => {
    handle.actions.onConfirmedAction(handle.deviceId, handle.deviceName, "lan_recheck");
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

  if (handle.nameEl.textContent !== name) {
    handle.nameEl.textContent = name;
  }

  const updated = formatUpdated(device.state?.updatedAtSec);
  const presence = toggleCtx.presence?.(device, updated.isOnline) ?? {
    online: updated.isOnline,
    checking: false,
    source: "heartbeat" as const,
  };
  const presenceCls = `presence-badge ${presence.online ? "presence-online" : "presence-offline"}`;
  const presenceText = (presence.online ? "Online" : "Offline") + (presence.checking ? " …" : "");
  const presenceTitle = presence.checking
    ? "Checking (ping sent)"
    : presence.source === "ping"
      ? presence.online
        ? "Answered the latest ping"
        : "No answer to the latest ping"
      : "From the 5-minute heartbeat";
  if (handle.presenceEl.title !== presenceTitle) handle.presenceEl.title = presenceTitle;
  if (handle.presenceEl.className !== presenceCls) {
    handle.presenceEl.className = presenceCls;
  }
  if (handle.presenceEl.textContent !== presenceText) {
    handle.presenceEl.textContent = presenceText;
  }

  const door = doorBadgeInfo(device.state?.door);
  if (handle.doorBannerEl.className !== door.cls) {
    handle.doorBannerEl.className = door.cls;
  }
  if (handle.doorTextEl.textContent !== door.text) {
    handle.doorTextEl.textContent = door.text;
  }
  if (handle.doorCueEl.textContent !== door.cue) {
    handle.doorCueEl.textContent = door.cue;
  }

  const showOtaReboot = canOtaRebootLevel(device.accessLevel);
  const fwUpdate = showOtaReboot
    ? availableFirmwareUpdate(device.meta?.firmwareVersion, latestFirmware.get(device.meta?.board ?? DEFAULT_OTA_BOARD))
    : null;
  const fwBase = device.meta?.firmwareVersion ? `v${device.meta.firmwareVersion}` : "—";
  const fw = fwUpdate ? `${fwBase} (v${fwUpdate} available)` : fwBase;
  handle.firmwareDd.classList.toggle("fw-update-available", fwUpdate !== null);
  const ip = device.meta?.ip || "—";
  const ssid = device.state?.ssid?.trim();
  const rssiPart = device.state?.rssi !== undefined ? `${device.state.rssi} dBm` : undefined;
  const wifi = ssid && rssiPart ? `${ssid} (${rssiPart})` : (ssid ?? rssiPart ?? "—");
  setText(handle.lastSeenDd, updated.label, exactTime(device.state?.updatedAtSec));
  const lt = lastToggleSummary(device, toggleCtx.myUid, toggleCtx.userNames);
  const ltText = lt ? `${formatAgo(lt.atSec)}${lt.by ? ` by ${lt.by}` : ""} via ${lt.via}` : "—";
  setText(handle.lastToggleDd, ltText, exactTime(lt?.atSec));
  if (handle.firmwareDd.textContent !== fw) handle.firmwareDd.textContent = fw;
  if (handle.ipDd.textContent !== ip) handle.ipDd.textContent = ip;
  if (handle.rssiDd.textContent !== wifi) handle.rssiDd.textContent = wifi;

  patchToggleStatus(handle, device, toggleCtx, nowMs);

  if (device.commandAck?.status) {
    const ackTime = device.commandAck.handledAtSec
      ? timeFormatter.format(new Date(device.commandAck.handledAtSec * 1000))
      : "";
    const ackText = `${device.commandAck.status}${ackTime ? ` (${ackTime})` : ""}`;
    handle.ackDt.hidden = false;
    handle.ackDd.hidden = false;
    if (handle.ackDd.textContent !== ackText) handle.ackDd.textContent = ackText;
  } else {
    handle.ackDt.hidden = true;
    handle.ackDd.hidden = true;
  }

  const showToggle = canToggleLevel(device.accessLevel);
  handle.toggleBtn.hidden = !showToggle;
  if (showToggle) {
    const cooldownUntil = cooldownUntilByDevice.get(device.id) || 0;
    const coolingDown = cooldownUntil > nowMs;
    handle.toggleBtn.disabled = coolingDown;
    const nextLabel = coolingDown ? "Cooling down…" : "Toggle Garage Door";
    if (handle.toggleBtn.textContent !== nextLabel) {
      handle.toggleBtn.textContent = nextLabel;
    }
  }

  const otaLabel = fwUpdate ? `Update to v${fwUpdate}` : "Check OTA Update";
  if (handle.otaBtn.textContent !== otaLabel) handle.otaBtn.textContent = otaLabel;
  const toolsLabel = fwUpdate ? "Device tools · update available" : "Device tools";
  if (handle.toolsSummary.textContent !== toolsLabel) handle.toolsSummary.textContent = toolsLabel;
  handle.toolsSummary.classList.toggle("fw-update-available", fwUpdate !== null);
  const showRecheck = canManageUsersLevel(device.accessLevel);
  handle.otaBtn.hidden = !showOtaReboot;
  handle.rebootBtn.hidden = !showOtaReboot;
  handle.recheckBtn.hidden = !showRecheck;
  handle.secondaryWrap.hidden = !showOtaReboot && !showRecheck;
  handle.actionsWrap.hidden = !showToggle && handle.secondaryWrap.hidden;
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
