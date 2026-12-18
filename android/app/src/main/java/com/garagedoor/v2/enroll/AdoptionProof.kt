package com.garagedoor.v2.enroll

import com.garagedoor.v2.local.HmacSigner

/**
 * Adoption proof (design phase 3): lowercase hex HMAC-SHA256 keyed with the device's setup WiFi
 * password (from its sticker) over "adopt\n" + deviceId + "\n" + uid. A pending adoption record is
 * only trusted when this matches its `proof`. Mirrors lan_adoption_proof() in firmware/src/lan_access.c
 * and web/src/adoptionProof.ts.
 */
object AdoptionProof {
    private val DEVICE_ID = Regex("^[0-9a-f]{6}$")
    private val SETUP_PASSWORD = Regex("^[0-9a-f]{16}$")

    fun isValidDeviceId(id: String): Boolean = DEVICE_ID.matches(id)
    fun isValidSetupPassword(password: String): Boolean = SETUP_PASSWORD.matches(password)

    fun compute(setupPassword: String, deviceId: String, uid: String): String =
        HmacSigner.hmacSha256Hex(
            key = setupPassword.toByteArray(Charsets.UTF_8),
            message = "adopt\n$deviceId\n$uid".toByteArray(Charsets.UTF_8)
        )

    /** True when [proof] was made with this sticker password for this device and uid. */
    fun matches(setupPassword: String, deviceId: String, uid: String, proof: String): Boolean =
        java.security.MessageDigest.isEqual(
            compute(setupPassword, deviceId, uid).toByteArray(),
            proof.lowercase().toByteArray()
        )
}
