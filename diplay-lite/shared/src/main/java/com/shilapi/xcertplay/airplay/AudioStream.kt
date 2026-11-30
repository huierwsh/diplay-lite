package com.shilapi.xcertplay.airplay

import android.os.Process
import java.io.Closeable
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.TreeMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

enum class AudioCodecKind { AAC_LC, OPUS, LPCM }

data class AudioFormat(
    val codec: AudioCodecKind,
    val sampleRate: Int,
    val channels: Int,
    val payloadType: Int,
    val audioType: String = "media",
)

class AudioStream(
    private val key: ByteArray,
    private val streamType: Int = -1,
    private val onDiagnostic: (String) -> Unit = {},

    private val peerControlPort: Int = 0,
) : Closeable {
    interface Listener {
        fun onStarted(firstSample: Int) {}
        fun onRtp(rtp: ByteArray, sample: Int) {}
        fun onPacket(
            wire: ByteArray,
            rtp: ByteArray?,
            sample: Int?,
            error: Throwable?,
        ) {}
    }

    private val closed = AtomicBoolean(false)
    private val receivedPackets = AtomicInteger()
    private val decryptedPackets = AtomicInteger()
    private val authenticationFailures = AtomicInteger()
    private var dataSocket: DatagramSocket? = null
    private var controlSocket: DatagramSocket? = null
    private var dataThread: Thread? = null
    private var controlThread: Thread? = null
    private var started = false

    private val reorderLock = Any()
    private val held = TreeMap<Int, PendingFrame>()
    private var expectedSeq = -1
    private var gapSinceNanos = 0L
    private val requestSequence = AtomicInteger()
    @Volatile private var controlPeerAddress: InetAddress? = null

    private var requestsSent = 0
    private var requestsDisabled = false
    private var reqFirst = -1
    private var reqCount = 0
    private var reqSentNanos = 0L
    private var reqWindowNanos = 0L
    private var reqBudget = 0

    private val retrFilled = AtomicInteger()
    private val retrLate = AtomicInteger()
    private val retrDuplicate = AtomicInteger()
    private val retrDecryptFailures = AtomicInteger()
    private val retrReplies = AtomicInteger()
    private var retrHoldFlushes = 0

    fun listen(listener: Listener): Pair<Int, Int> {
        val data = bindAnyPort()

        if (data.receiveBufferSize < AUDIO_RECEIVE_BUFFER_BYTES) {
            runCatching { data.receiveBufferSize = AUDIO_RECEIVE_BUFFER_BYTES }
        }
        val control = bindControlPort()
        dataSocket = data
        controlSocket = control

        onDiagnostic(
            "Audio: ports type=$streamType dataPort=${data.localPort}(${familyOf(data)}) " +
                "controlPort=${control.localPort}(${familyOf(control)})",
        )
        if (peerControlPort > 0) {

            runCatching { data.soTimeout = RETRANSMIT_POLL_MS }
            onDiagnostic("Audio: retr armed type=$streamType peerControlPort=$peerControlPort")
        } else {

            onDiagnostic("Audio: retr off type=$streamType no peer controlPort")
        }

        dataThread = Thread({

            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            runData(data, listener)
        }, "airplay-audio-rx").apply {
            isDaemon = true
            start()
        }
        controlThread = Thread({ runControl(control) }, "airplay-rtcp-rx").apply {
            isDaemon = true
            start()
        }
        return data.localPort to control.localPort
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        dataSocket?.close()
        controlSocket?.close()
        dataThread?.interrupt()
        controlThread?.interrupt()
    }

    private fun runData(socket: DatagramSocket, listener: Listener) {
        val stats = StreamReceiveStats("audio type=$streamType", onDiagnostic)
        val buffer = ByteArray(DATAGRAM_BYTES)
        try {
            while (!closed.get()) {

                if (peerControlPort > 0) releaseExpiredHeld(listener)
                val packet = DatagramPacket(buffer, buffer.size)
                try {
                    stats.reading()
                    socket.receive(packet)
                } catch (_: Exception) {
                    if (closed.get()) return else continue
                }

                if (controlPeerAddress == null && packet.address != null) {
                    controlPeerAddress = packet.address
                }
                stats.received(packet.length, if (packet.length >= 12)
                    ((buffer[2].toInt() and 0xff) shl 8) or (buffer[3].toInt() and 0xff) else null)
                val wire = packet.data.copyOf(packet.length)
                val packetNumber = receivedPackets.incrementAndGet()
                if (wire.size < RTP_HEADER_LEN + TAIL_LEN) {
                    if (packetNumber == 1) {
                        android.util.Log.w(
                            TAG,
                            "audio stream type=$streamType short packet bytes=${wire.size}",
                        )
                    }
                    listener.onPacket(
                        wire,
                        null,
                        null,
                        IOException("audio packet shorter than RTP header plus tail"),
                    )
                    stats.processed()
                    continue
                }

                val sample = readU32Be(wire, 4)
                val rtp = try {
                    decryptWire(wire)
                } catch (error: Exception) {
                    val failureNumber = authenticationFailures.incrementAndGet()
                    if (failureNumber == 1) {
                        android.util.Log.w(
                            TAG,
                            "audio stream type=$streamType first decrypt failure " +
                                "wire=${wire.toHexString()}",
                            error,
                        )
                    }
                    listener.onPacket(wire, null, sample, error)
                    stats.processed()
                    continue
                }
                val decryptedNumber = decryptedPackets.incrementAndGet()
                if (decryptedNumber <= FIRST_PACKET_LOG_COUNT) {
                    android.util.Log.i(
                        TAG,
                        "audio stream type=$streamType packet=$decryptedNumber sample=$sample " +
                            "wireBytes=${wire.size} payloadBytes=${rtp.size - RTP_HEADER_LEN} " +
                            "payloadHead=" +
                            "${rtp.copyOfRange(RTP_HEADER_LEN, minOf(rtp.size, RTP_HEADER_LEN + 16)).toHexString()}",
                    )
                } else if (decryptedNumber % PACKET_LOG_INTERVAL == 0) {

                    val heldSize = synchronized(reorderLock) { held.size }
                    val health =
                        "audio stream type=$streamType decrypted=$decryptedNumber " +
                            "authFailures=${authenticationFailures.get()} retrReq=$requestsSent " +
                            "retrReply=${retrReplies.get()} retrFill=${retrFilled.get()} " +
                            "retrLate=${retrLate.get()} retrDup=${retrDuplicate.get()} " +
                            "retrFail=${retrDecryptFailures.get()} " +
                            "retrHoldFlush=$retrHoldFlushes heldSize=$heldSize"
                    android.util.Log.i(TAG, health)
                    onDiagnostic(health)
                }
                listener.onPacket(wire, rtp, sample, null)
                if (!started) {
                    started = true
                    listener.onStarted(sample)
                }
                if (peerControlPort > 0) {

                    acceptPacket(readU16Be(wire, 2), rtp, sample, listener)
                } else {
                    listener.onRtp(rtp, sample)
                }
                stats.processed()
            }
        } catch (error: Exception) {

            android.util.Log.w(
                TAG,
                "audio stream type=$streamType rx loop crashed: ${error.message}",
                error,
            )
            onDiagnostic("Audio: rx loop crashed type=$streamType ${error.javaClass.simpleName}: ${error.message}")
            runCatching { close() }
        } finally { stats.flush(ended = true) }
    }

    private fun runControl(socket: DatagramSocket) {
        val buffer = ByteArray(DATAGRAM_BYTES)
        val counts = HashMap<Int, Int>()
        val detailsLogged = HashMap<Int, Int>()
        var total = 0
        var lastSummarisedTotal = -1
        var nextSummaryNanos = System.nanoTime() + CONTROL_SUMMARY_INTERVAL_NANOS
        while (!closed.get()) {
            val packet = DatagramPacket(buffer, buffer.size)
            try {
                socket.receive(packet)
            } catch (_: Exception) {
                if (closed.get()) return
                continue
            }
            if (controlPeerAddress == null && packet.address != null) {
                controlPeerAddress = packet.address
            }
            val length = packet.length
            if (length < CONTROL_HEADER_LEN) {
                onDiagnostic("Audio: control rx type=$streamType short packet bytes=$length")
                continue
            }
            val headerByte = buffer[1].toInt() and 0xff
            val payloadType = headerByte and 0x7f
            val marker = (headerByte and 0x80) != 0
            val sequence = readU16Be(buffer, 2)
            total++
            if (total == 1) {
                onDiagnostic(
                    "Audio: control peer type=$streamType from=" +
                        "${packet.address?.hostAddress}:${packet.port}",
                )
            }

            val seen = (counts[payloadType] ?: 0) + 1
            counts[payloadType] = seen
            val detailed = detailsLogged[payloadType] ?: 0
            if (detailed < CONTROL_DETAIL_PACKETS) {
                detailsLogged[payloadType] = detailed + 1
                onDiagnostic(
                    "Audio: control rx type=$streamType pt=$payloadType marker=$marker " +
                        "len=$length seq=$sequence ${controlDetail(buffer, length, payloadType)}",
                )
            } else if (seen % CONTROL_LOG_INTERVAL == 0) {
                onDiagnostic(
                    "Audio: control rx type=$streamType pt=$payloadType n=$seen " +
                        "len=$length seq=$sequence ${controlDetail(buffer, length, payloadType)}",
                )
            }
            val now = System.nanoTime()
            if (now >= nextSummaryNanos) {
                nextSummaryNanos = now + CONTROL_SUMMARY_INTERVAL_NANOS
                if (total != lastSummarisedTotal) {
                    lastSummarisedTotal = total
                    onDiagnostic(
                        "Audio: control summary type=$streamType total=$total " +
                            counts.entries.sortedBy { it.key }
                                .joinToString(" ") { "pt${it.key}=${it.value}" },
                    )
                }
            }

            if (payloadType == CONTROL_PT_RETRANSMIT_REPLY) handleRetransmitReply(buffer, length)
        }
    }

    private fun controlDetail(buffer: ByteArray, length: Int, payloadType: Int): String =
        when (payloadType) {
            CONTROL_PT_RETRANSMIT_REQUEST -> {
                if (length >= CONTROL_HEADER_LEN + 4) {
                    val firstLost = readU16Be(buffer, CONTROL_HEADER_LEN)
                    val lostCount = readU16Be(buffer, CONTROL_HEADER_LEN + 2)
                    "firstLostSn=$firstLost lostCount=$lostCount"
                } else {
                    "truncated"
                }
            }
            CONTROL_PT_RETRANSMIT_REPLY -> {
                if (length >= CONTROL_HEADER_LEN + 4) {

                    val resentSn = readU16Be(buffer, CONTROL_HEADER_LEN + 2)
                    val resentPt = buffer[CONTROL_HEADER_LEN + 1].toInt() and 0x7f
                    "resentSn=$resentSn resentPt=$resentPt"
                } else {
                    "truncated"
                }
            }
            CONTROL_PT_TIME_SYNC -> {
                if (length >= CONTROL_HEADER_LEN + 12) {
                    "nextRtpTimestamp=" + readU32Be(buffer, CONTROL_HEADER_LEN + 8)
                } else {
                    "truncated"
                }
            }
            else -> "head=" + buffer.copyOf(minOf(length, 16)).toHexString()
        }

    private fun acceptPacket(seq: Int, rtp: ByteArray, sample: Int, listener: Listener) {
        var deliverNow: PendingFrame? = null
        var requestFirst = -1
        var requestCount = 0
        synchronized(reorderLock) {
            if (expectedSeq == -1) {
                expectedSeq = (seq + 1) and 0xffff
                deliverNow = PendingFrame(rtp, sample)
            } else {
                val distance = (seq - expectedSeq) and 0xffff
                when {
                    distance == 0 -> {

                        held.remove(seq)
                        deliverNow = PendingFrame(rtp, sample)
                        expectedSeq = (expectedSeq + 1) and 0xffff
                    }
                    distance < SEQ_HALF_RANGE -> {
                        if (held.isEmpty()) gapSinceNanos = System.nanoTime()
                        held[seq] = PendingFrame(rtp, sample)
                        if (held.size > MAX_HOLD_PACKETS) {

                            expectedSeq = held.firstKey()
                            gapSinceNanos = 0L
                        } else {
                            requestFirst = expectedSeq
                            requestCount = minOf(distance, REQUEST_MAX_LOST)
                        }
                    }
                    else -> retrDuplicate.incrementAndGet()
                }
            }
        }
        deliverNow?.let { listener.onRtp(it.rtp, it.sample) }
        drainHeld(listener)
        if (requestCount > 0) maybeSendRequest(requestFirst, requestCount)
    }

    private fun drainHeld(listener: Listener) {
        while (true) {
            val frame = synchronized(reorderLock) {
                val next = held[expectedSeq]
                if (next == null) {
                    if (held.isNotEmpty() && gapSinceNanos == 0L) gapSinceNanos = System.nanoTime()
                    return
                }
                held.remove(expectedSeq)
                expectedSeq = (expectedSeq + 1) and 0xffff
                next
            }
            listener.onRtp(frame.rtp, frame.sample)
        }
    }

    private fun releaseExpiredHeld(listener: Listener) {
        synchronized(reorderLock) {
            if (expectedSeq == -1 || held.isEmpty() || gapSinceNanos == 0L) return
            if (System.nanoTime() - gapSinceNanos < RETRANSMIT_HOLD_TIMEOUT_NANOS) return
            expectedSeq = held.firstKey()
            gapSinceNanos = 0L
            retrHoldFlushes++
        }
        drainHeld(listener)
    }

    private fun maybeSendRequest(firstSn: Int, lostCount: Int) {
        if (requestsDisabled) return
        val now = System.nanoTime()
        if (now >= reqWindowNanos + 1_000_000_000L) {
            reqWindowNanos = now
            reqBudget = RETRANSMIT_MAX_REQUESTS_PER_SECOND
        }
        if (reqBudget <= 0) return
        val sameRange = firstSn == reqFirst && lostCount == reqCount
        if (sameRange) {
            if (now - reqSentNanos < RETRANSMIT_RETRY_NANOS) return
        } else if (now - reqSentNanos < RETRANSMIT_MIN_REQUEST_INTERVAL_NANOS) {
            return
        }
        if (sendRetransmitRequest(firstSn, lostCount)) {
            reqSentNanos = now
            reqFirst = firstSn
            reqCount = lostCount
            reqBudget--
        }
    }

    private fun sendRetransmitRequest(firstSn: Int, lostCount: Int): Boolean {
        val socket = controlSocket
        val target = controlPeerAddress
        if (socket == null || target == null) return false
        val packet = ByteArray(CONTROL_HEADER_LEN + 4)
        packet[0] = 0x80.toByte()
        packet[1] = (0x80 or CONTROL_PT_RETRANSMIT_REQUEST).toByte()
        val seq = requestSequence.incrementAndGet() and 0xffff
        packet[2] = ((seq ushr 8) and 0xff).toByte()
        packet[3] = (seq and 0xff).toByte()
        packet[8] = ((firstSn ushr 8) and 0xff).toByte()
        packet[9] = (firstSn and 0xff).toByte()
        packet[10] = ((lostCount ushr 8) and 0xff).toByte()
        packet[11] = (lostCount and 0xff).toByte()
        requestsSent++
        return try {
            socket.send(DatagramPacket(packet, packet.size, target, peerControlPort))
            if (requestsSent <= FIRST_PACKET_LOG_COUNT || requestsSent % RETRANSMIT_LOG_INTERVAL == 0) {
                onDiagnostic(
                    "Audio: retr req type=$streamType n=$requestsSent firstSn=$firstSn " +
                        "lost=$lostCount to=${target.hostAddress}:$peerControlPort",
                )
            }
            true
        } catch (error: Exception) {

            onDiagnostic("Audio: retr req failed type=$streamType reason=${error.message} — retr req disabled")
            requestsDisabled = true
            false
        }
    }

    private fun handleRetransmitReply(buffer: ByteArray, length: Int) {
        if (length < CONTROL_HEADER_LEN + RTP_HEADER_LEN + TAIL_LEN) return
        val replies = retrReplies.incrementAndGet()
        if (replies == 1) {

            onDiagnostic(
                "Audio: retr reply first type=$streamType len=$length " +
                    "from=${controlPeerAddress?.hostAddress ?: "?"}",
            )
        }
        val wire = buffer.copyOfRange(CONTROL_HEADER_LEN, length)
        val rtp = try {
            decryptWire(wire)
        } catch (error: Exception) {
            val failures = retrDecryptFailures.incrementAndGet()
            if (failures == 1) {

                onDiagnostic(
                    "audio stream type=$streamType first retransmit decrypt failure " +
                        "len=$length ${error.javaClass.simpleName}: ${error.message}",
                )
                android.util.Log.w(
                    TAG,
                    "audio stream type=$streamType retransmit decrypt failure len=$length",
                    error,
                )
            }
            return
        }
        val seq = readU16Be(wire, 2)
        val sample = readU32Be(wire, 4)
        synchronized(reorderLock) {
            if (expectedSeq == -1) return
            if (((seq - expectedSeq) and 0xffff) >= SEQ_HALF_RANGE) {
                retrLate.incrementAndGet()
                return
            }
            if (held.containsKey(seq)) {
                retrDuplicate.incrementAndGet()
                return
            }
            held[seq] = PendingFrame(rtp, sample)
            retrFilled.incrementAndGet()
        }
    }

    private fun decryptWire(wire: ByteArray): ByteArray {
        val aad = wire.copyOfRange(4, RTP_HEADER_LEN)
        val sealedEnd = wire.size - NONCE_LEN
        val sealed = wire.copyOfRange(RTP_HEADER_LEN, sealedEnd)
        val nonce = ByteArray(12).also { wire.copyOfRange(sealedEnd, wire.size).copyInto(it, 4) }
        val payload = AirPlayCrypto.chachaOpen(key, nonce, sealed, aad)
        return wire.copyOf(RTP_HEADER_LEN) + payload
    }

    private class PendingFrame(val rtp: ByteArray, val sample: Int)

    private fun bindAnyPort(): DatagramSocket {
        val socket = DatagramSocket(null)
        socket.reuseAddress = true
        return try {
            socket.bind(InetSocketAddress(0))
            socket
        } catch (error: Exception) {
            onDiagnostic("audio 端口通配绑定失败，回退 IPv4: ${error.message}")
            runCatching { socket.close() }
            DatagramSocket(null).apply {
                reuseAddress = true
                bind(InetSocketAddress(InetAddress.getByName("0.0.0.0"), 0))
            }
        }
    }

    private fun bindControlPort(): DatagramSocket {
        val socket = DatagramSocket(null)
        socket.reuseAddress = true
        return try {
            socket.bind(InetSocketAddress(InetAddress.getByName("0.0.0.0"), 0))
            socket
        } catch (error: Exception) {
            onDiagnostic("audio 控制口 IPv4 绑定失败，回退 IPv6 通配: ${error.message}")
            runCatching { socket.close() }
            DatagramSocket(null).apply {
                reuseAddress = true
                bind(InetSocketAddress(InetAddress.getByName("::"), 0))
            }
        }
    }

    private fun familyOf(socket: DatagramSocket): String =
        if (socket.localAddress is java.net.Inet6Address) "IPv6" else "IPv4"

    private fun readU32Be(source: ByteArray, offset: Int): Int =
        ((source[offset].toInt() and 0xff) shl 24) or
            ((source[offset + 1].toInt() and 0xff) shl 16) or
            ((source[offset + 2].toInt() and 0xff) shl 8) or
            (source[offset + 3].toInt() and 0xff)

    private fun readU16Be(source: ByteArray, offset: Int): Int =
        ((source[offset].toInt() and 0xff) shl 8) or (source[offset + 1].toInt() and 0xff)

    private fun ByteArray.toHexString(): String =
        joinToString("") { byte -> "%02x".format(byte.toInt() and 0xff) }

    private companion object {
        const val TAG = "xcertplay-usb"
        const val DATAGRAM_BYTES = 4_096
        const val AUDIO_RECEIVE_BUFFER_BYTES = 512 * 1024
        const val RTP_HEADER_LEN = 12
        const val TAG_LEN = 16
        const val NONCE_LEN = 8
        const val TAIL_LEN = TAG_LEN + NONCE_LEN
        const val FIRST_PACKET_LOG_COUNT = 3
        const val PACKET_LOG_INTERVAL = 100

        const val CONTROL_HEADER_LEN = 8
        const val CONTROL_PT_TIME_SYNC = 84
        const val CONTROL_PT_RETRANSMIT_REQUEST = 85
        const val CONTROL_PT_RETRANSMIT_REPLY = 86
        const val CONTROL_DETAIL_PACKETS = 3
        const val CONTROL_LOG_INTERVAL = 100
        const val CONTROL_SUMMARY_INTERVAL_NANOS = 10_000_000_000L

        const val RETRANSMIT_POLL_MS = 40
        const val RETRANSMIT_HOLD_TIMEOUT_NANOS = 150_000_000L
        const val RETRANSMIT_RETRY_NANOS = 100_000_000L
        const val RETRANSMIT_MIN_REQUEST_INTERVAL_NANOS = 15_000_000L
        const val RETRANSMIT_MAX_REQUESTS_PER_SECOND = 30
        const val REQUEST_MAX_LOST = 24
        const val MAX_HOLD_PACKETS = 48
        const val SEQ_HALF_RANGE = 0x8000
        const val RETRANSMIT_LOG_INTERVAL = 25
    }
}

