package com.garagedoor.v2.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.net.InetAddress

class NsdDiscoveryManagerTest {

    @Test
    fun `prefers IPv4 over IPv6 link-local`() {
        val linkLocalV6 = InetAddress.getByName("fe80::1234:5678:abcd:ef01")
        val ipv4 = InetAddress.getByName("192.168.1.42")

        assertEquals("192.168.1.42", selectPreferredHostAddress(listOf(linkLocalV6, ipv4)))
    }

    @Test
    fun `ignores IPv6 link-local when no other address exists`() {
        val linkLocalV6 = InetAddress.getByName("fe80::1")

        assertNull(selectPreferredHostAddress(listOf(linkLocalV6)))
    }

    @Test
    fun `falls back to global IPv6 when no IPv4 is present`() {
        val globalV6 = InetAddress.getByName("2001:db8::42")

        assertEquals("2001:db8:0:0:0:0:0:42", selectPreferredHostAddress(listOf(globalV6)))
    }

    @Test
    fun `skips loopback addresses`() {
        val loopback = InetAddress.getByName("127.0.0.1")
        val lanV4 = InetAddress.getByName("10.0.0.55")

        assertEquals("10.0.0.55", selectPreferredHostAddress(listOf(loopback, lanV4)))
    }
}
