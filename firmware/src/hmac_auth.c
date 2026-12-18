#include "hmac_auth.h"

#include <string.h>

static const char HEX_DIGITS[] = "0123456789abcdef";

void hmac_bytes_to_hex(const uint8_t *bytes, size_t len, char *out_hex) {
    for (size_t i = 0U; i < len; ++i) {
        out_hex[i * 2U] = HEX_DIGITS[(bytes[i] >> 4U) & 0x0FU];
        out_hex[i * 2U + 1U] = HEX_DIGITS[bytes[i] & 0x0FU];
    }
    out_hex[len * 2U] = '\0';
}

bool hmac_constant_time_equal(const void *a, const void *b, size_t len) {
    const volatile uint8_t *pa = (const volatile uint8_t *)a;
    const volatile uint8_t *pb = (const volatile uint8_t *)b;
    uint8_t diff = 0U;
    for (size_t i = 0U; i < len; ++i) {
        diff |= (uint8_t)(pa[i] ^ pb[i]);
    }
    return diff == 0U;
}

static char to_lower_ascii(char c) {
    if (c >= 'A' && c <= 'F') {
        return (char)(c + ('a' - 'A'));
    }
    return c;
}

// Portable FIPS 180-4 SHA-256 + RFC 2104 HMAC-SHA256. The same code runs on the device and in
// the native unit tests, so the tested implementation is the shipped one.
typedef struct {
    uint32_t state[8];
    uint64_t bit_count;
    uint8_t buffer[64];
    size_t buffer_len;
} Sha256Ctx;

static const uint32_t SHA256_K[64] = {
    0x428a2f98U, 0x71374491U, 0xb5c0fbcfU, 0xe9b5dba5U,
    0x3956c25bU, 0x59f111f1U, 0x923f82a4U, 0xab1c5ed5U,
    0xd807aa98U, 0x12835b01U, 0x243185beU, 0x550c7dc3U,
    0x72be5d74U, 0x80deb1feU, 0x9bdc06a7U, 0xc19bf174U,
    0xe49b69c1U, 0xefbe4786U, 0x0fc19dc6U, 0x240ca1ccU,
    0x2de92c6fU, 0x4a7484aaU, 0x5cb0a9dcU, 0x76f988daU,
    0x983e5152U, 0xa831c66dU, 0xb00327c8U, 0xbf597fc7U,
    0xc6e00bf3U, 0xd5a79147U, 0x06ca6351U, 0x14292967U,
    0x27b70a85U, 0x2e1b2138U, 0x4d2c6dfcU, 0x53380d13U,
    0x650a7354U, 0x766a0abbU, 0x81c2c92eU, 0x92722c85U,
    0xa2bfe8a1U, 0xa81a664bU, 0xc24b8b70U, 0xc76c51a3U,
    0xd192e819U, 0xd6990624U, 0xf40e3585U, 0x106aa070U,
    0x19a4c116U, 0x1e376c08U, 0x2748774cU, 0x34b0bcb5U,
    0x391c0cb3U, 0x4ed8aa4aU, 0x5b9cca4fU, 0x682e6ff3U,
    0x748f82eeU, 0x78a5636fU, 0x84c87814U, 0x8cc70208U,
    0x90befffaU, 0xa4506cebU, 0xbef9a3f7U, 0xc67178f2U
};

static inline uint32_t rotr32(uint32_t x, uint32_t n) {
    return (x >> n) | (x << (32U - n));
}

