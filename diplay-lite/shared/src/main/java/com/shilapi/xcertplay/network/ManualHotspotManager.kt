package com.shilapi.xcertplay.network

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import android.net.ConnectivityManager
import android.net.wifi.ScanResult
import android.net.wifi.SoftApConfiguration
import android.net.wifi.WifiConfiguration
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Looper
import android.util.Log
import com.shilapi.xcertplay.orchestration.ManualHotspotBand
import com.shilapi.xcertplay.orchestration.ManualHotspotSecurity
import com.shilapi.xcertplay.transport.Iap2WirelessSecurity
import java.io.IOException
import java.lang.reflect.Proxy
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.SocketException
import java.util.Collections
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit

class ManualHotspotManager(
    context: Context,
    ssid: String,
    passphrase: String,
    band: ManualHotspotBand,
    channel: Int,
    security: ManualHotspotSecurity,
    private val preferIpv4: Boolean = false,
    private val onDiagnostic: (String) -> Unit = {},
) : WirelessHotspotManager {
    private val appContext = context.applicationContext
    private val connectivityManager =
        appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    private val wifiManager = appContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        ?: throw IllegalStateException("WifiManager is unavailable")
    private val expectedSsid = ssid
    private val passphrase = passphrase
    private val expectedBand = band
    private val expectedChannel = channel
    private val expectedSecurity = security.toIap2Security()

    @Volatile
    private var closed = false

    private var softApProbe: SoftApCallbackProbe? = null

    override fun staClientCount(): Int = softApProbe?.clientCount ?: -1

    init {
        require(expectedSsid.isNotBlank()) { "ssid must not be blank" }
        require('\u0000' !in expectedSsid) { "ssid must not contain U+0000" }
        require('\u0000' !in passphrase) { "passphrase must not contain U+0000" }
        require(passphrase.isEmpty() || passphrase.length in 8..63) {
            "passphrase must be empty or between 8 and 63 characters"
        }
        require(channel in 0..196) { "channel must be 0 or in 1..196" }
        require(expectedSecurity == Iap2WirelessSecurity.NONE || passphrase.isNotEmpty()) {
            "passphrase is required for secured manual hotspots"
        }
        require(expectedSecurity != Iap2WirelessSecurity.NONE || passphrase.isEmpty()) {
            "passphrase must be empty for open manual hotspots"
        }
    }

    override fun start(timeoutMillis: Long): WirelessHotspotInfo {
        check(Looper.myLooper() != Looper.getMainLooper()) {
            "ManualHotspotManager.start must not run on the main thread"
        }
        require(timeoutMillis > 0) { "timeoutMillis must be positive" }

        val deadlineNanos = deadlineAfter(timeoutMillis)
        if (softApProbe == null) {
            softApProbe = SoftApCallbackProbe(appContext, wifiManager, onDiagnostic).also {
                it.register()
            }
        }
        val apConfiguration = readApConfiguration()
        if (apConfiguration != null && apConfiguration.ssid != expectedSsid) {
            throw IOException(
                "Manual hotspot SSID does not match the active local AP configuration: " +
                    "'${apConfiguration.ssid}'",
            )
        }
        validateApConfiguration(apConfiguration)

        var lastReason = "local hotspot interface was not found"
        while (true) {
            check(!closed) { "ManualHotspotManager is closed" }
            val localInterface = findLocalHotspotInterface()
            if (localInterface != null) {
                val connectionFrequency = frequencyFromConnectionInfo()
                val scanFrequency = frequencyFromScanResult(localInterface)

                val softApFrequency = softApProbe?.frequencyMHz
                    ?: awaitSoftApFrequency(softApProbe, SOFT_AP_CALLBACK_WAIT_MILLIS)
                val observation = observeManualHotspotChannel(
                    apChannel = apConfiguration?.channel ?: 0,
                    softApFrequencyMHz = softApFrequency,
                    connectionFrequencyMHz = connectionFrequency,
                    scanFrequencyMHz = scanFrequency,
                    apFrequencyMHz = apConfiguration?.frequencyMHz,
                )

                val channel: Int
                val channelSource: String
                when {
                    observation.channel > 0 -> {
                        channel = observation.channel
                        channelSource = observation.source
                    }
                    expectedChannel > 0 -> {
                        channel = expectedChannel
                        channelSource = "user-config"
                    }
                    else -> {
                        val recalled = ConfirmedChannelMemory
                            .recall(appContext, ConfirmedChannelMemory.ROLE_CAR)
                            .takeIf { it > 0 }
                        if (recalled != null) {
                            channel = recalled
                            channelSource = "memory"
                        } else {
                            val fiveGhz = isFiveGhzHotspot(
                                apBand = apConfiguration?.band,
                                softApFrequencyMHz = softApFrequency,
                                apFrequencyMHz = apConfiguration?.frequencyMHz,
                                connectionFrequencyMHz = connectionFrequency,
                                scanFrequencyMHz = scanFrequency,
                                expected = expectedBand,
                            )
                            channel = if (fiveGhz) DEFAULT_5G_CHANNEL else DEFAULT_24G_CHANNEL
                            channelSource = if (fiveGhz) "assumed-5g" else "assumed-2.4g"
                        }
                    }
                }
                val frequencyMHz: Int?
                val frequencySource: String
                when {
                    softApFrequency != null -> {
                        frequencyMHz = softApFrequency
                        frequencySource = "softap-callback"
                    }
                    apConfiguration?.frequencyMHz != null -> {
                        frequencyMHz = apConfiguration.frequencyMHz
                        frequencySource = "ap-config"
                    }
                    connectionFrequency != null -> {
                        frequencyMHz = connectionFrequency
                        frequencySource = "sta-connection"
                    }
                    scanFrequency != null -> {
                        frequencyMHz = scanFrequency
                        frequencySource = "scan"
                    }
                    else -> {
                        frequencyMHz = null
                        frequencySource = "unknown"
                    }
                }
                val security = apConfiguration?.security ?: expectedSecurity

                onDiagnostic("Manual hotspot configReadable=${apConfiguration != null} " +
                    "security=$security " +
                    "configChannel=${channelText(apConfiguration?.channel ?: 0)} " +
                    "expectedChannel=${channelText(expectedChannel)} " +
                    "observedChannel=${channelText(observation.channel)} " +
                    "observedSource=${observation.source} " +
                    "sendChannel=${channelText(channel)} " +
                    "sendChannelSource=$channelSource " +
                    "softApCallback=${softApProbe?.status ?: "off"} " +
                    "softApFrequency=${softApFrequency?.let { "${it}MHz" } ?: "unknown"} " +
                    "hardwareAddressKnown=${localInterface.hardwareAddress != null} iface=${localInterface.name} " +
                    "ipv4Preferred=$preferIpv4 " +
                    "family=${if (localInterface.hostAddress is Inet6Address) "IPv6" else "IPv4"}")
                if (security != Iap2WirelessSecurity.NONE && passphrase.isEmpty()) {
                    throw IOException("Manual hotspot is secured but no passphrase was provided")
                }

                if (expectedSsid.any { it.code > 126 }) {
                    onDiagnostic(
                        "Manual hotspot ssid contains non-ASCII characters " +
                            "(iPhone auto-join may fail): \"$expectedSsid\"",
                    )
                }

                if (observation.channel == 0 && channel == 0) {
                    Log.w(
                        TAG,
                        "Could not read the active hotspot channel from Android public APIs; " +
                            "0x4301 channel field will be omitted (iPhone scans all channels)",
                    )
                } else if (observation.channel == 0) {
                    Log.w(
                        TAG,
                        "Active hotspot channel was not observable; using $channel " +
                            "(source=$channelSource)",
                    )
                }
                val observedBandLabel = wifiBandLabel(apConfiguration?.band)
                return WirelessHotspotInfo(
                    ssid = expectedSsid,
                    passphrase = passphrase,
                    security = security,
                    channel = channel,
                    frequencyMHz = frequencyMHz,
                    bssid = localInterface.hardwareAddress,
                    interfaceName = localInterface.name,
                    hostAddress = localInterface.hostAddress,
                    bandLabel = when (expectedBand) {
                        ManualHotspotBand.GHZ_2_4 -> "2.4 GHz"
                        ManualHotspotBand.GHZ_5 -> "5 GHz"
                        ManualHotspotBand.AUTO ->
                            frequencyMHz?.let(::bandLabel) ?: observedBandLabel ?: "Auto"
                    },
                    backend = WirelessHotspotBackend.MANUAL_HOTSPOT,
                    channelSource = channelSource,
                    frequencySource = frequencySource,
                )
            }

            val remainingNanos = remainingNanos(deadlineNanos)
            if (remainingNanos <= 0) {
                throw IOException(
                    "Timed out after ${timeoutMillis}ms waiting for the manual hotspot: " +
                        lastReason,
                )
            }
            sleep(minOf(remainingNanos, INTERFACE_POLL_NANOS))
        }
    }

    override fun close() {
        closed = true
        softApProbe?.unregister()
        softApProbe = null
    }

    private fun validateApConfiguration(configuration: ManualApConfiguration?) {
        configuration ?: return
        if (expectedChannel > 0 && configuration.channel > 0 &&
            configuration.channel != expectedChannel
        ) {
            throw IOException(
                "Manual hotspot channel ${configuration.channel} does not match configured " +
                "channel $expectedChannel",
            )
        }
        val actualBand = when (configuration.band) {
            1 -> ManualHotspotBand.GHZ_2_4
            2 -> ManualHotspotBand.GHZ_5
            else -> null
        }
        if (actualBand != null && expectedBand != ManualHotspotBand.AUTO &&
            actualBand != expectedBand
        ) {
            throw IOException(
                "Manual hotspot band ${wifiBandLabel(configuration.band)} does not match " +
                    "configured band ${wifiBandLabel(if (expectedBand == ManualHotspotBand.GHZ_2_4) 1 else 2)}",
            )
        }

        if ((configuration.security == Iap2WirelessSecurity.NONE) != (expectedSecurity == Iap2WirelessSecurity.NONE)) {
            throw IOException(
                "Manual hotspot security ${configuration.security} does not match configured " +
                    "security $expectedSecurity",
            )
        }
        val frequency = configuration.frequencyMHz ?: return
        when (expectedBand) {
            ManualHotspotBand.GHZ_2_4 -> if (frequency !in 2_400..2_500) {
                throw IOException("Manual hotspot is not running on 2.4 GHz")
            }
            ManualHotspotBand.GHZ_5 -> if (frequency !in 5_150..5_895) {
                throw IOException("Manual hotspot is not running on 5 GHz")
            }
            ManualHotspotBand.AUTO -> Unit
        }
    }

    private fun findLocalHotspotInterface(): LocalHotspotInterface? {
        val interfaces = try {
            NetworkInterface.getNetworkInterfaces()
        } catch (_: SocketException) {
            null
        } ?: return null

        val primaryInterface =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                connectivityManager?.activeNetwork
                    ?.let { connectivityManager.getLinkProperties(it)?.interfaceName }
            } else {
                null
            }
        return Collections.list(interfaces)
            .asSequence()
            .filter { isUsableInterface(it, primaryInterface) }
            .mapNotNull { networkInterface ->
                networkInterface.hotspotAddress()?.let { address ->
                    LocalHotspotInterface(
                        name = networkInterface.name,
                        hostAddress = address,
                        hardwareAddress = runCatching { networkInterface.hardwareAddress?.toMacAddressString() }
                            .getOrNull()?.takeUnless { it == "02:00:00:00:00:00" || it == "00:00:00:00:00:00" }
                            ?: HotspotInterfaceBssid.read(networkInterface.name),
                        score = interfaceScore(networkInterface.name, address),
                    )
                }
            }
            .maxByOrNull(LocalHotspotInterface::score)
    }

    private fun isUsableInterface(
        networkInterface: NetworkInterface,
        primaryInterface: String?,
    ): Boolean = try {
        networkInterface.name != primaryInterface &&
            !networkInterface.isLoopback &&
            networkInterface.isUp &&
            EXCLUDED_INTERFACE_PREFIXES.none { networkInterface.name.startsWith(it) }
    } catch (_: SocketException) {
        false
    }

    private fun interfaceScore(name: String, address: InetAddress): Int {
        var score = when {
            name.startsWith("ap") || name.contains("softap", ignoreCase = true) -> 100
            name.startsWith("p2p") -> 80
            name.startsWith("wlan") -> 70
            else -> 0
        }
        if (address is Inet4Address) {
            val bytes = address.address
            when {
                bytes[0] == 192.toByte() && bytes[1] == 168.toByte() -> score += 30
                address.isSiteLocalAddress -> score += 20
            }
        }
        if (address is Inet6Address && address.isLinkLocalAddress) score += 15
        return score
    }

    private fun NetworkInterface.hotspotAddress(): InetAddress? =
        wirelessHostAddress(Collections.list(inetAddresses), interfaceIndexCompat(), preferIpv4)

    private fun NetworkInterface.interfaceIndexCompat(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.KITKAT) index else 0

    private fun frequencyFromConnectionInfo(): Int? {
        val connectionInfo = try {
            wifiManager.connectionInfo
        } catch (_: SecurityException) {
            null
        } ?: return null
        if (unquote(connectionInfo.ssid) != expectedSsid) return null
        return wifiInfoFrequencyMhz(connectionInfo)
    }

    private fun frequencyFromScanResult(localInterface: LocalHotspotInterface): Int? {
        val localBssid = localInterface.hardwareAddress ?: return null
        var scanResults = try {
            wifiManager.scanResults
        } catch (_: SecurityException) {
            null
        } ?: return null

        if (scanResults.none { it.BSSID.equals(localBssid, ignoreCase = true) }) {

            diagnoseScanObservationMiss(scanResults.size, localBssid)
            try {
                wifiManager.startScan()
            } catch (_: Throwable) {

            }
            sleep(900_000_000L)
            scanResults = try {
                wifiManager.scanResults
            } catch (_: SecurityException) {
                null
            } ?: return null
        }
        for (result in scanResults) {
            if (!result.BSSID.equals(localBssid, ignoreCase = true)) continue

            val frequency = scanResultFrequency(result)
            if (frequency != null && frequency > 0) {
                onDiagnostic(
                    "Manual hotspot scan hit own AP bssid=$localBssid frequency=$frequency " +
                        "ssidObserved=${result.SSID}",
                )
                return frequency
            }
        }
        return null
    }

    private fun diagnoseScanObservationMiss(cachedCount: Int, localBssid: String) {
        val locationPermission = if (Build.VERSION.SDK_INT >= 23) {
            val coarse = appContext.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) ==
                PackageManager.PERMISSION_GRANTED
            val fine = appContext.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) ==
                PackageManager.PERMISSION_GRANTED
            coarse || fine
        } else {
            true
        }
        val locationEnabled = try {
            val lm = appContext.getSystemService(Context.LOCATION_SERVICE) as LocationManager
            lm.isProviderEnabled(LocationManager.GPS_PROVIDER) ||
                lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER)
        } catch (_: Throwable) {
            false
        }
        onDiagnostic(
            "Manual hotspot scan observation miss: cachedResults=$cachedCount ownBssid=$localBssid " +
                "locationPermission=$locationPermission locationEnabled=$locationEnabled " +
                "(Android 6+ needs location permission + location service ON for scan results)",
        )
    }

    private fun scanResultFrequency(result: ScanResult): Int? {
        val frequency = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            result.frequency
        } else {
            try {
                ScanResult::class.java.getField("frequency").getInt(result)
            } catch (_: Throwable) {
                0
            }
        }
        if (frequency <= 0) return null

        return frequency
    }

    @SuppressLint("PrivateApi")
    private fun readApConfiguration(): ManualApConfiguration? =
        readSoftApConfiguration() ?: readLegacyApConfiguration()

    @SuppressLint("PrivateApi")
    private fun readSoftApConfiguration(): ManualApConfiguration? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        return try {
            val method = WifiManager::class.java.getMethod("getSoftApConfiguration")
            val configuration = method.invoke(wifiManager) as? SoftApConfiguration
                ?: return null
            val ssid = configuration.ssid ?: return null

            val bandAndChannel = run {
                val band = (
                    SoftApConfiguration::class.java
                        .getMethod("getBand")
                        .invoke(configuration) as? Number
                    )?.toInt()
                val channel = SoftApConfiguration::class.java
                    .getMethod("getChannel")
                    .invoke(configuration) as? Number
                if (band == null || channel == null) null else band to channel.toInt()
            }
            val band = bandAndChannel?.first
            val channel = bandAndChannel?.second ?: 0
            ManualApConfiguration(
                ssid = ssid,
                band = band,
                channel = channel,
                frequencyMHz = wifiChannelToFrequencyMhz(channel, band),
                security = mapSoftApSecurity(configuration.securityType),
            )
        } catch (_: Throwable) {
            null
        }
    }

    @SuppressLint("PrivateApi")
    private fun readLegacyApConfiguration(): ManualApConfiguration? {
        return try {
            val method = WifiManager::class.java.getMethod("getWifiApConfiguration")
            val configuration = method.invoke(wifiManager) as? WifiConfiguration
                ?: return null
            val ssid = unquote(configuration.SSID) ?: return null
            val channel = try {
                WifiConfiguration::class.java.getField("apChannel").getInt(configuration)
            } catch (_: Exception) {

                0
            }
            val band = try {
                legacyHotspotBandToSoftApBand(WifiConfiguration::class.java.getField("apBand").getInt(configuration))
            } catch (_: Exception) {
                null
            }
            ManualApConfiguration(
                ssid = ssid,
                band = band,
                channel = channel,
                frequencyMHz = wifiChannelToFrequencyMhz(channel, band),
                security = mapWifiConfigurationSecurity(configuration),
            )
        } catch (_: Throwable) {
            null
        }
    }

    private fun mapSoftApSecurity(securityType: Int): Iap2WirelessSecurity = when (securityType) {
        SoftApConfiguration.SECURITY_TYPE_OPEN -> Iap2WirelessSecurity.NONE
        SoftApConfiguration.SECURITY_TYPE_WPA2_PSK -> Iap2WirelessSecurity.WPA_WPA2
        SoftApConfiguration.SECURITY_TYPE_WPA3_SAE_TRANSITION ->
            Iap2WirelessSecurity.WPA3_TRANSITION
        SoftApConfiguration.SECURITY_TYPE_WPA3_SAE -> Iap2WirelessSecurity.WPA3_ONLY
        else -> Iap2WirelessSecurity.WPA_WPA2
    }

    private fun mapWifiConfigurationSecurity(
        configuration: WifiConfiguration,
    ): Iap2WirelessSecurity {
        val keyManagement = configuration.allowedKeyManagement ?: return Iap2WirelessSecurity.NONE
        val open = keyManagement.get(WifiConfiguration.KeyMgmt.NONE)
        val wpa2 = keyManagement.get(WifiConfiguration.KeyMgmt.WPA2_PSK)
        val sae = keyManagement.get(WifiConfiguration.KeyMgmt.SAE)
        return when {
            open && !wpa2 && !sae -> Iap2WirelessSecurity.NONE
            wpa2 && sae -> Iap2WirelessSecurity.WPA3_TRANSITION
            wpa2 -> Iap2WirelessSecurity.WPA_WPA2
            sae -> Iap2WirelessSecurity.WPA3_ONLY
            else -> Iap2WirelessSecurity.WPA_WPA2
        }
    }

    private fun bandLabel(frequencyMHz: Int): String = when (frequencyMHz) {
        in 2400..2500 -> "2.4 GHz"
        in 5150..5895 -> "5 GHz"
        in 5925..7125 -> "6 GHz"
        else -> "Unknown band"
    }

    private fun unquote(value: String?): String? {
        if (value == null) return null
        return if (value.length >= 2 && value.first() == '"' && value.last() == '"') {
            value.substring(1, value.length - 1)
        } else {
            value
        }
    }

    private fun ByteArray.toMacAddressString(): String =
        joinToString(":") { byte -> "%02x".format(byte.toInt() and 0xff) }

    private fun sleep(nanos: Long) {
        try {
            TimeUnit.NANOSECONDS.sleep(nanos)
        } catch (interrupted: InterruptedException) {
            Thread.currentThread().interrupt()
            throw IOException("Interrupted while waiting for the manual hotspot", interrupted)
        }
    }

    private fun deadlineAfter(timeoutMillis: Long): Long {
        val now = System.nanoTime()
        val delta = timeoutMillis * NANOS_PER_MILLISECOND
        return if (Long.MAX_VALUE - now < delta) Long.MAX_VALUE else now + delta
    }

    private fun remainingNanos(deadlineNanos: Long): Long =
        (deadlineNanos - System.nanoTime()).coerceAtLeast(0L)

    private fun channelText(value: Int): String = if (value > 0) value.toString() else "auto"

    private fun isFiveGhzHotspot(
        apBand: Int?,
        softApFrequencyMHz: Int?,
        apFrequencyMHz: Int?,
        connectionFrequencyMHz: Int?,
        scanFrequencyMHz: Int?,
        expected: ManualHotspotBand,
    ): Boolean {
        when (apBand) {
            1 -> return false
            2 -> return true
        }
        val frequency = listOfNotNull(
            softApFrequencyMHz,
            apFrequencyMHz,
            connectionFrequencyMHz,
            scanFrequencyMHz,
        ).firstOrNull()
        if (frequency != null) return frequency >= FIVE_GHZ_MIN_MHZ
        return expected == ManualHotspotBand.GHZ_5
    }

    private fun awaitSoftApFrequency(probe: SoftApCallbackProbe?, maxMillis: Long): Int? {
        probe ?: return null
        probe.frequencyMHz?.let { return it }
        if (!probe.registered) return null
        val deadline = deadlineAfter(maxMillis)
        while (remainingNanos(deadline) > 0L) {
            sleep(minOf(remainingNanos(deadline), SOFT_AP_CALLBACK_POLL_NANOS))
            probe.frequencyMHz?.let { return it }
        }
        return null
    }

    private class ManualApConfiguration(
        val ssid: String,
        val band: Int?,
        val channel: Int,
        val frequencyMHz: Int?,
        val security: Iap2WirelessSecurity,
    )

    private class LocalHotspotInterface(
        val name: String,
        val hostAddress: InetAddress,
        val hardwareAddress: String?,
        val score: Int,
    )

    private companion object {
        const val TAG = "xcertplay-usb"
        const val NANOS_PER_MILLISECOND = 1_000_000L

        const val SOFT_AP_CALLBACK_WAIT_MILLIS = 600L

        const val DEFAULT_24G_CHANNEL = 6
        const val DEFAULT_5G_CHANNEL = 149

        const val FIVE_GHZ_MIN_MHZ = 4_900
        val INTERFACE_POLL_NANOS: Long = TimeUnit.MILLISECONDS.toNanos(250)
        val SOFT_AP_CALLBACK_POLL_NANOS: Long = TimeUnit.MILLISECONDS.toNanos(100)
        val EXCLUDED_INTERFACE_PREFIXES = listOf(
            "lo",
            "dummy",
            "rmnet",
            "r_rmnet",
            "tun",
            "ppp",
            "sit",
            "ip6",
            "bond",
        )
    }
}

