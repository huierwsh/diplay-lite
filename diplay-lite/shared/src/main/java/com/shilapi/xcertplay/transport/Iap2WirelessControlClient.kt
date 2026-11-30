package com.shilapi.xcertplay.transport

import com.shilapi.xcertplay.CarPlayFailureClass
import com.shilapi.xcertplay.iap2.message.Iap2CarPlayMessages
import com.shilapi.xcertplay.iap2.message.Iap2ControlMessages
import com.shilapi.xcertplay.iap2.message.Iap2WirelessMessages
import com.shilapi.xcertplay.iap2.message.Iap2WirelessSessionParameters
import com.shilapi.xcertplay.iap2.session.Iap2Session
import com.shilapi.xcertplay.iap2.wire.Iap2Frame
import com.shilapi.xcertplay.mfi.Iap2MfiAuthenticationClient
import kotlin.math.min

class Iap2WirelessControlClient(
    private val session: Iap2Session,
    private val mfi: Iap2MfiAuthenticationClient,
) {

    @Volatile
    private var invitationEndpoint: Iap2WirelessCarPlayEndpoint? = null

    fun sendCarPlayInvitation(): Boolean {
        val endpoint = invitationEndpoint ?: return false
        return try {
            session.send(carPlayStartSession(endpoint), INVITATION_SEND_TIMEOUT_MILLIS)
            true
        } catch (error: Throwable) {
            false
        }
    }

    fun run(
        identification: Iap2IdentificationConfig,
        endpoint: Iap2WirelessCarPlayEndpoint,
        timeoutMillis: Long = DEFAULT_TIMEOUT_MILLIS,
        locationProvider: Iap2LocationProvider? = null,
        onReady: () -> Unit = {},
        onIncoming: (Iap2Frame) -> Unit = {},
        onProgress: (String) -> Unit = {},
        phoneOnAirPlay: () -> Boolean = { false },

        credentialJoinTimeoutMillis: Long = 0L,

        authSilenceTimeoutMillis: Long = 0L,

        phoneAuthenticated: () -> Boolean = { false },

        onCredentialSent: ((beforeAirPlayTcp: Boolean) -> Unit)? = null,

        relayTestFakeCredential: Pair<String, String>? = null,

        relayKickAfterResends: Int = -1,

        staAssociated: () -> Boolean? = { true },

        staAbsentWaitNanos: Long = START_SESSION_STA_WAIT_NANOS,

    ): Iap2WirelessControlResult {
        require(identification.wireless != null || identification.usbWirelessUpgradeSsid != null) {
            "Wireless control requires wireless (Bluetooth) or usbWirelessUpgradeSsid (USB bootstrap) transport"
        }
        require(timeoutMillis == NO_TIMEOUT_MILLIS || timeoutMillis in 1..MAX_TIMEOUT_MILLIS) {
            "timeoutMillis must be in 1..$MAX_TIMEOUT_MILLIS or NO_TIMEOUT_MILLIS"
        }

        invitationEndpoint = endpoint

        var deadlineNanos = if (timeoutMillis == NO_TIMEOUT_MILLIS) {
            Long.MAX_VALUE
        } else {
            deadlineAfter(timeoutMillis)
        }

        val silenceEnabled = authSilenceTimeoutMillis > 0L && relayTestFakeCredential == null
        val silenceDeadlineNanos =
            if (silenceEnabled) deadlineAfter(authSilenceTimeoutMillis) else Long.MAX_VALUE
        var stage = Iap2WirelessControlStage.IDENTIFIED

        fun awaitStaAssociationBeforeStart() {
            val first = staAssociated()
            if (first == true) return
            val startedAt = System.nanoTime()
            val budgetNanos = if (first == null) {
                START_SESSION_STA_UNKNOWN_WAIT_NANOS
            } else {
                staAbsentWaitNanos
            }
            val limitNanos = startedAt + budgetNanos
            var state = first
            while (state != true && System.nanoTime() < limitNanos) {
                try {
                    Thread.sleep(200L)
                } catch (_: InterruptedException) {
                    break
                }
                state = staAssociated()
            }
            onProgress(
                "wireless start-session gate: associated=${state ?: "unknown"} " +
                    "waitedMs=${(System.nanoTime() - startedAt) / 1_000_000} " +
                    "budgetMs=${budgetNanos / 1_000_000}",
            )
        }
        try {
            val bringUpDeadlineNanos = min(deadlineNanos, silenceDeadlineNanos)
            Iap2IdentificationClient(session).identify(identification, requireRemaining(bringUpDeadlineNanos))
            onProgress("iap2 identification accepted")
            mfi.run(session, requireRemaining(bringUpDeadlineNanos), onProgress)
        } catch (error: Throwable) {
            if (
                silenceEnabled &&
                !session.isClosed &&
                System.nanoTime() >= silenceDeadlineNanos &&
                !phoneOnAirPlay() &&
                !phoneAuthenticated()
            ) {
                onProgress(
                    "iap2 auth silence: no 0x5702, no tunnel iap2 auth, no first TCP within " +
                        "${authSilenceTimeoutMillis}ms of control-plane ready; " +
                        "restarting generation reason=credential-no-auth",
                )
                return Iap2WirelessControlResult(
                    Iap2WirelessControlTerminal.CREDENTIAL_NO_AUTH,
                    stage,
                    0,
                    0,
                    0,
                    false,
                    0,
                    false,
                )
            }
            throw error
        }
        stage = Iap2WirelessControlStage.AUTHENTICATED
        onProgress("iap2 authentication accepted")

        for (subscription in Iap2ControlMessages.subscriptions()) {
            send(subscription, deadlineNanos)
        }
        stage = Iap2WirelessControlStage.SUBSCRIBED
        onProgress("iap2 subscriptions sent")
        onReady()

        deadlineNanos = Long.MAX_VALUE

        var credentialSentAtNanos: Long? = null

        fun sendRealCredential() {
            val beforeAirPlayTcp = !phoneOnAirPlay()
            send(accessoryWiFiConfiguration(endpoint), deadlineNanos)
            if (beforeAirPlayTcp && credentialSentAtNanos == null) {
                credentialSentAtNanos = System.nanoTime()
            }
            onCredentialSent?.invoke(beforeAirPlayTcp)
        }

        var forwardedFrames = 0
        var wifiConfigurationsSent = 0
        var carPlayStartSessionsSent = 0
        var preTransportWiFiConfigurationsSent = 0
        var postTransportWiFiConfigurationsSent = 0
        var transportNotificationSeen = false
        var wirelessCarPlayAvailableSeen = false
        var locationActive = false
        var locationSentLogged = false

        var nextCredentialResendNanos: Long? = null
        var credentialResendsSent = 0

        var everOnAirPlay = false
        var airPlayLostAtNanos: Long? = null

        var wifiConfigurationRequested = false

        var relayTestPhase = if (relayTestFakeCredential != null) 0 else -1
        while (true) {
                val remaining = remainingMillis(deadlineNanos)

                val silenceRemaining =
                    if (silenceEnabled) remainingMillis(silenceDeadlineNanos) else Long.MAX_VALUE
                val waitBudget = min(remaining, silenceRemaining).coerceAtLeast(1L)
                if (remaining == 0L) {
                    return Iap2WirelessControlResult(
                        Iap2WirelessControlTerminal.TIMED_OUT,
                        stage,
                        forwardedFrames,
                        wifiConfigurationsSent,
                        carPlayStartSessionsSent,
                        transportNotificationSeen,
                        postTransportWiFiConfigurationsSent,
                        wirelessCarPlayAvailableSeen,
                    )
                }
                if (locationActive && sendLatestLocation(locationProvider, deadlineNanos) && !locationSentLogged) {
                    locationSentLogged = true
                    onProgress("iap2 tx=0xfffb location-information")
                }
                val pollTimeout = when {
                    locationActive -> min(waitBudget, LOCATION_POLL_INTERVAL_MILLIS)
                    nextCredentialResendNanos != null ->
                        min(waitBudget, CREDENTIAL_RESEND_POLL_MILLIS)

                    else -> min(waitBudget, AIRPLAY_PRESENCE_POLL_MILLIS)
                }
                val incoming = session.recv(pollTimeout)

                val onAirPlayNow = phoneOnAirPlay()
                if (onAirPlayNow) {
                    everOnAirPlay = true
                    airPlayLostAtNanos = null
                } else if (everOnAirPlay) {
                    val lostAt = airPlayLostAtNanos
                        ?: System.nanoTime().also { airPlayLostAtNanos = it }
                    val stalledMs = (System.nanoTime() - lostAt) / 1_000_000L
                    if (stalledMs >= AIRPLAY_STALL_WATCHDOG_MILLIS) {
                        onProgress(
                            "iap2 watchdog: AirPlay TCP absent for ${stalledMs}ms " +
                                "after an active session; declaring wireless stall",
                        )
                        return Iap2WirelessControlResult(
                            Iap2WirelessControlTerminal.AIRPLAY_STALLED,
                            stage,
                            forwardedFrames,
                            wifiConfigurationsSent,
                            carPlayStartSessionsSent,
                            transportNotificationSeen,
                            postTransportWiFiConfigurationsSent,
                            wirelessCarPlayAvailableSeen,
                        )
                    }
                }

                val credentialAtNanos = credentialSentAtNanos
                if (
                    credentialJoinTimeoutMillis > 0L &&
                    credentialAtNanos != null &&
                    !everOnAirPlay &&
                    !session.isClosed &&
                    relayTestFakeCredential == null
                ) {
                    val waitedMs = (System.nanoTime() - credentialAtNanos) / 1_000_000L
                    if (waitedMs >= credentialJoinTimeoutMillis) {
                        onProgress(
                            "credential anchor: no TCP within ${credentialJoinTimeoutMillis}ms " +
                                "(waited=${waitedMs}ms); restarting generation " +
                                "reason=credential-no-join resends=$credentialResendsSent " +
                                "wifiConfigs=$wifiConfigurationsSent " +
                                "carPlayStarts=$carPlayStartSessionsSent",
                        )
                        return Iap2WirelessControlResult(
                            Iap2WirelessControlTerminal.CREDENTIAL_NO_JOIN,
                            stage,
                            forwardedFrames,
                            wifiConfigurationsSent,
                            carPlayStartSessionsSent,
                            transportNotificationSeen,
                            postTransportWiFiConfigurationsSent,
                            wirelessCarPlayAvailableSeen,
                        )
                    }
                }

                if (
                    silenceEnabled &&
                    !wifiConfigurationRequested &&
                    !everOnAirPlay &&
                    !phoneAuthenticated() &&
                    !session.isClosed &&
                    System.nanoTime() >= silenceDeadlineNanos
                ) {
                    onProgress(
                        "iap2 auth silence: no 0x5702, no tunnel iap2 auth, no first TCP within " +
                            "${authSilenceTimeoutMillis}ms of control-plane ready; " +
                            "restarting generation reason=credential-no-auth",
                    )
                    return Iap2WirelessControlResult(
                        Iap2WirelessControlTerminal.CREDENTIAL_NO_AUTH,
                        stage,
                        forwardedFrames,
                        wifiConfigurationsSent,
                        carPlayStartSessionsSent,
                        transportNotificationSeen,
                        postTransportWiFiConfigurationsSent,
                        wirelessCarPlayAvailableSeen,
                    )
                }
                if (incoming == null) {
                    if (session.isClosed) {
                        return Iap2WirelessControlResult(
                            Iap2WirelessControlTerminal.CHANNEL_CLOSED,
                            stage,
                            forwardedFrames,
                            wifiConfigurationsSent,
                            carPlayStartSessionsSent,
                            transportNotificationSeen,
                            postTransportWiFiConfigurationsSent,
                            wirelessCarPlayAvailableSeen,
                        )
                    }
                    if (remainingMillis(deadlineNanos) == 0L) {
                        return Iap2WirelessControlResult(
                            Iap2WirelessControlTerminal.TIMED_OUT,
                            stage,
                            forwardedFrames,
                            wifiConfigurationsSent,
                            carPlayStartSessionsSent,
                            transportNotificationSeen,
                            postTransportWiFiConfigurationsSent,
                            wirelessCarPlayAvailableSeen,
                        )
                    }
                    val resendAt = nextCredentialResendNanos

                    if (
                        (relayTestPhase == 1 || relayTestPhase == 2) &&
                        resendAt != null &&
                        System.nanoTime() >= resendAt &&
                        !phoneOnAirPlay()
                    ) {
                        if (relayTestPhase == 1) {
                            val fake = relayTestFakeCredential!!
                            val fakeEndpoint = Iap2WirelessCarPlayEndpoint(
                                ssid = fake.first,
                                passphrase = fake.second,
                                channel = 1,
                                security = Iap2WirelessSecurity.WPA_WPA2,
                                ipAddresses = endpoint.ipAddresses,
                                airPlayPort = endpoint.airPlayPort,
                                deviceIdentifier = endpoint.deviceIdentifier,
                                publicKey = endpoint.publicKey,
                                sourceVersion = endpoint.sourceVersion,
                            )
                            send(accessoryWiFiConfiguration(fakeEndpoint), deadlineNanos)
                            relayTestPhase = 2
                            nextCredentialResendNanos =
                                System.nanoTime() + RELAY_TEST_RESTORE_DELAY_NANOS
                            onProgress(
                                "[RELAY-TEST] phase2 fake 0x5703 sent ssid=${fake.first} " +
                                    "(expect iPhone to leave current AP)",
                            )
                        } else {
                            sendRealCredential()
                            send(carPlayStartSession(endpoint), deadlineNanos)
                            relayTestPhase = 3
                            credentialResendsSent = 0
                            nextCredentialResendNanos =
                                System.nanoTime() + CREDENTIAL_RESEND_INTERVAL_NANOS
                            onProgress(
                                "[RELAY-TEST] phase3 true credential restored; " +
                                    "normal resend window restarted",
                            )
                        }
                        continue
                    }

                    val kickThreshold =
                        when {
                            relayTestPhase == 3 -> MAX_CREDENTIAL_RESENDS
                            relayKickAfterResends > 0 -> relayKickAfterResends
                            else -> MAX_CREDENTIAL_RESENDS
                        }
                    if (
                        resendAt != null &&
                        credentialResendsSent < kickThreshold &&
                        System.nanoTime() >= resendAt &&
                        !phoneOnAirPlay()
                    ) {
                        sendRealCredential()
                        wifiConfigurationsSent++

                        send(carPlayStartSession(endpoint), deadlineNanos)
                        carPlayStartSessionsSent++
                        credentialResendsSent++
                        nextCredentialResendNanos =
                            if (credentialResendsSent >= kickThreshold) {
                                if (relayTestPhase == 0) {

                                    relayTestPhase = 1
                                    System.nanoTime() + RELAY_TEST_PHASE2_DELAY_NANOS
                                } else {
                                    null
                                }
                            } else {
                                System.nanoTime() + CREDENTIAL_RESEND_INTERVAL_NANOS
                            }
                        onProgress(
                            "iap2 tx=0x5703/0x4301 credential resend #$credentialResendsSent " +

                                "(no AirPlay TCP yet)",
                        )
                    }
                    continue
                }

                when (incoming.messageId) {
                    REQUEST_ACCESSORY_WIFI_CONFIGURATION -> {
                        wifiConfigurationRequested = true

                        if (relayTestPhase in 1..2) {
                            relayTestPhase = -1
                            onProgress("[RELAY-TEST] cancelled: iPhone sent 0x5702")
                        }
                        onProgress("iap2 rx=0x5702 request-wifi-configuration")
                        val postTransport = transportNotificationSeen
                        val sentCount = if (postTransport) {
                            postTransportWiFiConfigurationsSent
                        } else {
                            preTransportWiFiConfigurationsSent
                        }
                        val limit = if (postTransport) {
                            MAX_POST_TRANSPORT_WIFI_CONFIGURATION_SENDS
                        } else {
                            MAX_PRE_TRANSPORT_WIFI_CONFIGURATION_SENDS
                        }
                        if (sentCount >= limit) {
                            onProgress(
                                "iap2 0x5703 ignored: maximum Wi-Fi configuration sends reached",
                            )
                        } else {
                            sendRealCredential()
                            stage = later(
                                stage,
                                if (postTransport) {
                                    Iap2WirelessControlStage.POST_TRANSPORT_WIFI_CONFIG_SENT
                                } else {
                                    Iap2WirelessControlStage.WIFI_CONFIG_SENT
                                },
                            )
                            wifiConfigurationsSent++
                            if (postTransport) {
                                postTransportWiFiConfigurationsSent++
                            } else {
                                preTransportWiFiConfigurationsSent++
                            }
                            onProgress("iap2 tx=0x5703 accessory-wifi-configuration")
                        }
                    }

                    CARPLAY_AVAILABILITY -> {

                        if (relayTestPhase in 1..2) {
                            relayTestPhase = -1
                            onProgress("[RELAY-TEST] cancelled: iPhone sent 0x4300")
                        }
                        onProgress("iap2 rx=0x4300 carplay-availability")
                        awaitStaAssociationBeforeStart()
                        send(carPlayStartSession(endpoint), deadlineNanos)
                        stage = later(stage, Iap2WirelessControlStage.CARPLAY_START_SENT)
                        carPlayStartSessionsSent++
                        onProgress("iap2 tx=0x4301 carplay-start-session")

                        if (nextCredentialResendNanos == null) {
                            nextCredentialResendNanos =
                                System.nanoTime() + CREDENTIAL_RESEND_INTERVAL_NANOS
                        }
                    }

                    WIRELESS_CARPLAY_UPDATE -> {
                        val available = Iap2WirelessMessages.wirelessCarPlayAvailability(incoming)
                        if (available) wirelessCarPlayAvailableSeen = true
                        onProgress("iap2 rx=0x4e0d wireless-carplay-update available=$available")
                    }

                    DEVICE_TRANSPORT_IDENTIFIER_NOTIFICATION -> {

                        if (relayTestPhase in 1..2) {
                            relayTestPhase = -1
                            onProgress("[RELAY-TEST] cancelled: iPhone sent 0x4E0E")
                        }
                        transportNotificationSeen = true
                        val identifiers = Iap2WirelessMessages.deviceTransportIdentifier(incoming)
                        stage = later(stage, Iap2WirelessControlStage.TRANSPORT_NOTIFIED)
                        onProgress(
                            "iap2 rx=0x4e0e device-transport-identifier " +
                                "bluetooth=${identifiers.bluetoothMac ?: "none"} " +
                                "usb=${identifiers.usbTransportIdentifier ?: "none"}; " +
                                "resending 0x5703",
                        )
                        if (
                            postTransportWiFiConfigurationsSent >=
                            MAX_POST_TRANSPORT_WIFI_CONFIGURATION_SENDS
                        ) {
                            onProgress(
                                "iap2 post-transport 0x5703 ignored: " +
                                    "maximum Wi-Fi configuration sends reached",
                            )
                        } else {
                            sendRealCredential()
                            stage = later(
                                stage,
                                Iap2WirelessControlStage.POST_TRANSPORT_WIFI_CONFIG_SENT,
                            )
                            wifiConfigurationsSent++
                            postTransportWiFiConfigurationsSent++
                            onProgress(
                                "iap2 tx=0x5703 post-transport accessory-wifi-configuration",
                            )
                        }
                    }

                    Iap2LocationMessages.START_LOCATION_INFORMATION -> {
                        onProgress("iap2 rx=0xfffa start-location-information")
                        locationActive = startLocationUpdates(locationProvider, onProgress)
                        locationSentLogged = false
                        if (locationActive && sendLatestLocation(locationProvider, deadlineNanos)) {
                            locationSentLogged = true
                            onProgress("iap2 tx=0xfffb location-information")
                        }
                    }

                    Iap2LocationMessages.STOP_LOCATION_INFORMATION -> {
                        onProgress("iap2 rx=0xfffc stop-location-information")
                        locationActive = false
                        locationSentLogged = false
                        locationProvider?.stop()
                    }

                    else -> {
                        onProgress("iap2 rx=0x${incoming.messageId.toString(16).padStart(4, '0')}")
                        onIncoming(incoming)
                        forwardedFrames++
                    }
                }
        }
    }

    private fun send(frame: Iap2Frame, deadlineNanos: Long) {
        session.send(frame, requireRemaining(deadlineNanos))
    }

    private fun sendLatestLocation(
        provider: Iap2LocationProvider?,
        deadlineNanos: Long,
    ): Boolean {
        val sentence = provider?.latestNmea() ?: return false
        return session.sendBestEffort(
            Iap2LocationMessages.locationInformation(sentence),
            1_000L,
        )
    }

    private fun startLocationUpdates(
        provider: Iap2LocationProvider?,
        onProgress: (String) -> Unit,
    ): Boolean {
        if (provider == null) return false
        return try {
            provider.start().also { started ->
                if (!started) onProgress("iap2 location provider did not start")
            }
        } catch (error: Exception) {
            onProgress("iap2 location provider start failed: ${error.message}")
            false
        }
    }

    companion object {
        private const val REQUEST_ACCESSORY_WIFI_CONFIGURATION = 0x5702
        private const val ACCESSORY_WIFI_CONFIGURATION = 0x5703

        private const val START_SESSION_STA_WAIT_NANOS = 8_000_000_000L

        private const val START_SESSION_STA_UNKNOWN_WAIT_NANOS = 2_000_000_000L
        private const val CARPLAY_AVAILABILITY = 0x4300
        private const val CARPLAY_START_SESSION = 0x4301
        private const val WIRELESS_CARPLAY_UPDATE = 0x4e0d
        private const val DEVICE_TRANSPORT_IDENTIFIER_NOTIFICATION = 0x4e0e
        private const val LOCATION_POLL_INTERVAL_MILLIS = 1_000L

        private const val CREDENTIAL_RESEND_INTERVAL_MILLIS = 5_000L
        private const val CREDENTIAL_RESEND_INTERVAL_NANOS = 5_000L * 1_000_000L

        private const val AIRPLAY_PRESENCE_POLL_MILLIS = 5_000L
        private const val AIRPLAY_STALL_WATCHDOG_MILLIS = 30_000L
        private const val CREDENTIAL_RESEND_POLL_MILLIS = 1_000L
        private const val MAX_CREDENTIAL_RESENDS = 12

        const val RELAY_TEST_ENABLED = false
        private const val RELAY_TEST_PHASE2_DELAY_NANOS = 2_000L * 1_000_000L

        private const val RELAY_TEST_RESTORE_DELAY_NANOS = 1_500L * 1_000_000L
        const val NO_TIMEOUT_MILLIS = Long.MAX_VALUE
        private const val DEFAULT_TIMEOUT_MILLIS = 60_000L
        private const val MAX_TIMEOUT_MILLIS = 24 * 60 * 60 * 1_000L
        private const val MAX_RECV_TIMEOUT_MILLIS = 5 * 60 * 1_000L
        private const val MAX_PRE_TRANSPORT_WIFI_CONFIGURATION_SENDS = 5
        private const val MAX_POST_TRANSPORT_WIFI_CONFIGURATION_SENDS = 2
        private const val NANOS_PER_MILLISECOND = 1_000_000L

        private const val INVITATION_SEND_TIMEOUT_MILLIS = 2_000L

        const val IAP2_AUTH_SILENCE_TIMEOUT_MILLIS = 20_000L

        fun accessoryWiFiConfiguration(endpoint: Iap2WirelessCarPlayEndpoint): Iap2Frame =
            Iap2WirelessMessages.accessoryWiFiConfiguration(
                ssid = endpoint.ssid,
                passphrase = endpoint.passphrase,
                channel = endpoint.channel,
                securityType = endpoint.security.wireValue,
                bssid = endpoint.bssid?.let(::macAddressToBytes),
            )

        fun carPlayStartSession(endpoint: Iap2WirelessCarPlayEndpoint): Iap2Frame =
            Iap2CarPlayMessages.startSession(
                wireless = Iap2WirelessSessionParameters(
                    ssid = endpoint.ssid,
                    passphrase = endpoint.passphrase,
                    channel = endpoint.channel,
                    ipAddresses = endpoint.ipAddresses,
                    securityType = endpoint.security.wireValue,
                ),
                airPlayPort = endpoint.airPlayPort,
                deviceIdentifier = endpoint.deviceIdentifier,
                publicKey = endpoint.publicKey,
                sourceVersion = endpoint.sourceVersion,
            )

        private fun later(
            current: Iap2WirelessControlStage,
            next: Iap2WirelessControlStage,
        ): Iap2WirelessControlStage = if (current.ordinal >= next.ordinal) current else next

        private fun deadlineAfter(timeoutMillis: Long): Long {
            val now = System.nanoTime()
            val delta = timeoutMillis * NANOS_PER_MILLISECOND
            return if (Long.MAX_VALUE - now < delta) Long.MAX_VALUE else now + delta
        }

        private fun requireRemaining(deadlineNanos: Long): Long = remainingMillis(deadlineNanos).also {
            if (it == 0L) throw IphoneUsbException.TimedOut(
                "Timed out during wireless iAP2 control bring-up",
                failureClass = CarPlayFailureClass.Iap2Timeout,
            )
        }

        private fun remainingMillis(deadlineNanos: Long): Long {
            val remaining = deadlineNanos - System.nanoTime()
            if (remaining <= 0) return 0L
            return min(
                MAX_RECV_TIMEOUT_MILLIS,
                (remaining + NANOS_PER_MILLISECOND - 1) / NANOS_PER_MILLISECOND,
            )
        }
    }
}

