#include <stdio.h>
#include <string.h>
#include <unity.h>

#include "command_guard.h"
#include "door_sensor.h"
#include "factory_reset.h"
#include "hmac_auth.h"
#include "lan_access.h"
#include "relay_controller.h"

#define CLIENT_A 0x0A000002U // 10.0.0.2
#define CLIENT_B 0x0A000063U // 10.0.0.99

void setUp(void) {}
void tearDown(void) {}

// ---------- RelayController Tests ----------

static void test_relay_starts_deenergized_and_pulses_300ms(void) {
    RelayController r;
    relay_controller_init(&r, RELAY_DEFAULT_PULSE_MS, RELAY_DEFAULT_COOLDOWN_MS);

    TEST_ASSERT_FALSE(relay_controller_is_energized(&r));
    TEST_ASSERT_FALSE(relay_controller_tick(&r, 100U));
    TEST_ASSERT_EQUAL_UINT32(0U, relay_controller_cooldown_remaining_ms(&r, 100U));

    TEST_ASSERT_TRUE(relay_controller_trigger(&r, 1000U));
    TEST_ASSERT_TRUE(relay_controller_is_energized(&r));
    // First tick (the pin write in loop()) starts the pulse timer.
    TEST_ASSERT_TRUE(relay_controller_tick(&r, 1000U));
    TEST_ASSERT_TRUE(relay_controller_tick(&r, 1299U));
    TEST_ASSERT_EQUAL_UINT32(301U, relay_controller_cooldown_remaining_ms(&r, 1299U));

    // At exactly 300 ms elapsed, pulse ends and cooldown begins.
    TEST_ASSERT_FALSE(relay_controller_tick(&r, 1300U));
    TEST_ASSERT_FALSE(relay_controller_is_energized(&r));
    TEST_ASSERT_EQUAL_UINT32(300U, relay_controller_cooldown_remaining_ms(&r, 1300U));
}

static void test_relay_cooldown_blocks_rapid_double_tap(void) {
    RelayController r;
    relay_controller_init(&r, RELAY_DEFAULT_PULSE_MS, RELAY_DEFAULT_COOLDOWN_MS);

    TEST_ASSERT_TRUE(relay_controller_trigger(&r, 100U));
    TEST_ASSERT_TRUE(relay_controller_tick(&r, 100U));
    // Double tap during pulse
    TEST_ASSERT_FALSE(relay_controller_trigger(&r, 200U));
    // Double tap during cooldown
    TEST_ASSERT_FALSE(relay_controller_tick(&r, 400U));
    TEST_ASSERT_FALSE(relay_controller_trigger(&r, 500U));
    TEST_ASSERT_EQUAL_UINT32(200U, relay_controller_cooldown_remaining_ms(&r, 500U));

    // Still 1 ms left at 699
    TEST_ASSERT_FALSE(relay_controller_trigger(&r, 699U));
    // Ready at 700 (100 + 300 + 300)
    TEST_ASSERT_TRUE(relay_controller_trigger(&r, 700U));
    TEST_ASSERT_TRUE(relay_controller_is_energized(&r));
}

static void test_relay_handles_millis_wraparound(void) {
    RelayController r;
    relay_controller_init(&r, RELAY_DEFAULT_PULSE_MS, RELAY_DEFAULT_COOLDOWN_MS);

    uint32_t start = 0xFFFFFF00U;
    TEST_ASSERT_TRUE(relay_controller_trigger(&r, start));
    TEST_ASSERT_TRUE(relay_controller_tick(&r, start));
    TEST_ASSERT_TRUE(relay_controller_tick(&r, start + 299U));
    TEST_ASSERT_FALSE(relay_controller_tick(&r, start + 300U));
    TEST_ASSERT_FALSE(relay_controller_trigger(&r, start + 599U));
    TEST_ASSERT_TRUE(relay_controller_trigger(&r, start + 600U));
}

static void test_relay_pulse_full_length_when_pin_write_is_delayed(void) {
    RelayController r;
    relay_controller_init(&r, RELAY_DEFAULT_PULSE_MS, RELAY_DEFAULT_COOLDOWN_MS);

    // Command arrives at t=1000 but loop() only reaches the pin write at t=1450
    // (e.g. a slow TLS read after the SSE callback). The pulse must still last 300 ms.
    TEST_ASSERT_TRUE(relay_controller_trigger(&r, 1000U));
    TEST_ASSERT_TRUE(relay_controller_is_energized(&r));
    TEST_ASSERT_EQUAL_UINT32(600U, relay_controller_cooldown_remaining_ms(&r, 1400U));

    // A second trigger while armed is rejected and must not start the timer early.
    TEST_ASSERT_FALSE(relay_controller_trigger(&r, 1400U));

    TEST_ASSERT_TRUE(relay_controller_tick(&r, 1450U));
    TEST_ASSERT_TRUE(relay_controller_tick(&r, 1749U));
    TEST_ASSERT_FALSE(relay_controller_tick(&r, 1750U));
    TEST_ASSERT_EQUAL_UINT32(300U, relay_controller_cooldown_remaining_ms(&r, 1750U));
}

// ---------- DoorSensor Tests ----------

