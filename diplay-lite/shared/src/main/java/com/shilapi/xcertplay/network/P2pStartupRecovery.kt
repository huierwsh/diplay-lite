package com.shilapi.xcertplay.network

import android.net.wifi.p2p.WifiP2pManager
import java.io.IOException

internal enum class P2pCreationMode {
    ALIGNED_5_GHZ, ALIGNED_2_GHZ, FIXED_5_GHZ, FIXED_2_GHZ, SYSTEM_DEFAULT, PREFERRED_CHANNEL,

    BAND_5_GHZ, BAND_2_GHZ,
}

internal data class P2pCreationRequest(val mode: P2pCreationMode, val frequencyMHz: Int? = null)

internal class P2pCreateRejected(val reason: Int, message: String, val replyMillis: Long? = null) : IOException(message)

internal class P2pConfigBuildCompatibilityFailure(cause: NoSuchMethodError) :
    IOException("Wi-Fi P2P custom configuration unavailable on this Android 10 framework", cause)

internal object P2pStartupRecovery {
    fun rememberedFrequency(frequency: Int): P2pCreationRequest? = when {
        frequency in 2412..2462 && (frequency - 2412) % 5 == 0 ->
            P2pCreationRequest(P2pCreationMode.FIXED_2_GHZ, frequency)
        frequency in listOf(5180, 5200, 5220, 5240, 5745, 5765, 5785, 5805, 5825) ->
            P2pCreationRequest(P2pCreationMode.FIXED_5_GHZ, frequency)
        else -> null
    }

    fun plan(stationFrequency: Int?, preferred: P2pCreationRequest? = null,
             preferredChannel: Int = WifiP2pChannels.AUTO,
             bandRequests: Boolean = true,
             fiveGhz: Boolean = true): List<P2pCreationRequest> = buildList {
        WifiP2pChannels.frequencyMhz(preferredChannel)?.let {
            add(P2pCreationRequest(P2pCreationMode.PREFERRED_CHANNEL, it))
            return@buildList
        }
        WifiP2pChannels.band(preferredChannel)?.let {
            addAll(bandPlan(stationFrequency, it, bandRequests))
            return@buildList
        }
        val aligned24 = stationFrequency != null && stationFrequency in 2412..2462 &&
            (stationFrequency - 2412) % 5 == 0
        val aligned5 = stationFrequency in listOf(5180, 5200, 5220, 5240, 5745, 5765, 5785, 5805, 5825)
        val frequencies = mutableSetOf<Int>()
        fun channel(mode: P2pCreationMode, frequency: Int) {
            if (frequencies.add(frequency)) add(P2pCreationRequest(mode, frequency))
        }

        val stationOnFiveGhz = stationFrequency != null && stationFrequency in 5150..5895
        val remembered = preferred?.frequencyMHz?.let(::rememberedFrequency)
            ?.takeIf { fiveGhz || it.frequencyMHz!! !in 5150..5895 }
        val rememberedSwitches = stationOnFiveGhz && remembered != null &&
            remembered.frequencyMHz!! in 5150..5895 && remembered.frequencyMHz != stationFrequency

        if (preferred?.mode == P2pCreationMode.SYSTEM_DEFAULT && preferred.frequencyMHz == null &&
            !stationOnFiveGhz) add(preferred)
        else if (remembered != null && !rememberedSwitches) channel(remembered.mode, remembered.frequencyMHz!!)
        if (aligned24) channel(P2pCreationMode.ALIGNED_2_GHZ, requireNotNull(stationFrequency))
        if (aligned5) channel(P2pCreationMode.ALIGNED_5_GHZ, requireNotNull(stationFrequency))
        fun twoGhz() = listOf(2437, 2412, 2462).forEach { channel(P2pCreationMode.FIXED_2_GHZ, it) }
        fun fiveGhzChannels() = listOf(5180, 5745).filter { fiveGhz }.forEach { channel(P2pCreationMode.FIXED_5_GHZ, it) }

        if (aligned24 || stationOnFiveGhz) { twoGhz(); fiveGhzChannels() } else { fiveGhzChannels(); twoGhz() }
        if (rememberedSwitches) channel(remembered!!.mode, remembered.frequencyMHz!!)

        if (none { it.mode == P2pCreationMode.SYSTEM_DEFAULT }) add(P2pCreationRequest(P2pCreationMode.SYSTEM_DEFAULT))
    }

    private fun bandPlan(stationFrequency: Int?, band: WifiP2pBand, bandRequests: Boolean): List<P2pCreationRequest> {
        val five = band == WifiP2pBand.FIVE_GHZ
        val aligned = stationFrequency?.let(::rememberedFrequency)?.takeIf { band.contains(it.frequencyMHz) }
        val fixedMode = if (five) P2pCreationMode.FIXED_5_GHZ else P2pCreationMode.FIXED_2_GHZ
        val fixed = if (five) listOf(5180, 5745, 5220, 5785) else listOf(2437, 2412, 2462)
        return buildList {

            aligned?.let { add(P2pCreationRequest(if (five) P2pCreationMode.ALIGNED_5_GHZ else P2pCreationMode.ALIGNED_2_GHZ, it.frequencyMHz)) }
            if (bandRequests) add(P2pCreationRequest(if (five) P2pCreationMode.BAND_5_GHZ else P2pCreationMode.BAND_2_GHZ))
            fixed.filter { it != aligned?.frequencyMHz }.forEach { add(P2pCreationRequest(fixedMode, it)) }
        }
    }

    fun create(
        stationFrequency: Int?,
        beforeRetry: () -> Unit,
        preferred: P2pCreationRequest? = null,
        preferredChannel: Int = WifiP2pChannels.AUTO,
        bandRequests: Boolean = true,
        fiveGhz: Boolean = true,
        busyCause: (P2pCreateRejected) -> IOException? = { null },
        request: (P2pCreationRequest) -> Unit,
    ): P2pCreationRequest {
        val modes = plan(stationFrequency, preferred, preferredChannel, bandRequests, fiveGhz)
        var lastRejection: P2pCreateRejected? = null
        for ((index, mode) in modes.withIndex()) {
            var retriedBusy = false
            while (true) {
                try {
                    request(mode)
                    return mode
                } catch (failure: P2pConfigBuildCompatibilityFailure) {
                    if (preferredChannel != WifiP2pChannels.AUTO) {
                        throw P2pChannelUnavailableException(preferredChannel, failure.message.orEmpty(), failure)
                    }
                    if (mode.mode == P2pCreationMode.SYSTEM_DEFAULT) throw failure

                    beforeRetry()
                    val systemDefault = P2pCreationRequest(P2pCreationMode.SYSTEM_DEFAULT)
                    request(systemDefault)

                    return systemDefault
                } catch (failure: P2pCreateRejected) {
                    lastRejection = failure

                    if (failure.reason == WifiP2pManager.BUSY) busyCause(failure)?.let { throw it }
                    when {

                        failure.reason == WIFIP2P_REASON_NO_PERMISSION ||
                            failure.reason == WifiP2pManager.P2P_UNSUPPORTED -> throw failure
                        failure.reason == WifiP2pManager.BUSY && !retriedBusy -> {
                            retriedBusy = true
                            beforeRetry()
                        }

                        index < modes.lastIndex -> {
                            beforeRetry()
                            break
                        }
                        else -> if (preferredChannel != WifiP2pChannels.AUTO) {
                            throw P2pChannelUnavailableException(preferredChannel, failure.message.orEmpty(), failure)
                        } else throw failure
                    }
                }
            }
        }
        throw lastRejection ?: error("No Wi-Fi Direct creation mode attempted")
    }
}