static void sha256_transform(Sha256Ctx *ctx, const uint8_t block[64]) {
    uint32_t w[64];
    for (size_t i = 0U; i < 16U; ++i) {
        w[i] = ((uint32_t)block[i * 4U] << 24U) |
               ((uint32_t)block[i * 4U + 1U] << 16U) |
               ((uint32_t)block[i * 4U + 2U] << 8U) |
               ((uint32_t)block[i * 4U + 3U]);
    }
    for (size_t i = 16U; i < 64U; ++i) {
        uint32_t s0 = rotr32(w[i - 15U], 7U) ^ rotr32(w[i - 15U], 18U) ^ (w[i - 15U] >> 3U);
        uint32_t s1 = rotr32(w[i - 2U], 17U) ^ rotr32(w[i - 2U], 19U) ^ (w[i - 2U] >> 10U);
        w[i] = w[i - 16U] + s0 + w[i - 7U] + s1;
    }

    uint32_t a = ctx->state[0];
    uint32_t b = ctx->state[1];
    uint32_t c = ctx->state[2];
    uint32_t d = ctx->state[3];
    uint32_t e = ctx->state[4];
    uint32_t f = ctx->state[5];
    uint32_t g = ctx->state[6];
    uint32_t h = ctx->state[7];

    for (size_t i = 0U; i < 64U; ++i) {
        uint32_t S1 = rotr32(e, 6U) ^ rotr32(e, 11U) ^ rotr32(e, 25U);
        uint32_t ch = (e & f) ^ ((~e) & g);
        uint32_t temp1 = h + S1 + ch + SHA256_K[i] + w[i];
        uint32_t S0 = rotr32(a, 2U) ^ rotr32(a, 13U) ^ rotr32(a, 22U);
        uint32_t maj = (a & b) ^ (a & c) ^ (b & c);
        uint32_t temp2 = S0 + maj;

        h = g;
        g = f;
        f = e;
        e = d + temp1;
        d = c;
        c = b;
        b = a;
        a = temp1 + temp2;
    }

    ctx->state[0] += a;
    ctx->state[1] += b;
    ctx->state[2] += c;
    ctx->state[3] += d;
    ctx->state[4] += e;
    ctx->state[5] += f;
    ctx->state[6] += g;
    ctx->state[7] += h;
}

static void sha256_init(Sha256Ctx *ctx) {
    ctx->state[0] = 0x6a09e667U;
    ctx->state[1] = 0xbb67ae85U;
    ctx->state[2] = 0x3c6ef372U;
    ctx->state[3] = 0xa54ff53aU;
    ctx->state[4] = 0x510e527fU;
    ctx->state[5] = 0x9b05688cU;
    ctx->state[6] = 0x1f83d9abU;
    ctx->state[7] = 0x5be0cd19U;
    ctx->bit_count = 0U;
    ctx->buffer_len = 0U;
}

static void sha256_update(Sha256Ctx *ctx, const uint8_t *data, size_t len) {
    for (size_t i = 0U; i < len; ++i) {
        ctx->buffer[ctx->buffer_len++] = data[i];
        if (ctx->buffer_len == 64U) {
            sha256_transform(ctx, ctx->buffer);
            ctx->bit_count += 512U;
            ctx->buffer_len = 0U;
        }
    }
}

static void sha256_final(Sha256Ctx *ctx, uint8_t hash[32]) {
    ctx->bit_count += (uint64_t)ctx->buffer_len * 8U;
    ctx->buffer[ctx->buffer_len++] = 0x80U;

    if (ctx->buffer_len > 56U) {
        while (ctx->buffer_len < 64U) {
            ctx->buffer[ctx->buffer_len++] = 0x00U;
        }
        sha256_transform(ctx, ctx->buffer);
        ctx->buffer_len = 0U;
    }

    while (ctx->buffer_len < 56U) {
        ctx->buffer[ctx->buffer_len++] = 0x00U;
    }

    for (int i = 7; i >= 0; --i) {
        ctx->buffer[ctx->buffer_len++] = (uint8_t)((ctx->bit_count >> (i * 8)) & 0xFFU);
    }
    sha256_transform(ctx, ctx->buffer);

    for (size_t i = 0U; i < 8U; ++i) {
        hash[i * 4U] = (uint8_t)((ctx->state[i] >> 24U) & 0xFFU);
        hash[i * 4U + 1U] = (uint8_t)((ctx->state[i] >> 16U) & 0xFFU);
        hash[i * 4U + 2U] = (uint8_t)((ctx->state[i] >> 8U) & 0xFFU);
        hash[i * 4U + 3U] = (uint8_t)(ctx->state[i] & 0xFFU);
    }
}

typedef struct {
    Sha256Ctx inner;
    uint8_t opad[64];
} HmacStream;

static void hmac_stream_init(HmacStream *s, const uint8_t *key, size_t key_len) {
    uint8_t key_block[64];
    memset(key_block, 0, sizeof(key_block));

    if (key_len > 64U) {
        Sha256Ctx kctx;
        sha256_init(&kctx);
        sha256_update(&kctx, key, key_len);
        sha256_final(&kctx, key_block);
    } else if (key_len > 0U) {
        memcpy(key_block, key, key_len);
    }

    uint8_t ipad[64];
    for (size_t i = 0U; i < 64U; ++i) {
        ipad[i] = (uint8_t)(key_block[i] ^ 0x36U);
        s->opad[i] = (uint8_t)(key_block[i] ^ 0x5CU);
    }

    sha256_init(&s->inner);
    sha256_update(&s->inner, ipad, sizeof(ipad));
}

