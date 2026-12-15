package com.garagedoor.v2.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import javax.crypto.AEADBadTagException
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

class PrefsSecretStoreTest {

    private fun generateTestKey(): SecretKey {
        val gen = KeyGenerator.getInstance("AES")
        gen.init(256)
        return gen.generateKey()
    }

    @Test
    fun `encrypt and decrypt round-trips 64-char hex secret`() {
        val key = generateTestKey()
        val secret = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"

        val encrypted = AesGcmSecretCipher.encrypt(secret, key)
        assertTrue(AesGcmSecretCipher.isEncrypted(encrypted))
        assertFalse(encrypted.contains(secret))

        val decrypted = AesGcmSecretCipher.decrypt(encrypted, key)
        assertEquals(secret, decrypted)
    }

    @Test
    fun `encrypt produces distinct ciphertexts for same plaintext`() {
        val key = generateTestKey()
        val secret = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"

        val enc1 = AesGcmSecretCipher.encrypt(secret, key)
        val enc2 = AesGcmSecretCipher.encrypt(secret, key)

        assertNotEquals(enc1, enc2)
        assertEquals(secret, AesGcmSecretCipher.decrypt(enc1, key))
        assertEquals(secret, AesGcmSecretCipher.decrypt(enc2, key))
    }

    @Test(expected = AEADBadTagException::class)
    fun `decrypt rejects ciphertext tampered with wrong key`() {
        val key1 = generateTestKey()
        val key2 = generateTestKey()
        val encrypted = AesGcmSecretCipher.encrypt("secret_value", key1)

        AesGcmSecretCipher.decrypt(encrypted, key2)
    }
}
