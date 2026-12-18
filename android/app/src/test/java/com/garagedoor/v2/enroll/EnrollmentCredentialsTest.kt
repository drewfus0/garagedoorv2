package com.garagedoor.v2.enroll

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.SecureRandom

class EnrollmentCredentialsTest {
    @Test
    fun generatesWellFormedUniqueLogins() {
        val a = EnrollmentCredentials.generate("9cba9d", "rainbowgarage-v2", SecureRandom())
        val b = EnrollmentCredentials.generate("9cba9d", "rainbowgarage-v2", SecureRandom())

        val email = Regex("^garage-9cba9d-[0-9a-f]{6}@devices\\.rainbowgarage-v2\\.firebaseapp\\.com$")
        assertTrue(a.email, email.matches(a.email))
        assertEquals(EnrollmentCredentials.PASSWORD_LENGTH, a.password.length)
        assertTrue(a.password.all { it.isLetterOrDigit() })
        assertNotEquals(a.email, b.email)
        assertNotEquals(a.password, b.password)
        // Firmware limits: email and password at most 128 chars each.
        assertTrue(a.email.length <= 128)
    }

    @Test
    fun neverPrintsThePassword() {
        val creds = EnrollmentCredentials.generate("9cba9d", "p")
        assertFalse(creds.toString().contains(creds.password))
    }

    @Test
    fun validatesDeviceIdsAndSecrets() {
        assertTrue(EnrollmentCredentials.isValidDeviceId("9cba9d"))
        for (bad in listOf("9CBA9D", "9cba9", "9cba9d0", "garage-9cba9d", "")) {
            assertFalse(bad, EnrollmentCredentials.isValidDeviceId(bad))
        }
        assertTrue(EnrollmentCredentials.isValidLocalSecret("f".repeat(64)))
        assertFalse(EnrollmentCredentials.isValidLocalSecret("F".repeat(64)))
        assertFalse(EnrollmentCredentials.isValidLocalSecret("f".repeat(63)))
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsInvalidDeviceId() {
        EnrollmentCredentials.generate("../evil", "p")
    }
}
