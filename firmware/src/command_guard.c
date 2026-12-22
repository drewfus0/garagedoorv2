#include "command_guard.h"

#include <ctype.h>
#include <stdlib.h>
#include <string.h>

CommandAction command_guard_parse_action(const char *action_str) {
    if (action_str == NULL) {
        return CMD_ACTION_NONE;
    }
    if (strcmp(action_str, "toggle") == 0) {
        return CMD_ACTION_TOGGLE;
    }
    if (strcmp(action_str, "ota_update") == 0) {
        return CMD_ACTION_OTA_UPDATE;
    }
    if (strcmp(action_str, "reboot") == 0) {
        return CMD_ACTION_REBOOT;
    }
    if (strcmp(action_str, "lan_recheck") == 0) {
        return CMD_ACTION_LAN_RECHECK;
    }
    if (strcmp(action_str, "factory_reset_keep_wifi") == 0) {
        return CMD_ACTION_FACTORY_RESET_KEEP_WIFI;
    }
    if (strcmp(action_str, "factory_reset") == 0) {
        return CMD_ACTION_FACTORY_RESET;
    }
    return CMD_ACTION_NONE;
}

// Shared by commands and pings once the id (and, for commands, the action) is known to be well formed.
static CommandDecision evaluate_id_and_age(
    const char *last_id,
    const char *id,
    uint64_t requested_at_ms,
    uint64_t now_epoch_ms,
    uint64_t max_age_ms) {
    if (last_id != NULL && strcmp(last_id, id) == 0) {
        return CMD_DECISION_IGNORE_DUPLICATE;
    }

    if (now_epoch_ms < COMMAND_MIN_VALID_EPOCH_MS) {
        return CMD_DECISION_DEFER_NO_CLOCK;
    }

    if (requested_at_ms < COMMAND_MIN_VALID_EPOCH_MS) {
        return CMD_DECISION_IGNORE_STALE;
    }

    uint64_t effective_max_age = (max_age_ms > 0ULL) ? max_age_ms : COMMAND_MAX_AGE_MS;

    if (now_epoch_ms > requested_at_ms) {
        if ((now_epoch_ms - requested_at_ms) > effective_max_age) {
            return CMD_DECISION_IGNORE_STALE;
        }
    } else {
        if ((requested_at_ms - now_epoch_ms) > COMMAND_MAX_FUTURE_SKEW_MS) {
            return CMD_DECISION_IGNORE_STALE;
        }
    }
    return CMD_DECISION_ACCEPT;
}

CommandDecision command_guard_evaluate(
    const char *last_handled_id,
    const char *cmd_id,
    const char *action_str,
    uint64_t requested_at_ms,
    uint64_t now_epoch_ms,
    uint64_t max_age_ms,
    CommandAction *out_action) {
    if (out_action != NULL) {
        *out_action = CMD_ACTION_NONE;
    }

    if (cmd_id == NULL) {
        return CMD_DECISION_REJECT_INVALID;
    }

    size_t id_len = strlen(cmd_id);
    if (id_len < 8U || id_len > 64U) {
        return CMD_DECISION_REJECT_INVALID;
    }

    CommandAction action = command_guard_parse_action(action_str);
    if (action == CMD_ACTION_NONE) {
        return CMD_DECISION_REJECT_INVALID;
    }

    CommandDecision decision = evaluate_id_and_age(last_handled_id, cmd_id, requested_at_ms, now_epoch_ms, max_age_ms);
    if (decision == CMD_DECISION_ACCEPT && out_action != NULL) {
        *out_action = action;
    }
    return decision;
}

CommandDecision command_guard_evaluate_ping(
    const char *last_ping_id,
    const char *ping_id,
    uint64_t requested_at_ms,
    uint64_t now_epoch_ms,
    uint64_t max_age_ms) {
    if (ping_id == NULL) {
        return CMD_DECISION_REJECT_INVALID;
    }
    size_t id_len = strlen(ping_id);
    if (id_len < 8U || id_len > 64U) {
        return CMD_DECISION_REJECT_INVALID;
    }
    return evaluate_id_and_age(last_ping_id, ping_id, requested_at_ms, now_epoch_ms, max_age_ms);
}

typedef struct {
    unsigned long major;
    unsigned long minor;
    unsigned long patch;
    const char *prerelease; // NULL if release build
} SemVer;

static bool parse_semver(const char *s, SemVer *out) {
    if (s == NULL || *s == '\0') {
        return false;
    }
    if (*s == 'v' || *s == 'V') {
        ++s;
    }

    char *end = NULL;
    if (!isdigit((unsigned char)*s)) return false;
    out->major = strtoul(s, &end, 10);
    if (*end != '.') return false;

    s = end + 1;
    if (!isdigit((unsigned char)*s)) return false;
    out->minor = strtoul(s, &end, 10);
    if (*end != '.') return false;

    s = end + 1;
    if (!isdigit((unsigned char)*s)) return false;
    out->patch = strtoul(s, &end, 10);

    if (*end == '-') {
        if (end[1] == '\0' || end[1] == '+') {
            return false;
        }
        out->prerelease = end + 1;
    } else if (*end == '\0' || *end == '+') {
        out->prerelease = NULL;
    } else {
        return false;
    }
    return true;
}

static size_t prerelease_end_len(const char *s) {
    size_t len = 0U;
    while (s[len] != '\0' && s[len] != '+') {
        ++len;
    }
    return len;
}

