package com.garagedoor.v2.local

/**
 * What the app signs LAN requests with. Either the setup secret an unenrolled device hands out
 * on its setup network (64 hex, LAN API v1 message format; enrollment only) or a per-user key issued by the device (LAN API v2: the uid travels in `X-User`
 * and is part of the signed message). A user key is carried through the existing `secret: String`
 * parameters encoded as `u:<uid>:<key>`; a setup secret never contains ':' so the two can't mix.
 */
data class LanCredential(val key: String, val uid: String?) {
    val isUserKey: Boolean get() = uid != null

    companion object {
        private const val PREFIX = "u:"
        private val UID = Regex("^[A-Za-z0-9_.-]{1,128}$")
        private val KEY = Regex("^[0-9a-f]{64}$")

        fun encodeUserKey(uid: String, key: String): String {
            require(UID.matches(uid)) { "Invalid uid for a LAN key" }
            require(KEY.matches(key)) { "Invalid LAN key" }
            return "$PREFIX$uid:$key"
        }

        fun decode(secret: String): LanCredential {
            if (secret.startsWith(PREFIX)) {
                val rest = secret.substring(PREFIX.length)
                val sep = rest.lastIndexOf(':')
                if (sep > 0) {
                    val uid = rest.substring(0, sep)
                    val key = rest.substring(sep + 1)
                    if (UID.matches(uid) && KEY.matches(key)) return LanCredential(key, uid)
                }
            }
            return LanCredential(secret, null)
        }
    }
}