object AudioStreamCodec {
    fun fromFormatBits(bits: Long, payloadType: Int, audioType: String = "media"): AudioFormat {
        val isAacLc = (bits and (AAC_LC_44K_STEREO or AAC_LC_48K_STEREO)) != 0L
        val isOpus = (bits and OPUS_MONO) != 0L

        val pcm = PCM_FORMAT.entries.sortedByDescending { it.key }
            .firstOrNull { (it.key and bits) != 0L }?.value
        return when {
            isOpus -> AudioFormat(AudioCodecKind.OPUS, 48_000, 1, payloadType, audioType)
            isAacLc -> AudioFormat(
                AudioCodecKind.AAC_LC,
                if ((bits and AAC_LC_48K_STEREO) != 0L) 48_000 else 44_100,
                2,
                payloadType,
                audioType,
            )
            pcm != null -> AudioFormat(AudioCodecKind.LPCM, pcm.first, pcm.second, payloadType, audioType)
            else -> AudioFormat(AudioCodecKind.LPCM, 44_100, 2, payloadType, audioType)
        }
    }

    private const val AAC_LC_44K_STEREO = 0x400000L
    private const val AAC_LC_48K_STEREO = 0x800000L
    private const val OPUS_MONO = 0x10000000L or 0x20000000L or 0x40000000L

    private val PCM_FORMAT = mapOf(
        0x4L to (8_000 to 1),
        0x8L to (8_000 to 2),
        0x10L to (16_000 to 1),
        0x20L to (16_000 to 2),
        0x40L to (24_000 to 1),
        0x80L to (24_000 to 2),
        0x100L to (32_000 to 1),
        0x200L to (32_000 to 2),
        0x400L to (44_100 to 1),
        0x800L to (44_100 to 2),
        0x4000L to (48_000 to 1),
        0x8000L to (48_000 to 2),
    )
}
