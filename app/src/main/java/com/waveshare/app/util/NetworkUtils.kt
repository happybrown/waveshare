package com.waveshare.app.util

import java.net.Inet4Address
import java.net.NetworkInterface

data class HostPort(val host: String, val port: Int)

/**
 * Local IPv4 lookup (preferring Wi-Fi over VPN/cellular) and strict host:port parser
 * that safely handles IPv4, IPv4:port, and bracketed IPv6 inputs.
 */
object NetworkUtils {
    private val IPV4_REGEX = Regex("^(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})$")
    private val PREFERRED_WIFI_PREFIXES = listOf("wlan", "wifi", "ap", "swlan")
    private val DEPRIORITIZED_PREFIXES = listOf("tun", "tap", "ppp", "rmnet", "ccmni", "p2p", "dummy")

    fun localIpv4Address(): String? {
        return runCatching {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return null
            var fallback: String? = null
            for (ni in interfaces) {
                if (!ni.isUp || ni.isLoopback) continue
                val name = ni.name.orEmpty().lowercase()
                val isWifi = PREFERRED_WIFI_PREFIXES.any { name.startsWith(it) }
                val isDeprioritized = DEPRIORITIZED_PREFIXES.any { name.startsWith(it) }
                for (addr in ni.inetAddresses) {
                    if (!addr.isLoopbackAddress && addr is Inet4Address && addr.isSiteLocalAddress) {
                        val ip = addr.hostAddress ?: continue
                        if (isWifi) return ip
                        if (!isDeprioritized && fallback == null) fallback = ip
                    }
                }
            }
            fallback
        }.getOrNull()
    }

    /**
     * Parses user-supplied host/port input:
     * - "192.168.0.12" -> HostPort("192.168.0.12", defaultPort)
     * - "192.168.0.12:45455" -> HostPort("192.168.0.12", 45455)
     * - "[fe80::1]:45455" -> HostPort("fe80::1", 45455)
     * - "fe80::1" -> HostPort("fe80::1", defaultPort)
     * Returns null on malformed host or port outside 1..65535.
     */
    fun parseHostPort(raw: String, defaultPort: Int): HostPort? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null

        val host: String
        val port: Int
        if (trimmed.startsWith("[")) {
            val closeIdx = trimmed.indexOf(']')
            if (closeIdx <= 1) return null
            host = trimmed.substring(1, closeIdx)
            val rest = trimmed.substring(closeIdx + 1)
            port = when {
                rest.isEmpty() -> defaultPort
                rest.startsWith(":") -> rest.substring(1).toIntOrNull() ?: return null
                else -> return null
            }
        } else {
            val colonCount = trimmed.count { it == ':' }
            when {
                colonCount == 0 -> {
                    host = trimmed
                    port = defaultPort
                }
                colonCount == 1 -> {
                    val idx = trimmed.indexOf(':')
                    host = trimmed.substring(0, idx).trim()
                    port = trimmed.substring(idx + 1).trim().toIntOrNull() ?: return null
                }
                else -> {
                    // Bare IPv6 address (do not split on ':')
                    host = trimmed
                    port = defaultPort
                }
            }
        }

        if (port !in 1..65535) return null
        if (host.contains(" ")) return null
        if (IPV4_REGEX.matches(host)) {
            val octets = host.split('.').map { it.toIntOrNull() ?: return null }
            if (octets.any { it !in 0..255 }) return null
        } else if (host.contains('.')) {
            // Reject obviously malformed IPv4-like strings such as "999.999.1.1" or "1.2.3"
            val parts = host.split('.')
            if (parts.all { p -> p.all { it.isDigit() } && p.isNotEmpty() }) return null
        }
        return HostPort(host, port)
    }
}
