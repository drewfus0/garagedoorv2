import { readFileSync } from "node:fs";
import { resolve, dirname } from "node:path";
import { fileURLToPath } from "node:url";
import { describe, it, before, after, beforeEach } from "node:test";
import {
  initializeTestEnvironment,
  assertFails,
  assertSucceeds,
} from "@firebase/rules-unit-testing";
import { ref, get, set, update, remove, serverTimestamp } from "firebase/database";

const __dirname = dirname(fileURLToPath(import.meta.url));
const RULES_PATH = resolve(__dirname, "../database.rules.json");

const PROJECT_ID = "demo-garagedoor-v2";
const USER_UID = "user-alice"; // legacy `true` admin
const STRUCTURED_ADMIN_UID = "user-admin2";
const TOGGLE_MEMBER_UID = "user-toggle";
const OTA_MEMBER_UID = "user-ota";
const MANAGER_UID = "user-manager";
const UNAUTHORIZED_UID = "user-eve";
const DEVICE_A_UID = "device-uid-a";
const DEVICE_B_UID = "device-uid-b";
const DEVICE_A_ID = "garage-a1b2c3";
const DEVICE_B_ID = "garage-d4e5f6";
const VALID_LOCAL_SECRET = "a".repeat(64);

let testEnv;

before(async () => {
  testEnv = await initializeTestEnvironment({
    projectId: PROJECT_ID,
    database: {
      host: "127.0.0.1",
      port: 9000,
      rules: readFileSync(RULES_PATH, "utf8"),
    },
  });
});

after(async () => {
  if (testEnv) {
    await testEnv.cleanup();
  }
});

beforeEach(async () => {
  await testEnv.clearDatabase();
  await testEnv.withSecurityRulesDisabled(async (context) => {
    const db = context.database();
    await set(ref(db, "/"), {
      accessControl: {
        users: {
          [USER_UID]: true,
          [STRUCTURED_ADMIN_UID]: {
            role: "admin",
            email: "admin2@example.com",
            displayName: "Admin Two",
            addedAtMs: 1730000000000,
            addedBy: USER_UID,
          },
          [TOGGLE_MEMBER_UID]: {
            role: "member",
            email: "toggle@example.com",
            displayName: "Toggle Member",
            devices: {
              [DEVICE_A_ID]: "toggle",
            },
          },
          [OTA_MEMBER_UID]: {
            role: "member",
            email: "ota@example.com",
            displayName: "OTA Member",
            devices: {
              [DEVICE_A_ID]: "ota_reboot",
            },
          },
          [MANAGER_UID]: {
            role: "member",
            email: "manager@example.com",
            displayName: "Device A Manager",
            devices: {
              [DEVICE_A_ID]: "manage_users",
            },
          },
        },
        managers: {
          [MANAGER_UID]: {
            [DEVICE_A_ID]: true,
          },
        },
        devices: {
          [DEVICE_A_UID]: DEVICE_A_ID,
          [DEVICE_B_UID]: DEVICE_B_ID,
        },
      },
      deviceDirectory: {
        [DEVICE_A_ID]: { name: "Main Garage" },
        [DEVICE_B_ID]: { name: "Workshop Garage" },
      },
      accessRequests: {
        [UNAUTHORIZED_UID]: {
          email: "eve@example.com",
          displayName: "Eve",
          requestedDeviceId: DEVICE_A_ID,
          requestedLevel: "toggle",
          note: "Please grant access",
          requestedAtMs: 1730000050000,
        },
      },
      devices: {
        [DEVICE_A_ID]: {
          meta: {
            name: "Main Garage",
            firmwareVersion: "2.0.0",
            ip: "192.168.1.50",
            bootAtSec: 1730000000,
          },
          state: {
            door: "closed",
            updatedAtSec: 1730000100,
          },
          localSecret: VALID_LOCAL_SECRET,
        },
        [DEVICE_B_ID]: {
          meta: {
            name: "Workshop Garage",
            firmwareVersion: "2.0.0",
          },
          state: {
            door: "open",
            updatedAtSec: 1730000200,
          },
          localSecret: "b".repeat(64),
        },
      },
    });
  });
});

describe("Unauthenticated & unauthorized access", () => {
  it("denies all reads and writes for unauthenticated clients", async () => {
    const db = testEnv.unauthenticatedContext().database();
    await assertFails(get(ref(db, "/")));
    await assertFails(get(ref(db, "/accessControl")));
    await assertFails(get(ref(db, "/accessRequests")));
    await assertFails(get(ref(db, "/devices")));
    await assertFails(get(ref(db, `/devices/${DEVICE_A_ID}/state`)));
    await assertFails(
      set(ref(db, `/devices/${DEVICE_A_ID}/command`), {
        id: "cmd-12345678",
        action: "toggle",
        requestedAtMs: serverTimestamp(),
        requestedBy: "anon",
      })
    );
  });

  it("denies device and admin reads/writes for non-allowlisted users, but allows own access record & accessRequest", async () => {
    const db = testEnv.authenticatedContext(UNAUTHORIZED_UID).database();
    await assertFails(get(ref(db, "/accessControl")));
    await assertFails(get(ref(db, "/accessControl/users")));
    await assertFails(get(ref(db, "/accessRequests")));
    await assertFails(get(ref(db, "/devices")));
    await assertFails(get(ref(db, `/devices/${DEVICE_A_ID}`)));
    await assertFails(
      set(ref(db, `/devices/${DEVICE_A_ID}/command`), {
        id: "cmd-12345678",
        action: "toggle",
        requestedAtMs: serverTimestamp(),
        requestedBy: UNAUTHORIZED_UID,
      })
    );

    // Can read names-only /deviceDirectory, own user record, and manage own accessRequest
    await assertSucceeds(get(ref(db, "/deviceDirectory")));
    await assertFails(set(ref(db, `/deviceDirectory/${DEVICE_A_ID}`), { name: "Hacked" }));
    await assertSucceeds(get(ref(db, `/accessControl/users/${UNAUTHORIZED_UID}`)));
    await assertSucceeds(get(ref(db, `/accessRequests/${UNAUTHORIZED_UID}`)));
    await assertSucceeds(
      set(ref(db, `/accessRequests/${UNAUTHORIZED_UID}`), {
        email: "eve@example.com",
        displayName: "Eve Updated",
        requestedDeviceId: DEVICE_A_ID,
        requestedLevel: "ota_reboot",
        note: "Hello",
        requestedAtMs: serverTimestamp(),
      })
    );
    await assertFails(
      set(ref(db, `/accessRequests/${UNAUTHORIZED_UID}`), {
        email: "eve@example.com",
        displayName: "Eve",
        requestedDeviceId: DEVICE_A_ID,
        requestedLevel: "admin",
        requestedAtMs: serverTimestamp(),
      })
    );
    await assertSucceeds(remove(ref(db, `/accessRequests/${UNAUTHORIZED_UID}`)));

    // Cannot read or write another user's accessRequest or self-promote
    await assertFails(get(ref(db, "/accessRequests/other-user")));
    await assertFails(
      set(ref(db, "/accessRequests/other-user"), {
        email: "x@example.com",
        requestedAtMs: serverTimestamp(),
      })
    );
    await assertFails(set(ref(db, `/accessControl/users/${UNAUTHORIZED_UID}`), true));
  });
});