static void test_door_sensor_debounce_and_transitions(void) {
    DoorSensor s;
    door_sensor_init(&s, 50U, false);

    TEST_ASSERT_EQUAL_INT(DOOR_STATE_UNKNOWN, door_sensor_state(&s));
    TEST_ASSERT_EQUAL_STRING("unknown", door_sensor_state_str(door_sensor_state(&s)));

    // Initial HIGH sample at t=100 (HIGH = closed when inverted=false)
    TEST_ASSERT_FALSE(door_sensor_update(&s, true, 100U));
    TEST_ASSERT_FALSE(door_sensor_update(&s, true, 149U));
    TEST_ASSERT_TRUE(door_sensor_update(&s, true, 150U));
    TEST_ASSERT_EQUAL_INT(DOOR_STATE_CLOSED, door_sensor_state(&s));
    TEST_ASSERT_EQUAL_STRING("closed", door_sensor_state_str(door_sensor_state(&s)));

    // Brief glitch LOW for 30 ms must not trigger a transition
    TEST_ASSERT_FALSE(door_sensor_update(&s, false, 200U));
    TEST_ASSERT_FALSE(door_sensor_update(&s, false, 230U));
    TEST_ASSERT_FALSE(door_sensor_update(&s, true, 235U));
    TEST_ASSERT_FALSE(door_sensor_update(&s, true, 300U));
    TEST_ASSERT_EQUAL_INT(DOOR_STATE_CLOSED, door_sensor_state(&s));

    // Sustained LOW for 50 ms transitions to OPEN
    TEST_ASSERT_FALSE(door_sensor_update(&s, false, 400U));
    TEST_ASSERT_FALSE(door_sensor_update(&s, false, 449U));
    TEST_ASSERT_TRUE(door_sensor_update(&s, false, 450U));
    TEST_ASSERT_EQUAL_INT(DOOR_STATE_OPEN, door_sensor_state(&s));
    TEST_ASSERT_EQUAL_STRING("open", door_sensor_state_str(door_sensor_state(&s)));
}

static void test_door_sensor_polarity_inversion_and_wraparound(void) {
    DoorSensor s;
    door_sensor_init(&s, 50U, true);

    uint32_t t0 = 0xFFFFFFE0U;
    TEST_ASSERT_FALSE(door_sensor_update(&s, true, t0));
    TEST_ASSERT_TRUE(door_sensor_update(&s, true, t0 + 50U));
    // With inverted=true, HIGH means OPEN
    TEST_ASSERT_EQUAL_INT(DOOR_STATE_OPEN, door_sensor_state(&s));

    // Flipping polarity at runtime immediately re-maps stable raw level
    TEST_ASSERT_TRUE(door_sensor_set_inverted(&s, false));
    TEST_ASSERT_EQUAL_INT(DOOR_STATE_CLOSED, door_sensor_state(&s));
    TEST_ASSERT_FALSE(door_sensor_set_inverted(&s, false));
}

// ---------- HmacAuth Tests ----------

static void test_hmac_sha256_rfc4231_vectors(void) {
    // RFC 4231 Test Case 1
    uint8_t key1[20];
    memset(key1, 0x0b, sizeof(key1));
    const char *data1 = "Hi There";
    uint8_t mac1[HMAC_SHA256_BYTES];
    char hex1[HMAC_SHA256_HEX_LEN + 1U];
    hmac_sha256_raw(key1, sizeof(key1), (const uint8_t *)data1, strlen(data1), mac1);
    hmac_bytes_to_hex(mac1, sizeof(mac1), hex1);
    TEST_ASSERT_EQUAL_STRING(
        "b0344c61d8db38535ca8afceaf0bf12b881dc200c9833da726e9376c2e32cff7",
        hex1);

    // RFC 4231 Test Case 2
    const char *key2 = "Jefe";
    const char *data2 = "what do ya want for nothing?";
    uint8_t mac2[HMAC_SHA256_BYTES];
    char hex2[HMAC_SHA256_HEX_LEN + 1U];
    hmac_sha256_raw(
        (const uint8_t *)key2,
        strlen(key2),
        (const uint8_t *)data2,
        strlen(data2),
        mac2);
    hmac_bytes_to_hex(mac2, sizeof(mac2), hex2);
    TEST_ASSERT_EQUAL_STRING(
        "5bdcc146bf60754e6a042426089575c75a003f089d2739839dec58b964ec3843",
        hex2);
}

static void test_hmac_challenge_response_single_use_and_expiry(void) {
    const char *secret = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
    HmacAuth auth;
    hmac_auth_init(&auth, 15000U);

    uint8_t rnd1[HMAC_NONCE_BYTES];
    for (size_t i = 0U; i < sizeof(rnd1); ++i) {
        rnd1[i] = (uint8_t)(i + 1U);
    }

    char nonce1[HMAC_NONCE_HEX_LEN + 1U];
    hmac_auth_issue_nonce(&auth, rnd1, 1000U, CLIENT_A, nonce1);

    const char *body = "{\"ssid\":\"HomeWiFi\"}";
    char sig1[HMAC_SHA256_HEX_LEN + 1U];
    hmac_compute_request_signature(secret, "POST", "/api/v1/wifi/networks", nonce1, body, strlen(body), sig1);

    // Valid request succeeds
    TEST_ASSERT_TRUE(hmac_auth_verify_request(
        &auth, CLIENT_A, secret, "POST", "/api/v1/wifi/networks", nonce1, body, strlen(body), sig1, 5000U));

    // Exact replay of same nonce fails immediately
    TEST_ASSERT_FALSE(hmac_auth_verify_request(
        &auth, CLIENT_A, secret, "POST", "/api/v1/wifi/networks", nonce1, body, strlen(body), sig1, 5001U));

    // Bad signature consumes nonce so retrying with valid signature still fails
    rnd1[0] = 0xAA;
    char nonce2[HMAC_NONCE_HEX_LEN + 1U];
    hmac_auth_issue_nonce(&auth, rnd1, 6000U, CLIENT_A, nonce2);
    char sig2[HMAC_SHA256_HEX_LEN + 1U];
    hmac_compute_request_signature(secret, "POST", "/api/v1/toggle", nonce2, "", 0U, sig2);

    char bad_sig[HMAC_SHA256_HEX_LEN + 1U];
    memcpy(bad_sig, sig2, sizeof(bad_sig));
    bad_sig[0] = (bad_sig[0] == 'a') ? 'b' : 'a';

    TEST_ASSERT_FALSE(hmac_auth_verify_request(
        &auth, CLIENT_A, secret, "POST", "/api/v1/toggle", nonce2, "", 0U, bad_sig, 7000U));
    TEST_ASSERT_FALSE(hmac_auth_verify_request(
        &auth, CLIENT_A, secret, "POST", "/api/v1/toggle", nonce2, "", 0U, sig2, 7001U));

    // Expired nonce (> 15000 ms) fails
    rnd1[0] = 0xBB;
    char nonce3[HMAC_NONCE_HEX_LEN + 1U];
    hmac_auth_issue_nonce(&auth, rnd1, 10000U, CLIENT_A, nonce3);
    char sig3[HMAC_SHA256_HEX_LEN + 1U];
    hmac_compute_request_signature(secret, "GET", "/api/v1/status", nonce3, "", 0U, sig3);
    TEST_ASSERT_FALSE(hmac_auth_verify_request(
        &auth, CLIENT_A, secret, "GET", "/api/v1/status", nonce3, "", 0U, sig3, 25001U));
}