enum class Iap2WirelessSecurity(val wireValue: Int) {
    NONE(0),
    WEP(1),
    WPA_WPA2(2),
    WPA3_TRANSITION(3),
    WPA3_ONLY(4),
}

class Iap2WirelessCarPlayEndpoint(
    val ssid: String,
    val passphrase: String,
    val channel: Int,
    val security: Iap2WirelessSecurity,
    ipAddresses: List<String>,
    val airPlayPort: Int,
    val deviceIdentifier: String,
    val publicKey: String,
    val sourceVersion: String,
    val bssid: String? = null,
) {
    val ipAddresses: List<String> = ipAddresses.toList()

    init {
        require(ssid.isNotBlank()) { "ssid is required and must not be blank" }
        require('\u0000' !in ssid) { "ssid must not contain U+0000" }
        require('\u0000' !in passphrase) { "passphrase must not contain U+0000" }
        if (security != Iap2WirelessSecurity.NONE) {
            require(passphrase.isNotEmpty()) { "passphrase is required for secured Wi-Fi" }
        }
        require(channel in 0..0xff) { "channel must be in 0..255" }
        require(ipAddresses.isNotEmpty()) { "At least one wireless IP address is required" }
        require(ipAddresses.all { it.isNotBlank() && '\u0000' !in it }) {
            "Every wireless IP address must be non-blank and must not contain U+0000"
        }
        require(airPlayPort in 1..65535) { "airPlayPort must be in 1..65535" }
        require(deviceIdentifier.isNotBlank()) { "deviceIdentifier is required and must not be blank" }
        require('\u0000' !in deviceIdentifier) { "deviceIdentifier must not contain U+0000" }
        require(publicKey.isNotEmpty()) { "publicKey is required and must not be empty" }
        require('\u0000' !in publicKey) { "publicKey must not contain U+0000" }
        require(sourceVersion.isNotEmpty()) { "sourceVersion is required and must not be empty" }
        require('\u0000' !in sourceVersion) { "sourceVersion must not contain U+0000" }
    }
}