describe("Global Admin permissions (legacy true & structured role: admin)", () => {
  it("can read /devices, /accessControl/users, /accessRequests, and send any command", async () => {
    for (const adminUid of [USER_UID, STRUCTURED_ADMIN_UID]) {
      const db = testEnv.authenticatedContext(adminUid).database();
      await assertSucceeds(get(ref(db, "/devices")));
      await assertSucceeds(get(ref(db, `/devices/${DEVICE_A_ID}/localSecret`)));
      await assertSucceeds(get(ref(db, "/accessControl/users")));
      await assertSucceeds(get(ref(db, "/accessRequests")));
      await assertSucceeds(
        set(ref(db, `/devices/${DEVICE_A_ID}/command`), {
          id: `cmd-${adminUid}-123456`,
          action: "ota_update",
          requestedAtMs: serverTimestamp(),
          requestedBy: adminUid,
        })
      );
    }
  });

  it("cannot read /accessControl/devices or write /accessControl root", async () => {
    const db = testEnv.authenticatedContext(USER_UID).database();
    await assertFails(get(ref(db, "/accessControl")));
    await assertFails(get(ref(db, "/accessControl/devices")));
    await assertFails(get(ref(db, `/accessControl/devices/${DEVICE_A_UID}`)));
    await assertFails(set(ref(db, "/accessControl"), {}));
    await assertFails(set(ref(db, "/accessControl/devices"), {}));
  });

  it("can onboard users, grant permissions, and delete handled requests, but cannot self-delete or self-demote", async () => {
    const db = testEnv.authenticatedContext(STRUCTURED_ADMIN_UID).database();

    // Self-delete and self-demote are blocked
    await assertFails(remove(ref(db, `/accessControl/users/${STRUCTURED_ADMIN_UID}`)));
    await assertFails(set(ref(db, `/accessControl/users/${STRUCTURED_ADMIN_UID}/role`), "member"));

    // Can self-upgrade legacy true or update own displayName while keeping admin role
    await assertSucceeds(
      set(ref(db, `/accessControl/users/${STRUCTURED_ADMIN_UID}`), {
        role: "admin",
        email: "admin2@example.com",
        displayName: "Admin Two Updated",
        addedAtMs: serverTimestamp(),
        addedBy: STRUCTURED_ADMIN_UID,
      })
    );

    // Approve Eve as a member with manage_users on Device B (atomic multi-path update)
    await assertSucceeds(
      update(ref(db, "/"), {
        [`accessControl/users/${UNAUTHORIZED_UID}`]: {
          role: "member",
          email: "eve@example.com",
          displayName: "Eve",
          addedAtMs: serverTimestamp(),
          addedBy: STRUCTURED_ADMIN_UID,
          devices: {
            [DEVICE_B_ID]: "manage_users",
          },
        },
        [`accessControl/managers/${UNAUTHORIZED_UID}/${DEVICE_B_ID}`]: true,
        [`accessRequests/${UNAUTHORIZED_UID}`]: null,
      })
    );
  });

  it("rejects commands with spoofed timestamp, spoofed requestedBy, invalid action, or extra fields", async () => {
    const db = testEnv.authenticatedContext(USER_UID).database();

    await assertFails(
      set(ref(db, `/devices/${DEVICE_A_ID}/command`), {
        id: "cmd-abcdef123456",
        action: "toggle",
        requestedAtMs: 1700000000000,
        requestedBy: USER_UID,
      })
    );

    await assertFails(
      set(ref(db, `/devices/${DEVICE_A_ID}/command`), {
        id: "cmd-abcdef123456",
        action: "toggle",
        requestedAtMs: serverTimestamp(),
        requestedBy: "someone-else",
      })
    );

    await assertFails(
      set(ref(db, `/devices/${DEVICE_A_ID}/command`), {
        id: "cmd-abcdef123456",
        action: "arbitrary_exec",
        requestedAtMs: serverTimestamp(),
        requestedBy: USER_UID,
      })
    );

    await assertFails(
      set(ref(db, `/devices/${DEVICE_A_ID}/command`), {
        id: "short",
        action: "toggle",
        requestedAtMs: serverTimestamp(),
        requestedBy: USER_UID,
      })
    );

    await assertFails(
      set(ref(db, `/devices/${DEVICE_A_ID}/command`), {
        id: "cmd-abcdef123456",
        action: "toggle",
        requestedAtMs: serverTimestamp(),
        requestedBy: USER_UID,
        extra: "not-allowed",
      })
    );

    await assertFails(remove(ref(db, `/devices/${DEVICE_A_ID}/command`)));
  });

  it("cannot write device meta, state, commandAck, or localSecret", async () => {
    const db = testEnv.authenticatedContext(USER_UID).database();
    await assertFails(
      set(ref(db, `/devices/${DEVICE_A_ID}/state`), {
        door: "open",
        updatedAtSec: 1730000999,
      })
    );
    await assertFails(
      set(ref(db, `/devices/${DEVICE_A_ID}/commandAck`), {
        id: "cmd-abcdef123456",
        status: "executed",
        handledAtSec: 1730000999,
      })
    );
    await assertFails(set(ref(db, `/devices/${DEVICE_A_ID}/meta/name`), "Hacked"));
    await assertFails(set(ref(db, `/devices/${DEVICE_A_ID}/localSecret`), "f".repeat(64)));
  });
});

describe("Per-device member permissions", () => {
  it("toggle-only member can read granted device meta/state/commandAck and toggle, but not localSecret, ota/reboot, other devices, or user management", async () => {
    const db = testEnv.authenticatedContext(TOGGLE_MEMBER_UID).database();

    await assertSucceeds(get(ref(db, `/devices/${DEVICE_A_ID}/meta`)));
    await assertSucceeds(get(ref(db, `/devices/${DEVICE_A_ID}/state`)));
    await assertSucceeds(get(ref(db, `/devices/${DEVICE_A_ID}/commandAck`)));
    await assertSucceeds(
      set(ref(db, `/devices/${DEVICE_A_ID}/command`), {
        id: "cmd-toggle-12345",
        action: "toggle",
        requestedAtMs: serverTimestamp(),
        requestedBy: TOGGLE_MEMBER_UID,
      })
    );

    // Denied: /devices root, device root, localSecret, ota_update, reboot, Device B, accessControl/users, accessRequests
    await assertFails(get(ref(db, "/devices")));
    await assertFails(get(ref(db, `/devices/${DEVICE_A_ID}`)));
    await assertFails(get(ref(db, `/devices/${DEVICE_A_ID}/localSecret`)));
    await assertFails(get(ref(db, `/devices/${DEVICE_B_ID}/state`)));
    await assertFails(
      set(ref(db, `/devices/${DEVICE_A_ID}/command`), {
        id: "cmd-ota-12345678",
        action: "ota_update",
        requestedAtMs: serverTimestamp(),
        requestedBy: TOGGLE_MEMBER_UID,
      })
    );
    await assertFails(
      set(ref(db, `/devices/${DEVICE_A_ID}/command`), {
        id: "cmd-reboot-12345",
        action: "reboot",
        requestedAtMs: serverTimestamp(),
        requestedBy: TOGGLE_MEMBER_UID,
      })
    );
    // Existing member can submit a request for another device or higher level, and admin can approve without wiping existing devices
    await assertSucceeds(
      set(ref(db, `/accessRequests/${TOGGLE_MEMBER_UID}`), {
        email: "toggle@example.com",
        displayName: "Toggle Member",
        requestedDeviceId: DEVICE_B_ID,
        requestedLevel: "toggle",
        requestedAtMs: serverTimestamp(),
      })
    );
    const adminDb = testEnv.authenticatedContext(STRUCTURED_ADMIN_UID).database();
    await assertSucceeds(
      update(ref(adminDb, "/"), {
        [`accessControl/users/${TOGGLE_MEMBER_UID}/devices/${DEVICE_B_ID}`]: "toggle",
        [`accessRequests/${TOGGLE_MEMBER_UID}`]: null,
      })
    );
    await assertSucceeds(get(ref(db, `/devices/${DEVICE_B_ID}/state`)));
    await assertSucceeds(get(ref(db, `/devices/${DEVICE_A_ID}/state`)));
  });

  it("ota_reboot member can send toggle, ota_update, and reboot, but not manage users", async () => {
    const db = testEnv.authenticatedContext(OTA_MEMBER_UID).database();

    await assertFails(get(ref(db, `/devices/${DEVICE_A_ID}/localSecret`)));
    await assertSucceeds(
      set(ref(db, `/devices/${DEVICE_A_ID}/command`), {
        id: "cmd-toggle-mem-1",
        action: "toggle",
        requestedAtMs: serverTimestamp(),
        requestedBy: OTA_MEMBER_UID,
      })
    );
    await assertSucceeds(
      set(ref(db, `/devices/${DEVICE_A_ID}/command`), {
        id: "cmd-ota-member-1",
        action: "ota_update",
        requestedAtMs: serverTimestamp(),
        requestedBy: OTA_MEMBER_UID,
      })
    );
    await assertSucceeds(
      set(ref(db, `/devices/${DEVICE_A_ID}/command`), {
        id: "cmd-reboot-mem-1",
        action: "reboot",
        requestedAtMs: serverTimestamp(),
        requestedBy: OTA_MEMBER_UID,
      })
    );
    await assertFails(get(ref(db, "/accessControl/users")));
    await assertFails(get(ref(db, "/accessRequests")));
  });

  it("manage_users manager can toggle, ota/reboot, and manage members on managed device only", async () => {
    const db = testEnv.authenticatedContext(MANAGER_UID).database();

    // Inherits toggle and ota_reboot on Device A; the retired localSecret is unreadable
    await assertFails(get(ref(db, `/devices/${DEVICE_A_ID}/localSecret`)));
    await assertSucceeds(
      set(ref(db, `/devices/${DEVICE_A_ID}/command`), {
        id: "cmd-mgr-toggle-1",
        action: "toggle",
        requestedAtMs: serverTimestamp(),
        requestedBy: MANAGER_UID,
      })
    );
    await assertSucceeds(
      set(ref(db, `/devices/${DEVICE_A_ID}/command`), {
        id: "cmd-mgr-ota-1234",
        action: "ota_update",
        requestedAtMs: serverTimestamp(),
        requestedBy: MANAGER_UID,
      })
    );

    // Can read user list and access requests
    await assertSucceeds(get(ref(db, "/accessControl/users")));
    await assertSucceeds(get(ref(db, "/accessRequests")));

    // Can approve Eve on managed Device A
    await assertSucceeds(
      update(ref(db, "/"), {
        [`accessControl/users/${UNAUTHORIZED_UID}`]: {
          role: "member",
          email: "eve@example.com",
          displayName: "Eve",
          addedAtMs: serverTimestamp(),
          addedBy: MANAGER_UID,
          devices: {
            [DEVICE_A_ID]: "toggle",
          },
        },
        [`accessRequests/${UNAUTHORIZED_UID}`]: null,
      })
    );

    // Can promote existing member to ota_reboot or manage_users (with matching managers index) on Device A
    await assertSucceeds(
      set(ref(db, `/accessControl/users/${TOGGLE_MEMBER_UID}/devices/${DEVICE_A_ID}`), "ota_reboot")
    );
    await assertSucceeds(
      update(ref(db, "/"), {
        [`accessControl/users/${TOGGLE_MEMBER_UID}/devices/${DEVICE_A_ID}`]: "manage_users",
        [`accessControl/managers/${TOGGLE_MEMBER_UID}/${DEVICE_A_ID}`]: true,
      })
    );

    // Denied: invalid level string
    await assertFails(
      set(ref(db, `/accessControl/users/${OTA_MEMBER_UID}/devices/${DEVICE_A_ID}`), "superadmin")
    );

    // Denied: writing managers index without matching manage_users level
    await assertFails(
      set(ref(db, `/accessControl/managers/${OTA_MEMBER_UID}/${DEVICE_A_ID}`), true)
    );

    // Denied: setting manage_users without matching managers index
    await assertFails(
      set(ref(db, `/accessControl/users/${OTA_MEMBER_UID}/devices/${DEVICE_A_ID}`), "manage_users")
    );

    // Denied: creating a member on unmanaged Device B
    await assertFails(
      set(ref(db, "/accessControl/users/new-bob"), {
        role: "member",
        email: "bob@example.com",
        devices: {
          [DEVICE_B_ID]: "toggle",
        },
      })
    );

    // Denied: creating a global admin
    await assertFails(
      set(ref(db, "/accessControl/users/new-admin"), {
        role: "admin",
        email: "newadmin@example.com",
      })
    );

    // Denied: modifying a Global Admin's permissions
    await assertFails(
      set(ref(db, `/accessControl/users/${STRUCTURED_ADMIN_UID}/devices/${DEVICE_A_ID}`), "toggle")
    );
  });
});