static void issue(HmacAuth *auth, uint8_t seed, uint32_t now_ms, uint32_t client, char out[HMAC_NONCE_HEX_LEN + 1U]) {
    uint8_t rnd[HMAC_NONCE_BYTES];
    memset(rnd, seed, sizeof(rnd));
    hmac_auth_issue_nonce(auth, rnd, now_ms, client, out);
}

static bool verify_status(HmacAuth *auth, uint32_t client, const char *nonce, uint32_t now_ms) {
    const char *secret = "fedcba9876543210fedcba9876543210fedcba9876543210fedcba9876543210";
    char sig[HMAC_SHA256_HEX_LEN + 1U];
    hmac_compute_request_signature(secret, "GET", "/api/v1/status", nonce, "", 0U, sig);
    return hmac_auth_verify_request(auth, client, secret, "GET", "/api/v1/status", nonce, "", 0U, sig, now_ms);
}

static void test_hmac_flooding_client_only_evicts_its_own_nonces(void) {
    HmacAuth auth;
    hmac_auth_init(&auth, 15000U);

    char legit[HMAC_NONCE_HEX_LEN + 1U];
    issue(&auth, 0x01U, 1000U, CLIENT_A, legit);

    // One attacker host hammers /api/v1/challenge.
    char flood[HMAC_NONCE_HEX_LEN + 1U];
    for (uint8_t i = 0U; i < 50U; ++i) {
        issue(&auth, (uint8_t)(0x40U + i), 1001U + i, CLIENT_B, flood);
    }

    TEST_ASSERT_TRUE(verify_status(&auth, CLIENT_A, legit, 1100U));
    // Only the attacker's newest nonces survive (per-client cap).
    TEST_ASSERT_TRUE(verify_status(&auth, CLIENT_B, flood, 1100U));
}

static void test_hmac_full_table_hosts_recycle_their_own_slots(void) {
    HmacAuth auth;
    hmac_auth_init(&auth, 15000U);

    char legit[HMAC_NONCE_HEX_LEN + 1U];
    issue(&auth, 0x01U, 1000U, CLIENT_A, legit);

    // Seven other hosts fill the table, then three of them ask again: they must recycle their
    // own slots instead of evicting the legitimate client's older nonce.
    char tmp[HMAC_NONCE_HEX_LEN + 1U];
    uint8_t seed = 0x20U;
    for (uint32_t host = 0U; host < 7U; ++host) {
        issue(&auth, seed++, 1010U + host, 0x0A000100U + host, tmp);
    }
    for (uint32_t host = 0U; host < 3U; ++host) {
        issue(&auth, seed++, 1020U + host, 0x0A000100U + host, tmp);
    }

    TEST_ASSERT_TRUE(verify_status(&auth, CLIENT_A, legit, 1100U));
}

static void test_hmac_nonce_bound_to_requesting_client(void) {
    HmacAuth auth;
    hmac_auth_init(&auth, 15000U);

    char nonce[HMAC_NONCE_HEX_LEN + 1U];
    issue(&auth, 0x07U, 1000U, CLIENT_A, nonce);

    // Another host presenting A's nonce is rejected and does not burn it.
    TEST_ASSERT_FALSE(verify_status(&auth, CLIENT_B, nonce, 1100U));
    TEST_ASSERT_TRUE(verify_status(&auth, CLIENT_A, nonce, 1200U));
    TEST_ASSERT_FALSE(verify_status(&auth, CLIENT_A, nonce, 1300U));
}

static void test_hmac_per_client_cap_reuses_oldest(void) {
    HmacAuth auth;
    hmac_auth_init(&auth, 15000U);

    char n1[HMAC_NONCE_HEX_LEN + 1U], n2[HMAC_NONCE_HEX_LEN + 1U], n3[HMAC_NONCE_HEX_LEN + 1U];
    issue(&auth, 0x11U, 1000U, CLIENT_A, n1);
    issue(&auth, 0x12U, 1010U, CLIENT_A, n2);
    issue(&auth, 0x13U, 1020U, CLIENT_A, n3);  // cap 2: replaces n1

    TEST_ASSERT_FALSE(verify_status(&auth, CLIENT_A, n1, 1100U));
    TEST_ASSERT_TRUE(verify_status(&auth, CLIENT_A, n2, 1100U));
    TEST_ASSERT_TRUE(verify_status(&auth, CLIENT_A, n3, 1100U));
}

// ---------- CommandGuard & OTA SemVer Tests ----------