private fun ManualHotspotSecurity.toIap2Security(): Iap2WirelessSecurity = when (this) {
    ManualHotspotSecurity.OPEN -> Iap2WirelessSecurity.NONE
    ManualHotspotSecurity.WPA2 -> Iap2WirelessSecurity.WPA_WPA2
    ManualHotspotSecurity.WPA3_TRANSITION -> Iap2WirelessSecurity.WPA3_TRANSITION
    ManualHotspotSecurity.WPA3 -> Iap2WirelessSecurity.WPA3_ONLY
}

private class SoftApCallbackProbe(
    private val context: Context,
    private val wifiManager: WifiManager,
    private val onDiagnostic: (String) -> Unit,
) {
    @Volatile
    var frequencyMHz: Int? = null
        private set

    @Volatile
    var clientCount: Int = -1
        private set

    @Volatile
    var status: String = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        "not-registered"
    } else {
        "unsupported"
    }
        private set

    val registered: Boolean get() = status == "registered"

    private var proxy: Any? = null
    private var callbackType: Class<*>? = null

    @SuppressLint("PrivateApi")
    fun register() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        try {
            val type = Class.forName("android.net.wifi.WifiManager\$SoftApCallback")
            callbackType = type
            val created = Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { _, method, args ->
                when (method.name) {
                    "onConnectedClientsChanged" -> {

                        val clients = args?.firstOrNull { it is Collection<*> } as? Collection<*>
                        if (clients != null) {
                            updateClientCount(clients.size, method.name)
                        } else {
                            onDiagnostic(
                                "SoftApCallback onConnectedClientsChanged args=" +
                                    (args?.joinToString { it?.javaClass?.simpleName ?: "null" } ?: "null"),
                            )
                        }
                        args?.firstOrNull { it?.javaClass?.name == "android.net.wifi.SoftApInfo" }
                            ?.let(::readFrequency)
                    }
                    "onConnected" -> {
                        updateClientCount(if (clientCount < 0) 1 else clientCount + 1, method.name)
                        args?.firstOrNull { it?.javaClass?.name == "android.net.wifi.SoftApInfo" }
                            ?.let(::readFrequency)
                    }
                    "onDisconnected" -> {
                        updateClientCount((clientCount - 1).coerceAtLeast(0), method.name)
                        args?.firstOrNull { it?.javaClass?.name == "android.net.wifi.SoftApInfo" }
                            ?.let(::readFrequency)
                    }
                    "onInfoChanged" ->
                        args?.firstOrNull { it?.javaClass?.name == "android.net.wifi.SoftApInfo" }
                            ?.let(::readFrequency)
                    else -> Unit
                }
                null
            }
            val executor = Executor { command -> command.run() }
            WifiManager::class.java
                .getMethod("registerSoftApCallback", Executor::class.java, type)
                .invoke(wifiManager, executor, created)
            proxy = created
            status = "registered"
        } catch (error: Throwable) {

            val cause = (error as? java.lang.reflect.InvocationTargetException)?.targetException ?: error
            status = "failed:${cause.javaClass.simpleName}"
            onDiagnostic(
                "Manual hotspot SoftApCallback unavailable: " +
                    "${cause.javaClass.name}: ${cause.message} " +
                    "(fineLocation=${permissionGranted(android.Manifest.permission.ACCESS_FINE_LOCATION)} " +
                    "nearbyWifi=${permissionGranted("android.permission.NEARBY_WIFI_DEVICES")})",
            )
        }
    }

    fun unregister() {
        val created = proxy ?: return
        val type = callbackType ?: return
        proxy = null
        try {
            WifiManager::class.java.getMethod("unregisterSoftApCallback", type)
                .invoke(wifiManager, created)
        } catch (_: Throwable) {
        }
    }

    private fun updateClientCount(value: Int, source: String) {
        val normalized = value.coerceAtLeast(0)
        if (normalized != clientCount) {
            clientCount = normalized
            onDiagnostic("SoftApCallback $source clients=$normalized")
        }
    }

    private fun readFrequency(info: Any) {
        val mhz = try {
            (info.javaClass.getMethod("getFrequency").invoke(info) as? Number)?.toInt()
        } catch (_: Throwable) {
            null
        } ?: return
        if (mhz > 0) {
            frequencyMHz = mhz
            status = "registered"
        }
    }

    private fun permissionGranted(permission: String): Boolean = try {
        context.packageManager.checkPermission(permission, context.packageName) ==
            PackageManager.PERMISSION_GRANTED
    } catch (_: Throwable) {
        false
    }
}

internal fun wifiInfoFrequencyMhz(info: WifiInfo): Int? {
    val frequency = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
        info.frequency
    } else {
        try {
            WifiInfo::class.java.getMethod("getFrequency").invoke(info) as? Int
        } catch (_: Throwable) {
            null
        }
    }
    return frequency?.takeIf { it > 0 }
}