describe("Device account permissions", () => {
  it("can read and update its own meta, state, and commandAck", async () => {
    const db = testEnv.authenticatedContext(DEVICE_A_UID).database();
    await assertSucceeds(get(ref(db, `/devices/${DEVICE_A_ID}/command`)));
    await assertSucceeds(
      set(ref(db, `/devices/${DEVICE_A_ID}/meta`), {
        name: "Main Garage",
        firmwareVersion: "2.0.1",
        ip: "192.168.1.51",
        bootAtSec: 1730000500,
      })
    );
    await assertSucceeds(
      set(ref(db, `/devices/${DEVICE_A_ID}/state`), {
        door: "open",
        updatedAtSec: 1730000505,
        rssi: -61,
        ssid: "GarageNet",
        uptimeSec: 5,
      })
    );
    await assertSucceeds(
      set(ref(db, `/devices/${DEVICE_A_ID}/commandAck`), {
        id: "cmd-abcdef123456",
        status: "executed",
        handledAtSec: 1730000506,
      })
    );
  });

  it("rejects invalid door state from device", async () => {
    const db = testEnv.authenticatedContext(DEVICE_A_UID).database();
    await assertFails(
      set(ref(db, `/devices/${DEVICE_A_ID}/state`), {
        door: "ajar",
        updatedAtSec: 1730000505,
      })
    );
    await assertFails(
      set(ref(db, `/devices/${DEVICE_A_ID}/state`), {
        door: "closed",
        updatedAtSec: 1730000505,
        ssid: "x".repeat(33),
      })
    );
  });

  it("cannot write its own command node", async () => {
    const db = testEnv.authenticatedContext(DEVICE_A_UID).database();
    await assertFails(
      set(ref(db, `/devices/${DEVICE_A_ID}/command`), {
        id: "cmd-abcdef123456",
        action: "toggle",
        requestedAtMs: serverTimestamp(),
        requestedBy: DEVICE_A_UID,
      })
    );
  });

  it("cannot read or write another device or /accessControl", async () => {
    const db = testEnv.authenticatedContext(DEVICE_A_UID).database();
    await assertFails(get(ref(db, "/devices")));
    await assertFails(get(ref(db, `/devices/${DEVICE_B_ID}`)));
    await assertFails(get(ref(db, `/devices/${DEVICE_B_ID}/localSecret`)));
    await assertFails(
      set(ref(db, `/devices/${DEVICE_B_ID}/state`), {
        door: "closed",
        updatedAtSec: 1730000600,
      })
    );
    await assertFails(get(ref(db, "/accessControl")));
  });
});

describe("LAN toggle feed (localToggle)", () => {
  const ENTRY = { status: "executed", from: "192.168.1.42", atSec: 1730000700 };

  it("the device can publish its latest LAN toggle; toggle members and admins can read it", async () => {
    const deviceDb = testEnv.authenticatedContext(DEVICE_A_UID).database();
    await assertSucceeds(set(ref(deviceDb, `/devices/${DEVICE_A_ID}/localToggle`), ENTRY));
    await assertSucceeds(
      set(ref(deviceDb, `/devices/${DEVICE_A_ID}/localToggle`), { ...ENTRY, status: "cooldown" })
    );
    for (const uid of [TOGGLE_MEMBER_UID, OTA_MEMBER_UID, MANAGER_UID, USER_UID]) {
      const db = testEnv.authenticatedContext(uid).database();
      await assertSucceeds(get(ref(db, `/devices/${DEVICE_A_ID}/localToggle`)));
    }
  });

  it("rejects malformed entries, deletion, and other devices", async () => {
    const deviceDb = testEnv.authenticatedContext(DEVICE_A_UID).database();
    const path = `/devices/${DEVICE_A_ID}/localToggle`;
    await assertFails(set(ref(deviceDb, path), { ...ENTRY, status: "opened" }));
    await assertFails(set(ref(deviceDb, path), { ...ENTRY, from: "x" }));
    await assertFails(set(ref(deviceDb, path), { ...ENTRY, atSec: "now" }));
    await assertFails(set(ref(deviceDb, path), { status: "executed", from: "192.168.1.42" }));
    await assertFails(set(ref(deviceDb, path), { ...ENTRY, by: "someone" }));
    await assertFails(remove(ref(deviceDb, path)));
    await assertFails(set(ref(deviceDb, `/devices/${DEVICE_B_ID}/localToggle`), ENTRY));
  });

  it("users cannot write it, and outsiders or other devices cannot read it", async () => {
    for (const uid of [TOGGLE_MEMBER_UID, MANAGER_UID, USER_UID]) {
      const db = testEnv.authenticatedContext(uid).database();
      await assertFails(set(ref(db, `/devices/${DEVICE_A_ID}/localToggle`), ENTRY));
    }
    for (const uid of [UNAUTHORIZED_UID, DEVICE_B_UID]) {
      const db = testEnv.authenticatedContext(uid).database();
      await assertFails(get(ref(db, `/devices/${DEVICE_A_ID}/localToggle`)));
    }
  });
});

describe("Last toggle record (lastToggle)", () => {
  const ENTRY = { atSec: 1730000700, source: "cloud", uid: TOGGLE_MEMBER_UID };
  const path = `/devices/${DEVICE_A_ID}/lastToggle`;

  it("the device records cloud and LAN toggles; members with any grant and admins can read it", async () => {
    const deviceDb = testEnv.authenticatedContext(DEVICE_A_UID).database();
    await assertSucceeds(set(ref(deviceDb, path), ENTRY));
    await assertSucceeds(set(ref(deviceDb, path), { atSec: 1730000800, source: "lan", uid: USER_UID, from: "192.168.1.42" }));
    await assertSucceeds(set(ref(deviceDb, path), { atSec: 1730000900, source: "cloud" }));
    for (const uid of [TOGGLE_MEMBER_UID, OTA_MEMBER_UID, MANAGER_UID, USER_UID, STRUCTURED_ADMIN_UID]) {
      await assertSucceeds(get(ref(testEnv.authenticatedContext(uid).database(), path)));
    }
  });

  it("rejects malformed entries, deletion, other devices, and user writes", async () => {
    const deviceDb = testEnv.authenticatedContext(DEVICE_A_UID).database();
    await assertFails(set(ref(deviceDb, path), { ...ENTRY, source: "button" }));
    await assertFails(set(ref(deviceDb, path), { ...ENTRY, atSec: "now" }));
    await assertFails(set(ref(deviceDb, path), { source: "cloud" }));
    await assertFails(set(ref(deviceDb, path), { ...ENTRY, uid: "" }));
    await assertFails(set(ref(deviceDb, path), { ...ENTRY, from: "x" }));
    await assertFails(set(ref(deviceDb, path), { ...ENTRY, extra: 1 }));
    await assertFails(remove(ref(deviceDb, path)));
    await assertFails(set(ref(deviceDb, `/devices/${DEVICE_B_ID}/lastToggle`), ENTRY));
    for (const uid of [TOGGLE_MEMBER_UID, MANAGER_UID, USER_UID]) {
      await assertFails(set(ref(testEnv.authenticatedContext(uid).database(), path), ENTRY));
    }
    for (const uid of [UNAUTHORIZED_UID, DEVICE_B_UID]) {
      await assertFails(get(ref(testEnv.authenticatedContext(uid).database(), path)));
    }
  });
});