static void test_command_guard_parses_lan_recheck_and_refuses_rotate_secret(void) {
    const uint64_t now_ms = 1760000000000ULL;
    CommandAction action = CMD_ACTION_NONE;

    // rotate_secret went away with the shared LAN secret; it is now just an unknown action.
    TEST_ASSERT_EQUAL_INT(CMD_ACTION_NONE, command_guard_parse_action("rotate_secret"));
    TEST_ASSERT_EQUAL_INT(
        CMD_DECISION_REJECT_INVALID,
        command_guard_evaluate("cmd-previous-0001", "cmd-rotate-00001", "rotate_secret",
                               now_ms - 1000ULL, now_ms, COMMAND_MAX_AGE_MS, &action));
    TEST_ASSERT_EQUAL_INT(CMD_ACTION_NONE, action);

    TEST_ASSERT_EQUAL_INT(CMD_ACTION_LAN_RECHECK, command_guard_parse_action("lan_recheck"));
    TEST_ASSERT_EQUAL_INT(
        CMD_DECISION_ACCEPT,
        command_guard_evaluate("cmd-previous-0001", "cmd-recheck-0001", "lan_recheck",
                               now_ms - 1000ULL, now_ms, COMMAND_MAX_AGE_MS, &action));
    TEST_ASSERT_EQUAL_INT(CMD_ACTION_LAN_RECHECK, action);
}

static void test_command_guard_accepts_fresh_and_rejects_replay_and_stale(void) {
    const uint64_t now_ms = 1760000000000ULL;
    CommandAction action = CMD_ACTION_NONE;

    // Fresh valid toggle command -> accepted
    TEST_ASSERT_EQUAL_INT(
        CMD_DECISION_ACCEPT,
        command_guard_evaluate(
            "cmd-previous-0001",
            "cmd-fresh-000002",
            "toggle",
            now_ms - 1500ULL,
            now_ms,
            COMMAND_MAX_AGE_MS,
            &action));
    TEST_ASSERT_EQUAL_INT(CMD_ACTION_TOGGLE, action);

    // Exact duplicate ID -> ignored
    TEST_ASSERT_EQUAL_INT(
        CMD_DECISION_IGNORE_DUPLICATE,
        command_guard_evaluate(
            "cmd-fresh-000002",
            "cmd-fresh-000002",
            "toggle",
            now_ms - 1000ULL,
            now_ms,
            COMMAND_MAX_AGE_MS,
            &action));

    // Stale command (> 30 s old, e.g., after power outage) -> ignored
    TEST_ASSERT_EQUAL_INT(
        CMD_DECISION_IGNORE_STALE,
        command_guard_evaluate(
            "",
            "cmd-stale-000003",
            "toggle",
            now_ms - 30001ULL,
            now_ms,
            COMMAND_MAX_AGE_MS,
            &action));

    // Unsynced clock (1970) -> deferred, never executed
    TEST_ASSERT_EQUAL_INT(
        CMD_DECISION_DEFER_NO_CLOCK,
        command_guard_evaluate(
            "",
            "cmd-noclock-0004",
            "toggle",
            now_ms,
            1000ULL,
            COMMAND_MAX_AGE_MS,
            &action));

    // Invalid action or too-short ID -> rejected
    TEST_ASSERT_EQUAL_INT(
        CMD_DECISION_REJECT_INVALID,
        command_guard_evaluate("", "short", "toggle", now_ms, now_ms, COMMAND_MAX_AGE_MS, &action));
    TEST_ASSERT_EQUAL_INT(
        CMD_DECISION_REJECT_INVALID,
        command_guard_evaluate("", "cmd-badact-00005", "rm_rf", now_ms, now_ms, COMMAND_MAX_AGE_MS, &action));
}

static void test_ota_semver_and_manifest_validation(void) {
    TEST_ASSERT_TRUE(ota_compare_semver("2.0.0", "2.0.0-alpha.1") > 0);
    TEST_ASSERT_TRUE(ota_compare_semver("2.0.0-alpha.1", "2.0.0") < 0);
    TEST_ASSERT_TRUE(ota_compare_semver("2.0.1", "2.0.0") > 0);
    TEST_ASSERT_TRUE(ota_compare_semver("2.1.0", "2.0.9") > 0);
    TEST_ASSERT_TRUE(ota_compare_semver("3.0.0", "2.9.9") > 0);
    TEST_ASSERT_EQUAL_INT(0, ota_compare_semver("2.0.0", "2.0.0"));
    TEST_ASSERT_TRUE(ota_compare_semver("2.0.0-alpha.2", "2.0.0-alpha.1") > 0);
    TEST_ASSERT_TRUE(ota_compare_semver("2.0.0-alpha.10", "2.0.0-alpha.7") > 0);
    TEST_ASSERT_TRUE(ota_compare_semver("2.0.0-alpha.10", "2.0.0-alpha.2") > 0);
    TEST_ASSERT_TRUE(ota_compare_semver("2.0.0-alpha.9", "2.0.0-alpha.10") < 0);
    TEST_ASSERT_TRUE(ota_compare_semver("2.0.0-beta.1", "2.0.0-alpha.10") > 0);
    TEST_ASSERT_TRUE(ota_compare_semver("2.0.0-alpha.1", "2.0.0-alpha") > 0);
    TEST_ASSERT_TRUE(ota_compare_semver("2.0.0-1", "2.0.0-alpha") < 0);
    TEST_ASSERT_EQUAL_INT(0, ota_compare_semver("2.0.0-alpha.10+build.1", "2.0.0-alpha.10+build.2"));
    TEST_ASSERT_TRUE(ota_compare_semver("2.0.0", "2.0.0-alpha.10") > 0);

    TEST_ASSERT_TRUE(ota_is_safe_filename("firmware.bin"));
    TEST_ASSERT_TRUE(ota_is_safe_filename("garage-v2.0.1.bin"));
    TEST_ASSERT_FALSE(ota_is_safe_filename("../evil.bin"));
    TEST_ASSERT_FALSE(ota_is_safe_filename("https://evil.com/fw.bin"));
    TEST_ASSERT_FALSE(ota_is_safe_filename("/etc/passwd"));
    TEST_ASSERT_FALSE(ota_is_safe_filename(""));

    TEST_ASSERT_TRUE(ota_is_valid_sha256_hex(
        "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"));
    TEST_ASSERT_FALSE(ota_is_valid_sha256_hex("too-short"));
    TEST_ASSERT_FALSE(ota_is_valid_sha256_hex(
        "zzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzz"));
}

