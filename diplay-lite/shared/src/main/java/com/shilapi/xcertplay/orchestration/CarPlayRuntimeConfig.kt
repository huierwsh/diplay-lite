package com.shilapi.xcertplay.orchestration

import com.shilapi.xcertplay.transport.Iap2IdentificationConfig
import java.net.Inet6Address
import java.net.InetAddress

enum class CarPlayTransport {
    WIRELESS,

    WIRED,
}

enum class MfiTarget {
    LOCAL,
}

enum class WirelessHotspotMode {
    MANUAL,
    MANUAL_IPV4,

    RELAY,

    WIFI_P2P,
    ;

    val isManualHotspot: Boolean get() = this == MANUAL || this == MANUAL_IPV4
}

enum class ManualHotspotBand {
    AUTO,
    GHZ_2_4,
    GHZ_5,
}

enum class ManualHotspotSecurity {
    OPEN,
    WPA2,
    WPA3_TRANSITION,
    WPA3,
}

class CarPlayRuntimeConfig(
    val hostMac: ByteArray = DEFAULT_HOST_MAC,
    val linkLocal: String = "fd00::2",
    val identification: Iap2IdentificationConfig,
    val availableCurrentMilliAmps: Int = 2400,
    val label: String = "xcertplay",
    val hostName: String = "xcertplay",
    val transport: CarPlayTransport = CarPlayTransport.WIRELESS,
    val wirelessHotspotMode: WirelessHotspotMode = WirelessHotspotMode.MANUAL,
    val manualHotspotSsid: String? = null,
    val manualHotspotPassphrase: String? = null,
    val manualHotspotBand: ManualHotspotBand = ManualHotspotBand.AUTO,
    val manualHotspotChannel: Int = 0,
    val manualHotspotSecurity: ManualHotspotSecurity = ManualHotspotSecurity.WPA2,
    val wirelessBluetoothDeviceAddress: String? = null,

    val wirelessBluetoothLastGoodAddress: String? = null,
    val locationReportingEnabled: Boolean = false,

    val wiredNcmGuardEnabled: Boolean = true,

    val wiredKernelNcmExperiment: Boolean = false,

    val userspaceNetworkEnabled: Boolean = false,

    val usbWirelessUpgrade: Boolean = false,

    val usbBtDongle: Boolean = false,

    val usbBtDongleName: String = "DiPlay CarPlay",

    val videoVsyncPacing: Boolean = false,

    val videoNoCoalesce: Boolean = false,

    val wirelessEarlyHandoffOnFrame: Boolean = true,

    val wirelessStaKickFor5g: Boolean = true,
) {
    init {
        require(hostMac.size == 6) { "hostMac must be 6 bytes" }

        require(isValidTunIpv6(linkLocal)) { "linkLocal must be a link-local or ULA IPv6 literal" }
        require(availableCurrentMilliAmps in 0..0xffff) {
            "availableCurrentMilliAmps must be in 0..65535"
        }
        require(label.isNotBlank()) { "label must not be blank" }
        require(hostName.isNotBlank()) { "hostName must not be blank" }

        if (transport == CarPlayTransport.WIRELESS && wirelessHotspotMode == WirelessHotspotMode.RELAY) {
            require(!manualHotspotSsid.isNullOrBlank()) {
                "relaySsid is required in relay mode"
            }
            val relayPassphrase = manualHotspotPassphrase.orEmpty()
            require('\u0000' !in relayPassphrase) {
                "relayPassphrase must not contain U+0000"
            }
            require(relayPassphrase.isEmpty() || relayPassphrase.length in 8..63) {
                "relayPassphrase must be empty or between 8 and 63 characters"
            }
        }
        if (transport == CarPlayTransport.WIRELESS && wirelessHotspotMode.isManualHotspot) {
            val ssid = manualHotspotSsid
            require(!ssid.isNullOrBlank()) {
                "manualHotspotSsid is required in manual hotspot mode"
            }
            require('\u0000' !in ssid) {
                "manualHotspotSsid must not contain U+0000"
            }
            val passphrase = manualHotspotPassphrase.orEmpty()
            require('\u0000' !in passphrase) {
                "manualHotspotPassphrase must not contain U+0000"
            }
            require(passphrase.isEmpty() || passphrase.length in 8..63) {
                "manualHotspotPassphrase must be empty or between 8 and 63 characters"
            }
            require(manualHotspotChannel in 0..196) {
                "manualHotspotChannel must be 0 or in 1..196"
            }
            require(
                manualHotspotSecurity == ManualHotspotSecurity.OPEN ||
                    passphrase.length in 8..63,
            ) {
                "A passphrase between 8 and 63 characters is required for secured manual hotspots"
            }
            require(
                manualHotspotChannel == 0 ||
                    isManualHotspotChannelCompatible(manualHotspotBand, manualHotspotChannel),
            ) {
                "manualHotspotChannel is not valid for the selected manual hotspot band"
            }
            require(
                manualHotspotSecurity == ManualHotspotSecurity.OPEN || passphrase.isNotEmpty(),
            ) {
                "manualHotspotPassphrase is required for secured manual hotspots"
            }
        }
    }

    companion object {
        val DEFAULT_HOST_MAC = byteArrayOf(0x02, 0x00, 0x00, 0x00, 0x00, 0x02)
        private fun isValidTunIpv6(value: String): Boolean {
            if (value.contains('%') || '\u0000' in value || !value.contains(':')) return false
            return try {
                val address = InetAddress.getByName(value)

                address is Inet6Address &&
                    (address.isLinkLocalAddress || address.address[0] == 0xfd.toByte())
            } catch (_: Exception) {
                false
            }
        }
    }
}

fun isManualHotspotChannelCompatible(band: ManualHotspotBand, channel: Int): Boolean = when (band) {
    ManualHotspotBand.AUTO -> channel in 1..196
    ManualHotspotBand.GHZ_2_4 -> channel in 1..14
    ManualHotspotBand.GHZ_5 -> channel in 32..177
}