describe("Presence ping (ping / pong)", () => {
  const pingPath = `/devices/${DEVICE_A_ID}/ping`;
  const pongPath = `/devices/${DEVICE_A_ID}/pong`;
  const ping = (uid, extra = {}) => ({ id: "ping-12345678", requestedAtMs: serverTimestamp(), requestedBy: uid, ...extra });

  it("members with any grant and admins can ping and see others' pings; the device can read it", async () => {
    for (const uid of [TOGGLE_MEMBER_UID, OTA_MEMBER_UID, MANAGER_UID, USER_UID, STRUCTURED_ADMIN_UID]) {
      const db = testEnv.authenticatedContext(uid).database();
      await assertSucceeds(set(ref(db, pingPath), ping(uid)));
      // Viewers share pings (suppression), so each must see everyone's.
      await assertSucceeds(get(ref(db, pingPath)));
    }
    await assertSucceeds(get(ref(testEnv.authenticatedContext(DEVICE_A_UID).database(), pingPath)));
    for (const uid of [UNAUTHORIZED_UID, DEVICE_B_UID]) {
      await assertFails(get(ref(testEnv.authenticatedContext(uid).database(), pingPath)));
    }
    await assertFails(get(ref(testEnv.authenticatedContext(TOGGLE_MEMBER_UID).database(), `/devices/${DEVICE_B_ID}/ping`)));
  });

  it("rejects pings from outsiders, other devices, for ungranted devices, or with spoofed fields", async () => {
    await assertFails(set(ref(testEnv.authenticatedContext(UNAUTHORIZED_UID).database(), pingPath), ping(UNAUTHORIZED_UID)));
    await assertFails(set(ref(testEnv.authenticatedContext(DEVICE_B_UID).database(), pingPath), ping(DEVICE_B_UID)));
    const member = testEnv.authenticatedContext(TOGGLE_MEMBER_UID).database();
    await assertFails(set(ref(member, `/devices/${DEVICE_B_ID}/ping`), ping(TOGGLE_MEMBER_UID)));
    await assertFails(set(ref(member, pingPath), ping(USER_UID)));
    await assertFails(set(ref(member, pingPath), ping(TOGGLE_MEMBER_UID, { requestedAtMs: 1730000000000 })));
    await assertFails(set(ref(member, pingPath), ping(TOGGLE_MEMBER_UID, { id: "short" })));
    await assertFails(set(ref(member, pingPath), ping(TOGGLE_MEMBER_UID, { action: "toggle" })));
    await assertFails(remove(ref(member, pingPath)));
  });

  it("a ping can't be smuggled into the command slot", async () => {
    const member = testEnv.authenticatedContext(TOGGLE_MEMBER_UID).database();
    await assertFails(
      set(ref(member, `/devices/${DEVICE_A_ID}/command`), {
        id: "ping-12345678", action: "ping", requestedAtMs: serverTimestamp(), requestedBy: TOGGLE_MEMBER_UID,
      })
    );
  });

  it("only the device writes pong; members with any grant can read it", async () => {
    const deviceDb = testEnv.authenticatedContext(DEVICE_A_UID).database();
    await assertSucceeds(set(ref(deviceDb, pongPath), { id: "ping-12345678", atSec: 1730000700 }));
    await assertFails(set(ref(deviceDb, pongPath), { id: "ping-12345678" }));
    await assertFails(set(ref(deviceDb, pongPath), { id: "ping-12345678", atSec: 1730000700, extra: true }));
    await assertFails(remove(ref(deviceDb, pongPath)));
    await assertFails(set(ref(testEnv.authenticatedContext(DEVICE_B_UID).database(), pongPath), { id: "ping-12345678", atSec: 1 }));
    for (const uid of [TOGGLE_MEMBER_UID, OTA_MEMBER_UID, MANAGER_UID, USER_UID]) {
      const db = testEnv.authenticatedContext(uid).database();
      await assertSucceeds(get(ref(db, pongPath)));
      await assertFails(set(ref(db, pongPath), { id: "ping-12345678", atSec: 1730000700 }));
    }
    for (const uid of [UNAUTHORIZED_UID, DEVICE_B_UID]) {
      await assertFails(get(ref(testEnv.authenticatedContext(uid).database(), pongPath)));
    }
  });
});