static FactoryResetButton make_reset_button(void) {
    FactoryResetButton b;
    factory_reset_init(&b, FACTORY_RESET_KEEP_WIFI_MS, FACTORY_RESET_ALL_MS, FACTORY_RESET_MAX_HOLD_MS,
                       FACTORY_RESET_RELEASE_MS);
    return b;
}

// Holds the pad from `start` to `end` (inclusive) in 50 ms samples, then releases; returns the action.
static FactoryResetAction hold_and_release(FactoryResetButton *b, uint32_t start, uint32_t end) {
    FactoryResetAction action = FACTORY_RESET_NONE;
    for (uint32_t t = start; (uint32_t)(t - start) <= (uint32_t)(end - start); t += 50U) {
        TEST_ASSERT_EQUAL(FACTORY_RESET_NONE, factory_reset_update(b, true, t));
    }
    for (uint32_t t = end + 50U; (uint32_t)(t - end) <= 1000U; t += 50U) {
        FactoryResetAction a = factory_reset_update(b, false, t);
        if (a != FACTORY_RESET_NONE) {
            TEST_ASSERT_EQUAL(FACTORY_RESET_NONE, action);  // fires once
            action = a;
        }
    }
    return action;
}

void test_factory_reset_hold_durations(void) {
    FactoryResetButton b = make_reset_button();
    TEST_ASSERT_EQUAL(FACTORY_RESET_NONE, hold_and_release(&b, 1000U, 1000U + 2950U));
    TEST_ASSERT_EQUAL(FACTORY_RESET_KEEP_WIFI, hold_and_release(&b, 10000U, 10000U + 3000U));
    TEST_ASSERT_EQUAL(FACTORY_RESET_KEEP_WIFI, hold_and_release(&b, 20000U, 20000U + 9950U));
    TEST_ASSERT_EQUAL(FACTORY_RESET_ALL, hold_and_release(&b, 40000U, 40000U + 10000U));
    TEST_ASSERT_EQUAL(FACTORY_RESET_ALL, hold_and_release(&b, 60000U, 60000U + 30000U));
    // A stuck pad (or a wet one) never resets anything.
    TEST_ASSERT_EQUAL(FACTORY_RESET_NONE, hold_and_release(&b, 100000U, 100000U + 30050U));
    TEST_ASSERT_EQUAL(FACTORY_RESET_NONE, hold_and_release(&b, 200000U, 200000U + 600000U));
    // Wraps around millis() cleanly.
    TEST_ASSERT_EQUAL(FACTORY_RESET_KEEP_WIFI, hold_and_release(&b, 0xFFFFF000U, 0xFFFFF000U + 4000U));
}

void test_factory_reset_stage_feedback_and_dropouts(void) {
    FactoryResetButton b = make_reset_button();
    TEST_ASSERT_EQUAL(FACTORY_RESET_STAGE_IDLE, factory_reset_stage(&b, 0U));
    factory_reset_update(&b, true, 0U);
    TEST_ASSERT_EQUAL(FACTORY_RESET_STAGE_IDLE, factory_reset_stage(&b, 2999U));
    TEST_ASSERT_EQUAL(FACTORY_RESET_STAGE_KEEP_WIFI, factory_reset_stage(&b, 3000U));
    TEST_ASSERT_EQUAL(FACTORY_RESET_STAGE_ALL, factory_reset_stage(&b, 10000U));
    TEST_ASSERT_EQUAL(FACTORY_RESET_STAGE_STUCK, factory_reset_stage(&b, 30001U));

    // A 100 ms dropout mid-hold does not end it; the hold keeps counting from the first touch.
    b = make_reset_button();
    factory_reset_update(&b, true, 0U);
    factory_reset_update(&b, true, 1500U);
    TEST_ASSERT_EQUAL(FACTORY_RESET_NONE, factory_reset_update(&b, false, 1600U));
    factory_reset_update(&b, true, 1600U);
    factory_reset_update(&b, true, 3200U);
    TEST_ASSERT_EQUAL(FACTORY_RESET_NONE, factory_reset_update(&b, false, 3300U));
    TEST_ASSERT_EQUAL(FACTORY_RESET_KEEP_WIFI, factory_reset_update(&b, false, 3350U));
    TEST_ASSERT_EQUAL(FACTORY_RESET_STAGE_IDLE, factory_reset_stage(&b, 3400U));

    // Short taps do nothing.
    TEST_ASSERT_EQUAL(FACTORY_RESET_NONE, factory_reset_update(&b, true, 5000U));
    TEST_ASSERT_EQUAL(FACTORY_RESET_NONE, factory_reset_update(&b, false, 5300U));
}

void test_reset_pad_threshold_and_baseline_drift(void) {
    ResetTouchPad pad;
    reset_pad_init(&pad);
    TEST_ASSERT_FALSE(reset_pad_update(&pad, 60U));  // first sample sets the baseline
    TEST_ASSERT_FALSE(reset_pad_update(&pad, 0U));   // read error is never a touch
    TEST_ASSERT_FALSE(reset_pad_update(&pad, 41U));  // 68% of baseline
    TEST_ASSERT_TRUE(reset_pad_update(&pad, 30U));   // 50% of baseline
    // A long touch does not drag the baseline down.
    for (int i = 0; i < 500; ++i) {
        TEST_ASSERT_TRUE(reset_pad_update(&pad, 20U));
    }
    TEST_ASSERT_TRUE(pad.baseline >= 58U);
    // Slow upward drift while untouched is followed.
    for (int i = 0; i < 500; ++i) {
        reset_pad_update(&pad, 90U);
    }
    TEST_ASSERT_TRUE(pad.baseline >= 88U);
    TEST_ASSERT_TRUE(reset_pad_update(&pad, 50U));
}

