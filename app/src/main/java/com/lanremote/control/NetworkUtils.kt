package com.lanremote.control

import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.Collections

data class NetworkAddresses(
    val lanIps: List<String>,
    val tailscaleIps: List<String>
)

object NetworkUtils {

    /**
     * Enumerates active non-loopback IPv4 addresses and separates standard LAN/Wi-Fi
     * addresses from Tailscale (CGNAT 100.64.0.0/10) addresses.
     */
    fun getLocalAddresses(): NetworkAddresses {
        val lanIps = mutableListOf<String>()
        val tailscaleIps = mutableListOf<String>()

        try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return NetworkAddresses(
                lanIps = emptyList(),
                tailscaleIps = emptyList()
            )

            for (iface in Collections.list(interfaces)) {
                if (!iface.isUp || iface.isLoopback) continue
                val ifaceName = iface.name.orEmpty().lowercase()

                for (addr in Collections.list(iface.inetAddresses)) {
                    if (addr !is Inet4Address || addr.isLoopbackAddress) continue
                    val ip = addr.hostAddress ?: continue
                    val raw = addr.address

                    if (isTailscaleIp(ifaceName, raw)) {
                        if (!tailscaleIps.contains(ip)) {
                            tailscaleIps.add(ip)
                        }
                    } else if (isLanInterfaceOrPrivateIp(ifaceName, raw)) {
                        if (!lanIps.contains(ip)) {
                            lanIps.add(ip)
                        }
                    }
                }
            }
        } catch (_: Exception) {
            // Return whatever addresses were gathered before the error.
        }

        return NetworkAddresses(lanIps = lanIps, tailscaleIps = tailscaleIps)
    }

    fun primaryDisplayIp(addresses: NetworkAddresses): String {
        return addresses.lanIps.firstOrNull()
            ?: addresses.tailscaleIps.firstOrNull()
            ?: "Unavailable"
    }

    private fun isTailscaleIp(ifaceName: String, raw: ByteArray): Boolean {
        if (raw.size != 4) return false
        val b0 = raw[0].toInt() and 0xFF
        val b1 = raw[1].toInt() and 0xFF
        val isCgnat = (b0 == 100 && b1 in 64..127)
        return isCgnat || ifaceName.startsWith("tailscale")
    }

    private fun isLanInterfaceOrPrivateIp(ifaceName: String, raw: ByteArray): Boolean {
        if (raw.size != 4) return false
        val b0 = raw[0].toInt() and 0xFF
        val b1 = raw[1].toInt() and 0xFF

        val isRfc1918 = (b0 == 10) ||
            (b0 == 172 && b1 in 16..31) ||
            (b0 == 192 && b1 == 168)

        val isLanIface = ifaceName.startsWith("wlan") ||
            ifaceName.startsWith("eth") ||
            ifaceName.startsWith("ap") ||
            ifaceName.startsWith("swlan") ||
            ifaceName.startsWith("rndis")

        return isRfc1918 || isLanIface
    }
}