describe("Device enrollment (admin maps a new device account)", () => {
  const NEW_DEVICE_UID = "device-uid-new";
  const NEW_DEVICE_ID = "9cba9d";

  // A mapping is created together with its /accessControl/deviceOwners entry, in one update.
  const mapUpdate = (uid, deviceId) => ({
    [`accessControl/devices/${uid}`]: deviceId,
    [`accessControl/deviceOwners/${deviceId}`]: uid,
  });

  it("legacy and structured admins can map a new device account to a 6-hex device ID", async () => {
    for (const [i, adminUid] of [USER_UID, STRUCTURED_ADMIN_UID].entries()) {
      const db = testEnv.authenticatedContext(adminUid).database();
      await assertSucceeds(update(ref(db), mapUpdate(`${NEW_DEVICE_UID}-${adminUid}`, `9cba9${i}`)));
    }
  });

  it("the new device account can then publish its meta", async () => {
    const adminDb = testEnv.authenticatedContext(USER_UID).database();
    await assertSucceeds(update(ref(adminDb), mapUpdate(NEW_DEVICE_UID, NEW_DEVICE_ID)));
    const deviceDb = testEnv.authenticatedContext(NEW_DEVICE_UID).database();
    await assertSucceeds(
      set(ref(deviceDb, `/devices/${NEW_DEVICE_ID}/meta`), {
        name: "Garage Door",
        firmwareVersion: "2.1.0-alpha.3",
        ip: "192.168.1.125",
        bootAtSec: 1730000000,
      })
    );
    await assertSucceeds(set(ref(deviceDb, `/devices/${NEW_DEVICE_ID}/meta/name`), "Garage Door"));
    await assertFails(set(ref(deviceDb, `/devices/${DEVICE_A_ID}/meta/name`), "Garage Door"));
  });

  it("admins cannot repoint an existing mapping or map a malformed device ID", async () => {
    const db = testEnv.authenticatedContext(USER_UID).database();
    await assertFails(set(ref(db, `/accessControl/devices/${DEVICE_A_UID}`), NEW_DEVICE_ID));
    await assertFails(update(ref(db), mapUpdate(DEVICE_A_UID, NEW_DEVICE_ID)));
    for (const bad of ["9CBA9D", "9cba9", "9cba9d0", "garage-9cba9d", "../xyz", 123456, { id: NEW_DEVICE_ID }]) {
      await assertFails(set(ref(db, `/accessControl/devices/${NEW_DEVICE_UID}`), bad));
      if (typeof bad === "string" && !bad.includes("/") && !bad.includes(".")) {
        await assertFails(update(ref(db), mapUpdate(NEW_DEVICE_UID, bad)));
      }
    }
  });

  it("a mapping needs its deviceOwners entry, and an owner entry needs its mapping", async () => {
    const db = testEnv.authenticatedContext(USER_UID).database();
    await assertFails(set(ref(db, `/accessControl/devices/${NEW_DEVICE_UID}`), NEW_DEVICE_ID));
    await assertFails(set(ref(db, `/accessControl/deviceOwners/${NEW_DEVICE_ID}`), NEW_DEVICE_UID));
    await assertFails(
      update(ref(db), {
        [`accessControl/devices/${NEW_DEVICE_UID}`]: NEW_DEVICE_ID,
        [`accessControl/deviceOwners/${NEW_DEVICE_ID}`]: "someone-else",
      })
    );
  });

  it("a second device account cannot be mapped to a device ID that already has an owner", async () => {
    const db = testEnv.authenticatedContext(USER_UID).database();
    await assertSucceeds(update(ref(db), mapUpdate(NEW_DEVICE_UID, NEW_DEVICE_ID)));
    await assertFails(update(ref(db), mapUpdate("device-uid-dup", NEW_DEVICE_ID)));
    await assertFails(set(ref(db, `/accessControl/devices/device-uid-dup`), NEW_DEVICE_ID));
  });

  it("admins can backfill the owner of an existing mapping, but only with the mapped uid", async () => {
    const db = testEnv.authenticatedContext(STRUCTURED_ADMIN_UID).database();
    await assertFails(set(ref(db, `/accessControl/deviceOwners/a1b2c3`), DEVICE_A_UID));
    await testEnv.withSecurityRulesDisabled(async (context) => {
      await set(ref(context.database(), `/accessControl/devices/device-uid-legacy`), "a1b2c3");
    });
    await assertFails(set(ref(db, `/accessControl/deviceOwners/a1b2c3`), DEVICE_A_UID));
    await assertSucceeds(set(ref(db, `/accessControl/deviceOwners/a1b2c3`), "device-uid-legacy"));
    await assertFails(set(ref(db, `/accessControl/deviceOwners/a1b2c3`), "device-uid-legacy-2"));
  });

  it("re-enrolling replaces the old account in one update, never leaving two", async () => {
    const db = testEnv.authenticatedContext(USER_UID).database();
    await assertSucceeds(update(ref(db), mapUpdate(NEW_DEVICE_UID, NEW_DEVICE_ID)));
    const replacement = "device-uid-replacement";
    // Keeping the old mapping while repointing the owner is refused.
    await assertFails(
      update(ref(db), {
        [`accessControl/devices/${replacement}`]: NEW_DEVICE_ID,
        [`accessControl/deviceOwners/${NEW_DEVICE_ID}`]: replacement,
      })
    );
    await assertSucceeds(
      update(ref(db), {
        [`accessControl/devices/${NEW_DEVICE_UID}`]: null,
        [`accessControl/devices/${replacement}`]: NEW_DEVICE_ID,
        [`accessControl/deviceOwners/${NEW_DEVICE_ID}`]: replacement,
      })
    );
    const replacementDb = testEnv.authenticatedContext(replacement).database();
    await assertSucceeds(set(ref(replacementDb, `/devices/${NEW_DEVICE_ID}/meta/name`), "Garage Door"));
    const oldDb = testEnv.authenticatedContext(NEW_DEVICE_UID).database();
    await assertFails(set(ref(oldDb, `/devices/${NEW_DEVICE_ID}/meta/name`), "Garage Door"));
  });

  it("retiring an owned device removes the mapping and the owner together", async () => {
    const db = testEnv.authenticatedContext(USER_UID).database();
    await assertSucceeds(update(ref(db), mapUpdate(NEW_DEVICE_UID, NEW_DEVICE_ID)));
    await assertFails(remove(ref(db, `/accessControl/devices/${NEW_DEVICE_UID}`)));
    await assertFails(remove(ref(db, `/accessControl/deviceOwners/${NEW_DEVICE_ID}`)));
    await assertSucceeds(
      update(ref(db), {
        [`accessControl/devices/${NEW_DEVICE_UID}`]: null,
        [`accessControl/deviceOwners/${NEW_DEVICE_ID}`]: null,
      })
    );
  });

  it("only admins can read deviceOwners", async () => {
    const adminDb = testEnv.authenticatedContext(USER_UID).database();
    await assertSucceeds(update(ref(adminDb), mapUpdate(NEW_DEVICE_UID, NEW_DEVICE_ID)));
    await assertSucceeds(get(ref(adminDb, `/accessControl/deviceOwners/${NEW_DEVICE_ID}`)));
    for (const uid of [MANAGER_UID, OTA_MEMBER_UID, TOGGLE_MEMBER_UID, NEW_DEVICE_UID, UNAUTHORIZED_UID]) {
      const db = testEnv.authenticatedContext(uid).database();
      await assertFails(get(ref(db, `/accessControl/deviceOwners/${NEW_DEVICE_ID}`)));
    }
  });

  it("admins can delete a mapping to retire a device account", async () => {
    const db = testEnv.authenticatedContext(STRUCTURED_ADMIN_UID).database();
    await assertSucceeds(remove(ref(db, `/accessControl/devices/${DEVICE_B_UID}`)));
    await testEnv.withSecurityRulesDisabled(async (context) => {
      const snap = await get(ref(context.database(), `/accessControl/devices/${DEVICE_B_UID}`));
      if (snap.exists()) throw new Error("mapping should be gone");
    });
    const retiredDb = testEnv.authenticatedContext(DEVICE_B_UID).database();
    await assertFails(set(ref(retiredDb, `/devices/${DEVICE_B_ID}/meta/name`), "Garage Door"));
  });

  it("managers, members, devices, and outsiders cannot create or delete mappings", async () => {
    for (const uid of [MANAGER_UID, OTA_MEMBER_UID, TOGGLE_MEMBER_UID, DEVICE_A_UID, UNAUTHORIZED_UID]) {
      const db = testEnv.authenticatedContext(uid).database();
      await assertFails(set(ref(db, `/accessControl/devices/${NEW_DEVICE_UID}`), NEW_DEVICE_ID));
      await assertFails(set(ref(db, `/accessControl/devices/${uid}`), NEW_DEVICE_ID));
      await assertFails(remove(ref(db, `/accessControl/devices/${DEVICE_B_UID}`)));
      await assertFails(update(ref(db), mapUpdate(NEW_DEVICE_UID, NEW_DEVICE_ID)));
    }
    const anon = testEnv.unauthenticatedContext().database();
    await assertFails(set(ref(anon, `/accessControl/devices/${NEW_DEVICE_UID}`), NEW_DEVICE_ID));
    await assertFails(update(ref(anon), mapUpdate(NEW_DEVICE_UID, NEW_DEVICE_ID)));
  });
});

describe("Retired localSecret", () => {
  it("nobody can write rotate_secret or ack secret_rotated any more", async () => {
    for (const uid of [USER_UID, STRUCTURED_ADMIN_UID, MANAGER_UID]) {
      const db = testEnv.authenticatedContext(uid).database();
      await assertFails(
        set(ref(db, `/devices/${DEVICE_A_ID}/command`), {
          id: `cmd-rotate-${uid}`.slice(0, 64).padEnd(8, "x"),
          action: "rotate_secret",
          requestedAtMs: serverTimestamp(),
          requestedBy: uid,
        })
      );
    }
    const device = testEnv.authenticatedContext(DEVICE_A_UID).database();
    await assertFails(
      set(ref(device, `/devices/${DEVICE_A_ID}/commandAck`), {
        id: "cmd-rotate-admin-1",
        status: "secret_rotated",
        handledAtSec: 1730000700,
      })
    );
  });

  it("only admins can read a leftover copy; members can't", async () => {
    await assertSucceeds(get(ref(testEnv.authenticatedContext(STRUCTURED_ADMIN_UID).database(), `/devices/${DEVICE_A_ID}/localSecret`)));
    for (const uid of [MANAGER_UID, OTA_MEMBER_UID, TOGGLE_MEMBER_UID, DEVICE_B_UID]) {
      const db = testEnv.authenticatedContext(uid).database();
      await assertFails(get(ref(db, `/devices/${DEVICE_A_ID}/localSecret`)));
    }
  });

  it("the device and admins may delete it, nobody may write a new one", async () => {
    const device = testEnv.authenticatedContext(DEVICE_A_UID).database();
    await assertFails(set(ref(device, `/devices/${DEVICE_A_ID}/localSecret`), "d".repeat(64)));
    await assertFails(remove(ref(testEnv.authenticatedContext(DEVICE_B_UID).database(), `/devices/${DEVICE_A_ID}/localSecret`)));
    await assertFails(remove(ref(testEnv.authenticatedContext(MANAGER_UID).database(), `/devices/${DEVICE_A_ID}/localSecret`)));
    await assertSucceeds(remove(ref(device, `/devices/${DEVICE_A_ID}/localSecret`)));
    const admin = testEnv.authenticatedContext(STRUCTURED_ADMIN_UID).database();
    await assertFails(set(ref(admin, `/devices/${DEVICE_B_ID}/localSecret`), "e".repeat(64)));
    await assertSucceeds(remove(ref(admin, `/devices/${DEVICE_B_ID}/localSecret`)));
  });
});