void test_hmac_user_signature_format_vectors(void) {
    const char *secret = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
    const char *nonce = "00112233445566778899aabbccddeeff";
    char sig[HMAC_SHA256_HEX_LEN + 1U];
    // v2: METHOD\nPATH\nNONCE\nUID\nBODY (reference values from Python's hmac module).
    hmac_compute_user_request_signature(secret, "POST", "/api/v1/toggle", nonce, "userA", "{}", 2U, sig);
    TEST_ASSERT_EQUAL_STRING("80c69b0c545e0d24365f0f376952de8beb649446d3dd02c9f1acf63c5b899f77", sig);
    // NULL uid keeps the v1 format.
    hmac_compute_user_request_signature(secret, "POST", "/api/v1/toggle", nonce, NULL, "{}", 2U, sig);
    TEST_ASSERT_EQUAL_STRING("b239320e3c12b6b2178495afc18b89cdb54b674020116f4088f5df1de8faba51", sig);
    hmac_compute_request_signature(secret, "POST", "/api/v1/toggle", nonce, "{}", 2U, sig);
    TEST_ASSERT_EQUAL_STRING("b239320e3c12b6b2178495afc18b89cdb54b674020116f4088f5df1de8faba51", sig);
}

void test_hmac_user_signature_cannot_be_replayed_as_another_uid(void) {
    const char *key = "aaaabbbbccccddddeeeeffff0000111122223333444455556666777788889999";
    HmacAuth auth;
    hmac_auth_init(&auth, 15000U);
    uint8_t rnd[HMAC_NONCE_BYTES] = {1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16};
    char nonce[HMAC_NONCE_HEX_LEN + 1U];
    char sig[HMAC_SHA256_HEX_LEN + 1U];

    hmac_auth_issue_nonce(&auth, rnd, 1000U, CLIENT_A, nonce);
    hmac_compute_user_request_signature(key, "POST", "/api/v1/toggle", nonce, "alice", "", 0U, sig);
    TEST_ASSERT_FALSE(hmac_auth_verify_user_request(
        &auth, CLIENT_A, key, "POST", "/api/v1/toggle", nonce, "mallory", "", 0U, sig, 1100U));

    rnd[0] = 0x55;
    hmac_auth_issue_nonce(&auth, rnd, 2000U, CLIENT_A, nonce);
    hmac_compute_user_request_signature(key, "POST", "/api/v1/toggle", nonce, "alice", "", 0U, sig);
    // A v1 verify of a v2 signature fails, and vice versa.
    TEST_ASSERT_FALSE(hmac_auth_verify_request(&auth, CLIENT_A, key, "POST", "/api/v1/toggle", nonce, "", 0U, sig, 2100U));

    rnd[0] = 0x66;
    hmac_auth_issue_nonce(&auth, rnd, 3000U, CLIENT_A, nonce);
    hmac_compute_user_request_signature(key, "POST", "/api/v1/toggle", nonce, "alice", "", 0U, sig);
    TEST_ASSERT_TRUE(hmac_auth_verify_user_request(
        &auth, CLIENT_A, key, "POST", "/api/v1/toggle", nonce, "alice", "", 0U, sig, 3100U));
}

void test_lan_levels_and_uid_validation(void) {
    TEST_ASSERT_EQUAL(LAN_LEVEL_ADMIN, lan_level_from_firebase("admin", NULL));
    TEST_ASSERT_EQUAL(LAN_LEVEL_ADMIN, lan_level_from_firebase("admin", "toggle"));
    TEST_ASSERT_EQUAL(LAN_LEVEL_MANAGE_USERS, lan_level_from_firebase("member", "manage_users"));
    TEST_ASSERT_EQUAL(LAN_LEVEL_OTA_REBOOT, lan_level_from_firebase(NULL, "ota_reboot"));
    TEST_ASSERT_EQUAL(LAN_LEVEL_TOGGLE, lan_level_from_firebase("member", "toggle"));
    TEST_ASSERT_EQUAL(LAN_LEVEL_NONE, lan_level_from_firebase("member", NULL));
    TEST_ASSERT_EQUAL(LAN_LEVEL_NONE, lan_level_from_firebase(NULL, "admin"));  // a grant can't say admin
    TEST_ASSERT_EQUAL(LAN_LEVEL_NONE, lan_level_from_firebase("Admin", "Toggle"));
    for (int l = LAN_LEVEL_NONE; l <= LAN_LEVEL_ADMIN; ++l) {
        TEST_ASSERT_EQUAL(l, lan_level_parse(lan_level_str((LanLevel)l)));
    }

    TEST_ASSERT_TRUE(lan_uid_is_valid("TJ6AhpeuHIZFVGP9gm7bWhzxiB03"));
    TEST_ASSERT_TRUE(lan_uid_is_valid("user-a_b.c"));
    TEST_ASSERT_FALSE(lan_uid_is_valid(""));
    TEST_ASSERT_FALSE(lan_uid_is_valid(NULL));
    TEST_ASSERT_FALSE(lan_uid_is_valid("a\nb"));
    TEST_ASSERT_FALSE(lan_uid_is_valid("a b"));
    TEST_ASSERT_FALSE(lan_uid_is_valid("a/b"));
    char long_uid[LAN_UID_MAX_LEN + 2U];
    memset(long_uid, 'a', sizeof(long_uid));
    long_uid[LAN_UID_MAX_LEN] = '\0';
    TEST_ASSERT_TRUE(lan_uid_is_valid(long_uid));
    long_uid[LAN_UID_MAX_LEN] = 'a';
    long_uid[LAN_UID_MAX_LEN + 1U] = '\0';
    TEST_ASSERT_FALSE(lan_uid_is_valid(long_uid));

    TEST_ASSERT_TRUE(lan_key_is_valid("0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"));
    TEST_ASSERT_FALSE(lan_key_is_valid("0123456789ABCDEF0123456789abcdef0123456789abcdef0123456789abcdef"));
    TEST_ASSERT_FALSE(lan_key_is_valid("0123"));
}

