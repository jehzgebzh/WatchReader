package com.watchreader.server

import java.net.Inet4Address
import java.net.NetworkInterface

enum class LanNetworkKind {
    WIFI_LAN,
    HOTSPOT_OR_ETH,
    BLUETOOTH_ONLY,
    CELLULAR_ONLY,
    NONE
}

data class LanNetworkInfo(
    val kind: LanNetworkKind,
    val ipAddress: String?,
    val prefixLength: Int,
    val interfaceName: String?
) {
    /** Human-readable subnet hint such as "192.168.1.*" */
    val subnetHint: String
        get() {
            val ip = ipAddress ?: return ""
            val parts = ip.split('.')
            if (parts.size != 4) return ip
            return when {
                prefixLength >= 24 -> "${parts[0]}.${parts[1]}.${parts[2]}.*"
                prefixLength >= 16 -> "${parts[0]}.${parts[1]}.*.*"
                else -> "${parts[0]}.*.*.*"
            }
        }

    val isLanUsable: Boolean
        get() = (kind == LanNetworkKind.WIFI_LAN || kind == LanNetworkKind.HOTSPOT_OR_ETH) &&
            !ipAddress.isNullOrBlank()
}

/**
 * Resolves the watch's active LAN IPv4 address, subnet mask, and transport type via
 * NetworkInterface enumeration (zero Location permission required on Android 8-14).
 * Deliberately rejects cellular, Bluetooth PAN/bridge (common on Huawei Watch 2/3/4),
 * VPN tunnel, and dummy interfaces so users always get a clear "Connect Wi-Fi" prompt
 * instead of an unreachable QR code.
 */
object LanAddressResolver {

    internal data class InterfaceClassification(
        val kind: LanNetworkKind,
        val priority: Int,
        val usable: Boolean
    )

    internal fun classifyInterfaceName(rawName: String): InterfaceClassification {
        val name = rawName.trim().lowercase()
        return when {
            name.startsWith("bt-pan") || name.startsWith("bnep") || name.startsWith("hisi_bt") ->
                InterfaceClassification(LanNetworkKind.BLUETOOTH_ONLY, 0, false)
            name.startsWith("rmnet") || name.startsWith("v4-rmnet") || name.startsWith("ccmni") ||
                name.startsWith("pdp") || name.startsWith("wwan") || name.startsWith("clat") ->
                InterfaceClassification(LanNetworkKind.CELLULAR_ONLY, 0, false)
            name.startsWith("tun") || name.startsWith("tap") || name.startsWith("ppp") ||
                name.startsWith("dummy") || name.startsWith("sit") || name.startsWith("ip6tnl") ||
                name.startsWith("lo") ->
                InterfaceClassification(LanNetworkKind.NONE, 0, false)
            name.startsWith("wlan") || name.startsWith("wifi") ->
                InterfaceClassification(LanNetworkKind.WIFI_LAN, 100, true)
            name.startsWith("ap") || name.startsWith("swlan") || name.startsWith("softap") ->
                InterfaceClassification(LanNetworkKind.HOTSPOT_OR_ETH, 90, true)
            name.startsWith("eth") || name.startsWith("rndis") || name.startsWith("usb") ->
                InterfaceClassification(LanNetworkKind.HOTSPOT_OR_ETH, 80, true)
            else ->
                InterfaceClassification(LanNetworkKind.NONE, 0, false)
        }
    }

    fun inspectNetwork(): LanNetworkInfo {
        var bestLan: Pair<Int, LanNetworkInfo>? = null
        var hasBluetooth = false
        var hasCellular = false

        runCatching {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return LanNetworkInfo(
                kind = LanNetworkKind.NONE,
                ipAddress = null,
                prefixLength = 24,
                interfaceName = null
            )

            while (interfaces.hasMoreElements()) {
                val nif = interfaces.nextElement()
                if (!nif.isUp || nif.isLoopback || nif.isVirtual) continue
                val cls = classifyInterfaceName(nif.name)

                for (ifaceAddr in nif.interfaceAddresses) {
                    val addr = ifaceAddr.address
                    if (addr !is Inet4Address || addr.isLoopbackAddress || addr.isLinkLocalAddress) {
                        continue
                    }
                    val ip = addr.hostAddress ?: continue
                    val prefix = ifaceAddr.networkPrefixLength.toInt().coerceIn(8, 30)

                    when {
                        cls.kind == LanNetworkKind.BLUETOOTH_ONLY -> {
                            hasBluetooth = true
                            continue
                        }
                        cls.kind == LanNetworkKind.CELLULAR_ONLY -> {
                            hasCellular = true
                            continue
                        }
                        !cls.usable -> continue
                    }

                    val siteLocalBonus = if (addr.isSiteLocalAddress) 20 else 0
                    val score = cls.priority + siteLocalBonus
                    val info = LanNetworkInfo(
                        kind = cls.kind,
                        ipAddress = ip,
                        prefixLength = prefix,
                        interfaceName = nif.name
                    )
                    if (bestLan == null || score > bestLan!!.first) {
                        bestLan = score to info
                    }
                }
            }
        }

        if (bestLan != null) return bestLan!!.second
        return when {
            hasBluetooth -> LanNetworkInfo(
                kind = LanNetworkKind.BLUETOOTH_ONLY,
                ipAddress = null,
                prefixLength = 24,
                interfaceName = null
            )
            hasCellular -> LanNetworkInfo(
                kind = LanNetworkKind.CELLULAR_ONLY,
                ipAddress = null,
                prefixLength = 24,
                interfaceName = null
            )
            else -> LanNetworkInfo(
                kind = LanNetworkKind.NONE,
                ipAddress = null,
                prefixLength = 24,
                interfaceName = null
            )
        }
    }

    fun findLocalIpv4Address(): String? = inspectNetwork().takeIf { it.isLanUsable }?.ipAddress

    /**
     * Checks whether [ipA] and [ipB] belong to the same IPv4 subnet given [prefixLength].
     */
    fun isSameSubnet(ipA: String?, ipB: String?, prefixLength: Int): Boolean {
        val a = ipv4ToInt(ipA) ?: return false
        val b = ipv4ToInt(ipB) ?: return false
        val bits = prefixLength.coerceIn(0, 32)
        val mask = if (bits == 0) 0 else (-1 shl (32 - bits))
        return (a and mask) == (b and mask)
    }

    private fun ipv4ToInt(ip: String?): Int? {
        if (ip.isNullOrBlank()) return null
        val cleaned = ip.trim().removePrefix("::ffff:")
        val parts = cleaned.split('.')
        if (parts.size != 4) return null
        var acc = 0
        for (p in parts) {
            val octet = p.toIntOrNull() ?: return null
            if (octet !in 0..255) return null
            acc = (acc shl 8) or octet
        }
        return acc
    }
}
