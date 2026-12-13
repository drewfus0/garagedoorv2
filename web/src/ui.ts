import type { DeviceAction, DeviceRecord } from "./devices";
import {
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

    // Primary Toggle button (respects 300ms cooldown + per-device access level)
    const actionsWrap = el("div", "device-actions");
    if (canToggleLevel(device.accessLevel)) {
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
      actionsWrap.append(toggleBtn);
    }

    // Secondary actions row (OTA/Reboot require ota_reboot+ level; Copy Secret requires localSecret)
    const secondary = el("div", "secondary-actions");

    if (canOtaRebootLevel(device.accessLevel)) {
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
    }

    if (device.localSecret) {
      const secret = device.localSecret;
      const copyBtn = el("button", "btn btn-secondary btn-sm", "Copy Local Secret");
      copyBtn.type = "button";
      copyBtn.addEventListener("click", () => {
        actions.onCopySecret(secret, name);
      });
      secondary.append(copyBtn);
    }

    if (secondary.childElementCount > 0) {
      actionsWrap.append(secondary);
    }
    if (actionsWrap.childElementCount > 0) {
      card.append(top, doorBanner, dl, actionsWrap);
    } else {
      card.append(top, doorBanner, dl);
    }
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
    label.textContent = `${deviceLabels.get(deviceId) || deviceId} (${deviceId})`;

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

  // 1. Render pending access requests
  requestsContainer.replaceChildren();
  requestsEmptyEl.hidden = requests.length > 0;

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
          label.textContent = `${deviceLabels.get(deviceId) || deviceId} (${deviceId})`;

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