void test_lan_rtdb_string_values_as_firebaseclient_returns_them(void) {
    char buf[32];
    // FirebaseClient strips the JSON quotes: this is what broke admin keys in 2.1.0-alpha.9.
    TEST_ASSERT_EQUAL_STRING("admin", lan_rtdb_string("admin", buf, sizeof(buf)));
    TEST_ASSERT_EQUAL(LAN_LEVEL_ADMIN, lan_level_from_firebase(lan_rtdb_string("admin", buf, sizeof(buf)), NULL));
    TEST_ASSERT_EQUAL_STRING("manage_users", lan_rtdb_string("\"manage_users\"", buf, sizeof(buf)));
    TEST_ASSERT_NULL(lan_rtdb_string("null", buf, sizeof(buf)));
    TEST_ASSERT_NULL(lan_rtdb_string("", buf, sizeof(buf)));
    TEST_ASSERT_NULL(lan_rtdb_string(NULL, buf, sizeof(buf)));
    TEST_ASSERT_EQUAL_STRING("abc", lan_rtdb_string("abcdef", buf, 4U));  // truncates, never overflows
    TEST_ASSERT_EQUAL_STRING("", lan_rtdb_string("\"\"", buf, sizeof(buf)));
}

void test_stream_routes_by_path(void) {
    char uid[130];
    TEST_ASSERT_EQUAL(STREAM_ROUTE_ROOT, command_guard_stream_route("/", uid, sizeof(uid)));
    TEST_ASSERT_EQUAL(STREAM_ROUTE_COMMAND, command_guard_stream_route("/command", uid, sizeof(uid)));
    // A single field of a command must never run as a command.
    TEST_ASSERT_EQUAL(STREAM_ROUTE_IGNORE, command_guard_stream_route("/command/action", uid, sizeof(uid)));
    TEST_ASSERT_EQUAL(STREAM_ROUTE_IGNORE, command_guard_stream_route("/commandAck", uid, sizeof(uid)));
    TEST_ASSERT_EQUAL(STREAM_ROUTE_IGNORE, command_guard_stream_route("/state", uid, sizeof(uid)));
    TEST_ASSERT_EQUAL(STREAM_ROUTE_IGNORE, command_guard_stream_route("/lanKeys/abc", uid, sizeof(uid)));
    TEST_ASSERT_EQUAL(STREAM_ROUTE_LAN_REQUESTS, command_guard_stream_route("/lanKeyRequests", uid, sizeof(uid)));
    TEST_ASSERT_EQUAL(STREAM_ROUTE_LAN_REQUEST_ONE,
                      command_guard_stream_route("/lanKeyRequests/0gu5RDmNS2ZLXxnnV2jVZ9b9ArC2", uid, sizeof(uid)));
    TEST_ASSERT_EQUAL_STRING("0gu5RDmNS2ZLXxnnV2jVZ9b9ArC2", uid);
    TEST_ASSERT_EQUAL(STREAM_ROUTE_IGNORE, command_guard_stream_route("/lanKeyRequests/", uid, sizeof(uid)));
    TEST_ASSERT_EQUAL(STREAM_ROUTE_IGNORE, command_guard_stream_route("/lanKeyRequests/a/b", uid, sizeof(uid)));
    TEST_ASSERT_EQUAL(STREAM_ROUTE_IGNORE, command_guard_stream_route("/lanKeyRequestsX", uid, sizeof(uid)));
    TEST_ASSERT_EQUAL(STREAM_ROUTE_IGNORE, command_guard_stream_route("/lanKeyRequests/abcdef", uid, 4U));
    TEST_ASSERT_EQUAL(STREAM_ROUTE_IGNORE, command_guard_stream_route(NULL, uid, sizeof(uid)));
    TEST_ASSERT_EQUAL(STREAM_ROUTE_PING, command_guard_stream_route("/ping", uid, sizeof(uid)));
    // A single field of a ping, and the device's own pong echoing back, are ignored.
    TEST_ASSERT_EQUAL(STREAM_ROUTE_IGNORE, command_guard_stream_route("/ping/id", uid, sizeof(uid)));
    TEST_ASSERT_EQUAL(STREAM_ROUTE_IGNORE, command_guard_stream_route("/pong", uid, sizeof(uid)));
    TEST_ASSERT_EQUAL(STREAM_ROUTE_IGNORE, command_guard_stream_route("/lastToggle", uid, sizeof(uid)));
}

void test_ping_evaluation(void) {
    const uint64_t now = 1797786000000ULL;
    TEST_ASSERT_EQUAL(CMD_DECISION_ACCEPT, command_guard_evaluate_ping("", "ping-0001", now - 1000ULL, now, 30000ULL));
    TEST_ASSERT_EQUAL(CMD_DECISION_ACCEPT, command_guard_evaluate_ping(NULL, "ping-0001", now, now, 30000ULL));
    TEST_ASSERT_EQUAL(CMD_DECISION_IGNORE_DUPLICATE,
                      command_guard_evaluate_ping("ping-0001", "ping-0001", now, now, 30000ULL));
    TEST_ASSERT_EQUAL(CMD_DECISION_IGNORE_STALE,
                      command_guard_evaluate_ping("", "ping-0001", now - 31000ULL, now, 30000ULL));
    TEST_ASSERT_EQUAL(CMD_DECISION_IGNORE_STALE,
                      command_guard_evaluate_ping("", "ping-0001", now + COMMAND_MAX_FUTURE_SKEW_MS + 1ULL, now, 30000ULL));
    TEST_ASSERT_EQUAL(CMD_DECISION_DEFER_NO_CLOCK, command_guard_evaluate_ping("", "ping-0001", now, 1000ULL, 30000ULL));
    TEST_ASSERT_EQUAL(CMD_DECISION_REJECT_INVALID, command_guard_evaluate_ping("", "short", now, now, 30000ULL));
    TEST_ASSERT_EQUAL(CMD_DECISION_REJECT_INVALID, command_guard_evaluate_ping("", NULL, now, now, 30000ULL));
    // "ping" is not a command action: it can never run through /command.
    TEST_ASSERT_EQUAL(CMD_ACTION_NONE, command_guard_parse_action("ping"));
}

