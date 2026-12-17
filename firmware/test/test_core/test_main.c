#include <string.h>
#include <unity.h>

#include "command_guard.h"
#include "door_sensor.h"
#include "hmac_auth.h"
#include "relay_controller.h"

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
    hmac_auth_issue_nonce(&auth, rnd1, 1000U, nonce1);

    const char *body = "{\"ssid\":\"HomeWiFi\"}";
    char sig1[HMAC_SHA256_HEX_LEN + 1U];
    hmac_compute_request_signature(secret, "POST", "/api/v1/wifi/networks", nonce1, body, strlen(body), sig1);

    // Valid request succeeds
    TEST_ASSERT_TRUE(hmac_auth_verify_request(
        &auth, secret, "POST", "/api/v1/wifi/networks", nonce1, body, strlen(body), sig1, 5000U));

    // Exact replay of same nonce fails immediately
    TEST_ASSERT_FALSE(hmac_auth_verify_request(
        &auth, secret, "POST", "/api/v1/wifi/networks", nonce1, body, strlen(body), sig1, 5001U));

    // Bad signature consumes nonce so retrying with valid signature still fails
    rnd1[0] = 0xAA;
    char nonce2[HMAC_NONCE_HEX_LEN + 1U];
    hmac_auth_issue_nonce(&auth, rnd1, 6000U, nonce2);
    char sig2[HMAC_SHA256_HEX_LEN + 1U];
    hmac_compute_request_signature(secret, "POST", "/api/v1/toggle", nonce2, "", 0U, sig2);

    char bad_sig[HMAC_SHA256_HEX_LEN + 1U];
    memcpy(bad_sig, sig2, sizeof(bad_sig));
    bad_sig[0] = (bad_sig[0] == 'a') ? 'b' : 'a';

    TEST_ASSERT_FALSE(hmac_auth_verify_request(
        &auth, secret, "POST", "/api/v1/toggle", nonce2, "", 0U, bad_sig, 7000U));
    TEST_ASSERT_FALSE(hmac_auth_verify_request(
        &auth, secret, "POST", "/api/v1/toggle", nonce2, "", 0U, sig2, 7001U));

    // Expired nonce (> 15000 ms) fails
    rnd1[0] = 0xBB;
    char nonce3[HMAC_NONCE_HEX_LEN + 1U];
    hmac_auth_issue_nonce(&auth, rnd1, 10000U, nonce3);
    char sig3[HMAC_SHA256_HEX_LEN + 1U];
    hmac_compute_request_signature(secret, "GET", "/api/v1/status", nonce3, "", 0U, sig3);
    TEST_ASSERT_FALSE(hmac_auth_verify_request(
        &auth, secret, "GET", "/api/v1/status", nonce3, "", 0U, sig3, 25001U));
}

static void test_hmac_ring_buffer_eviction(void) {
    const char *secret = "fedcba9876543210fedcba9876543210fedcba9876543210fedcba9876543210";
    HmacAuth auth;
    hmac_auth_init(&auth, 15000U);

    char nonces[5][HMAC_NONCE_HEX_LEN + 1U];
    for (uint8_t i = 0U; i < 5U; ++i) {
        uint8_t rnd[HMAC_NONCE_BYTES];
        memset(rnd, (uint8_t)(0x10U + i), sizeof(rnd));
        hmac_auth_issue_nonce(&auth, rnd, 1000U + (uint32_t)i * 10U, nonces[i]);
    }

    // Slot 0 was evicted by nonce #4 (5th nonce in a 4-slot ring buffer)
    char sig0[HMAC_SHA256_HEX_LEN + 1U];
    hmac_compute_request_signature(secret, "GET", "/api/v1/status", nonces[0], "", 0U, sig0);
    TEST_ASSERT_FALSE(hmac_auth_verify_request(
        &auth, secret, "GET", "/api/v1/status", nonces[0], "", 0U, sig0, 2000U));

    // Nonces 1..4 remain valid
    for (uint8_t i = 1U; i < 5U; ++i) {
        char sig[HMAC_SHA256_HEX_LEN + 1U];
        hmac_compute_request_signature(secret, "GET", "/api/v1/status", nonces[i], "", 0U, sig);
        TEST_ASSERT_TRUE(hmac_auth_verify_request(
            &auth, secret, "GET", "/api/v1/status", nonces[i], "", 0U, sig, 2000U));
    }
}

// ---------- CommandGuard & OTA SemVer Tests ----------

static void test_command_guard_parses_rotate_secret(void) {
    const uint64_t now_ms = 1760000000000ULL;
    CommandAction action = CMD_ACTION_NONE;

    TEST_ASSERT_EQUAL_INT(CMD_ACTION_ROTATE_SECRET, command_guard_parse_action("rotate_secret"));
    TEST_ASSERT_EQUAL_INT(CMD_ACTION_NONE, command_guard_parse_action("rotate"));
    TEST_ASSERT_EQUAL_INT(
        CMD_DECISION_ACCEPT,
        command_guard_evaluate("cmd-previous-0001", "cmd-rotate-00001", "rotate_secret",
                               now_ms - 1000ULL, now_ms, COMMAND_MAX_AGE_MS, &action));
    TEST_ASSERT_EQUAL_INT(CMD_ACTION_ROTATE_SECRET, action);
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
    RUN_TEST(test_hmac_ring_buffer_eviction);
    RUN_TEST(test_command_guard_accepts_fresh_and_rejects_replay_and_stale);
    RUN_TEST(test_command_guard_parses_rotate_secret);
    RUN_TEST(test_ota_semver_and_manifest_validation);
    return UNITY_END();
}
