import "./styles.css";

import type { User } from "firebase/auth";
import type { Unsubscribe } from "firebase/database";
import { formatAuthError, loginWithEmail, loginWithGoogle, logout, subscribeAuth } from "./auth";
import {
  revokeAndRemoveDevice,
  sendDeviceCommand,
  newPingId,
  sendDevicePing,
  subscribeDevicesForAccess,
  updateDeviceUi,
  type DeviceRecord,
} from "./devices";
import {
  saveAndroidAppConfig,
  subscribeAndroidAppConfig,
  type AndroidAppConfig,
} from "./appConfig";
import { PresenceTracker } from "./presence";
import { projectId } from "./firebase";
import {
  ADOPTION_WINDOWS,
  DEFAULT_ADOPTION_WINDOW_MINUTES,
  approveAdoption,
  cleanupAdoptions,
  closeAdoption,
  openAdoptionInvite,
  subscribeAdoptions,
  type AdoptionInvite,
  type PendingAdoption,
} from "./adoption";
import { DEVICE_ID_PATTERN, SETUP_PASSWORD_PATTERN, adoptionProof, proofMatches } from "./adoptionProof";
import { DEFAULT_OTA_BOARD, latestFirmwareVersion } from "./firmwareUpdates";
import {
  openConfirmDialog,
  readDeviceLevelSelects,
  renderDeviceLevelSelects,
  renderDevices,
  renderDeviceSettings,
  renderUsersView,
  type ResetLevel,
} from "./ui";
import {
  applyDeviceGrants,
  approveAccessRequest,
  cancelAccessRequest,
  canManageUsersLevel,
  canOtaRebootLevel,
  denyAccessRequest,
  devicesNeedingLanRecheck,
  DEVICE_ACCESS_LEVELS,
  getManagedDeviceIds,
  removeUser,
  submitAccessRequest,
  subscribeAccessRequests,
  subscribeAllUsers,
  subscribeDeviceDirectory,
  subscribeSelfAccess,
  subscribeSelfAccessRequest,
  syncDeviceDirectory,
  updateUserDeviceLevel,
  updateUserRole,
  upsertUserByUid,
  type AccessRequestRecord,
  type CurrentUserAccess,
  type DeviceAccessLevel,
  type DeviceDirectoryEntry,
  type UserAccessRecord,
  type UserRole,
} from "./users";

const COOLDOWN_MS = 600;

function requireEl<T extends HTMLElement>(id: string): T {
  const node = document.getElementById(id);
  if (!node) {
    throw new Error(`Missing required DOM element #${id}`);
  }
  return node as T;
}

const statusBanner = requireEl<HTMLDivElement>("status-banner");
const btnSignOut = requireEl<HTMLButtonElement>("btn-sign-out");
const btnAllowlistSignOut = requireEl<HTMLButtonElement>("btn-allowlist-sign-out");

const mainNav = requireEl<HTMLElement>("main-nav");
const navDoors = requireEl<HTMLButtonElement>("nav-doors");
const navAndroidApp = requireEl<HTMLButtonElement>("nav-android-app");
const navAccount = requireEl<HTMLButtonElement>("nav-account");
const pendingRequestsBadge = requireEl<HTMLSpanElement>("pending-requests-badge");

const viewLoading = requireEl<HTMLElement>("view-loading");
const viewAuth = requireEl<HTMLElement>("view-auth");
const viewNotAllowlisted = requireEl<HTMLElement>("view-not-allowlisted");
const viewDashboard = requireEl<HTMLElement>("view-dashboard");
const viewDeviceSettings = requireEl<HTMLElement>("view-device-settings");
const viewAndroidApp = requireEl<HTMLElement>("view-android-app");
const viewAccount = requireEl<HTMLElement>("view-account");

const btnSettingsBack = requireEl<HTMLButtonElement>("btn-settings-back");
const settingsDeviceTitle = requireEl<HTMLElement>("settings-device-title");
const settingsContent = requireEl<HTMLDivElement>("settings-content");

const androidAppVersion = requireEl<HTMLParagraphElement>("android-app-version");
const androidAppNotes = requireEl<HTMLParagraphElement>("android-app-notes");
const androidAppUnavailable = requireEl<HTMLParagraphElement>("android-app-unavailable");
const androidAppPlayLink = requireEl<HTMLAnchorElement>("android-app-play-link");
const androidAppAdminSection = requireEl<HTMLDetailsElement>("android-app-admin-section");
const androidAppConfigForm = requireEl<HTMLFormElement>("android-app-config-form");
const cfgPlayUrlInput = requireEl<HTMLInputElement>("cfg-play-url");
const cfgAppVersionInput = requireEl<HTMLInputElement>("cfg-app-version");
const cfgAppNotesInput = requireEl<HTMLInputElement>("cfg-app-notes");
const cfgAppErrorEl = requireEl<HTMLParagraphElement>("cfg-app-error");
const btnSaveAppConfig = requireEl<HTMLButtonElement>("btn-save-app-config");

const accountDisplayName = requireEl<HTMLElement>("account-display-name");
const accountEmail = requireEl<HTMLElement>("account-email");
const accountRolePill = requireEl<HTMLElement>("account-role-pill");
const accountUid = requireEl<HTMLElement>("account-uid");
const btnAccountCopyUid = requireEl<HTMLButtonElement>("btn-account-copy-uid");
const accountAccessSummary = requireEl<HTMLDivElement>("account-access-summary");
const accountPendingRequest = requireEl<HTMLDivElement>("account-pending-request");
const accountPendingSummary = requireEl<HTMLParagraphElement>("account-pending-summary");
const btnAccountCancelRequest = requireEl<HTMLButtonElement>("btn-account-cancel-request");
const accountManagementSection = requireEl<HTMLDivElement>("account-management-section");

const btnGoogleSignIn = requireEl<HTMLButtonElement>("btn-google-signin");
const loginForm = requireEl<HTMLFormElement>("login-form");
const emailInput = requireEl<HTMLInputElement>("email");
const passwordInput = requireEl<HTMLInputElement>("password");
const btnTogglePassword = requireEl<HTMLButtonElement>("btn-toggle-password");
const btnEmailSignIn = requireEl<HTMLButtonElement>("btn-email-signin");
const authErrorEl = requireEl<HTMLParagraphElement>("auth-error");

const requestPendingBox = requireEl<HTMLDivElement>("request-pending-box");
const requestPendingSummary = requireEl<HTMLParagraphElement>("request-pending-summary");
const btnCancelRequest = requireEl<HTMLButtonElement>("btn-cancel-request");
const requestAccessForm = requireEl<HTMLFormElement>("request-access-form");
const reqDisplayNameInput = requireEl<HTMLInputElement>("req-display-name");
const reqDeviceSelect = requireEl<HTMLSelectElement>("req-device");
const reqLevelSelect = requireEl<HTMLSelectElement>("req-level");
const reqNoteInput = requireEl<HTMLInputElement>("req-note");
const requestErrorEl = requireEl<HTMLParagraphElement>("request-error");
const btnSubmitRequest = requireEl<HTMLButtonElement>("btn-submit-request");
const pendingUidEl = requireEl<HTMLElement>("pending-uid");
const allowlistCliEl = requireEl<HTMLPreElement>("allowlist-cli");
const btnCopyUid = requireEl<HTMLButtonElement>("btn-copy-uid");
const btnRetryAccess = requireEl<HTMLButtonElement>("btn-retry-access");

const btnRequestDoorAccess = requireEl<HTMLButtonElement>("btn-request-door-access");
const devicesGrid = requireEl<HTMLDivElement>("devices-grid");
const devicesEmpty = requireEl<HTMLDivElement>("devices-empty");

