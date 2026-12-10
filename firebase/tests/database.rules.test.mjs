import { readFileSync } from "node:fs";
import { resolve, dirname } from "node:path";
import { fileURLToPath } from "node:url";
import { describe, it, before, after, beforeEach } from "node:test";
import {
  initializeTestEnvironment,
  assertFails,
  assertSucceeds,
} from "@firebase/rules-unit-testing";
import { ref, get, set, remove, serverTimestamp } from "firebase/database";

const __dirname = dirname(fileURLToPath(import.meta.url));
const RULES_PATH = resolve(__dirname, "../database.rules.json");

const PROJECT_ID = "demo-garagedoor-v2";
const USER_UID = "user-alice";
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
        },
        devices: {
          [DEVICE_A_UID]: DEVICE_A_ID,
          [DEVICE_B_UID]: DEVICE_B_ID,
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

  it("denies all reads and writes for authenticated non-allowlisted users", async () => {
    const db = testEnv.authenticatedContext(UNAUTHORIZED_UID).database();
    await assertFails(get(ref(db, "/accessControl")));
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
  });
});

describe("Allowlisted human user permissions", () => {
  it("can read /devices and individual device subtrees", async () => {
    const db = testEnv.authenticatedContext(USER_UID).database();
    await assertSucceeds(get(ref(db, "/devices")));
    await assertSucceeds(get(ref(db, `/devices/${DEVICE_A_ID}/state`)));
    await assertSucceeds(get(ref(db, `/devices/${DEVICE_A_ID}/localSecret`)));
  });

  it("cannot read or write /accessControl", async () => {
    const db = testEnv.authenticatedContext(USER_UID).database();
    await assertFails(get(ref(db, "/accessControl")));
    await assertFails(set(ref(db, `/accessControl/users/${UNAUTHORIZED_UID}`), true));
  });

  it("can write a valid command with serverTimestamp and own UID", async () => {
    const db = testEnv.authenticatedContext(USER_UID).database();
    await assertSucceeds(
      set(ref(db, `/devices/${DEVICE_A_ID}/command`), {
        id: "cmd-abcdef123456",
        action: "toggle",
        requestedAtMs: serverTimestamp(),
        requestedBy: USER_UID,
      })
    );
  });

  it("rejects commands with spoofed timestamp, spoofed requestedBy, invalid action, or extra fields", async () => {
    const db = testEnv.authenticatedContext(USER_UID).database();

    // Spoofed timestamp (not ServerValue.TIMESTAMP / now)
    await assertFails(
      set(ref(db, `/devices/${DEVICE_A_ID}/command`), {
        id: "cmd-abcdef123456",
        action: "toggle",
        requestedAtMs: 1700000000000,
        requestedBy: USER_UID,
      })
    );

    // Spoofed requestedBy
    await assertFails(
      set(ref(db, `/devices/${DEVICE_A_ID}/command`), {
        id: "cmd-abcdef123456",
        action: "toggle",
        requestedAtMs: serverTimestamp(),
        requestedBy: "someone-else",
      })
    );

    // Invalid action
    await assertFails(
      set(ref(db, `/devices/${DEVICE_A_ID}/command`), {
        id: "cmd-abcdef123456",
        action: "arbitrary_exec",
        requestedAtMs: serverTimestamp(),
        requestedBy: USER_UID,
      })
    );

    // Short command ID
    await assertFails(
      set(ref(db, `/devices/${DEVICE_A_ID}/command`), {
        id: "short",
        action: "toggle",
        requestedAtMs: serverTimestamp(),
        requestedBy: USER_UID,
      })
    );

    // Unexpected extra field
    await assertFails(
      set(ref(db, `/devices/${DEVICE_A_ID}/command`), {
        id: "cmd-abcdef123456",
        action: "toggle",
        requestedAtMs: serverTimestamp(),
        requestedBy: USER_UID,
        extra: "not-allowed",
      })
    );

    // Deleting command is forbidden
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

describe("Device account permissions", () => {
  it("can read and update its own meta, state, commandAck, and localSecret", async () => {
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
    await assertSucceeds(
      set(ref(db, `/devices/${DEVICE_A_ID}/localSecret`), "c".repeat(64))
    );
  });

  it("rejects invalid door state or malformed localSecret from device", async () => {
    const db = testEnv.authenticatedContext(DEVICE_A_UID).database();
    await assertFails(
      set(ref(db, `/devices/${DEVICE_A_ID}/state`), {
        door: "ajar",
        updatedAtSec: 1730000505,
      })
    );
    await assertFails(set(ref(db, `/devices/${DEVICE_A_ID}/localSecret`), "too-short"));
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