static void hmac_stream_update(HmacStream *s, const void *data, size_t len) {
    if (len > 0U) {
        sha256_update(&s->inner, (const uint8_t *)data, len);
    }
}

static void hmac_stream_final(HmacStream *s, uint8_t out_mac[HMAC_SHA256_BYTES]) {
    uint8_t inner_hash[32];
    sha256_final(&s->inner, inner_hash);

    Sha256Ctx outer;
    sha256_init(&outer);
    sha256_update(&outer, s->opad, sizeof(s->opad));
    sha256_update(&outer, inner_hash, sizeof(inner_hash));
    sha256_final(&outer, out_mac);
}

void hmac_sha256_raw(
    const uint8_t *key,
    size_t key_len,
    const uint8_t *msg,
    size_t msg_len,
    uint8_t out_mac[HMAC_SHA256_BYTES]) {
    HmacStream stream;
    hmac_stream_init(&stream, key, key_len);
    hmac_stream_update(&stream, msg, msg_len);
    hmac_stream_final(&stream, out_mac);
}

void hmac_compute_request_signature(
    const char *secret,
    const char *method,
    const char *path,
    const char *nonce,
    const char *body,
    size_t body_len,
    char out_hex[HMAC_SHA256_HEX_LEN + 1U]) {
    hmac_compute_user_request_signature(secret, method, path, nonce, NULL, body, body_len, out_hex);
}

void hmac_compute_user_request_signature(
    const char *secret,
    const char *method,
    const char *path,
    const char *nonce,
    const char *uid,
    const char *body,
    size_t body_len,
    char out_hex[HMAC_SHA256_HEX_LEN + 1U]) {
    static const char NL = '\n';
    HmacStream stream;
    hmac_stream_init(&stream, (const uint8_t *)secret, strlen(secret));
    hmac_stream_update(&stream, method, strlen(method));
    hmac_stream_update(&stream, &NL, 1U);
    hmac_stream_update(&stream, path, strlen(path));
    hmac_stream_update(&stream, &NL, 1U);
    hmac_stream_update(&stream, nonce, strlen(nonce));
    hmac_stream_update(&stream, &NL, 1U);
    if (uid != NULL) {
        hmac_stream_update(&stream, uid, strlen(uid));
        hmac_stream_update(&stream, &NL, 1U);
    }
    if (body != NULL && body_len > 0U) {
        hmac_stream_update(&stream, body, body_len);
    }

    uint8_t mac[HMAC_SHA256_BYTES];
    hmac_stream_final(&stream, mac);
    hmac_bytes_to_hex(mac, HMAC_SHA256_BYTES, out_hex);
}

void hmac_auth_init(HmacAuth *auth, uint32_t nonce_ttl_ms) {
    memset(auth, 0, sizeof(*auth));
    auth->nonce_ttl_ms = nonce_ttl_ms > 0U ? nonce_ttl_ms : HMAC_DEFAULT_TTL_MS;
}

static void expire_slots(HmacAuth *auth, uint32_t now_ms) {
    for (size_t i = 0U; i < HMAC_NONCE_SLOTS; ++i) {
        HmacNonceSlot *s = &auth->slots[i];
        if (s->active && (uint32_t)(now_ms - s->issued_at_ms) > auth->nonce_ttl_ms) {
            s->active = false;
        }
    }
}

static size_t client_slot_count(const HmacAuth *auth, uint32_t client_id) {
    size_t n = 0U;
    for (size_t i = 0U; i < HMAC_NONCE_SLOTS; ++i) {
        if (auth->slots[i].active && auth->slots[i].client_id == client_id) {
            ++n;
        }
    }
    return n;
}

// Oldest active slot, optionally restricted to one client. Returns -1 if none.
static int oldest_slot(const HmacAuth *auth, uint32_t now_ms, bool any_client, uint32_t client_id) {
    int best = -1;
    uint32_t best_age = 0U;
    for (size_t i = 0U; i < HMAC_NONCE_SLOTS; ++i) {
        const HmacNonceSlot *s = &auth->slots[i];
        if (!s->active || (!any_client && s->client_id != client_id)) {
            continue;
        }
        uint32_t age = now_ms - s->issued_at_ms;
        if (best < 0 || age > best_age) {
            best = (int)i;
            best_age = age;
        }
    }
    return best;
}