const requestDoorDialog = requireEl<HTMLDialogElement>("request-door-dialog");
const memberRequestForm = requireEl<HTMLFormElement>("member-request-form");
const memberReqDeviceSelect = requireEl<HTMLSelectElement>("member-req-device");
const memberReqLevelSelect = requireEl<HTMLSelectElement>("member-req-level");
const memberReqNoteInput = requireEl<HTMLInputElement>("member-req-note");
const memberReqErrorEl = requireEl<HTMLParagraphElement>("member-req-error");
const btnMemberReqCancel = requireEl<HTMLButtonElement>("btn-member-req-cancel");
const btnMemberReqSubmit = requireEl<HTMLButtonElement>("btn-member-req-submit");

const usersScopeHint = requireEl<HTMLParagraphElement>("users-scope-hint");
const adoptSection = requireEl<HTMLDetailsElement>("adopt-section");
const adoptForm = requireEl<HTMLFormElement>("adopt-form");
const adoptDeviceIdInput = requireEl<HTMLInputElement>("adopt-device-id");
const adoptPasswordInput = requireEl<HTMLInputElement>("adopt-password");
const adoptWindowSelect = requireEl<HTMLSelectElement>("adopt-window");
const adoptErrorEl = requireEl<HTMLParagraphElement>("adopt-error");
const btnAdoptOpen = requireEl<HTMLButtonElement>("btn-adopt-open");
const adoptList = requireEl<HTMLDivElement>("adopt-list");
const requestsList = requireEl<HTMLDivElement>("requests-list");
const requestsEmpty = requireEl<HTMLDivElement>("requests-empty");
const addUserForm = requireEl<HTMLFormElement>("add-user-form");
const addUserUidInput = requireEl<HTMLInputElement>("add-user-uid");
const addUserNameInput = requireEl<HTMLInputElement>("add-user-name");
const addUserEmailInput = requireEl<HTMLInputElement>("add-user-email");
const addUserAdminRow = requireEl<HTMLDivElement>("add-user-admin-row");
const addUserIsAdminCheckbox = requireEl<HTMLInputElement>("add-user-is-admin");
const addUserDevicesFieldset = requireEl<HTMLFieldSetElement>("add-user-devices-fieldset");
const addUserDevicesList = requireEl<HTMLDivElement>("add-user-devices-list");
const addUserErrorEl = requireEl<HTMLParagraphElement>("add-user-error");
const btnAddUser = requireEl<HTMLButtonElement>("btn-add-user");
const usersList = requireEl<HTMLDivElement>("users-list");
const usersEmpty = requireEl<HTMLDivElement>("users-empty");

const confirmDialog = requireEl<HTMLDialogElement>("confirm-dialog");
const confirmTitle = requireEl<HTMLElement>("confirm-title");
const confirmMessage = requireEl<HTMLElement>("confirm-message");
const confirmSubmitBtn = requireEl<HTMLButtonElement>("confirm-submit-btn");

let currentUser: User | null = null;
let currentAccess: CurrentUserAccess | null = null;
type MainTab = "dashboard" | "android-app" | "account";
let activeTab: MainTab = "dashboard";
let selectedSettingsDeviceId: string | null = null;
/** True once the user navigates in-app via pushState, so "← Doors" can pop history instead of stacking duplicates. */
let navigatedInApp = false;

let selfAccessUnsub: Unsubscribe | null = null;
let selfRequestUnsub: Unsubscribe | null = null;
let directoryUnsub: Unsubscribe | null = null;
let devicesUnsub: Unsubscribe | null = null;
let appConfigUnsub: Unsubscribe | null = null;
let latestAppConfig: AndroidAppConfig | null = null;
let usersUnsub: Unsubscribe | null = null;
let adoptionsUnsub: Unsubscribe | null = null;
let latestInvites: AdoptionInvite[] = [];
let latestPending: PendingAdoption[] = [];
/** Whether the last render had any adoption in progress; the section opens only when one starts. */
let adoptionsWereActive = false;
let adoptionCleanupDone = false;
/** Sticker passwords typed in this session, by device ID. Never written anywhere. */
const adoptPasswords = new Map<string, string>();
/** Proof check results by `${deviceId}:${uid}`: true = matches the sticker password. */
const adoptVerified = new Map<string, boolean>();
let requestsUnsub: Unsubscribe | null = null;

let latestDirectory: DeviceDirectoryEntry[] = [];
let latestSelfRequest: AccessRequestRecord | null = null;
let latestDevices: DeviceRecord[] = [];
/** Presence pings this session has sent (see presence.ts); reset on sign-out. */
let presenceTracker = new PresenceTracker();
/** Latest published firmware per OTA board, for the "update available" hint. */
const latestFirmwareByBoard = new Map<string, string | null>();
let latestUsers: UserAccessRecord[] = [];
let latestRequests: AccessRequestRecord[] = [];
let addUserControls = new Map<string, HTMLSelectElement>();

const cooldownUntilByDevice = new Map<string, number>();
let statusTimer: number | undefined;

const REVOKE_DELAY_SEC = 10;
let pendingRevokeState: {
  deviceId: string;
  deviceName: string;
  commandId: string;
  remainingSec: number;
  acked: boolean;
  timerId: number;
} | null = null;

function cancelPendingRevoke(): void {
  if (pendingRevokeState) {
    window.clearInterval(pendingRevokeState.timerId);
    pendingRevokeState = null;
    if (selectedSettingsDeviceId) rerenderDeviceSettings();
  }
}

type ViewName = "loading" | "auth" | "not-allowlisted" | "dashboard" | "device-settings" | "android-app" | "account";

