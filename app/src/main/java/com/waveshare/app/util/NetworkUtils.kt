package com.waveshare.app.util

import java.net.Inet4Address
import java.net.NetworkInterface

/**
 * Returns the device's active local IPv4 address for manual IP pairing fallback
 * when Wi-Fi routers block UDP broadcasts (AP isolation).
 */
object NetworkUtils {
    fun localIpv4Address(): String? {
        return runCatching {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return null
            for (ni in interfaces) {
                if (!ni.isUp || ni.isLoopback) continue
                for (addr in ni.inetAddresses) {
                    if (!addr.isLoopbackAddress && addr is Inet4Address && addr.isSiteLocalAddress) {
                        return addr.hostAddress
                    }
                }
            }
            null
        }.getOrNull()
    }
}
