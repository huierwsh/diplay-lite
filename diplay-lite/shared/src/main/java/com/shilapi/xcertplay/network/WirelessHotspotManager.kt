package com.shilapi.xcertplay.network

import com.shilapi.xcertplay.transport.Iap2WirelessSecurity
import java.io.Closeable
import java.net.InetAddress

enum class WirelessHotspotBackend(val label: String) {
    WIFI_P2P("Wi-Fi P2P"),
    LOCAL_ONLY_HOTSPOT("LocalOnlyHotspot"),
    MANUAL_HOTSPOT("Manual hotspot"),
    RELAY_CLIENT("Relay (随身WiFi)"),
}

class WirelessHotspotInfo(
    val ssid: String,
    val passphrase: String,
    val security: Iap2WirelessSecurity,
    val channel: Int,
    val frequencyMHz: Int?,
    val bssid: String?,
    val interfaceName: String?,
    val hostAddress: InetAddress?,
    val bandLabel: String,
    val backend: WirelessHotspotBackend,

    val channelSource: String = "unlabeled",
    val frequencySource: String = "unlabeled",
) {
    override fun toString(): String =
        "WirelessHotspotInfo(backend=${backend.label}, ssid='$ssid', " +
            "passphrase=<redacted>, security=$security, channel=$channel, " +
            "channelSource=$channelSource, frequencyMHz=$frequencyMHz, " +
            "frequencySource=$frequencySource, bssid='$bssid', interfaceName=$interfaceName, " +
            "hostAddress=$hostAddress, bandLabel='$bandLabel')"
}

interface WirelessHotspotManager : Closeable {

    fun staClientCount(): Int = -1

    fun start(timeoutMillis: Long): WirelessHotspotInfo

    fun onCarPlayConfirmed() {}
}

internal fun wifiFrequencyMhzToChannel(frequencyMHz: Int): Int? = when {
    frequencyMHz in 2412..2472 && (frequencyMHz - 2407) % 5 == 0 ->
        (frequencyMHz - 2407) / 5
    frequencyMHz == 2484 -> 14
    frequencyMHz in 5160..5895 && (frequencyMHz - 5000) % 5 == 0 ->
        (frequencyMHz - 5000) / 5
    frequencyMHz in 5955..7115 && (frequencyMHz - 5950) % 5 == 0 ->
        (frequencyMHz - 5950) / 5
    else -> null
}

internal fun wifiChannelToFrequencyMhz(channel: Int, band: Int? = null): Int? = when {
    channel == 0 -> null
    band == 1 && channel in 1..13 -> 2407 + channel * 5
    band == 1 && channel == 14 -> 2484
    band == 2 && channel in 32..177 -> 5000 + channel * 5
    band == 4 && channel in 1..233 -> 5950 + channel * 5
    else -> null
}

internal fun wifiBandLabel(band: Int?): String? = when (band) {
    1 -> "2.4 GHz"
    2 -> "5 GHz"
    3 -> "2.4 / 5 GHz (auto)"
    4 -> "6 GHz"
    else -> null
}

internal fun legacyHotspotBandToSoftApBand(band: Int?): Int? = when (band) {
    0 -> 1
    1 -> 2
    -1 -> 3
    else -> null
}

internal class ObservedHotspotChannel(val channel: Int, val source: String)

internal fun observeManualHotspotChannel(
    apChannel: Int,
    softApFrequencyMHz: Int?,
    connectionFrequencyMHz: Int?,
    scanFrequencyMHz: Int?,
    apFrequencyMHz: Int?,
): ObservedHotspotChannel {

    softApFrequencyMHz?.let(::wifiFrequencyMhzToChannel)?.let {
        return ObservedHotspotChannel(it, "softap-callback")
    }
    if (apChannel > 0) return ObservedHotspotChannel(apChannel, "ap-config")
    connectionFrequencyMHz?.let(::wifiFrequencyMhzToChannel)?.let {
        return ObservedHotspotChannel(it, "sta-connection")
    }
    scanFrequencyMHz?.let(::wifiFrequencyMhzToChannel)?.let {
        return ObservedHotspotChannel(it, "scan")
    }
    apFrequencyMHz?.let(::wifiFrequencyMhzToChannel)?.let {
        return ObservedHotspotChannel(it, "ap-config")
    }
    return ObservedHotspotChannel(0, "unknown")
}

private val STANDARD_CHANNELS_2G = intArrayOf(1, 6, 11)

private val STANDARD_CHANNELS_5G = intArrayOf(36, 44, 149, 157)

internal fun snapHotspotChannel(channel: Int): Int {
    val table = when (channel) {
        in 1..14 -> STANDARD_CHANNELS_2G
        in 32..177 -> STANDARD_CHANNELS_5G
        else -> return channel
    }
    var best = table[0]
    var bestDistance = Math.abs(channel - best)
    for (candidate in table) {
        val distance = Math.abs(channel - candidate)
        if (distance < bestDistance) {
            best = candidate
            bestDistance = distance
        }
    }
    return best
}
