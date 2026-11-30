package com.shilapi.xcertplay.network

import android.content.Context
import android.net.wifi.WifiConfiguration
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.Build
import java.io.File
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket

class RelayClientManager(
    private val context: Context,
    private val ssid: String,
    private val passphrase: String,
    private val onDiagnostic: (String) -> Unit,
) : WirelessHotspotManager {

    private val appContext = context.applicationContext

    @Volatile
    private var wifiLock: WifiManager.WifiLock? = null

    @Volatile
    private var closed = false

    override fun start(timeoutMillis: Long): WirelessHotspotInfo {
        val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            ?: throw IOException("Wi-Fi service is unavailable on this device")

        if (!wifi.isWifiEnabled) {
            onDiagnostic("relay: Wi-Fi is off, enabling automatically")
            @Suppress("DEPRECATION")
            wifi.setWifiEnabled(true)
            val enableDeadline = System.currentTimeMillis() + WIFI_ENABLE_WAIT_MILLIS
            while (!wifi.isWifiEnabled && System.currentTimeMillis() < enableDeadline) {
                try {
                    Thread.sleep(WIFI_ENABLE_POLL_MILLIS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                }
            }
            if (!wifi.isWifiEnabled) {
                throw IOException(
                    "Wi-Fi could not be enabled automatically. Turn on Wi-Fi to use the relay channel.",
                )
            }
            onDiagnostic("relay: Wi-Fi enabled")
        }

        val netId = attachNetwork(wifi)
        onDiagnostic("relay: enableNetwork id=$netId ssid='$ssid', waiting for DHCP")
        val deadline = System.currentTimeMillis() + timeoutMillis

        var loggedAssociated = false
        var loggedStuck = false
        var associatedAtMillis = 0L
        while (System.currentTimeMillis() < deadline) {
            if (closed) throw IOException("Relay client closed while connecting")
            val info = wifi.connectionInfo
            if (isConnectedTo(info, ssid)) {
                if (info?.ipAddress == 0) {

                    if (!loggedAssociated) {
                        loggedAssociated = true
                        associatedAtMillis = System.currentTimeMillis()
                        onDiagnostic("relay: associated ssid='$ssid', waiting for IP address (DHCP)")
                    } else if (!loggedStuck) {

                        val stuckMs = System.currentTimeMillis() - associatedAtMillis
                        if (stuckMs >= ASSOCIATED_STALL_HINT_MILLIS) {
                            loggedStuck = true
                            onDiagnostic(
                                "relay: still no IP ${stuckMs}ms after association — most likely the " +
                                    "passphrase/encryption was rejected (4-way handshake incomplete) " +
                                    "or the hotspot DHCP is slow",
                            )
                        }
                    }
                } else {
                    val dhcp = wifi.dhcpInfo
                    val hostAddress = dhcp?.let { intToInetAddress(it.ipAddress) }
                    if (dhcp != null && hostAddress != null) {
                        val gw = intToInetAddress(dhcp.gateway)?.hostAddress ?: "none"
                        onDiagnostic("relay: joined ssid='$ssid' host=$hostAddress gw=$gw")
                        verifyGatewayReachable(dhcp.gateway)
                        acquireWifiLock(wifi)
                        return buildInfo(wifi, info, hostAddress)
                    }
                }
            }
            try {
                Thread.sleep(POLL_INTERVAL_MILLIS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                throw IOException("Relay client interrupted while connecting")
            }
        }
        throw IOException(
            "Could not join relay network '$ssid' within timeout; check the SSID/password in relay settings",
        )
    }

    override fun close() {
        closed = true

        try {
            wifiLock?.release()
        } catch (_: Exception) {
        }
        wifiLock = null
    }

    private fun acquireWifiLock(wifi: WifiManager) {
        if (wifiLock != null) return
        try {
            val lock = wifi.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "diplay-relay")
            lock.setReferenceCounted(false)
            lock.acquire()
            wifiLock = lock
            onDiagnostic("relay: WifiLock FULL_HIGH_PERF acquired")
        } catch (e: Exception) {
            onDiagnostic("relay: WifiLock acquire failed (non-fatal): ${e.message}")
        }
    }

    private fun attachNetwork(wifi: WifiManager): Int {

        if (isJoinedWithIp(wifi)) {
            val liveId = wifi.connectionInfo?.networkId ?: -1
            onDiagnostic(
                "relay: already joined '$ssid' with an IP (netId=$liveId); " +
                    "reusing the live connection, skipping the legacy Wi-Fi config API",
            )
            return liveId
        }
        val existing = try {
            wifi.configuredNetworks.orEmpty().firstOrNull { it.SSID == quoted(ssid) }
        } catch (_: Exception) {
            null
        }
        val netId = if (existing != null) {

            val pskMasked = existing.preSharedKey == null || existing.preSharedKey == PSK_MASKED
            val pskChanged = if (pskMasked) {
                false
            } else if (passphrase.isNotEmpty()) {
                existing.preSharedKey != quoted(passphrase)
            } else {

                existing.preSharedKey!!.isNotEmpty()
            }
            if (!pskChanged) {
                onDiagnostic(
                    "relay: reusing configured network id=${existing.networkId}" +
                        if (pskMasked) " (platform masks PSK as '$PSK_MASKED'; no update)" else "",
                )
            } else if (isJoinedWithIp(wifi)) {
                onDiagnostic(
                    "relay: PSK differs but already joined '$ssid' with an IP; " +
                        "keeping the live connection (no update/reconnect)",
                )
            } else {
                onDiagnostic(
                    "relay: configured network id=${existing.networkId} PSK mismatch " +
                        "(stored=${existing.preSharedKey?.length ?: 0} chars) — updating",
                )
                val config = relayConfiguration(existing.networkId)
                val updated = wifi.updateNetwork(config)
                if (updated < 0) {
                    onDiagnostic("relay: updateNetwork failed (code=$updated); falling back to add")
                    wifi.removeNetwork(existing.networkId)
                    val added = wifi.addNetwork(relayConfiguration(-1))
                    if (added < 0) {
                        throw IOException(
                            "Updating relay network '$ssid' password failed (code=$added)" +
                                legacyApiHint(),
                        )
                    }
                    onDiagnostic("relay: re-added network id=$added with current password")
                    return finishJoin(wifi, added)
                }
            }
            existing.networkId
        } else {
            val config = relayConfiguration(-1)
            val added = wifi.addNetwork(config)
            if (added < 0) {
                throw IOException(
                    "Adding relay network '$ssid' failed (code=$added)" + legacyApiHint(),
                )
            }
            onDiagnostic("relay: added network id=$added")
            added
        }
        return finishJoin(wifi, netId)
    }

    private fun relayConfiguration(networkId: Int): WifiConfiguration = WifiConfiguration().apply {
        SSID = quoted(ssid)
        if (networkId >= 0) this.networkId = networkId
        if (passphrase.isNotEmpty()) {
            preSharedKey = quoted(passphrase)
            allowedKeyManagement.set(WifiConfiguration.KeyMgmt.WPA_PSK)
        } else {
            preSharedKey = ""
            allowedKeyManagement.set(WifiConfiguration.KeyMgmt.NONE)
        }
    }

    private fun legacyApiHint(): String = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        "; the legacy Wi-Fi config API is no longer available to third-party apps on " +
            "Android 11+ (this is NOT a password problem). Join '$ssid' from the system " +
            "Wi-Fi settings first, then connect again"
    } else {
        "; check the passphrase/encryption in relay settings"
    }

    private fun isJoinedWithIp(wifi: WifiManager): Boolean {
        val info = wifi.connectionInfo ?: return false
        return info.ipAddress != 0 && isConnectedTo(info, ssid)
    }

    private fun finishJoin(wifi: WifiManager, netId: Int): Int {
        wifi.disconnect()
        if (!wifi.enableNetwork(netId, true)) {
            throw IOException("Enabling relay network '$ssid' failed")
        }
        if (!wifi.reconnect()) {
            onDiagnostic("relay: reconnect() returned false; still polling for DHCP")
        }
        return netId
    }

    private fun verifyGatewayReachable(gateway: Int) {
        val gatewayAddress = intToInetAddress(gateway)
            ?: throw IOException("RELAY_UNREACHABLE: relay network returned no gateway")
        for (attempt in 1..REACHABLE_ATTEMPTS) {
            if (closed) throw IOException("Relay client closed during reachability check")

            if (gatewayResolvableByArp(gatewayAddress)) {
                onDiagnostic(
                    "relay: gateway $gatewayAddress present in ARP cache (L2 reachable) — " +
                        "skipping ICMP/TCP probes (attempt $attempt)",
                )
                return
            }
            try {
                if (gatewayAddress.isReachable(REACHABLE_TIMEOUT_MILLIS)) {
                    onDiagnostic("relay: gateway $gatewayAddress reachable (attempt $attempt)")
                    return
                }
            } catch (_: Exception) {

            }
            try {
                Thread.sleep(REACHABLE_RETRY_DELAY_MILLIS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }

        onDiagnostic(
            "relay: gateway $gatewayAddress did not answer ICMP ($REACHABLE_ATTEMPTS probes); " +
                "probing TCP ports to tell 'ICMP blocked' from 'real AP isolation'",
        )
        val tcpPort = probeTcpPort(gatewayAddress)
        if (tcpPort > 0) {
            onDiagnostic(
                "relay: gateway answered TCP on port $tcpPort — ICMP is blocked by the hotspot " +
                    "firewall (common on Windows hosted network / phone tethering); continuing",
            )
            return
        }

        throw IOException(
            "RELAY_UNREACHABLE: gateway ${gatewayAddress.hostAddress} did not answer ICMP or TCP; " +
                "the relay router may block this device (AP isolation) or the iPhone is on another network",
        )
    }

    private fun gatewayResolvableByArp(gatewayAddress: InetAddress): Boolean {
        val target = gatewayAddress.hostAddress ?: return false
        val unresolved = "00:00:00:00:00:00"
        return try {
            val file = File("/proc/net/arp")
            if (!file.exists()) return false
            file.useLines { lines ->
                lines.drop(1).any { line ->
                    val cols = line.trim().split(Regex("\\s+"))
                    cols.size >= 4 &&
                        cols[0] == target &&
                        !cols[3].equals(unresolved, ignoreCase = true)
                }
            }
        } catch (_: Exception) {

            false
        }
    }

    private fun probeTcpPort(gateway: InetAddress): Int {
        for (port in GATEWAY_TCP_PROBE_PORTS) {
            if (closed) return 0

            var socket: Socket? = null
            try {
                socket = Socket()
                socket.connect(InetSocketAddress(gateway, port), TCP_PROBE_TIMEOUT_MILLIS)
                return port
            } catch (_: Exception) {

            } finally {
                runCatching { socket?.close() }
            }
        }
        return 0
    }

    private fun buildInfo(wifi: WifiManager, info: WifiInfo, hostAddress: InetAddress): WirelessHotspotInfo {

        val frequencyMHz = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) info.frequency else 0

        val observedChannel = wifiFrequencyMhzToChannel(frequencyMHz) ?: 0

        val snappedChannel = snapHotspotChannel(observedChannel).takeIf { it > 0 }
        val recalledChannel = ConfirmedChannelMemory.recall(appContext, ConfirmedChannelMemory.ROLE_RELAY)
            .takeIf { it > 0 }
        val channel = snappedChannel ?: recalledChannel ?: DEFAULT_RELAY_CHANNEL

        val channelSource = when {
            snappedChannel != null -> "sta-connection"
            recalledChannel != null -> "memory"
            else -> "assumed-2.4g"
        }
        val bssid = info.bssid?.takeIf { it.isNotBlank() && it != "02:00:00:00:00:00" }
        return WirelessHotspotInfo(
            ssid = ssid,
            passphrase = passphrase,
            security = if (passphrase.isEmpty()) {
                com.shilapi.xcertplay.transport.Iap2WirelessSecurity.NONE
            } else {
                com.shilapi.xcertplay.transport.Iap2WirelessSecurity.WPA_WPA2
            },
            channel = channel,
            frequencyMHz = frequencyMHz.takeIf { it > 0 },
            bssid = bssid,
            interfaceName = "wlan0",
            hostAddress = hostAddress,
            bandLabel = when {
                frequencyMHz in 2_400..2_500 -> "2.4 GHz"
                frequencyMHz in 5_000..6_000 -> "5 GHz"
                else -> "relay"
            },
            backend = WirelessHotspotBackend.RELAY_CLIENT,
            channelSource = channelSource,
            frequencySource = if (frequencyMHz > 0) "sta-connection" else "unknown",
        )
    }

    private fun isConnectedTo(info: WifiInfo?, ssid: String): Boolean {
        val current = info?.ssid?.removeSurrounding("\"") ?: return false
        return current.equals(ssid, ignoreCase = false)
    }

    private fun quoted(value: String): String = "\"$value\""

    private fun intToInetAddress(value: Int): InetAddress? {
        if (value == 0) return null
        val bytes = byteArrayOf(
            (value and 0xff).toByte(),
            ((value ushr 8) and 0xff).toByte(),
            ((value ushr 16) and 0xff).toByte(),
            ((value ushr 24) and 0xff).toByte(),
        )
        return try {
            Inet4Address.getByAddress(bytes)
        } catch (_: Exception) {
            null
        }
    }

    private companion object {
        private const val POLL_INTERVAL_MILLIS = 500L

        private const val REACHABLE_TIMEOUT_MILLIS = 3_000

        private const val DEFAULT_RELAY_CHANNEL = 6
        private const val REACHABLE_RETRY_DELAY_MILLIS = 1_000L
        private const val REACHABLE_ATTEMPTS = 4

        private val GATEWAY_TCP_PROBE_PORTS = intArrayOf(53, 80, 443)
        private const val TCP_PROBE_TIMEOUT_MILLIS = 1_200

        private const val ASSOCIATED_STALL_HINT_MILLIS = 12_000L

        private const val PSK_MASKED = "*"

        private const val WIFI_ENABLE_WAIT_MILLIS = 8_000L
        private const val WIFI_ENABLE_POLL_MILLIS = 200L
    }
}