describe("Manager index consistency", () => {
  async function promoteToManager(db) {
    await assertSucceeds(
      update(ref(db, "/"), {
        [`accessControl/users/${TOGGLE_MEMBER_UID}/devices/${DEVICE_A_ID}`]: "manage_users",
        [`accessControl/managers/${TOGGLE_MEMBER_UID}/${DEVICE_A_ID}`]: true,
      })
    );
  }

  it("a manager cannot lower or remove a manage_users grant while leaving its managers entry behind", async () => {
    const db = testEnv.authenticatedContext(MANAGER_UID).database();
    await promoteToManager(db);

    // Stale index would keep read access to every user's record: rejected.
    await assertFails(set(ref(db, `/accessControl/users/${TOGGLE_MEMBER_UID}/devices/${DEVICE_A_ID}`), "toggle"));
    await assertFails(remove(ref(db, `/accessControl/users/${TOGGLE_MEMBER_UID}/devices/${DEVICE_A_ID}`)));

    // Lowering or removing together with the index cleanup is allowed.
    await assertSucceeds(
      update(ref(db, "/"), {
        [`accessControl/users/${TOGGLE_MEMBER_UID}/devices/${DEVICE_A_ID}`]: "toggle",
        [`accessControl/managers/${TOGGLE_MEMBER_UID}/${DEVICE_A_ID}`]: null,
      })
    );
    await promoteToManager(db);
    await assertSucceeds(
      update(ref(db, "/"), {
        [`accessControl/users/${TOGGLE_MEMBER_UID}/devices/${DEVICE_A_ID}`]: null,
        [`accessControl/managers/${TOGGLE_MEMBER_UID}/${DEVICE_A_ID}`]: null,
      })
    );
  });

  it("a demoted manager loses read access to the user list", async () => {
    const mgr = testEnv.authenticatedContext(MANAGER_UID).database();
    await promoteToManager(mgr);
    const promoted = testEnv.authenticatedContext(TOGGLE_MEMBER_UID).database();
    await assertSucceeds(get(ref(promoted, "/accessControl/users")));

    await assertSucceeds(
      update(ref(mgr, "/"), {
        [`accessControl/users/${TOGGLE_MEMBER_UID}/devices/${DEVICE_A_ID}`]: "toggle",
        [`accessControl/managers/${TOGGLE_MEMBER_UID}/${DEVICE_A_ID}`]: null,
      })
    );
    await assertFails(get(ref(promoted, "/accessControl/users")));
  });

  it("any signed-in user can read device names in deviceDirectory, by design", async () => {
    const db = testEnv.authenticatedContext(UNAUTHORIZED_UID).database();
    await assertSucceeds(get(ref(db, "/deviceDirectory")));
    await assertFails(get(ref(db, `/devices/${DEVICE_A_ID}/meta`)));
  });
});

describe("Per-user LAN keys (key requests, keys, device grant checks)", () => {
  const KEY = "e".repeat(64);
  const reqPath = (uid, deviceId = DEVICE_A_ID) => `/devices/${deviceId}/lanKeyRequests/${uid}`;
  const keyPath = (uid, deviceId = DEVICE_A_ID) => `/devices/${deviceId}/lanKeys/${uid}`;

  it("users with any grant, and admins, can request their own key", async () => {
    for (const uid of [TOGGLE_MEMBER_UID, OTA_MEMBER_UID, MANAGER_UID, USER_UID, STRUCTURED_ADMIN_UID]) {
      const db = testEnv.authenticatedContext(uid).database();
      await assertSucceeds(set(ref(db, reqPath(uid)), serverTimestamp()));
    }
  });

  it("nobody can request a key for someone else, a device they lack, or with a made-up time", async () => {
    const toggle = testEnv.authenticatedContext(TOGGLE_MEMBER_UID).database();
    await assertFails(set(ref(toggle, reqPath(OTA_MEMBER_UID)), serverTimestamp()));
    await assertFails(set(ref(toggle, reqPath(TOGGLE_MEMBER_UID, DEVICE_B_ID)), serverTimestamp()));
    await assertFails(set(ref(toggle, reqPath(TOGGLE_MEMBER_UID)), 1730000000000));
    await assertFails(set(ref(toggle, reqPath(TOGGLE_MEMBER_UID)), { at: serverTimestamp() }));
    const eve = testEnv.authenticatedContext(UNAUTHORIZED_UID).database();
    await assertFails(set(ref(eve, reqPath(UNAUTHORIZED_UID)), serverTimestamp()));
    const anon = testEnv.unauthenticatedContext().database();
    await assertFails(set(ref(anon, reqPath("anon")), serverTimestamp()));
  });

  it("the device reads requests, deletes them, and publishes keys; other devices cannot", async () => {
    const member = testEnv.authenticatedContext(TOGGLE_MEMBER_UID).database();
    await assertSucceeds(set(ref(member, reqPath(TOGGLE_MEMBER_UID)), serverTimestamp()));
    const device = testEnv.authenticatedContext(DEVICE_A_UID).database();
    await assertSucceeds(get(ref(device, `/devices/${DEVICE_A_ID}/lanKeyRequests`)));
    await assertFails(set(ref(device, reqPath(TOGGLE_MEMBER_UID)), serverTimestamp()));
    await assertSucceeds(remove(ref(device, reqPath(TOGGLE_MEMBER_UID))));
    await assertSucceeds(set(ref(device, keyPath(TOGGLE_MEMBER_UID)), KEY));
    await assertSucceeds(remove(ref(device, keyPath(TOGGLE_MEMBER_UID))));
    for (const bad of ["E".repeat(64), "e".repeat(63), 42, { k: KEY }]) {
      await assertFails(set(ref(device, keyPath(TOGGLE_MEMBER_UID)), bad));
    }
    const other = testEnv.authenticatedContext(DEVICE_B_UID).database();
    await assertFails(set(ref(other, keyPath(TOGGLE_MEMBER_UID)), KEY));
    await assertFails(get(ref(other, `/devices/${DEVICE_A_ID}/lanKeyRequests`)));
  });

  it("a key is readable only by its own user (and admins, who can read all devices)", async () => {
    await testEnv.withSecurityRulesDisabled(async (context) => {
      await set(ref(context.database(), keyPath(TOGGLE_MEMBER_UID)), KEY);
    });
    const own = testEnv.authenticatedContext(TOGGLE_MEMBER_UID).database();
    await assertSucceeds(get(ref(own, keyPath(TOGGLE_MEMBER_UID))));
    for (const uid of [OTA_MEMBER_UID, MANAGER_UID, UNAUTHORIZED_UID, DEVICE_B_UID]) {
      const db = testEnv.authenticatedContext(uid).database();
      await assertFails(get(ref(db, keyPath(TOGGLE_MEMBER_UID))));
    }
    for (const uid of [TOGGLE_MEMBER_UID, OTA_MEMBER_UID, MANAGER_UID]) {
      const db = testEnv.authenticatedContext(uid).database();
      await assertFails(set(ref(db, keyPath(uid)), KEY));
    }
  });

  it("a device can read any user's role and that user's grant on itself, nothing more", async () => {
    const device = testEnv.authenticatedContext(DEVICE_A_UID).database();
    await assertSucceeds(get(ref(device, `/accessControl/users/${STRUCTURED_ADMIN_UID}/role`)));
    await assertSucceeds(get(ref(device, `/accessControl/users/${TOGGLE_MEMBER_UID}/devices/${DEVICE_A_ID}`)));
    await assertSucceeds(get(ref(device, `/accessControl/users/${UNAUTHORIZED_UID}/devices/${DEVICE_A_ID}`)));
    await assertFails(get(ref(device, `/accessControl/users/${TOGGLE_MEMBER_UID}/devices/${DEVICE_B_ID}`)));
    await assertFails(get(ref(device, `/accessControl/users/${TOGGLE_MEMBER_UID}`)));
    await assertFails(get(ref(device, `/accessControl/users/${TOGGLE_MEMBER_UID}/email`)));
    await assertFails(get(ref(device, `/accessControl/users`)));
    for (const uid of [TOGGLE_MEMBER_UID, UNAUTHORIZED_UID]) {
      const db = testEnv.authenticatedContext(uid).database();
      await assertFails(get(ref(db, `/accessControl/users/${STRUCTURED_ADMIN_UID}/role`)));
      await assertFails(get(ref(db, `/accessControl/users/${OTA_MEMBER_UID}/devices/${DEVICE_A_ID}`)));
    }
  });

  it("lan_recheck is allowed for admins and manage_users only, and the device can ack it", async () => {
    const cmd = (uid, id) => ({ id, action: "lan_recheck", requestedAtMs: serverTimestamp(), requestedBy: uid });
    const admin = testEnv.authenticatedContext(STRUCTURED_ADMIN_UID).database();
    await assertSucceeds(set(ref(admin, `/devices/${DEVICE_B_ID}/command`), cmd(STRUCTURED_ADMIN_UID, "cmd-recheck-1")));
    const mgr = testEnv.authenticatedContext(MANAGER_UID).database();
    await assertSucceeds(set(ref(mgr, `/devices/${DEVICE_A_ID}/command`), cmd(MANAGER_UID, "cmd-recheck-2")));
    await assertFails(set(ref(mgr, `/devices/${DEVICE_B_ID}/command`), cmd(MANAGER_UID, "cmd-recheck-3")));
    for (const uid of [OTA_MEMBER_UID, TOGGLE_MEMBER_UID]) {
      const db = testEnv.authenticatedContext(uid).database();
      await assertFails(set(ref(db, `/devices/${DEVICE_A_ID}/command`), cmd(uid, "cmd-recheck-4")));
    }
    const device = testEnv.authenticatedContext(DEVICE_A_UID).database();
    await assertSucceeds(
      set(ref(device, `/devices/${DEVICE_A_ID}/commandAck`), {
        id: "cmd-recheck-2",
        status: "lan_rechecked",
        handledAtSec: 1730000800,
      })
    );
  });

  it("the device can record the LAN caller's uid in localToggle", async () => {
    const device = testEnv.authenticatedContext(DEVICE_A_UID).database();
    const entry = { status: "executed", from: "192.168.1.42", atSec: 1730000700 };
    await assertSucceeds(set(ref(device, `/devices/${DEVICE_A_ID}/localToggle`), { ...entry, uid: TOGGLE_MEMBER_UID }));
    await assertFails(set(ref(device, `/devices/${DEVICE_A_ID}/localToggle`), { ...entry, uid: "" }));
    await assertFails(set(ref(device, `/devices/${DEVICE_A_ID}/localToggle`), { ...entry, uid: 7 }));
  });
});

