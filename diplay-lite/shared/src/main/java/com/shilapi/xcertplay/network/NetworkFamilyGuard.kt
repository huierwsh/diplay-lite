package com.shilapi.xcertplay.network

import java.io.File
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.util.Collections

enum class NetworkFamilyClass(val code: Int, val label: String) {
    IPV6_CAPABLE(1, "可IPv6"),
    IPV4_ONLY(2, "仅IPv4"),
}

data class NetworkFamilyVerdict(
    val familyClass: NetworkFamilyClass,
    val reason: String,
    val interfaceName: String? = null,
    val ipv6Address: String? = null,
    val ipv4Address: String? = null,
) {
    fun describe(): String = buildString {
        append("class=").append(familyClass.code).append('(').append(familyClass.label).append(')')
        append(" reason=").append(reason)
        interfaceName?.let { append(" iface=").append(it) }
        append(" ipv6=").append(ipv6Address ?: "none")
        append(" ipv4=").append(ipv4Address ?: "none")
    }
}

object NetworkFamilyGuard {

    @Volatile
    private var startup: NetworkFamilyVerdict? = null

    @Synchronized
    fun selfCheckAtStartup(): NetworkFamilyVerdict {
        startup?.let { return it }
        val verdict = computeStartup()
        startup = verdict
        return verdict
    }

    fun startupVerdict(): NetworkFamilyVerdict? = startup

    fun classifyInterface(interfaceName: String?): NetworkFamilyVerdict {
        if (interfaceName.isNullOrBlank()) return startup ?: selfCheckAtStartup()
        val nif = runCatching { NetworkInterface.getByName(interfaceName) }.getOrNull()
            ?: return NetworkFamilyVerdict(
                NetworkFamilyClass.IPV4_ONLY,
                "iface-missing",
                interfaceName,
            )
        val scan = scan(interfaceName) ?: return NetworkFamilyVerdict(
            NetworkFamilyClass.IPV4_ONLY,
            "iface-unreadable",
            interfaceName,
        )
        if (!scan.up || scan.loopback) {
            return NetworkFamilyVerdict(NetworkFamilyClass.IPV4_ONLY, "iface-down", interfaceName)
        }
        if (scan.ipv6 == null) {
            return NetworkFamilyVerdict(
                NetworkFamilyClass.IPV4_ONLY,
                "iface-no-ipv6",
                interfaceName,
                ipv4Address = scan.ipv4?.hostAddress,
            )
        }
        return NetworkFamilyVerdict(
            NetworkFamilyClass.IPV6_CAPABLE,
            "iface-ok",
            interfaceName,
            scan.ipv6.hostAddress,
            scan.ipv4?.hostAddress,
        )
    }

    fun effectiveVerdict(interfaceName: String? = null): NetworkFamilyVerdict {
        val boot = startup ?: selfCheckAtStartup()
        if (boot.familyClass == NetworkFamilyClass.IPV4_ONLY) return boot
        return if (interfaceName.isNullOrBlank()) boot else classifyInterface(interfaceName)
    }

    fun isIpv6Capable(interfaceName: String? = null): Boolean =
        effectiveVerdict(interfaceName).familyClass == NetworkFamilyClass.IPV6_CAPABLE

    private fun computeStartup(): NetworkFamilyVerdict = try {
        val procEnabled = runCatching {
            val file = File("/proc/net/if_inet6")
            file.exists() && file.readLines().any { it.isNotBlank() }
        }.getOrDefault(false)

        val bindOk = runCatching {
            val socket = ServerSocket()
            try {
                socket.bind(InetSocketAddress(InetAddress.getByName("::"), 0))
                true
            } finally {
                runCatching { socket.close() }
            }
        }.getOrDefault(false)
        val scan = scan(null)
        val ipv6 = scan?.ipv6
        if (!procEnabled && !bindOk) {
            NetworkFamilyVerdict(
                NetworkFamilyClass.IPV4_ONLY,
                "stack-disabled(proc=$procEnabled bind=$bindOk)",
                ipv4Address = scan?.ipv4?.hostAddress,
            )
        } else if (!bindOk) {
            NetworkFamilyVerdict(
                NetworkFamilyClass.IPV4_ONLY,
                "bind-failed",
                ipv6Address = ipv6?.hostAddress,
                ipv4Address = scan?.ipv4?.hostAddress,
            )
        } else {
            NetworkFamilyVerdict(
                NetworkFamilyClass.IPV6_CAPABLE,
                if (ipv6 != null) "stack-ok+addr" else "stack-ok(no-iface-addr)",
                ipv6Address = ipv6?.hostAddress,
                ipv4Address = scan?.ipv4?.hostAddress,
            )
        }
    } catch (_: Throwable) {

        NetworkFamilyVerdict(NetworkFamilyClass.IPV4_ONLY, "self-check-error")
    }

    private class InterfaceScan(
        val up: Boolean,
        val loopback: Boolean,
        val ipv6: Inet6Address?,
        val ipv4: Inet4Address?,
    )

    private fun scan(onlyInterface: String?): InterfaceScan? {
        return try {
            val enumeration = NetworkInterface.getNetworkInterfaces() ?: return null
            val interfaces = Collections.list(enumeration)
            var firstIpv6: Inet6Address? = null
            var firstIpv4: Inet4Address? = null
            var sawUp = false
            var sawLoopback = false

            for (nif in interfaces.sortedByDescending { interfacePriority(it.name) }) {
                if (onlyInterface != null && nif.name != onlyInterface) continue
                val up = runCatching { nif.isUp }.getOrDefault(false)
                val loopback = runCatching { nif.isLoopback }.getOrDefault(false)
                if (onlyInterface != null) {

                    val addresses = runCatching {
                        Collections.list(nif.inetAddresses)
                    }.getOrDefault(emptyList<InetAddress>())
                    return InterfaceScan(
                        up,
                        loopback,
                        addresses.filterIsInstance<Inet6Address>().firstOrNull { usableIpv6(it) },
                        addresses.filterIsInstance<Inet4Address>().firstOrNull { it.isSiteLocalAddress },
                    )
                }
                if (!up) continue
                sawUp = true
                if (loopback) {
                    sawLoopback = true
                    continue
                }
                val addresses = runCatching {
                    Collections.list(nif.inetAddresses)
                }.getOrDefault(emptyList<InetAddress>())
                if (firstIpv6 == null) {
                    firstIpv6 = addresses.filterIsInstance<Inet6Address>().firstOrNull { usableIpv6(it) }
                }
                if (firstIpv4 == null) {
                    firstIpv4 = addresses.filterIsInstance<Inet4Address>().firstOrNull { it.isSiteLocalAddress }
                }
                if (firstIpv6 != null && firstIpv4 != null) break
            }
            InterfaceScan(sawUp, sawLoopback && !sawUp, firstIpv6, firstIpv4)
        } catch (_: Throwable) {
            null
        }
    }

    private fun interfacePriority(name: String): Int = when {
        name.startsWith("ap") || name.startsWith("wlan") ||
            name.startsWith("p2p") || name.startsWith("eth") -> 3
        name.startsWith("rmnet") || name.startsWith("ccmni") || name.startsWith("ppp") -> 0
        else -> 1
    }

    private fun usableIpv6(address: Inet6Address): Boolean = try {
        when {
            address.isAnyLocalAddress || address.isLoopbackAddress || address.isMulticastAddress -> false

            address.isLinkLocalAddress -> runCatching { address.scopeId }.getOrDefault(0) != 0
            else -> true
        }
    } catch (_: Throwable) {
        false
    }
}