void test_lan_adoption_proof_vector(void) {
    char proof[65];
    // Reference from Python's hmac module; web/src and Android tests use the same vector.
    lan_adoption_proof("0123456789abcdef", "9cba9d", "TJ6AhpeuHIZFVGP9gm7bWhzxiB03", proof);
    TEST_ASSERT_EQUAL_STRING("044819a0229f6484d0b17c70a0378e65e71ea913e05313ce0cb9c79366f26190", proof);
    char other[65];
    lan_adoption_proof("0123456789abcdef", "9cba9d", "someone-else", other);
    TEST_ASSERT_FALSE(strcmp(proof, other) == 0);
}

void test_lan_key_table_put_find_remove_and_capacity(void) {
    static LanKeyTable table;
    const char *key = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
    lan_table_init(&table);
    TEST_ASSERT_EQUAL(-1, lan_table_find(&table, "alice"));
    TEST_ASSERT_TRUE(lan_table_put(&table, "alice", LAN_LEVEL_TOGGLE, key));
    TEST_ASSERT_TRUE(lan_table_put(&table, "alice", LAN_LEVEL_ADMIN, key));  // replace, not duplicate
    TEST_ASSERT_EQUAL(1, lan_table_count(&table));
    int i = lan_table_find(&table, "alice");
    TEST_ASSERT_TRUE(i >= 0);
    TEST_ASSERT_EQUAL(LAN_LEVEL_ADMIN, table.entries[i].level);
    TEST_ASSERT_FALSE(lan_table_put(&table, "bob", LAN_LEVEL_NONE, key));
    TEST_ASSERT_FALSE(lan_table_put(&table, "bob", LAN_LEVEL_TOGGLE, "nothex"));
    TEST_ASSERT_FALSE(lan_table_put(&table, "bad uid", LAN_LEVEL_TOGGLE, key));
    TEST_ASSERT_TRUE(lan_table_remove(&table, "alice"));
    TEST_ASSERT_FALSE(lan_table_remove(&table, "alice"));
    TEST_ASSERT_EQUAL(0, lan_table_count(&table));

    char uid[16];
    for (unsigned n = 0U; n < LAN_MAX_USERS; ++n) {
        snprintf(uid, sizeof(uid), "user%u", n);
        TEST_ASSERT_TRUE(lan_table_put(&table, uid, LAN_LEVEL_TOGGLE, key));
    }
    TEST_ASSERT_FALSE(lan_table_put(&table, "one-too-many", LAN_LEVEL_TOGGLE, key));
    TEST_ASSERT_TRUE(lan_table_put(&table, "user3", LAN_LEVEL_OTA_REBOOT, key));  // update still fits
    TEST_ASSERT_TRUE(lan_table_remove(&table, "user7"));
    TEST_ASSERT_TRUE(lan_table_put(&table, "one-too-many", LAN_LEVEL_TOGGLE, key));
}

int main(void) {
    UNITY_BEGIN();
    RUN_TEST(test_relay_starts_deenergized_and_pulses_300ms);
    RUN_TEST(test_relay_cooldown_blocks_rapid_double_tap);
    RUN_TEST(test_relay_handles_millis_wraparound);
    RUN_TEST(test_relay_pulse_full_length_when_pin_write_is_delayed);
    RUN_TEST(test_door_sensor_debounce_and_transitions);
    RUN_TEST(test_door_sensor_polarity_inversion_and_wraparound);
    RUN_TEST(test_hmac_sha256_rfc4231_vectors);
    RUN_TEST(test_hmac_challenge_response_single_use_and_expiry);
    RUN_TEST(test_hmac_flooding_client_only_evicts_its_own_nonces);
    RUN_TEST(test_hmac_full_table_hosts_recycle_their_own_slots);
    RUN_TEST(test_hmac_nonce_bound_to_requesting_client);
    RUN_TEST(test_hmac_per_client_cap_reuses_oldest);
    RUN_TEST(test_command_guard_accepts_fresh_and_rejects_replay_and_stale);
    RUN_TEST(test_command_guard_parses_lan_recheck_and_refuses_rotate_secret);
    RUN_TEST(test_ota_semver_and_manifest_validation);
    RUN_TEST(test_hmac_user_signature_format_vectors);
    RUN_TEST(test_hmac_user_signature_cannot_be_replayed_as_another_uid);
    RUN_TEST(test_lan_levels_and_uid_validation);
    RUN_TEST(test_lan_rtdb_string_values_as_firebaseclient_returns_them);
    RUN_TEST(test_stream_routes_by_path);
    RUN_TEST(test_ping_evaluation);
    RUN_TEST(test_lan_adoption_proof_vector);
    RUN_TEST(test_lan_key_table_put_find_remove_and_capacity);
    RUN_TEST(test_factory_reset_hold_durations);
    RUN_TEST(test_factory_reset_stage_feedback_and_dropouts);
    RUN_TEST(test_reset_pad_threshold_and_baseline_drift);
    return UNITY_END();
}
