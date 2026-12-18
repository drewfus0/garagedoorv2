package com.garagedoor.v2.local

import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Computes HMAC-SHA256 signatures matching the controller firmware (`hmac_auth.c`).
 * Canonical payload: `METHOD + "\n" + PATH + "\n" + NONCE + "\n" + BODY`, or with a per-user key
 * (LAN API v2) `METHOD + "\n" + PATH + "\n" + NONCE + "\n" + UID + "\n" + BODY`.
 */
object HmacSigner {
    private const val ALGORITHM = "HmacSHA256"
    private val HEX_CHARS = "0123456789abcdef".toCharArray()

    fun hmacSha256Hex(key: ByteArray, message: ByteArray): String {
        val mac = Mac.getInstance(ALGORITHM)
        mac.init(SecretKeySpec(key, ALGORITHM))
        val digest = mac.doFinal(message)
        return bytesToHex(digest)
    }

    fun signRequest(
        secret: String,
        method: String,
        path: String,
        nonce: String,
        body: String = "",
        uid: String? = null
    ): String {
        val canonical = buildString(method.length + path.length + nonce.length + body.length + 4 + (uid?.length ?: 0)) {
            append(method.uppercase())
            append('\n')
            append(path)
            append('\n')
            append(nonce)
            append('\n')
            if (uid != null) {
                append(uid)
                append('\n')
            }
            append(body)
        }
        return hmacSha256Hex(
            key = secret.toByteArray(Charsets.UTF_8),
            message = canonical.toByteArray(Charsets.UTF_8)
        )
    }

    fun bytesToHex(bytes: ByteArray): String {
        val out = CharArray(bytes.size * 2)
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xFF
            out[i * 2] = HEX_CHARS[v ushr 4]
            out[i * 2 + 1] = HEX_CHARS[v and 0x0F]
        }
        return String(out)
    }
}
