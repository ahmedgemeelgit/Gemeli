package com.gemeli.app

import com.gemeli.app.core.network.PrivateIpGuard
import com.gemeli.app.core.network.RouterHttpClientFactory
import okhttp3.Protocol
import okhttp3.TlsVersion
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PrivateIpGuardTest {

    @Test
    fun `allows RFC1918 private LAN addresses`() {
        assertTrue(PrivateIpGuard.isPrivateLanIp("192.168.1.1"))
        assertTrue(PrivateIpGuard.isPrivateLanIp("192.168.0.1"))
        assertTrue(PrivateIpGuard.isPrivateLanIp("10.0.0.1"))
        assertTrue(PrivateIpGuard.isPrivateLanIp("172.16.0.1"))
        assertTrue(PrivateIpGuard.isPrivateLanIp("172.31.255.254"))
    }

    @Test
    fun `blocks public and invalid IP addresses`() {
        assertFalse(PrivateIpGuard.isPrivateLanIp("8.8.8.8"))
        assertFalse(PrivateIpGuard.isPrivateLanIp("172.32.0.1"))
        assertFalse(PrivateIpGuard.isPrivateLanIp("172.15.255.255"))
        assertFalse(PrivateIpGuard.isPrivateLanIp("192.169.1.1"))
        assertFalse(PrivateIpGuard.isPrivateLanIp("example.com"))
        assertFalse(PrivateIpGuard.isPrivateLanIp("127.0.0.1", allowLoopbackForTest = false))
    }

    @Test
    fun `allows loopback only when test flag is enabled`() {
        assertTrue(PrivateIpGuard.isPrivateLanIp("127.0.0.1", allowLoopbackForTest = true))
        assertTrue(PrivateIpGuard.isPrivateLanIp("localhost", allowLoopbackForTest = true))
    }

    @Test
    fun `router http factory supports forced TLS 1_0 HTTP_1_1 client`() {
        val client = RouterHttpClientFactory.create(
            allowedGatewayHost = "127.0.0.1",
            allowLoopbackForTest = true,
            forceTls10 = true
        )
        assertEquals(listOf(Protocol.HTTP_1_1), client.protocols)
        assertTrue(client.connectionSpecs.any { spec ->
            spec.isTls && spec.tlsVersions?.contains(TlsVersion.TLS_1_0) == true
        })
    }
}