static bool is_all_digits(const char *s, size_t len) {
    if (len == 0U) {
        return false;
    }
    for (size_t i = 0U; i < len; ++i) {
        if (!isdigit((unsigned char)s[i])) {
            return false;
        }
    }
    return true;
}

static int compare_numeric_tokens(const char *a, size_t a_len, const char *b, size_t b_len) {
    while (a_len > 1U && *a == '0') {
        ++a;
        --a_len;
    }
    while (b_len > 1U && *b == '0') {
        ++b;
        --b_len;
    }
    if (a_len != b_len) {
        return (a_len < b_len) ? -1 : 1;
    }
    int cmp = memcmp(a, b, a_len);
    if (cmp < 0) return -1;
    if (cmp > 0) return 1;
    return 0;
}

static int compare_prerelease(const char *a, const char *b) {
    const char *a_end = a + prerelease_end_len(a);
    const char *b_end = b + prerelease_end_len(b);

    while (a < a_end && b < b_end) {
        const char *a_dot = (const char *)memchr(a, '.', (size_t)(a_end - a));
        const char *b_dot = (const char *)memchr(b, '.', (size_t)(b_end - b));
        size_t a_len = (a_dot != NULL) ? (size_t)(a_dot - a) : (size_t)(a_end - a);
        size_t b_len = (b_dot != NULL) ? (size_t)(b_dot - b) : (size_t)(b_end - b);

        bool a_num = is_all_digits(a, a_len);
        bool b_num = is_all_digits(b, b_len);

        int cmp = 0;
        if (a_num && b_num) {
            cmp = compare_numeric_tokens(a, a_len, b, b_len);
        } else if (a_num != b_num) {
            // SemVer 2.0.0 §11.4.3: numeric identifiers always have lower precedence than non-numeric.
            cmp = a_num ? -1 : 1;
        } else {
            size_t min_len = (a_len < b_len) ? a_len : b_len;
            cmp = memcmp(a, b, min_len);
            if (cmp < 0) {
                cmp = -1;
            } else if (cmp > 0) {
                cmp = 1;
            } else if (a_len != b_len) {
                cmp = (a_len < b_len) ? -1 : 1;
            }
        }

        if (cmp != 0) {
            return cmp;
        }

        a = (a_dot != NULL) ? (a_dot + 1) : a_end;
        b = (b_dot != NULL) ? (b_dot + 1) : b_end;
    }

    if (a < a_end) return 1;
    if (b < b_end) return -1;
    return 0;
}

int ota_compare_semver(const char *a, const char *b) {
    SemVer va, vb;
    bool ok_a = parse_semver(a, &va);
    bool ok_b = parse_semver(b, &vb);
    if (!ok_a && !ok_b) return 0;
    if (!ok_a) return -1;
    if (!ok_b) return 1;

    if (va.major != vb.major) return (va.major < vb.major) ? -1 : 1;
    if (va.minor != vb.minor) return (va.minor < vb.minor) ? -1 : 1;
    if (va.patch != vb.patch) return (va.patch < vb.patch) ? -1 : 1;

    // Release (no prerelease tag) > prerelease tag
    if (va.prerelease == NULL && vb.prerelease == NULL) return 0;
    if (va.prerelease == NULL) return 1;
    if (vb.prerelease == NULL) return -1;

    return compare_prerelease(va.prerelease, vb.prerelease);
}

bool ota_is_safe_filename(const char *name) {
    if (name == NULL) {
        return false;
    }
    size_t len = strlen(name);
    if (len == 0U || len > 64U) {
        return false;
    }
    if (strstr(name, "..") != NULL) {
        return false;
    }
    for (size_t i = 0U; i < len; ++i) {
        unsigned char c = (unsigned char)name[i];
        bool allowed = isalnum(c) || c == '.' || c == '-' || c == '_';
        if (!allowed) {
            return false;
        }
    }
    return name[0] != '.';
}

bool ota_is_valid_sha256_hex(const char *hex) {
    if (hex == NULL || strlen(hex) != 64U) {
        return false;
    }
    for (size_t i = 0U; i < 64U; ++i) {
        if (!isxdigit((unsigned char)hex[i])) {
            return false;
        }
    }
    return true;
}

StreamRoute command_guard_stream_route(const char *path, char *out_uid, size_t out_len) {
    if (out_uid != NULL && out_len > 0U) {
        out_uid[0] = '\0';
    }
    if (path == NULL) {
        return STREAM_ROUTE_IGNORE;
    }
    if (strcmp(path, "/") == 0 || path[0] == '\0') {
        return STREAM_ROUTE_ROOT;
    }
    if (strcmp(path, "/command") == 0) {
        return STREAM_ROUTE_COMMAND;
    }
    if (strcmp(path, "/ping") == 0) {
        return STREAM_ROUTE_PING;
    }
    static const char REQUESTS[] = "/lanKeyRequests";
    size_t n = sizeof(REQUESTS) - 1U;
    if (strncmp(path, REQUESTS, n) == 0) {
        if (path[n] == '\0') {
            return STREAM_ROUTE_LAN_REQUESTS;
        }
        if (path[n] == '/' && path[n + 1U] != '\0' && strchr(path + n + 1U, '/') == NULL) {
            const char *uid = path + n + 1U;
            size_t len = strlen(uid);
            if (out_uid == NULL || len >= out_len) {
                return STREAM_ROUTE_IGNORE;
            }
            memcpy(out_uid, uid, len + 1U);
            return STREAM_ROUTE_LAN_REQUEST_ONE;
        }
    }
    return STREAM_ROUTE_IGNORE;
}
