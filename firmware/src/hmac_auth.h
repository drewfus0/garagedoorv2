#ifndef GARAGEDOOR_HMAC_AUTH_H
#define GARAGEDOOR_HMAC_AUTH_H

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

#define HMAC_SHA256_BYTES    32U
#define HMAC_SHA256_HEX_LEN  64U
#define HMAC_NONCE_BYTES     16U
#define HMAC_NONCE_HEX_LEN   32U
#define HMAC_SECRET_BYTES    32U
#define HMAC_SECRET_HEX_LEN  64U
#define HMAC_NONCE_SLOTS     8U
// Outstanding nonces allowed per client IP. A client asking for more reuses its own oldest
// slot, so one host flooding /api/v1/challenge can only evict its own nonces.
#define HMAC_MAX_NONCES_PER_CLIENT 2U
#define HMAC_DEFAULT_TTL_MS  15000U

typedef struct {
    bool active;
    uint32_t issued_at_ms;
    uint32_t client_id; // requester's IPv4 address; the nonce is only valid from this client
    char nonce[HMAC_NONCE_HEX_LEN + 1U];
} HmacNonceSlot;

typedef struct {
    uint32_t nonce_ttl_ms;
    HmacNonceSlot slots[HMAC_NONCE_SLOTS];
} HmacAuth;

void hmac_auth_init(HmacAuth *auth, uint32_t nonce_ttl_ms);

// Encodes `len` bytes into lowercase hex (`2 * len + 1` bytes required in `out_hex`).
void hmac_bytes_to_hex(const uint8_t *bytes, size_t len, char *out_hex);

// Constant-time byte comparison. Returns true iff both buffers match.
bool hmac_constant_time_equal(const void *a, const void *b, size_t len);

// Computes raw 32-byte HMAC-SHA256.
void hmac_sha256_raw(
    const uint8_t *key,
    size_t key_len,
    const uint8_t *msg,
    size_t msg_len,
    uint8_t out_mac[HMAC_SHA256_BYTES]);

// Computes lowercase hex HMAC-SHA256 over the canonical request format:
//   METHOD + "\n" + PATH + "\n" + NONCE + "\n" + BODY
// `out_hex` must be at least HMAC_SHA256_HEX_LEN + 1 bytes.
void hmac_compute_request_signature(
    const char *secret,
    const char *method,
    const char *path,
    const char *nonce,
    const char *body,
    size_t body_len,
    char out_hex[HMAC_SHA256_HEX_LEN + 1U]);

// Per-user variant (LAN API v2): when `uid` is not NULL the canonical message gains a UID line:
//   METHOD + "\n" + PATH + "\n" + NONCE + "\n" + UID + "\n" + BODY
// so a signature made with one user's key cannot be replayed under another uid. NULL = v1 format.
void hmac_compute_user_request_signature(
    const char *secret,
    const char *method,
    const char *path,
    const char *nonce,
    const char *uid,
    const char *body,
    size_t body_len,
    char out_hex[HMAC_SHA256_HEX_LEN + 1U]);

// Issues a single-use nonce for `client_id` (the requester's IPv4 address) from 16 caller-provided
// random bytes. Slot choice: expired slots are freed first; a client already holding
// HMAC_MAX_NONCES_PER_CLIENT nonces reuses its own oldest; otherwise a free slot; if the table is
// full, a client holding any nonce reuses its own oldest; only a client with none evicts another
// client's nonce (from the client holding the most slots, else the oldest overall).
// Writes the 32-char lowercase hex nonce + NUL terminator to `out_nonce`.
void hmac_auth_issue_nonce(
    HmacAuth *auth,
    const uint8_t random_bytes[HMAC_NONCE_BYTES],
    uint32_t now_ms,
    uint32_t client_id,
    char out_nonce[HMAC_NONCE_HEX_LEN + 1U]);

// Verifies an incoming request's X-Nonce and X-Signature headers.
// - Checks nonce presence, TTL, and that it was issued to the same `client_id`.
// - Immediately consumes (invalidates) the matching nonce slot even if the signature fails.
//   A nonce presented by a different client is rejected without being consumed.
// - Verifies HMAC-SHA256 in constant time (case-insensitive hex accepted).
bool hmac_auth_verify_request(
    HmacAuth *auth,
    uint32_t client_id,
    const char *secret,
    const char *method,
    const char *path,
    const char *nonce,
    const char *body,
    size_t body_len,
    const char *provided_sig_hex,
    uint32_t now_ms);

// hmac_auth_verify_request with the per-user message format (`uid` NULL = v1 format).
bool hmac_auth_verify_user_request(
    HmacAuth *auth,
    uint32_t client_id,
    const char *secret,
    const char *method,
    const char *path,
    const char *nonce,
    const char *uid,
    const char *body,
    size_t body_len,
    const char *provided_sig_hex,
    uint32_t now_ms);

#ifdef __cplusplus
}
#endif

#endif // GARAGEDOOR_HMAC_AUTH_H