private fun macAddressToBytes(value: String): ByteArray? {
    val parts = value.split(':')
    if (parts.size != 6) return null
    val bytes = ByteArray(6)
    for ((index, part) in parts.withIndex()) {
        val octet = part.toIntOrNull(16) ?: return null
        if (octet !in 0..0xff) return null
        bytes[index] = octet.toByte()
    }
    return bytes
}

enum class Iap2WirelessControlStage {
    IDENTIFIED,
    AUTHENTICATED,
    SUBSCRIBED,
    WIFI_CONFIG_SENT,
    CARPLAY_START_SENT,
    TRANSPORT_NOTIFIED,
    POST_TRANSPORT_WIFI_CONFIG_SENT,
}

enum class Iap2WirelessControlTerminal {
    CHANNEL_CLOSED,
    TIMED_OUT,
    AIRPLAY_STALLED,
    CREDENTIAL_NO_JOIN,
    CREDENTIAL_NO_AUTH,
}

data class Iap2WirelessControlResult(
    val terminal: Iap2WirelessControlTerminal,
    val stage: Iap2WirelessControlStage,
    val forwardedFrames: Int,
    val wifiConfigurationsSent: Int,
    val carPlayStartSessionsSent: Int,
    val transportNotificationSeen: Boolean,
    val postTransportWiFiConfigurationsSent: Int,
    val wirelessCarPlayAvailableSeen: Boolean,
)
