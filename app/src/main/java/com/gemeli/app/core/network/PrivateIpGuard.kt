package com.gemeli.app.core.network

/**
 * Enforces that router requests only ever target local private IPv4 addresses (RFC1918),
 * preventing credentials or cleartext HTTP traffic from ever leaving the local LAN.
 */
object PrivateIpGuard {

    fun isPrivateLanIp(host: String, allowLoopbackForTest: Boolean = false): Boolean {
        val cleaned = host.trim().removePrefix("[").removeSuffix("]")
        if (allowLoopbackForTest && (cleaned == "127.0.0.1" || cleaned == "localhost")) {
            return true
        }
        val parts = cleaned.split('.')
        if (parts.size != 4) return false

        val octets = parts.map { part ->
            val value = part.toIntOrNull() ?: return false
            if (value !in 0..255) return false
            value
        }

        val a = octets[0]
        val b = octets[1]

        return when {
            a == 10 -> true // 10.0.0.0/8
            a == 172 && b in 16..31 -> true // 172.16.0.0/12
            a == 192 && b == 168 -> true // 192.168.0.0/16
            else -> false
        }
    }
}
