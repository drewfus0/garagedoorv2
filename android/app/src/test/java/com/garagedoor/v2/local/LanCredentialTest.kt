package com.garagedoor.v2.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LanCredentialTest {
    private val key = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"

    @Test
    fun `user keys round-trip and shared secrets stay plain`() {
        val encoded = LanCredential.encodeUserKey("TJ6AhpeuHIZFVGP9gm7bWhzxiB03", key)
        val decoded = LanCredential.decode(encoded)
        assertTrue(decoded.isUserKey)
        assertEquals("TJ6AhpeuHIZFVGP9gm7bWhzxiB03", decoded.uid)
        assertEquals(key, decoded.key)

        val shared = LanCredential.decode(key)
        assertFalse(shared.isUserKey)
        assertNull(shared.uid)
        assertEquals(key, shared.key)
    }

    @Test
    fun `malformed user keys are treated as a plain secret, never half-parsed`() {
        for (bad in listOf("u:", "u:uid", "u::$key", "u:bad uid:$key", "u:uid:${key.uppercase()}", "u:uid:abc")) {
            assertNull(bad, LanCredential.decode(bad).uid)
        }
    }

    @Test(expected = IllegalArgumentException::class)
    fun `encoding refuses an invalid uid`() {
        LanCredential.encodeUserKey("a\nb", key)
    }

    @Test
    fun `v2 signature matches the firmware vector`() {
        val secret = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
        val nonce = "00112233445566778899aabbccddeeff"
        // Same vectors as firmware/test/test_core/test_main.c (test_hmac_user_signature_format_vectors).
        assertEquals(
            "80c69b0c545e0d24365f0f376952de8beb649446d3dd02c9f1acf63c5b899f77",
            HmacSigner.signRequest(secret, "POST", "/api/v1/toggle", nonce, "{}", uid = "userA")
        )
        assertEquals(
            "b239320e3c12b6b2178495afc18b89cdb54b674020116f4088f5df1de8faba51",
            HmacSigner.signRequest(secret, "POST", "/api/v1/toggle", nonce, "{}")
        )
    }
}
