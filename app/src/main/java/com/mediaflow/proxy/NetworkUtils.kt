package com.mediaflow.proxy

import java.net.Inet4Address
import java.net.NetworkInterface

object NetworkUtils {
    /**
     * Returns the first non-loopback IPv4 address (prefers Wi-Fi / LAN interfaces
     * like wlan0 / eth0) so other devices on the same home Wi-Fi can connect.
     */
    fun getLocalIpAddress(): String? {
        return try {
            val interfaces = NetworkInterface.getNetworkInterfaces()?.toList() ?: return null
            val preferred = listOf("wlan", "eth", "ap", "swlan")
            val candidates = mutableListOf<Pair<Int, String>>()

            for (ni in interfaces) {
                if (!ni.isUp || ni.isLoopback) continue
                val name = ni.name.lowercase()
                val prio = when {
                    preferred.any { name.startsWith(it) } -> 0
                    name.startsWith("rmnet") || name.startsWith("ccmni") || name.startsWith("pdp") -> 2
                    else -> 1
                }
                for (addr in ni.inetAddresses.toList()) {
                    if (addr is Inet4Address && !addr.isLoopbackAddress && !addr.isLinkLocalAddress) {
                        val ip = addr.hostAddress ?: continue
                        candidates.add(prio to ip)
                    }
                }
            }
            candidates.minByOrNull { it.first }?.second
        } catch (_: Exception) {
            null
        }
    }

    fun buildAccessUrl(port: Int): String {
        val ip = getLocalIpAddress() ?: "127.0.0.1"
        return "http://$ip:$port"
    }
}
