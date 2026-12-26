package io.github.luissuarez.frama.platform

import java.net.Inet4Address
import java.net.NetworkInterface

/**
 * Resolve a non-loopback local IPv4 address for LAN QR pairing on Android TV
 * (supports both Wi-Fi and wired Ethernet connections).
 */
object AndroidNetworkUtils {
    fun findLanIpv4Address(): String? {
        val candidates = mutableListOf<String>()
        val interfaces = runCatching { NetworkInterface.getNetworkInterfaces() }.getOrNull() ?: return null
        while (interfaces.hasMoreElements()) {
            val iface = interfaces.nextElement()
            if (!iface.isUp || iface.isLoopback || iface.isVirtual) continue
            val addresses = iface.inetAddresses
            while (addresses.hasMoreElements()) {
                val addr = addresses.nextElement()
                if (addr is Inet4Address && !addr.isLoopbackAddress) {
                    val host = addr.hostAddress ?: continue
                    if (addr.isSiteLocalAddress) {
                        return host
                    }
                    candidates.add(host)
                }
            }
        }
        return candidates.firstOrNull()
    }
}
