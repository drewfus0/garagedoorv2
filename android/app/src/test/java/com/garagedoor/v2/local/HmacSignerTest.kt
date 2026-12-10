package com.garagedoor.v2.local

import org.junit.Assert.assertEquals
import org.junit.Test

class HmacSignerTest {

    @Test
    fun rfc4231TestCase1() {
        val key = ByteArray(20) { 0x0b }
        val data = "Hi There".toByteArray(Charsets.UTF_8)
        assertEquals(
            "b0344c61d8db38535ca8afceaf0bf12b881dc200c9833da726e9376c2e32cff7",
            HmacSigner.hmacSha256Hex(key, data)
        )
    }

    @Test
    fun rfc4231TestCase2() {
        val key = "Jefe".toByteArray(Charsets.UTF_8)
        val data = "what do ya want for nothing?".toByteArray(Charsets.UTF_8)
        assertEquals(
            "5bdcc146bf60754e6a042426089575c75a003f089d2739839dec58b964ec3843",
            HmacSigner.hmacSha256Hex(key, data)
        )
    }

    @Test
    fun signRequestMatchesCanonicalFormat() {
        val secret = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
        val nonce = "0102030405060708090a0b0c0d0e0f10"
        val body = "{\"ssid\":\"HomeWiFi\"}"
        val expected = HmacSigner.hmacSha256Hex(
            secret.toByteArray(Charsets.UTF_8),
            "POST\n/api/v1/wifi/networks\n$nonce\n$body".toByteArray(Charsets.UTF_8)
        )

        val actual = HmacSigner.signRequest(
            secret = secret,
            method = "post",
            path = "/api/v1/wifi/networks",
            nonce = nonce,
            body = body
        )
        assertEquals(expected, actual)
        assertEquals(64, actual.length)
    }
}