function parseRouteHash(hash: string): { tab: MainTab; settingsDeviceId: string | null } {
  const clean = hash.replace(/^#\/?/, "").trim();
  const settingsMatch = /^doors\/([^/]+)\/settings$/.exec(clean);
  if (settingsMatch) {
    return { tab: "dashboard", settingsDeviceId: decodeURIComponent(settingsMatch[1]) };
  }
  if (clean === "android-app") {
    return { tab: "android-app", settingsDeviceId: null };
  }
  if (clean === "account") {
    return { tab: "account", settingsDeviceId: null };
  }
  return { tab: "dashboard", settingsDeviceId: null };
}

function buildRouteHash(tab: MainTab, settingsDeviceId: string | null): string {
  if (settingsDeviceId) {
    return `#doors/${encodeURIComponent(settingsDeviceId)}/settings`;
  }
  if (tab === "android-app") return "#android-app";
  if (tab === "account") return "#account";
  return "#doors";
}

function applyRoute(
  tab: MainTab,
  settingsDeviceId: string | null,
  historyMode: "push" | "replace" | "none"
): void {
  activeTab = tab;
  selectedSettingsDeviceId = settingsDeviceId;

  const targetHash = buildRouteHash(tab, settingsDeviceId);
  if (historyMode === "push" && window.location.hash !== targetHash) {
    window.history.pushState(null, "", targetHash);
    navigatedInApp = true;
  } else if (historyMode === "replace" && window.location.hash !== targetHash) {
    window.history.replaceState(null, "", targetHash);
  }

  if (settingsDeviceId) {
    if (latestDevices.some((d) => d.id === settingsDeviceId)) {
      rerenderDeviceSettings();
      showView("device-settings");
      return;
    }
    // Wait for devices to load if still empty; otherwise fall back to Doors.
    if (latestDevices.length > 0) {
      selectedSettingsDeviceId = null;
      window.history.replaceState(null, "", "#doors");
      showView("dashboard");
      return;
    }
    showView("device-settings");
    return;
  }

  if (tab === "android-app") {
    renderAndroidAppPage();
    showView("android-app");
  } else if (tab === "account") {
    renderAccountProfile();
    showView("account");
    if (currentAccess && canManageAnyUsers(currentAccess)) {
      refreshAddUserFormOptions();
      rerenderUsersView();
    }
  } else {
    showView("dashboard");
  }
}

function showView(active: ViewName): void {
  viewLoading.hidden = active !== "loading";
  viewAuth.hidden = active !== "auth";
  viewNotAllowlisted.hidden = active !== "not-allowlisted";
  viewDashboard.hidden = active !== "dashboard";
  viewDeviceSettings.hidden = active !== "device-settings";
  viewAndroidApp.hidden = active !== "android-app";
  viewAccount.hidden = active !== "account";

  const showNav =
    active === "dashboard" || active === "device-settings" || active === "android-app" || active === "account";
  mainNav.hidden = !showNav;
  navDoors.setAttribute("aria-current", active === "dashboard" || active === "device-settings" ? "page" : "false");
  navAndroidApp.setAttribute("aria-current", active === "android-app" ? "page" : "false");
  navAccount.setAttribute("aria-current", active === "account" ? "page" : "false");
}

function showStatus(message: string, durationMs = 3000): void {
  statusBanner.textContent = message;
  statusBanner.classList.add("is-visible");
  if (statusTimer !== undefined) {
    window.clearTimeout(statusTimer);
  }
  statusTimer = window.setTimeout(() => {
    statusBanner.classList.remove("is-visible");
  }, durationMs);
}

function clearAuthError(): void {
  authErrorEl.textContent = "";
  authErrorEl.hidden = true;
}

function showAuthError(msg: string): void {
  authErrorEl.textContent = msg;
  authErrorEl.hidden = false;
}

function clearInlineError(el: HTMLElement): void {
  el.textContent = "";
  el.hidden = true;
}

function showInlineError(el: HTMLElement, msg: string): void {
  el.textContent = msg;
  el.hidden = false;
}

function detachSelfAccessListener(): void {
  if (selfAccessUnsub) {
    selfAccessUnsub();
    selfAccessUnsub = null;
  }
}

function detachSelfRequestListener(): void {
  if (selfRequestUnsub) {
    selfRequestUnsub();
    selfRequestUnsub = null;
  }
  latestSelfRequest = null;
  accountPendingRequest.hidden = true;
}

function detachDirectoryListener(): void {
  if (directoryUnsub) {
    directoryUnsub();
    directoryUnsub = null;
  }
  latestDirectory = [];
}

function populateDeviceDirectorySelect(selectEl: HTMLSelectElement, includeAnyOption: boolean): void {
  const prev = selectEl.value;
  selectEl.replaceChildren();
  if (includeAnyOption || latestDirectory.length === 0) {
    const anyOpt = document.createElement("option");
    anyOpt.value = "";
    anyOpt.textContent =
      latestDirectory.length === 0 ? "Any door (none listed yet)" : "Any door / Let admin choose";
    selectEl.append(anyOpt);
  }
  for (const entry of latestDirectory) {
    const opt = document.createElement("option");
    opt.value = entry.id;
    opt.textContent = `${entry.name} (${entry.id})`;
    selectEl.append(opt);
  }
  if (prev && Array.from(selectEl.options).some((o) => o.value === prev)) {
    selectEl.value = prev;
  }
}

function describeRequestTarget(req: AccessRequestRecord): string {
  const devName = req.requestedDeviceId
    ? latestDirectory.find((d) => d.id === req.requestedDeviceId)?.name || req.requestedDeviceId
    : "Any door";
  const lvlLabel =
    DEVICE_ACCESS_LEVELS.find((o) => o.value === req.requestedLevel)?.label || "Toggle door";
  return `${devName} (${lvlLabel})`;
}

function renderSelfRequestBanners(): void {
  const req = latestSelfRequest;
  if (req) {
    const target = describeRequestTarget(req);
    const when = req.requestedAtMs ? ` • ${new Date(req.requestedAtMs).toLocaleString()}` : "";
    requestPendingBox.hidden = false;
    requestAccessForm.hidden = true;
    requestPendingSummary.textContent = `Requested ${target} as "${req.displayName || req.email}"${when}.`;

    const showOnAccount = Boolean(currentAccess && !currentAccess.isAdmin);
    accountPendingRequest.hidden = !showOnAccount;
    accountPendingSummary.textContent = `Requested ${target}${req.note ? ` — "${req.note}"` : ""}.`;
  } else {
    requestPendingBox.hidden = true;
    requestAccessForm.hidden = false;
    accountPendingRequest.hidden = true;
  }
}

function detachAppConfigListener(): void {
  if (appConfigUnsub) {
    appConfigUnsub();
    appConfigUnsub = null;
  }
  latestAppConfig = null;
  renderAndroidAppPage();
}

function renderAndroidAppPage(): void {
  const cfg = latestAppConfig;
  const hasUrl = Boolean(cfg?.playStoreUrl);
  androidAppPlayLink.hidden = !hasUrl;
  androidAppUnavailable.hidden = hasUrl;
  if (hasUrl && cfg?.playStoreUrl) {
    androidAppPlayLink.href = cfg.playStoreUrl;
  } else {
    androidAppPlayLink.href = "#";
  }

  androidAppVersion.hidden = !cfg?.versionName;
  androidAppVersion.textContent = cfg?.versionName ? `Latest version: ${cfg.versionName}` : "";

  androidAppNotes.hidden = !cfg?.notes;
  androidAppNotes.textContent = cfg?.notes || "";

  const isAdmin = Boolean(currentAccess?.isAdmin);
  androidAppAdminSection.hidden = !isAdmin;
  if (isAdmin && document.activeElement !== cfgPlayUrlInput && document.activeElement !== cfgAppVersionInput && document.activeElement !== cfgAppNotesInput) {
    cfgPlayUrlInput.value = cfg?.playStoreUrl || "";
    cfgAppVersionInput.value = cfg?.versionName || "";
    cfgAppNotesInput.value = cfg?.notes || "";
  }
}

function renderAccountProfile(): void {
  if (!currentUser || !currentAccess) return;
  const displayName =
    currentAccess.record.displayName || currentUser.displayName || currentUser.email || currentUser.uid;
  accountDisplayName.textContent = displayName;
  accountEmail.textContent = currentUser.email || currentAccess.record.email || "";
  accountUid.textContent = currentUser.uid;

  accountRolePill.textContent = currentAccess.isAdmin ? "Global Admin" : "Member";
  accountRolePill.className = `role-pill ${currentAccess.isAdmin ? "role-pill-admin" : "role-pill-member"}`;

  if (currentAccess.isAdmin) {
    accountAccessSummary.textContent = "Full access to all garage doors, settings, and user management.";
  } else {
    const entries = Object.entries(currentAccess.devices);
    if (entries.length === 0) {
      accountAccessSummary.textContent = "No doors assigned yet.";
    } else {
      const names = entries.map(([id, lvl]) => {
        const devName = latestDevices.find((d) => d.id === id)?.meta?.name || id;
        const lvlLabel = DEVICE_ACCESS_LEVELS.find((o) => o.value === lvl)?.label || lvl;
        return `${devName} (${lvlLabel})`;
      });
      accountAccessSummary.textContent = `Door access: ${names.join(", ")}.`;
    }
  }
}

function detachDevicesListener(): void {
  if (devicesUnsub) {
    devicesUnsub();
    devicesUnsub = null;
  }
  latestDevices = [];
  presenceTracker = new PresenceTracker();
}

/**
 * Pings every device that is due: no ping or pong from anyone within this viewer's randomized interval
 * (see presence.ts), so viewers share one ping instead of each sending their own. Fire-and-forget: a
 * ping has its own RTDB slot, so it never waits on or holds up a toggle.
 */
function pingDueDevices(): void {
  if (!currentUser || document.visibilityState !== "visible" || viewDashboard.hidden) return;
  const uid = currentUser.uid;
  const nowMs = Date.now();
  for (const device of latestDevices) {
    if (!presenceTracker.isDue(device.id, nowMs)) continue;
    const pingId = newPingId();
    presenceTracker.noteSent(device.id, pingId, nowMs);
    void sendDevicePing(device.id, uid, pingId).catch(() => {
      // Offline client or no rights: let the heartbeat decide instead of showing a false "offline".
      presenceTracker.forget(device.id, Date.now());
    });
  }
}

function detachManagementListeners(): void {
  if (adoptionsUnsub) {
    adoptionsUnsub();
    adoptionsUnsub = null;
  }
  latestInvites = [];
  latestPending = [];
  adoptionsWereActive = false;
  adoptSection.hidden = true;
  if (usersUnsub) {
    usersUnsub();
    usersUnsub = null;
  }
  if (requestsUnsub) {
    requestsUnsub();
    requestsUnsub = null;
  }
  latestUsers = [];
  latestRequests = [];
  pendingRequestsBadge.hidden = true;
  accountManagementSection.hidden = true;
}

function detachAllUserDataListeners(): void {
  detachSelfRequestListener();
  detachDirectoryListener();
  detachDevicesListener();
  detachAppConfigListener();
  detachManagementListeners();
  cancelPendingRevoke();
  selectedSettingsDeviceId = null;
  btnRequestDoorAccess.hidden = true;
  currentAccess = null;
}

function canManageAnyUsers(access: CurrentUserAccess | null): boolean {
  if (!access) return false;
  if (access.isAdmin) return true;
  return Object.values(access.devices).some((lvl) => canManageUsersLevel(lvl));
}

function rerenderDevices(): void {
  renderDevices(devicesGrid, devicesEmpty, latestDevices, cooldownUntilByDevice, {
    onToggle: async (deviceId) => {
      if (!currentUser) return;
      cooldownUntilByDevice.set(deviceId, Date.now() + COOLDOWN_MS);
      try {
        await sendDeviceCommand(deviceId, "toggle", currentUser.uid);
        showStatus("Toggle command sent.");
      } catch (err) {
        showStatus(`Failed to send toggle: ${err instanceof Error ? err.message : String(err)}`);
      } finally {
        rerenderDevices();
        window.setTimeout(() => rerenderDevices(), COOLDOWN_MS + 100);
      }
    },
    onOpenSettings: (deviceId) => {
      applyRoute("dashboard", deviceId, "push");
    },
  }, {
    myUid: currentUser?.uid,
    userNames: new Map(latestUsers.map((u) => [u.uid, u.displayName || u.email || "another user"])),
    presence: (device, heartbeatOnline) =>
      presenceTracker.presence(device.id, heartbeatOnline, device.pong?.id !== undefined, Date.now()),
  }, latestFirmwareByBoard);
}

function rerenderDeviceSettings(): void {
  if (!selectedSettingsDeviceId) return;
  const device = latestDevices.find((d) => d.id === selectedSettingsDeviceId);
  if (!device) {
    applyRoute(activeTab, null, "replace");
    return;
  }
  const revokeView =
    pendingRevokeState && pendingRevokeState.deviceId === device.id
      ? {
          deviceId: pendingRevokeState.deviceId,
          remainingSec: pendingRevokeState.remainingSec,
          acked: pendingRevokeState.acked,
        }
      : null;
  renderDeviceSettings(
    settingsContent,
    settingsDeviceTitle,
    device,
    latestFirmwareByBoard,
    {
      onUpdateUi: async (deviceId, color, icon) => {
        try {
          await updateDeviceUi(deviceId, { color, icon });
          showStatus("Door appearance saved.");
        } catch (err) {
          showStatus(`Failed to save appearance: ${err instanceof Error ? err.message : String(err)}`);
        }
      },
      onConfirmedAction: (deviceId, deviceName, action) => {
        void handleConfirmedAction(deviceId, deviceName, action);
      },
      onResetDevice: (deviceId, deviceName, level) => {
        void handleResetOrRevoke(deviceId, deviceName, level);
      },
      onRevokeNow: (deviceId, deviceName) => {
        cancelPendingRevoke();
        void promptConfirmRevoke(deviceId, deviceName);
      },
      onCancelPendingRevoke: () => {
        cancelPendingRevoke();
        showStatus("Cloud revoke cancelled.");
      },
    },
    Boolean(currentAccess?.isAdmin),
    revokeView
  );
}

async function promptConfirmRevoke(deviceId: string, deviceName: string): Promise<void> {
  if (!currentAccess?.isAdmin) return;
  const confirmed = await openConfirmDialog(confirmDialog, confirmTitle, confirmMessage, confirmSubmitBtn, {
    title: `Revoke & remove ${deviceName}?`,
    message:
      "This immediately revokes the device's Firebase credentials, deletes its RTDB node, and removes it from all users' dashboards.",
    confirmLabel: "Revoke & Remove",
  });
  if (!confirmed) return;
  try {
    await revokeAndRemoveDevice(deviceId, latestUsers);
    showStatus(`Revoked and removed ${deviceName}.`, 5000);
    if (selectedSettingsDeviceId === deviceId) {
      applyRoute("dashboard", null, "replace");
    }
  } catch (err) {
    showStatus(`Revoke failed: ${err instanceof Error ? err.message : String(err)}`, 8000);
  }
}

async function handleResetOrRevoke(deviceId: string, deviceName: string, level: ResetLevel): Promise<void> {
  if (!currentUser || !currentAccess?.isAdmin) return;
  if (level === "revoke_now") {
    await promptConfirmRevoke(deviceId, deviceName);
    return;
  }

  const keepWifi = level === "device";
  const confirmed = await openConfirmDialog(confirmDialog, confirmTitle, confirmMessage, confirmSubmitBtn, {
    title: keepWifi ? `Reset ${deviceName} (keep WiFi)?` : `Reset ${deviceName} + WiFi?`,
    message: keepWifi
      ? "The controller will wipe its adoption, Firebase login, and LAN keys while keeping saved WiFi networks, then reboot."
      : "The controller will wipe its adoption, Firebase login, LAN keys, and all saved WiFi networks, then reboot into setup AP mode.",
    confirmLabel: keepWifi ? "Reset Device" : "Reset Device + WiFi",
  });
  if (!confirmed) return;

  try {
    const action = keepWifi ? "factory_reset_keep_wifi" : "factory_reset";
    const commandId = await sendDeviceCommand(deviceId, action, currentUser.uid);
    if (level !== "device_wifi_revoke") {
      showStatus(`Reset command sent to ${deviceName}.`, 5000);
      return;
    }

    cancelPendingRevoke();
    showStatus(`Reset sent to ${deviceName}. Waiting ${REVOKE_DELAY_SEC}s before revoke…`, 4000);
    const timerId = window.setInterval(() => {
      if (!pendingRevokeState || pendingRevokeState.deviceId !== deviceId) return;
      pendingRevokeState.remainingSec -= 1;
      if (pendingRevokeState.remainingSec <= 0) {
        cancelPendingRevoke();
        void promptConfirmRevoke(deviceId, deviceName);
      } else if (selectedSettingsDeviceId === deviceId) {
        rerenderDeviceSettings();
      }
    }, 1000);
    pendingRevokeState = {
      deviceId,
      deviceName,
      commandId,
      remainingSec: REVOKE_DELAY_SEC,
      acked: false,
      timerId,
    };
    if (selectedSettingsDeviceId === deviceId) rerenderDeviceSettings();
  } catch (err) {
    showStatus(`Reset command failed: ${err instanceof Error ? err.message : String(err)}`, 8000);
  }
}

/** Looks up the published firmware for boards of devices this user can update; re-renders on change. */
async function refreshLatestFirmware(): Promise<void> {
  const boards = new Set(
    latestDevices.filter((d) => canOtaRebootLevel(d.accessLevel)).map((d) => d.meta?.board ?? DEFAULT_OTA_BOARD)
  );
  let changed = false;
  for (const board of boards) {
    const version = await latestFirmwareVersion(board);
    if (latestFirmwareByBoard.get(board) !== version) {
      latestFirmwareByBoard.set(board, version);
      changed = true;
    }
  }
  if (changed) {
    rerenderDevices();
    if (selectedSettingsDeviceId) rerenderDeviceSettings();
  }
}

function refreshAddUserFormOptions(): void {
  if (!currentAccess) return;
  addUserAdminRow.hidden = !currentAccess.isAdmin;
  if (!currentAccess.isAdmin) {
    addUserIsAdminCheckbox.checked = false;
  }
  addUserDevicesFieldset.hidden = addUserIsAdminCheckbox.checked;

  const labels = new Map<string, string>();
  const allIds: string[] = [];
  for (const d of latestDevices) {
    labels.set(d.id, d.meta?.name || `Garage ${d.id}`);
    allIds.push(d.id);
  }
  const managedIds = getManagedDeviceIds(currentAccess, allIds);
  const defaults: Record<string, DeviceAccessLevel> = {};
  for (const id of managedIds) {
    defaults[id] = "toggle";
  }
  addUserControls = renderDeviceLevelSelects(
    addUserDevicesList,
    "add-user-lvl",
    labels,
    managedIds,
    defaults
  );
}

function rerenderUsersView(): void {
  if (!currentAccess) return;
  const actor = currentAccess;

  usersScopeHint.textContent = actor.isAdmin
    ? "Global Admin: manage all users, global roles, and per-device permissions."
    : "Device Manager: manage non-admin members for the door(s) you manage.";

  const count = latestRequests.length;
  pendingRequestsBadge.textContent = String(count);
  pendingRequestsBadge.hidden = count === 0;

  renderUsersView(
    requestsList,
    requestsEmpty,
    usersList,
    usersEmpty,
    actor,
    latestDevices,
    latestRequests,
    latestUsers,
    {
      onApproveRequest: async (req, role, grants, existingUser) => {
        try {
          await approveAccessRequest(actor.uid, req, role, grants, existingUser);
          showStatus(`Approved ${req.displayName || req.email || req.uid}.`);
          if (existingUser) {
            // Approving never removes grants ("none" is skipped) but can lower a level.
            const applied = Object.fromEntries(Object.entries(grants).filter(([, lvl]) => lvl !== "none"));
            await recheckLanAfterAccessChange(existingUser, {
              role: role === "admin" ? "admin" : existingUser.role,
              devices: role === "admin" ? existingUser.devices : applyDeviceGrants(existingUser.devices, applied),
            });
          }
        } catch (err) {
          showStatus(`Approval failed: ${err instanceof Error ? err.message : String(err)}`);
        }
      },
      onDenyRequest: async (req) => {
        const confirmed = await openConfirmDialog(confirmDialog, confirmTitle, confirmMessage, confirmSubmitBtn, {
          title: "Deny access request?",
          message: `Remove the pending request from ${req.displayName || req.email || req.uid}?`,
          confirmLabel: "Deny Request",
        });
        if (!confirmed) return;
        try {
          await denyAccessRequest(req.uid);
          showStatus("Access request denied.");
        } catch (err) {
          showStatus(`Failed to deny request: ${err instanceof Error ? err.message : String(err)}`);
        }
      },
      onChangeRole: async (user, newRole) => {
        if (newRole === "member") {
          const confirmed = await openConfirmDialog(confirmDialog, confirmTitle, confirmMessage, confirmSubmitBtn, {
            title: `Demote ${user.displayName || user.email || user.uid}?`,
            message: "This user will lose Global Admin privileges and only retain any per-device permissions assigned to them.",
            confirmLabel: "Demote to Member",
          });
          if (!confirmed) return;
        }
        try {
          await updateUserRole(user.uid, newRole);
          showStatus(`Updated role to ${newRole}.`);
          await recheckLanAfterAccessChange(user, { role: newRole, devices: user.devices });
        } catch (err) {
          showStatus(`Role update failed: ${err instanceof Error ? err.message : String(err)}`);
        }
      },
      onChangeDeviceLevel: async (user, deviceId, level) => {
        try {
          await updateUserDeviceLevel(user.uid, deviceId, level);
          showStatus(`Updated access level for ${user.displayName || user.email || user.uid}.`);
          await recheckLanAfterAccessChange(user, {
            role: user.role,
            devices: applyDeviceGrants(user.devices, { [deviceId]: level }),
          });
        } catch (err) {
          showStatus(`Permission update failed: ${err instanceof Error ? err.message : String(err)}`);
          rerenderUsersView();
        }
      },
      onRemoveUser: async (user) => {
        const confirmed = await openConfirmDialog(confirmDialog, confirmTitle, confirmMessage, confirmSubmitBtn, {
          title: `Remove ${user.displayName || user.email || user.uid}?`,
          message: "This revokes all Firebase access for this account immediately.",
          confirmLabel: "Remove User",
        });
        if (!confirmed) return;
        try {
          await removeUser(user.uid);
          showStatus("User removed.");
          await recheckLanAfterAccessChange(user, null);
        } catch (err) {
          showStatus(`Remove failed: ${err instanceof Error ? err.message : String(err)}`);
        }
      },
    }
  );
}

/**
 * After a user's access is reduced, sends lan_recheck to every device where their level went
 * down, so the device revokes or downgrades their LAN key now instead of at its hourly check.
 */
async function recheckLanAfterAccessChange(
  before: UserAccessRecord,
  after: Pick<UserAccessRecord, "role" | "devices"> | null
): Promise<void> {
  if (!currentUser) return;
  const allDeviceIds = new Set([...latestDevices.map((d) => d.id), ...latestDirectory.map((d) => d.id)]);

  // Per-user LAN keys: the device re-checks every key now instead of at its next hourly check.
  const recheckFailed: string[] = [];
  for (const deviceId of devicesNeedingLanRecheck(before, after, allDeviceIds)) {
    try {
      await sendDeviceCommand(deviceId, "lan_recheck", currentUser.uid);
    } catch {
      recheckFailed.push(deviceId);
    }
  }
  if (recheckFailed.length > 0) {
    showStatus(
      `Access updated, but the LAN key re-check failed on: ${recheckFailed.join(", ")}. Those doors catch up when they reconnect, or within an hour.`
    );
  }
}

async function handleConfirmedAction(
  deviceId: string,
  deviceName: string,
  action: "ota_update" | "reboot" | "lan_recheck"
): Promise<void> {
  if (!currentUser) return;

  const dialogs: Record<"ota_update" | "reboot" | "lan_recheck", { title: string; message: string; confirmLabel: string; sent: string }> = {
    ota_update: {
      title: `Check OTA update for ${deviceName}?`,
      message:
        "The device will check Firebase Hosting for a newer firmware image and install it only if its SHA-256 and release signature are valid.",
      confirmLabel: "Check & Update",
      sent: `OTA check requested for ${deviceName}.`,
    },
    reboot: {
      title: `Reboot ${deviceName}?`,
      message: "The controller will restart cleanly while keeping the garage relay de-energized.",
      confirmLabel: "Reboot Device",
      sent: `Reboot command sent to ${deviceName}.`,
    },
    lan_recheck: {
      title: `Re-check LAN keys on ${deviceName}?`,
      message:
        "The device checks every user's LAN key against their current access now, revoking or downgrading any that changed.",
      confirmLabel: "Re-check",
      sent: `LAN key re-check requested for ${deviceName}.`,
    },
  };
  const dialog = dialogs[action];
  const confirmed = await openConfirmDialog(confirmDialog, confirmTitle, confirmMessage, confirmSubmitBtn, dialog);

  if (!confirmed) return;

  try {
    await sendDeviceCommand(deviceId, action, currentUser.uid);
    showStatus(dialog.sent);
  } catch (err) {
    showStatus(`Command failed: ${err instanceof Error ? err.message : String(err)}`);
  }
}

function enterNotAllowlistedState(user: User): void {
  detachDevicesListener();
  detachAppConfigListener();
  detachManagementListeners();
  cancelPendingRevoke();
  selectedSettingsDeviceId = null;
  btnRequestDoorAccess.hidden = true;
  activeTab = "dashboard";

  pendingUidEl.textContent = user.uid;
  const bootstrapJson = JSON.stringify({
    role: "admin",
    email: user.email || "",
    displayName: user.displayName || user.email || "Owner",
  });
  allowlistCliEl.textContent =
    `npx -y firebase-tools@16.0.0 database:set /accessControl/users/${user.uid} --data '${bootstrapJson}' --project ${projectId} --force`;

  if (!reqDisplayNameInput.value) {
    reqDisplayNameInput.value = user.displayName || user.email || "";
  }
  populateDeviceDirectorySelect(reqDeviceSelect, true);
  clearInlineError(requestErrorEl);
  showView("not-allowlisted");
  renderSelfRequestBanners();
}

function enterAuthorizedState(user: User, access: CurrentUserAccess): void {
  currentAccess = access;
  btnRequestDoorAccess.hidden = access.isAdmin;

  const initialRoute = parseRouteHash(window.location.hash);
  activeTab = initialRoute.tab;
  selectedSettingsDeviceId = initialRoute.settingsDeviceId;
  const canonicalHash = buildRouteHash(activeTab, selectedSettingsDeviceId);
  if (window.location.hash !== canonicalHash) {
    window.history.replaceState(null, "", canonicalHash);
  }

  const canManage = canManageAnyUsers(access);
  accountManagementSection.hidden = !canManage;

  detachAppConfigListener();
  appConfigUnsub = subscribeAndroidAppConfig({
    onConfig: (cfg) => {
      latestAppConfig = cfg;
      renderAndroidAppPage();
    },
    onError: (msg) => showStatus(msg, 6000),
  });
  renderAndroidAppPage();
  renderAccountProfile();

  detachDevicesListener();
  devicesUnsub = subscribeDevicesForAccess(access, {
    onData: (devices) => {
      latestDevices = devices;
      const nowMs = Date.now();
      for (const d of devices) presenceTracker.observe(d.id, d.ping?.id, d.pong?.id, nowMs);
      if (access.isAdmin) {
        void syncDeviceDirectory(
          devices.map((d) => ({ id: d.id, name: d.meta?.name || `Garage ${d.id}` })),
          latestDirectory
        ).catch(() => {});
      }
      showView(selectedSettingsDeviceId ? "device-settings" : activeTab);
      rerenderDevices();
      if (pendingRevokeState) {
        const target = devices.find((d) => d.id === pendingRevokeState!.deviceId);
        if (
          target?.commandAck?.id === pendingRevokeState.commandId &&
          target.commandAck.status === "factory_resetting"
        ) {
          const { deviceId, deviceName } = pendingRevokeState;
          cancelPendingRevoke();
          void promptConfirmRevoke(deviceId, deviceName);
        }
      }
      if (selectedSettingsDeviceId) rerenderDeviceSettings();
      renderAccountProfile();
      pingDueDevices();
      void refreshLatestFirmware();
      renderSelfRequestBanners();
      if (canManage) {
        refreshAddUserFormOptions();
        rerenderUsersView();
      }
    },
    onPermissionDenied: () => {
      enterNotAllowlistedState(user);
    },
    onError: (msg) => {
      showStatus(msg, 8000);
    },
  });

  detachManagementListeners();
  if (canManage) {
    accountManagementSection.hidden = false;
    usersUnsub = subscribeAllUsers({
      onUsers: (users) => {
        latestUsers = users;
        rerenderUsersView();
      },
      onError: (msg) => showStatus(msg, 6000),
    });
    requestsUnsub = subscribeAccessRequests({
      onRequests: (requests) => {
        latestRequests = requests;
        rerenderUsersView();
      },
      onError: (msg) => showStatus(msg, 6000),
    });
    refreshAddUserFormOptions();
    if (access.isAdmin) startAdoptionSync();
  }
  renderSelfRequestBanners();
}

// ---- Self-registering adoption (design phase 3) ------------------------------------------------

for (const w of ADOPTION_WINDOWS) {
  const opt = document.createElement("option");
  opt.value = String(w.minutes);
  opt.textContent = w.label;
  opt.selected = w.minutes === DEFAULT_ADOPTION_WINDOW_MINUTES;
  adoptWindowSelect.append(opt);
}

function startAdoptionSync(): void {
  adoptSection.hidden = false;
  adoptionCleanupDone = false;
  let invitesLoaded = false;
  let pendingLoaded = false;
  adoptionsUnsub = subscribeAdoptions({
    onInvites: (invites) => {
      latestInvites = invites;
      invitesLoaded = true;
      afterAdoptionsLoaded();
    },
    onPending: (pending) => {
      latestPending = pending;
      pendingLoaded = true;
      afterAdoptionsLoaded();
    },
    onError: (msg) => showStatus(msg, 6000),
  });
  function afterAdoptionsLoaded(): void {
    if (invitesLoaded && pendingLoaded && !adoptionCleanupDone) {
      adoptionCleanupDone = true;
      void cleanupAdoptions(latestInvites, latestPending);
    }
    void verifyPendingProofs().then(renderAdoptions);
  }
}

async function verifyPendingProofs(): Promise<void> {
  for (const p of latestPending) {
    const password = adoptPasswords.get(p.deviceId);
    const key = `${p.deviceId}:${p.uid}`;
    if (!password || adoptVerified.has(key)) continue;
    adoptVerified.set(key, proofMatches(await adoptionProof(password, p.deviceId, p.uid), p.proof));
  }
}

function renderAdoptions(): void {
  adoptList.replaceChildren();
  const ids = new Set([...latestInvites.map((i) => i.deviceId), ...latestPending.map((p) => p.deviceId)]);
  // The section is collapsed by default and opens when an adoption starts. Later renders leave it
  // alone, so an admin can still collapse it while the adoption runs.
  const adoptionsActive = ids.size > 0;
  if (adoptionsActive && !adoptionsWereActive) adoptSection.open = true;
  adoptionsWereActive = adoptionsActive;
  for (const deviceId of Array.from(ids).sort()) {
    const invite = latestInvites.find((i) => i.deviceId === deviceId);
    const pending = latestPending.find((p) => p.deviceId === deviceId);
    const card = document.createElement("div");
    card.className = "card";

    const title = document.createElement("p");
    const strong = document.createElement("strong");
    strong.textContent = `Device ${deviceId}`;
    title.append(strong);
    const status = document.createElement("span");
    status.className = "muted";
    if (invite) {
      const open = invite.expiresAtMs > Date.now();
      status.textContent = open
        ? ` · window open until ${new Date(invite.expiresAtMs).toLocaleTimeString()}`
        : " · window expired";
    }
    title.append(status);
    card.append(title);

    const actions = document.createElement("div");
    actions.className = "btn-row";
    if (!pending) {
      const wait = document.createElement("p");
      wait.className = "muted";
      wait.textContent =
        "Waiting for the device: join its setup WiFi, save your home WiFi on its page, and it registers itself.";
      card.append(wait);
    } else {
      const key = `${pending.deviceId}:${pending.uid}`;
      const verified = adoptVerified.get(key);
      const info = document.createElement("p");
      const fw = pending.firmwareVersion ? ` · firmware ${pending.firmwareVersion}` : "";
      const ip = pending.ip ? ` at ${pending.ip}` : "";
      info.textContent = `Registered${ip}${fw}. `;
      const proof = document.createElement("strong");
      if (verified === true) proof.textContent = "Sticker password verified.";
      else if (verified === false) proof.textContent = "Proof does NOT match the sticker password. Do not approve.";
      else proof.textContent = "Confirm the local IP above before approving, or verify with the sticker password.";
      info.append(proof);
      card.append(info);

      if (verified === undefined) {
        const verifyRow = document.createElement("div");
        verifyRow.className = "btn-row";
        const pw = document.createElement("input");
        pw.type = "text";
        pw.className = "mono";
        pw.maxLength = 16;
        pw.spellcheck = false;
        pw.autocapitalize = "none";
        pw.placeholder = "Optional: sticker password";
        pw.autocomplete = "off";
        const check = document.createElement("button");
        check.type = "button";
        check.className = "btn btn-sm btn-secondary";
        check.textContent = "Verify";
        check.addEventListener("click", () => {
          const value = pw.value.trim().toLowerCase();
          if (!SETUP_PASSWORD_PATTERN.test(value)) {
            showStatus("The setup WiFi password is 16 hex characters (0-9, a-f).", 5000);
            return;
          }
          adoptPasswords.set(deviceId, value);
          void verifyPendingProofs().then(renderAdoptions);
        });
        verifyRow.append(pw, check);
        card.append(verifyRow);
      }

      if (verified !== false) {
        const name = document.createElement("input");
        name.type = "text";
        name.maxLength = 64;
        name.placeholder = "Door name";
        name.value = latestDirectory.find((d) => d.id === deviceId)?.name ?? "";
        const approve = document.createElement("button");
        approve.type = "button";
        approve.className = "btn btn-sm btn-primary";
        approve.textContent = "Approve";
        approve.addEventListener("click", async () => {
          approve.disabled = true;
          try {
            await approveAdoption(pending, name.value);
            adoptPasswords.delete(deviceId);
            showStatus(`Adopted ${name.value.trim() || deviceId}. It comes online within about 15 seconds.`, 6000);
          } catch (e) {
            approve.disabled = false;
            showStatus(`Approving failed: ${e instanceof Error ? e.message : String(e)}`, 8000);
          }
        });
        actions.append(name, approve);
      }
    }
    const cancel = document.createElement("button");
    cancel.type = "button";
    cancel.className = "btn btn-sm";
    cancel.textContent = pending ? "Reject" : "Cancel";
    cancel.addEventListener("click", async () => {
      try {
        await closeAdoption(deviceId);
        adoptPasswords.delete(deviceId);
      } catch (e) {
        showStatus(`Could not close it: ${e instanceof Error ? e.message : String(e)}`, 8000);
      }
    });
    actions.append(cancel);
    card.append(actions);
    adoptList.append(card);
  }
}

adoptForm.addEventListener("submit", async (event) => {
  event.preventDefault();
  adoptErrorEl.hidden = true;
  const deviceId = adoptDeviceIdInput.value.trim().toLowerCase();
  const password = adoptPasswordInput.value.trim().toLowerCase();
  const minutes = Number(adoptWindowSelect.value) || DEFAULT_ADOPTION_WINDOW_MINUTES;
  let error = "";
  if (!DEVICE_ID_PATTERN.test(deviceId)) error = "The device ID is 6 hex characters (0-9, a-f), as on the sticker.";
  else if (password && !SETUP_PASSWORD_PATTERN.test(password)) {
    error = "If provided, the setup WiFi password must be 16 hex characters (0-9, a-f).";
  } else if (!currentUser) error = "Not signed in.";
  if (error) {
    adoptErrorEl.textContent = error;
    adoptErrorEl.hidden = false;
    return;
  }
  btnAdoptOpen.disabled = true;
  try {
    await openAdoptionInvite(deviceId, minutes, currentUser!.uid);
    if (password) adoptPasswords.set(deviceId, password);
    else adoptPasswords.delete(deviceId);
    adoptForm.reset();
    adoptWindowSelect.value = String(DEFAULT_ADOPTION_WINDOW_MINUTES);
    showStatus(`Adoption window open for ${deviceId}.`, 4000);
  } catch (e) {
    adoptErrorEl.textContent = `Could not open the window: ${e instanceof Error ? e.message : String(e)}`;
    adoptErrorEl.hidden = false;
  } finally {
    btnAdoptOpen.disabled = false;
  }
});

function startAccessSync(user: User): void {
  detachSelfAccessListener();
  detachAllUserDataListeners();
  showView("loading");

  directoryUnsub = subscribeDeviceDirectory({
    onDirectory: (entries) => {
      latestDirectory = entries;
      populateDeviceDirectorySelect(reqDeviceSelect, true);
      populateDeviceDirectorySelect(memberReqDeviceSelect, false);
      renderSelfRequestBanners();
    },
    onError: () => {},
  });

  selfRequestUnsub = subscribeSelfAccessRequest(user.uid, {
    onRequest: (req) => {
      latestSelfRequest = req;
      renderSelfRequestBanners();
    },
    onError: (msg) => {
      showStatus(msg, 6000);
    },
  });

  selfAccessUnsub = subscribeSelfAccess(user, {
    onAccess: (access) => {
      if (!access) {
        currentAccess = null;
        enterNotAllowlistedState(user);
        return;
      }
      enterAuthorizedState(user, access);
    },
    onError: (msg) => {
      showStatus(msg, 8000);
      enterNotAllowlistedState(user);
    },
  });
}

// Primary navigation handlers
navDoors.addEventListener("click", () => {
  if (!currentAccess) return;
  applyRoute("dashboard", null, "push");
});

navAndroidApp.addEventListener("click", () => {
  if (!currentAccess) return;
  applyRoute("android-app", null, "push");
});

navAccount.addEventListener("click", () => {
  if (!currentAccess) return;
  applyRoute("account", null, "push");
});

btnSettingsBack.addEventListener("click", () => {
  if (!currentAccess) return;
  if (navigatedInApp && window.history.length > 1) {
    window.history.back();
  } else {
    applyRoute("dashboard", null, "replace");
  }
});

function syncViewFromLocation(): void {
  if (!currentAccess) return;
  const route = parseRouteHash(window.location.hash);
  applyRoute(route.tab, route.settingsDeviceId, "none");
}

window.addEventListener("popstate", syncViewFromLocation);
window.addEventListener("hashchange", syncViewFromLocation);

androidAppConfigForm.addEventListener("submit", async (event) => {
  event.preventDefault();
  if (!currentAccess?.isAdmin) return;
  clearInlineError(cfgAppErrorEl);
  btnSaveAppConfig.disabled = true;
  try {
    await saveAndroidAppConfig({
      playStoreUrl: cfgPlayUrlInput.value,
      versionName: cfgAppVersionInput.value,
      notes: cfgAppNotesInput.value,
    });
    showStatus("Play Store link saved.");
  } catch (err) {
    showInlineError(cfgAppErrorEl, err instanceof Error ? err.message : "Failed to save Play Store link.");
  } finally {
    btnSaveAppConfig.disabled = false;
  }
});

// Accessible password visibility toggle
btnTogglePassword.addEventListener("click", () => {
  const revealed = passwordInput.type === "text";
  passwordInput.type = revealed ? "password" : "text";
  btnTogglePassword.setAttribute("aria-pressed", String(!revealed));
  btnTogglePassword.textContent = revealed ? "Show" : "Hide";
});

// Clear field errors on input
emailInput.addEventListener("input", () => {
  emailInput.removeAttribute("aria-invalid");
  clearAuthError();
});
passwordInput.addEventListener("input", () => {
  passwordInput.removeAttribute("aria-invalid");
  clearAuthError();
});

loginForm.addEventListener("submit", async (event) => {
  event.preventDefault();
  clearAuthError();

  if (!emailInput.checkValidity()) {
    emailInput.setAttribute("aria-invalid", "true");
    showAuthError("Please enter a valid email address.");
    emailInput.focus();
    return;
  }
  if (!passwordInput.checkValidity()) {
    passwordInput.setAttribute("aria-invalid", "true");
    showAuthError("Please enter your password (at least 6 characters).");
    passwordInput.focus();
    return;
  }

  btnEmailSignIn.disabled = true;
  btnGoogleSignIn.disabled = true;
  try {
    await loginWithEmail(emailInput.value.trim(), passwordInput.value);
    passwordInput.value = "";
  } catch (err) {
    showAuthError(formatAuthError(err));
  } finally {
    btnEmailSignIn.disabled = false;
    btnGoogleSignIn.disabled = false;
  }
});

btnGoogleSignIn.addEventListener("click", async () => {
  clearAuthError();
  btnGoogleSignIn.disabled = true;
  btnEmailSignIn.disabled = true;
  try {
    await loginWithGoogle();
  } catch (err) {
    showAuthError(formatAuthError(err));
  } finally {
    btnGoogleSignIn.disabled = false;
    btnEmailSignIn.disabled = false;
  }
});

async function handleSignOut(): Promise<void> {
  detachSelfAccessListener();
  detachAllUserDataListeners();
  navigatedInApp = false;
  if (window.location.hash) {
    window.history.replaceState(null, "", window.location.pathname + window.location.search);
  }
  await logout();
  showStatus("Signed out.");
}

btnSignOut.addEventListener("click", () => {
  void handleSignOut();
});

btnAllowlistSignOut.addEventListener("click", () => {
  void handleSignOut();
});

// Request access handlers
reqDisplayNameInput.addEventListener("input", () => {
  reqDisplayNameInput.removeAttribute("aria-invalid");
  clearInlineError(requestErrorEl);
});

requestAccessForm.addEventListener("submit", async (event) => {
  event.preventDefault();
  if (!currentUser) return;
  clearInlineError(requestErrorEl);

  const name = reqDisplayNameInput.value.trim();
  if (!name) {
    reqDisplayNameInput.setAttribute("aria-invalid", "true");
    showInlineError(requestErrorEl, "Please enter your name.");
    reqDisplayNameInput.focus();
    return;
  }

  btnSubmitRequest.disabled = true;
  try {
    const requestedDeviceId = reqDeviceSelect.value || undefined;
    const requestedLevel = reqLevelSelect.value as Exclude<DeviceAccessLevel, "none">;
    await submitAccessRequest(
      currentUser.uid,
      currentUser.email || "",
      name,
      reqNoteInput.value,
      requestedDeviceId,
      requestedLevel
    );
    showStatus("Access request sent.");
  } catch (err) {
    showInlineError(requestErrorEl, err instanceof Error ? err.message : "Failed to submit request.");
  } finally {
    btnSubmitRequest.disabled = false;
  }
});

async function handleCancelOwnRequest(triggerBtn: HTMLButtonElement): Promise<void> {
  if (!currentUser) return;
  triggerBtn.disabled = true;
  try {
    await cancelAccessRequest(currentUser.uid);
    showStatus("Access request cancelled.");
  } catch (err) {
    showStatus(`Failed to cancel request: ${err instanceof Error ? err.message : String(err)}`);
  } finally {
    triggerBtn.disabled = false;
  }
}

btnCancelRequest.addEventListener("click", () => {
  void handleCancelOwnRequest(btnCancelRequest);
});

btnAccountCancelRequest.addEventListener("click", () => {
  void handleCancelOwnRequest(btnAccountCancelRequest);
});

btnRequestDoorAccess.addEventListener("click", () => {
  populateDeviceDirectorySelect(memberReqDeviceSelect, false);
  clearInlineError(memberReqErrorEl);
  memberReqNoteInput.value = "";
  requestDoorDialog.showModal();
});

btnMemberReqCancel.addEventListener("click", () => {
  requestDoorDialog.close();
});

memberRequestForm.addEventListener("submit", async (event) => {
  event.preventDefault();
  if (!currentUser) return;
  clearInlineError(memberReqErrorEl);

  const requestedDeviceId = memberReqDeviceSelect.value || undefined;
  const requestedLevel = memberReqLevelSelect.value as Exclude<DeviceAccessLevel, "none">;
  const displayName =
    currentAccess?.record.displayName || currentUser.displayName || currentUser.email || currentUser.uid;

  btnMemberReqSubmit.disabled = true;
  try {
    await submitAccessRequest(
      currentUser.uid,
      currentUser.email || "",
      displayName,
      memberReqNoteInput.value,
      requestedDeviceId,
      requestedLevel
    );
    requestDoorDialog.close();
    showStatus("Door access request sent.");
  } catch (err) {
    showInlineError(memberReqErrorEl, err instanceof Error ? err.message : "Failed to submit request.");
  } finally {
    btnMemberReqSubmit.disabled = false;
  }
});

function copyCurrentUid(): void {
  if (!currentUser) return;
  void navigator.clipboard
    .writeText(currentUser.uid)
    .then(() => showStatus("Copied UID to clipboard."))
    .catch(() => showStatus("Could not access clipboard."));
}

btnCopyUid.addEventListener("click", copyCurrentUid);
btnAccountCopyUid.addEventListener("click", copyCurrentUid);

btnRetryAccess.addEventListener("click", () => {
  if (currentUser) {
    startAccessSync(currentUser);
  }
});

// Add user by UID handlers
addUserIsAdminCheckbox.addEventListener("change", () => {
  addUserDevicesFieldset.hidden = addUserIsAdminCheckbox.checked;
});

addUserUidInput.addEventListener("input", () => {
  addUserUidInput.removeAttribute("aria-invalid");
  clearInlineError(addUserErrorEl);
});

addUserForm.addEventListener("submit", async (event) => {
  event.preventDefault();
  if (!currentAccess) return;
  clearInlineError(addUserErrorEl);

  const uid = addUserUidInput.value.trim();
  if (!uid) {
    addUserUidInput.setAttribute("aria-invalid", "true");
    showInlineError(addUserErrorEl, "Firebase UID is required.");
    addUserUidInput.focus();
    return;
  }
  if (addUserEmailInput.value.trim() && !addUserEmailInput.checkValidity()) {
    addUserEmailInput.setAttribute("aria-invalid", "true");
    showInlineError(addUserErrorEl, "Please enter a valid email address.");
    addUserEmailInput.focus();
    return;
  }

  const role: UserRole =
    currentAccess.isAdmin && addUserIsAdminCheckbox.checked ? "admin" : "member";
  const grants = readDeviceLevelSelects(addUserControls);
  const existing = latestUsers.find((u) => u.uid === uid) || null;

  btnAddUser.disabled = true;
  try {
    await upsertUserByUid(
      currentAccess.uid,
      uid,
      {
        email: addUserEmailInput.value,
        displayName: addUserNameInput.value,
      },
      role,
      grants,
      existing
    );
    addUserForm.reset();
    addUserDevicesFieldset.hidden = false;
    refreshAddUserFormOptions();
    showStatus(`Saved access for ${uid}.`);
    if (existing) {
      await recheckLanAfterAccessChange(existing, {
        role: role === "admin" ? "admin" : existing.role,
        devices: role === "admin" ? existing.devices : applyDeviceGrants(existing.devices, grants),
      });
    }
  } catch (err) {
    showInlineError(addUserErrorEl, err instanceof Error ? err.message : "Failed to save user.");
  } finally {
    btnAddUser.disabled = false;
  }
});

// Keep relative "Last seen" timestamps fresh every 30s while dashboard is visible.
window.setInterval(() => {
  if (!viewDashboard.hidden && latestDevices.length > 0) {
    rerenderDevices();
    void refreshLatestFirmware();
  }
}, 30_000);

// Presence: every 2 s, ping devices that are due and redraw, so a ping that goes unanswered (ours or
// anyone's) flips to Offline without waiting for new data. Rendering only patches what changed.
window.setInterval(() => {
  if (viewDashboard.hidden || document.visibilityState !== "visible" || latestDevices.length === 0) return;
  pingDueDevices();
  rerenderDevices();
}, 2_000);
document.addEventListener("visibilitychange", () => {
  if (document.visibilityState === "visible") pingDueDevices();
});

// Web build stamp (vite.config.ts), so you can tell which deploy a browser is running.
function showBuildInfo(): void {
  const el = document.getElementById("build-info");
  if (!el) return;
  const built = new Date(__BUILD_INFO__.builtAt);
  const when = Number.isNaN(built.getTime()) ? "" : ` · built ${built.toLocaleString()}`;
  el.textContent = `Web ${__BUILD_INFO__.commit}${__BUILD_INFO__.dirty ? "+dirty" : ""}${when}`;
  el.title = __BUILD_INFO__.builtAt;
}
showBuildInfo();

subscribeAuth((user) => {
  currentUser = user;
  clearAuthError();

  if (!user) {
    detachSelfAccessListener();
    detachAllUserDataListeners();
    mainNav.hidden = true;
    showView("auth");
    return;
  }

  startAccessSync(user);
});