describe("Self-registering adoption (invites and pending records)", () => {
  const ID = "9cba9d";
  const SELF = "device-self-registered";
  const PROOF = "f".repeat(64);
  const invite = (uid, ms = 3600000) => ({ expiresAtMs: Date.now() + ms, createdBy: uid });
  const pending = (uid) => ({ uid, proof: PROOF, createdAtMs: serverTimestamp(), ip: "192.168.1.130", firmwareVersion: "2.1.0" });

  it("only admins can open, read and close an invite, for at most 24 hours", async () => {
    const admin = testEnv.authenticatedContext(STRUCTURED_ADMIN_UID).database();
    await assertSucceeds(set(ref(admin, `/adoptionInvites/${ID}`), invite(STRUCTURED_ADMIN_UID)));
    await assertSucceeds(get(ref(admin, "/adoptionInvites")));
    await assertFails(set(ref(admin, `/adoptionInvites/${ID}`), invite(STRUCTURED_ADMIN_UID, 25 * 3600000)));
    await assertFails(set(ref(admin, `/adoptionInvites/${ID}`), invite(STRUCTURED_ADMIN_UID, -1000)));
    await assertFails(set(ref(admin, `/adoptionInvites/${ID}`), invite(USER_UID)));
    await assertFails(set(ref(admin, `/adoptionInvites/ABCDEF`), invite(STRUCTURED_ADMIN_UID)));
    await assertFails(set(ref(admin, `/adoptionInvites/${ID}`), { ...invite(STRUCTURED_ADMIN_UID), note: "x" }));
    for (const uid of [MANAGER_UID, TOGGLE_MEMBER_UID, UNAUTHORIZED_UID, DEVICE_A_UID]) {
      const db = testEnv.authenticatedContext(uid).database();
      await assertFails(set(ref(db, `/adoptionInvites/${ID}`), invite(uid)));
      await assertFails(get(ref(db, "/adoptionInvites")));
    }
    await assertSucceeds(remove(ref(admin, `/adoptionInvites/${ID}`)));
  });

  it("a fresh account can post a pending record only while an invite is open", async () => {
    const device = testEnv.authenticatedContext(SELF).database();
    await assertFails(set(ref(device, `/pendingAdoptions/${ID}`), pending(SELF)));
    const admin = testEnv.authenticatedContext(USER_UID).database();
    await assertSucceeds(set(ref(admin, `/adoptionInvites/${ID}`), invite(USER_UID)));
    await assertFails(set(ref(device, `/pendingAdoptions/${ID}`), pending("someone-else")));
    await assertFails(set(ref(device, `/pendingAdoptions/${ID}`), { ...pending(SELF), proof: "nothex" }));
    await assertFails(set(ref(device, `/pendingAdoptions/${ID}`), { ...pending(SELF), createdAtMs: 1 }));
    await assertFails(set(ref(device, `/pendingAdoptions/${ID}`), { ...pending(SELF), extra: true }));
    await assertSucceeds(set(ref(device, `/pendingAdoptions/${ID}`), pending(SELF)));
    // Create-only: neither the device nor anyone else can overwrite or delete it.
    await assertFails(set(ref(device, `/pendingAdoptions/${ID}`), pending(SELF)));
    await assertFails(remove(ref(device, `/pendingAdoptions/${ID}`)));
    const other = testEnv.authenticatedContext("another-fresh-account").database();
    await assertFails(set(ref(other, `/pendingAdoptions/${ID}`), pending("another-fresh-account")));
    await assertFails(get(ref(device, "/pendingAdoptions")));
  });

  it("an already-mapped device account cannot post, and an expired invite admits nobody", async () => {
    await testEnv.withSecurityRulesDisabled(async (context) => {
      await set(ref(context.database(), `/adoptionInvites/${ID}`), { expiresAtMs: Date.now() - 1000, createdBy: USER_UID });
      await set(ref(context.database(), `/adoptionInvites/abcdef`), { expiresAtMs: Date.now() + 60000, createdBy: USER_UID });
    });
    const fresh = testEnv.authenticatedContext(SELF).database();
    await assertFails(set(ref(fresh, `/pendingAdoptions/${ID}`), pending(SELF)));
    const mapped = testEnv.authenticatedContext(DEVICE_A_UID).database();
    await assertFails(set(ref(mapped, `/pendingAdoptions/abcdef`), pending(DEVICE_A_UID)));
  });

  it("an admin approves in one update: mapping, owner, directory, invite and record", async () => {
    const admin = testEnv.authenticatedContext(USER_UID).database();
    await assertSucceeds(set(ref(admin, `/adoptionInvites/${ID}`), invite(USER_UID)));
    const device = testEnv.authenticatedContext(SELF).database();
    await assertSucceeds(set(ref(device, `/pendingAdoptions/${ID}`), pending(SELF)));
    await assertSucceeds(get(ref(admin, "/pendingAdoptions")));
    // Before approval the device cannot read its subtree; after, it can.
    await assertFails(get(ref(device, `/devices/${ID}/meta`)));
    await assertSucceeds(
      update(ref(admin), {
        [`accessControl/devices/${SELF}`]: ID,
        [`accessControl/deviceOwners/${ID}`]: SELF,
        [`deviceDirectory/${ID}`]: { name: "Side Door" },
        [`adoptionInvites/${ID}`]: null,
        [`pendingAdoptions/${ID}`]: null,
      })
    );
    await assertSucceeds(get(ref(device, `/devices/${ID}/meta`)));
    await assertSucceeds(get(ref(device, `/deviceDirectory/${ID}/name`)));
  });

  it("approval can hand the device its name in adoptedName; the device reads and clears it", async () => {
    const admin = testEnv.authenticatedContext(USER_UID).database();
    await assertSucceeds(set(ref(admin, `/devices/${DEVICE_A_ID}/adoptedName`), "Side Door"));
    await assertFails(set(ref(admin, `/devices/${DEVICE_A_ID}/adoptedName`), ""));
    await assertFails(set(ref(admin, `/devices/${DEVICE_A_ID}/adoptedName`), "x".repeat(65)));
    const device = testEnv.authenticatedContext(DEVICE_A_UID).database();
    await assertSucceeds(get(ref(device, `/devices/${DEVICE_A_ID}/adoptedName`)));
    await assertFails(set(ref(device, `/devices/${DEVICE_A_ID}/adoptedName`), "Mine"));
    await assertSucceeds(remove(ref(device, `/devices/${DEVICE_A_ID}/adoptedName`)));
    for (const uid of [MANAGER_UID, TOGGLE_MEMBER_UID, DEVICE_B_UID]) {
      const db = testEnv.authenticatedContext(uid).database();
      await assertFails(set(ref(db, `/devices/${DEVICE_A_ID}/adoptedName`), "Hijack"));
    }
  });

  it("members, managers and other devices cannot read or clear pending records", async () => {
    for (const uid of [MANAGER_UID, OTA_MEMBER_UID, DEVICE_A_UID]) {
      const db = testEnv.authenticatedContext(uid).database();
      await assertFails(get(ref(db, "/pendingAdoptions")));
      await assertFails(remove(ref(db, `/pendingAdoptions/${ID}`)));
    }
  });
});

