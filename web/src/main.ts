import "./styles.css";

import type { User } from "firebase/auth";
import type { Unsubscribe } from "firebase/database";
import { formatAuthError, loginWithEmail, loginWithGoogle, logout, subscribeAuth } from "./auth";
import { sendDeviceCommand, subscribeDevices, type DeviceAction, type DeviceRecord } from "./devices";
import { projectId } from "./firebase";
import { openConfirmDialog, renderDevices } from "./ui";

const COOLDOWN_MS = 600;

function requireEl<T extends HTMLElement>(id: string): T {
  const node = document.getElementById(id);
  if (!node) {
    throw new Error(`Missing required DOM element #${id}`);
  }
  return node as T;
}

const statusBanner = requireEl<HTMLDivElement>("status-banner");
const userBar = requireEl<HTMLDivElement>("user-bar");
const userEmailEl = requireEl<HTMLSpanElement>("user-email");
const btnSignOut = requireEl<HTMLButtonElement>("btn-sign-out");

const viewLoading = requireEl<HTMLElement>("view-loading");
const viewAuth = requireEl<HTMLElement>("view-auth");
const viewNotAllowlisted = requireEl<HTMLElement>("view-not-allowlisted");
const viewDashboard = requireEl<HTMLElement>("view-dashboard");

const btnGoogleSignIn = requireEl<HTMLButtonElement>("btn-google-signin");
const loginForm = requireEl<HTMLFormElement>("login-form");
const emailInput = requireEl<HTMLInputElement>("email");
const passwordInput = requireEl<HTMLInputElement>("password");
const btnTogglePassword = requireEl<HTMLButtonElement>("btn-toggle-password");
const btnEmailSignIn = requireEl<HTMLButtonElement>("btn-email-signin");
const authErrorEl = requireEl<HTMLParagraphElement>("auth-error");

const pendingUidEl = requireEl<HTMLElement>("pending-uid");
const allowlistCliEl = requireEl<HTMLPreElement>("allowlist-cli");
const btnCopyUid = requireEl<HTMLButtonElement>("btn-copy-uid");
const btnRetryAccess = requireEl<HTMLButtonElement>("btn-retry-access");

const devicesGrid = requireEl<HTMLDivElement>("devices-grid");
const devicesEmpty = requireEl<HTMLDivElement>("devices-empty");

const confirmDialog = requireEl<HTMLDialogElement>("confirm-dialog");
const confirmTitle = requireEl<HTMLElement>("confirm-title");
const confirmMessage = requireEl<HTMLElement>("confirm-message");
const confirmSubmitBtn = requireEl<HTMLButtonElement>("confirm-submit-btn");

let currentUser: User | null = null;
let devicesUnsub: Unsubscribe | null = null;
let latestDevices: DeviceRecord[] = [];
const cooldownUntilByDevice = new Map<string, number>();
let statusTimer: number | undefined;

function showView(active: "loading" | "auth" | "not-allowlisted" | "dashboard"): void {
  viewLoading.hidden = active !== "loading";
  viewAuth.hidden = active !== "auth";
  viewNotAllowlisted.hidden = active !== "not-allowlisted";
  viewDashboard.hidden = active !== "dashboard";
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

function detachDevicesListener(): void {
  if (devicesUnsub) {
    devicesUnsub();
    devicesUnsub = null;
  }
  latestDevices = [];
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
    onConfirmedAction: (deviceId, deviceName, action: Exclude<DeviceAction, "toggle">) => {
      void handleConfirmedAction(deviceId, deviceName, action);
    },
    onCopySecret: (secret, deviceName) => {
      void navigator.clipboard
        .writeText(secret)
        .then(() => showStatus(`Copied localSecret for ${deviceName}.`))
        .catch(() => showStatus("Could not access clipboard."));
    },
  });
}

async function handleConfirmedAction(
  deviceId: string,
  deviceName: string,
  action: Exclude<DeviceAction, "toggle">
): Promise<void> {
  if (!currentUser) return;

  const isOta = action === "ota_update";
  const confirmed = await openConfirmDialog(confirmDialog, confirmTitle, confirmMessage, confirmSubmitBtn, {
    title: isOta ? `Check OTA update for ${deviceName}?` : `Reboot ${deviceName}?`,
    message: isOta
      ? "The device will check Firebase Hosting for a newer SHA-256 verified firmware image and restart only if a valid newer build is available."
      : "The ESP8266 will restart cleanly while keeping the garage relay de-energized.",
    confirmLabel: isOta ? "Check & Update" : "Reboot Device",
  });

  if (!confirmed) return;

  try {
    await sendDeviceCommand(deviceId, action, currentUser.uid);
    showStatus(isOta ? `OTA check requested for ${deviceName}.` : `Reboot command sent to ${deviceName}.`);
  } catch (err) {
    showStatus(`Command failed: ${err instanceof Error ? err.message : String(err)}`);
  }
}

function startDevicesSync(user: User): void {
  detachDevicesListener();
  showView("loading");

  devicesUnsub = subscribeDevices({
    onData: (devices) => {
      latestDevices = devices;
      showView("dashboard");
      rerenderDevices();
    },
    onPermissionDenied: () => {
      detachDevicesListener();
      pendingUidEl.textContent = user.uid;
      allowlistCliEl.textContent =
        `npx -y firebase-tools@latest database:set /accessControl/users/${user.uid} --data 'true' --project ${projectId} --force`;
      showView("not-allowlisted");
    },
    onError: (msg) => {
      showStatus(msg, 8000);
    },
  });
}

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

btnSignOut.addEventListener("click", async () => {
  detachDevicesListener();
  await logout();
  showStatus("Signed out.");
});

btnCopyUid.addEventListener("click", () => {
  if (!currentUser) return;
  void navigator.clipboard
    .writeText(currentUser.uid)
    .then(() => showStatus("Copied UID to clipboard."))
    .catch(() => showStatus("Could not access clipboard."));
});

btnRetryAccess.addEventListener("click", () => {
  if (currentUser) {
    startDevicesSync(currentUser);
  }
});

// Keep relative "Last seen" timestamps fresh every 30s while dashboard is visible.
window.setInterval(() => {
  if (!viewDashboard.hidden && latestDevices.length > 0) {
    rerenderDevices();
  }
}, 30_000);

subscribeAuth((user) => {
  currentUser = user;
  clearAuthError();

  if (!user) {
    detachDevicesListener();
    userBar.hidden = true;
    userEmailEl.textContent = "";
    showView("auth");
    return;
  }

  userBar.hidden = false;
  userEmailEl.textContent = user.email || user.displayName || user.uid;
  startDevicesSync(user);
});