static size_t choose_slot(HmacAuth *auth, uint32_t now_ms, uint32_t client_id) {
    expire_slots(auth, now_ms);

    if (client_slot_count(auth, client_id) >= HMAC_MAX_NONCES_PER_CLIENT) {
        return (size_t)oldest_slot(auth, now_ms, false, client_id);
    }

    for (size_t i = 0U; i < HMAC_NONCE_SLOTS; ++i) {
        if (!auth->slots[i].active) {
            return i;
        }
    }

    // Table full: a client that already holds a nonce recycles its own oldest one.
    if (client_slot_count(auth, client_id) > 0U) {
        return (size_t)oldest_slot(auth, now_ms, false, client_id);
    }

    // A new client with the table full of other clients' nonces: evict from whichever client
    // holds the most slots, so a well-behaved client with a single nonce is the last to lose it.
    size_t heaviest_count = 0U;
    uint32_t heaviest_client = 0U;
    for (size_t i = 0U; i < HMAC_NONCE_SLOTS; ++i) {
        size_t n = client_slot_count(auth, auth->slots[i].client_id);
        if (n > heaviest_count) {
            heaviest_count = n;
            heaviest_client = auth->slots[i].client_id;
        }
    }
    if (heaviest_count > 1U) {
        return (size_t)oldest_slot(auth, now_ms, false, heaviest_client);
    }
    return (size_t)oldest_slot(auth, now_ms, true, 0U);
}

void hmac_auth_issue_nonce(
    HmacAuth *auth,
    const uint8_t random_bytes[HMAC_NONCE_BYTES],
    uint32_t now_ms,
    uint32_t client_id,
    char out_nonce[HMAC_NONCE_HEX_LEN + 1U]) {
    HmacNonceSlot *slot = &auth->slots[choose_slot(auth, now_ms, client_id)];

    slot->active = true;
    slot->issued_at_ms = now_ms;
    slot->client_id = client_id;
    hmac_bytes_to_hex(random_bytes, HMAC_NONCE_BYTES, slot->nonce);

    memcpy(out_nonce, slot->nonce, HMAC_NONCE_HEX_LEN + 1U);
}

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
    uint32_t now_ms) {
    return hmac_auth_verify_user_request(
        auth, client_id, secret, method, path, nonce, NULL, body, body_len, provided_sig_hex, now_ms);
}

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
    uint32_t now_ms) {
    if (secret == NULL || method == NULL || path == NULL ||
        nonce == NULL || provided_sig_hex == NULL) {
        return false;
    }

    if (strlen(secret) == 0U ||
        strlen(nonce) != HMAC_NONCE_HEX_LEN ||
        strlen(provided_sig_hex) != HMAC_SHA256_HEX_LEN) {
        return false;
    }

    // Find matching non-expired nonce slot in the ring buffer.
    int matched_index = -1;
    for (int i = 0; i < (int)HMAC_NONCE_SLOTS; ++i) {
        if (!auth->slots[i].active) {
            continue;
        }
        uint32_t age_ms = now_ms - auth->slots[i].issued_at_ms;
        if (age_ms > auth->nonce_ttl_ms) {
            // Expire stale slot eagerly.
            auth->slots[i].active = false;
            continue;
        }
        if (auth->slots[i].client_id == client_id &&
            hmac_constant_time_equal(auth->slots[i].nonce, nonce, HMAC_NONCE_HEX_LEN)) {
            matched_index = i;
        }
    }

    if (matched_index < 0) {
        return false;
    }

    // Consume nonce immediately (single-use even if signature check fails).
    auth->slots[matched_index].active = false;
    memset(auth->slots[matched_index].nonce, 0, sizeof(auth->slots[matched_index].nonce));

    char expected_hex[HMAC_SHA256_HEX_LEN + 1U];
    hmac_compute_user_request_signature(secret, method, path, nonce, uid, body, body_len, expected_hex);

    char normalized_sig[HMAC_SHA256_HEX_LEN + 1U];
    for (size_t i = 0U; i < HMAC_SHA256_HEX_LEN; ++i) {
        normalized_sig[i] = to_lower_ascii(provided_sig_hex[i]);
    }
    normalized_sig[HMAC_SHA256_HEX_LEN] = '\0';

    return hmac_constant_time_equal(expected_hex, normalized_sig, HMAC_SHA256_HEX_LEN);
}