describe("Door UI metadata (/devices/$id/ui)", () => {
  it("admins, ota_reboot, and manage_users can set valid color/icon; toggle-only and unauthorized cannot", async () => {
    for (const uid of [USER_UID, STRUCTURED_ADMIN_UID, OTA_MEMBER_UID, MANAGER_UID]) {
      const db = testEnv.authenticatedContext(uid).database();
      await assertSucceeds(set(ref(db, `/devices/${DEVICE_A_ID}/ui`), { color: "teal", icon: "workshop" }));
    }

    const toggleDb = testEnv.authenticatedContext(TOGGLE_MEMBER_UID).database();
    await assertSucceeds(get(ref(toggleDb, `/devices/${DEVICE_A_ID}/ui`)));
    await assertFails(set(ref(toggleDb, `/devices/${DEVICE_A_ID}/ui`), { color: "red", icon: "car" }));
    await assertFails(get(ref(toggleDb, `/devices/${DEVICE_B_ID}/ui`)));

    const unauthDb = testEnv.authenticatedContext(UNAUTHORIZED_UID).database();
    await assertFails(get(ref(unauthDb, `/devices/${DEVICE_A_ID}/ui`)));
    await assertFails(set(ref(unauthDb, `/devices/${DEVICE_A_ID}/ui`), { color: "blue", icon: "garage" }));

    // Device A manager cannot edit Device B UI
    const managerDb = testEnv.authenticatedContext(MANAGER_UID).database();
    await assertFails(set(ref(managerDb, `/devices/${DEVICE_B_ID}/ui`), { color: "blue", icon: "garage" }));
  });

  it("rejects unknown colors, icons, or extra fields", async () => {
    const adminDb = testEnv.authenticatedContext(STRUCTURED_ADMIN_UID).database();
    await assertFails(set(ref(adminDb, `/devices/${DEVICE_A_ID}/ui`), { color: "neon", icon: "garage" }));
    await assertFails(set(ref(adminDb, `/devices/${DEVICE_A_ID}/ui`), { color: "blue", icon: "rocket" }));
    await assertFails(set(ref(adminDb, `/devices/${DEVICE_A_ID}/ui`), { color: "blue", icon: "garage", extra: true }));
  });
});

describe("Gated Android app config (/appConfig/android)", () => {
  const VALID_CONFIG = {
    playStoreUrl: "https://play.google.com/apps/testing/com.garagedoor.v2",
    versionName: "2.1.0",
    versionCode: 18,
    notes: "Closed testing track for approved users.",
  };

  it("only admins can write valid Play Store config; accepted users can read; unauthenticated and unapproved cannot", async () => {
    const adminDb = testEnv.authenticatedContext(STRUCTURED_ADMIN_UID).database();
    await assertSucceeds(set(ref(adminDb, "/appConfig/android"), VALID_CONFIG));

    // Legacy admin, structured admin, toggle member, ota member, and manager can all read
    for (const uid of [USER_UID, STRUCTURED_ADMIN_UID, TOGGLE_MEMBER_UID, OTA_MEMBER_UID, MANAGER_UID]) {
      const db = testEnv.authenticatedContext(uid).database();
      await assertSucceeds(get(ref(db, "/appConfig/android")));
    }

    // Non-admins cannot write
    for (const uid of [TOGGLE_MEMBER_UID, OTA_MEMBER_UID, MANAGER_UID, UNAUTHORIZED_UID, DEVICE_A_UID]) {
      const db = testEnv.authenticatedContext(uid).database();
      await assertFails(set(ref(db, "/appConfig/android"), VALID_CONFIG));
    }

    // Unauthenticated, unapproved, and device accounts cannot read
    await assertFails(get(ref(testEnv.unauthenticatedContext().database(), "/appConfig/android")));
    await assertFails(get(ref(testEnv.authenticatedContext(UNAUTHORIZED_UID).database(), "/appConfig/android")));
    await assertFails(get(ref(testEnv.authenticatedContext(DEVICE_A_UID).database(), "/appConfig/android")));
  });

  it("rejects non-Play-Store URLs and unknown fields", async () => {
    const adminDb = testEnv.authenticatedContext(USER_UID).database();
    await assertFails(
      set(ref(adminDb, "/appConfig/android"), {
        playStoreUrl: "https://evil.example.com/app.apk",
      })
    );
    await assertFails(
      set(ref(adminDb, "/appConfig/android"), {
        ...VALID_CONFIG,
        apkUrl: "https://github.com/example/repo/releases/download/v1/app.apk",
      })
    );
  });
});

describe("Device AP recovery password (/devices/$id/apPassword)", () => {
  it("only the owning device can write a valid AP password; admin, ota_reboot, and manage_users can read; toggle-only and unauthorized cannot", async () => {
    const devA = testEnv.authenticatedContext(DEVICE_A_UID).database();
    const devB = testEnv.authenticatedContext(DEVICE_B_UID).database();

    await assertSucceeds(set(ref(devA, `/devices/${DEVICE_A_ID}/apPassword`), "0123456789abcdef"));
    // Too short (< 8 chars for WPA2) or non-string rejected
    await assertFails(set(ref(devA, `/devices/${DEVICE_A_ID}/apPassword`), "short"));
    await assertFails(set(ref(devA, `/devices/${DEVICE_A_ID}/apPassword`), 12345678));
    // Other device and users cannot write
    await assertFails(set(ref(devB, `/devices/${DEVICE_A_ID}/apPassword`), "0123456789abcdef"));
    for (const uid of [USER_UID, STRUCTURED_ADMIN_UID, MANAGER_UID, OTA_MEMBER_UID, TOGGLE_MEMBER_UID]) {
      const db = testEnv.authenticatedContext(uid).database();
      await assertFails(set(ref(db, `/devices/${DEVICE_A_ID}/apPassword`), "0123456789abcdef"));
    }

    // Allowed readers: legacy admin, structured admin, ota_reboot, manage_users
    for (const uid of [USER_UID, STRUCTURED_ADMIN_UID, OTA_MEMBER_UID, MANAGER_UID]) {
      const db = testEnv.authenticatedContext(uid).database();
      await assertSucceeds(get(ref(db, `/devices/${DEVICE_A_ID}/apPassword`)));
    }

    // Denied readers: toggle-only member, unauthorized user, other device, manager on another device
    for (const uid of [TOGGLE_MEMBER_UID, UNAUTHORIZED_UID, DEVICE_B_UID]) {
      const db = testEnv.authenticatedContext(uid).database();
      await assertFails(get(ref(db, `/devices/${DEVICE_A_ID}/apPassword`)));
    }
    const mgrDb = testEnv.authenticatedContext(MANAGER_UID).database();
    await assertFails(get(ref(mgrDb, `/devices/${DEVICE_B_ID}/apPassword`)));
  });
});

describe("Global Admin remote factory reset and device revoke", () => {
  it("only global admins can send factory_reset / factory_reset_keep_wifi; device can ack factory_resetting", async () => {
    const adminDb = testEnv.authenticatedContext(STRUCTURED_ADMIN_UID).database();
    for (const action of ["factory_reset_keep_wifi", "factory_reset"]) {
      await assertSucceeds(
        set(ref(adminDb, `/devices/${DEVICE_A_ID}/command`), {
          id: `cmd-${action}-1234`,
          action,
          requestedAtMs: serverTimestamp(),
          requestedBy: STRUCTURED_ADMIN_UID,
        })
      );
    }

    for (const uid of [MANAGER_UID, OTA_MEMBER_UID, TOGGLE_MEMBER_UID, UNAUTHORIZED_UID]) {
      const db = testEnv.authenticatedContext(uid).database();
      for (const action of ["factory_reset_keep_wifi", "factory_reset"]) {
        await assertFails(
          set(ref(db, `/devices/${DEVICE_A_ID}/command`), {
            id: `cmd-bad-${action}`,
            action,
            requestedAtMs: serverTimestamp(),
            requestedBy: uid,
          })
        );
      }
    }

    const devA = testEnv.authenticatedContext(DEVICE_A_UID).database();
    await assertSucceeds(
      set(ref(devA, `/devices/${DEVICE_A_ID}/commandAck`), {
        id: "cmd-factory_reset-1234",
        status: "factory_resetting",
        handledAtSec: 1730000100,
      })
    );
  });

  it("only global admins can delete /devices/$id and revoke a device cleanly", async () => {
    for (const uid of [MANAGER_UID, OTA_MEMBER_UID, TOGGLE_MEMBER_UID, UNAUTHORIZED_UID, DEVICE_A_UID]) {
      const db = testEnv.authenticatedContext(uid).database();
      await assertFails(remove(ref(db, `/devices/${DEVICE_A_ID}`)));
    }

    // Admin still cannot overwrite /devices/$id with arbitrary data, only delete it
    const adminDb = testEnv.authenticatedContext(STRUCTURED_ADMIN_UID).database();
    await assertFails(set(ref(adminDb, `/devices/${DEVICE_A_ID}`), { meta: { name: "Tampered" } }));

    // Seed a 6-hex device with matching deviceOwners + devices mapping and revoke it in one atomic update
    const HEX_ID = "a1b2c3";
    const HEX_UID = "device-uid-hex";
    await testEnv.withSecurityRulesDisabled(async (context) => {
      await update(ref(context.database(), "/"), {
        [`accessControl/devices/${HEX_UID}`]: HEX_ID,
        [`accessControl/deviceOwners/${HEX_ID}`]: HEX_UID,
        [`deviceDirectory/${HEX_ID}`]: { name: "Side Garage" },
        [`devices/${HEX_ID}/meta`]: { name: "Side Garage" },
      });
    });

    await assertSucceeds(
      update(ref(adminDb, "/"), {
        [`accessControl/devices/${HEX_UID}`]: null,
        [`accessControl/deviceOwners/${HEX_ID}`]: null,
        [`deviceDirectory/${HEX_ID}`]: null,
        [`devices/${HEX_ID}`]: null,
      })
    );
  });
});
