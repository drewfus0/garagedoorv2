package com.garagedoor.v2.enroll

import java.security.SecureRandom

/** Firebase email/password login that a newly enrolled controller signs in with. */
data class DeviceAccountCredentials(val email: String, val password: String) {
    override fun toString(): String = "DeviceAccountCredentials(email=$email, password=<redacted>)"
}

object EnrollmentCredentials {
    const val SETUP_SSID_PREFIX = "GarageDoor-"
    const val PASSWORD_LENGTH = 32

    private val DEVICE_ID = Regex("^[0-9a-f]{6}$")
    private val LOCAL_SECRET = Regex("^[0-9a-f]{64}$")
    private const val PASSWORD_ALPHABET =
        "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789"

    /** Device IDs are the last 3 bytes of the controller's MAC, as 6 lowercase hex chars. */
    fun isValidDeviceId(id: String): Boolean = DEVICE_ID.matches(id)

    fun isValidLocalSecret(secret: String): Boolean = LOCAL_SECRET.matches(secret)

    /**
     * A fresh login for [deviceId]. The random suffix keeps re-enrolling the same board from colliding
     * with its earlier account. The domain is never mailed; Firebase only checks the email's format.
     * The password (32 chars, ~190 bits) never leaves the app except to the device itself.
     */
    fun generate(
        deviceId: String,
        projectId: String,
        random: SecureRandom = SecureRandom()
    ): DeviceAccountCredentials {
        require(isValidDeviceId(deviceId)) { "Invalid device ID: $deviceId" }
        require(projectId.isNotBlank()) { "Missing Firebase project ID" }
        val suffix = buildString { repeat(6) { append("0123456789abcdef"[random.nextInt(16)]) } }
        val password = buildString {
            repeat(PASSWORD_LENGTH) { append(PASSWORD_ALPHABET[random.nextInt(PASSWORD_ALPHABET.length)]) }
        }
        return DeviceAccountCredentials(
            email = "garage-$deviceId-$suffix@devices.$projectId.firebaseapp.com",
            password = password
        )
    }
}
