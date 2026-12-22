#ifndef GARAGEDOOR_COMMAND_GUARD_H
#define GARAGEDOOR_COMMAND_GUARD_H

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

#define COMMAND_MAX_AGE_MS            30000ULL
#define COMMAND_MAX_FUTURE_SKEW_MS    60000ULL
#define COMMAND_MIN_VALID_EPOCH_MS    1700000000000ULL // Nov 2023; rejects unsynced 1970 clock

typedef enum {
    CMD_ACTION_NONE = 0,
    CMD_ACTION_TOGGLE = 1,
    CMD_ACTION_OTA_UPDATE = 2,
    CMD_ACTION_REBOOT = 3,
    /* 4 was rotate_secret, removed with the shared LAN secret in 2.1.0-alpha.18. */
    // Re-check every per-user LAN key against Firebase now (sent after someone's access is reduced).
    CMD_ACTION_LAN_RECHECK = 5,
    // Remote factory reset (Global Admin only): wipe adoption/LAN keys (keep WiFi) or wipe everything.
    CMD_ACTION_FACTORY_RESET_KEEP_WIFI = 6,
    CMD_ACTION_FACTORY_RESET = 7
} CommandAction;

typedef enum {
    CMD_DECISION_ACCEPT = 0,
    CMD_DECISION_IGNORE_DUPLICATE = 1,
    CMD_DECISION_IGNORE_STALE = 2,
    CMD_DECISION_DEFER_NO_CLOCK = 3,
    CMD_DECISION_REJECT_INVALID = 4
} CommandDecision;

CommandAction command_guard_parse_action(const char *action_str);

// Evaluates whether an incoming cloud command should be executed.
// Prevents replay across reboots/reconnects and rejects stale commands (> max_age_ms).
CommandDecision command_guard_evaluate(
    const char *last_handled_id,
    const char *cmd_id,
    const char *action_str,
    uint64_t requested_at_ms,
    uint64_t now_epoch_ms,
    uint64_t max_age_ms,
    CommandAction *out_action);

// Compares two semantic version strings (e.g. "2.0.0-alpha.1", "2.0.0", "2.1.0").
// Returns < 0 if a < b, 0 if equal, > 0 if a > b.
int ota_compare_semver(const char *a, const char *b);

// Validates a relative OTA artifact filename from version.json (no slashes, "..", or schemes).
bool ota_is_safe_filename(const char *name);

// Validates a 64-character hexadecimal SHA-256 string.
bool ota_is_valid_sha256_hex(const char *hex);

// The device's SSE stream covers /devices/<id> (not just /command), so each put/patch event is routed
// by its path relative to that node. Anything not listed is the device's own writes echoing back.
typedef enum {
    STREAM_ROUTE_IGNORE = 0,
    STREAM_ROUTE_ROOT = 1,            // "/": whole subtree (on connect/reconnect) or a patch of children
    STREAM_ROUTE_COMMAND = 2,         // "/command": a complete command object (or null)
    STREAM_ROUTE_LAN_REQUESTS = 3,    // "/lanKeyRequests": the whole request map
    STREAM_ROUTE_LAN_REQUEST_ONE = 4, // "/lanKeyRequests/<uid>": one request; uid copied to out_uid
    STREAM_ROUTE_PING = 5             // "/ping": a presence check from an app (never touches the relay)
} StreamRoute;

// Evaluates an app's presence ping (/devices/<id>/ping). Pings live outside /command, so they never
// replace or delay a toggle; answering one only writes /pong. Same id/age rules as a command, minus the
// action: ACCEPT, IGNORE_DUPLICATE (same id as the last answered ping), IGNORE_STALE (older than
// max_age_ms or implausibly far ahead), DEFER_NO_CLOCK, or REJECT_INVALID (bad id).
CommandDecision command_guard_evaluate_ping(
    const char *last_ping_id,
    const char *ping_id,
    uint64_t requested_at_ms,
    uint64_t now_epoch_ms,
    uint64_t max_age_ms);

// Classifies a stream event path. A path below /command (one field) is ignored: commands are written
// whole, and a partial command must never run. `out_uid` (out_len bytes) receives the uid for
// STREAM_ROUTE_LAN_REQUEST_ONE, or "" otherwise.
StreamRoute command_guard_stream_route(const char *path, char *out_uid, size_t out_len);

#ifdef __cplusplus
}
#endif

#endif // GARAGEDOOR_COMMAND_GUARD_H
