package com.shilapi.xcertplay.media

import android.media.AudioFormat as AndroidAudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AudioEffect
import android.media.audiofx.NoiseSuppressor
import android.os.Build
import android.os.Process
import android.os.SystemClock
import android.util.Log
import com.shilapi.xcertplay.airplay.AudioCodecKind
import com.shilapi.xcertplay.airplay.MicrophoneConfig
import com.shilapi.xcertplay.airplay.MicrophoneCounters
import com.shilapi.xcertplay.airplay.MicrophonePacketizer
import com.shilapi.xcertplay.airplay.toHexString
import com.shilapi.xcertplay.diag.boundedTrace
import java.io.Closeable
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

internal class MicrophoneUplink(
    private val config: MicrophoneConfig,
    private val diagnostics: ((String) -> Unit)? = null,

    private val muteRestore: (() -> String)? = null,

    private val rootMicSource: RootMicSource? = null,

    private val keepAliveUplink: Boolean = false,

    private val micGainDb: () -> Int = { 0 },
) : Closeable {
    private val running = AtomicBoolean(false)
    private val firstPacketLogged = AtomicBoolean(false)

    private val txPackets = java.util.concurrent.atomic.AtomicLong(0)
    private var lastTxLogMs = 0L
    @Volatile private var recorder: AudioRecord? = null
    @Volatile private var socket: DatagramSocket? = null
    @Volatile private var opusEncoder: OpusFrameEncoder? = null
    private var echoCanceler: AcousticEchoCanceler? = null
    private var noiseSuppressor: NoiseSuppressor? = null
    private var thread: Thread? = null

    private var nativeRate = 0
    private var nativeChannels = 0

    private var nativeSource = 0

    @Volatile private var activeRecorder: AudioRecord? = null

    @Volatile private var prefillSink: ByteArray? = null

    @Volatile private var promotionAttempted = false
    @Volatile private var sawNonZeroAudio = false
    private val rescueInFlight = AtomicBoolean(false)
    @Volatile private var rescueCount = 0
    private var resamplePos = 0.0
    private var resampleTail = ShortArray(0)

    private val triedSources = LinkedHashSet<Int>()

    private val triedChannels = LinkedHashSet<String>()
    @Volatile private var healExhausted = false

    private var encodeFailureReports = 0

    @Volatile private var lastReadReturnMs = 0L
    @Volatile private var readCallCount = 0
    @Volatile private var totalReadBytes = 0L

    @Volatile private var firstPacketWatchdogReported = false

    @Volatile private var ring: FrameRing? = null
    private var pacerThread: Thread? = null

    @Volatile private var silencePaddedFrames = 0L

    @Volatile private var rootStream: RootMicStream? = null
    @Volatile private var rootActive = false
    private var rootThread: Thread? = null
    private val rootInFlight = AtomicBoolean(false)
    @Volatile private var rootAttempts = 0
    @Volatile private var rootNonZeroSeen = false

    @Volatile private var lastRootAttemptMs = 0L

    @Volatile private var prewarmedStream: RootMicStream? = null

    private val preheatStarted = AtomicBoolean(false)

    private val preheatInFlight = AtomicBoolean(false)

    @Volatile private var uplinkStartMs = 0L

    @Volatile private var firstReadReported = false

    @Volatile private var firstReadAtMs = 0L

    private fun fail(message: String): Boolean {
        Log.w(TAG, message)
        diagnostics?.invoke("Microphone uplink failed: $message")
        running.set(false)
        return false
    }

    fun start(): Boolean {
        if (!running.compareAndSet(false, true)) return true

        preheatRootSource()

        var encoderBackend = "pcm"
        val nextEncoder = if (config.codec == AudioCodecKind.OPUS) {
            OpusEncoderSupport.createEncoder(config.bitrate ?: 48_000, diagnostics).also { encoder ->
                encoderBackend = when (encoder) {
                    is NativeOpusEncoder -> "libopus"
                    is OpusEncoder -> "MediaCodec"
                    else -> "none"
                }
            }
        } else {
            null
        }
        if (config.codec == AudioCodecKind.OPUS && nextEncoder == null) {
            return fail(
                "Opus encoder is unavailable on this device; the phone negotiated " +
                    "an OPUS microphone uplink this build cannot encode " +
                    "(MediaCodec absent, libopus probe failed)",
            )
        }

        muteRestore?.let { restore ->
            try {
                diagnostics?.invoke("Microphone mute-bit check: ${restore()}")
            } catch (error: Throwable) {
                diagnostics?.invoke("Microphone mute-bit check failed: ${error.javaClass.simpleName}")
            }
        }
        val opened = openRecorder()
        val nextRecorder = opened?.recorder
        if (nextRecorder == null) {
            nextEncoder?.close()
            return fail("recorder failed to initialize (all source×rate×mask candidates failed)")
        }
        nativeRate = opened.rate
        nativeChannels = opened.channels
        nativeSource = opened.source
        resamplePos = 0.0
        resampleTail = ShortArray(0)

        synchronized(triedSources) { triedSources.add(opened.source) }

        synchronized(triedChannels) { triedChannels.clear() }
        healExhausted = false
        val chosenSource = opened.source

        val nextSocket = try {
            bindAnyPort()
        } catch (error: Exception) {
            Log.e(TAG, "microphone socket creation failed | ${error.boundedTrace()}")
            nextRecorder.release()
            nextEncoder?.close()
            return fail("socket creation failed: ${error.message}")
        }

        recorder = nextRecorder
        socket = nextSocket
        opusEncoder = nextEncoder
        return try {
            val effects = attachAudioEffects(nextRecorder)
            nextRecorder.startRecording()
            val captureStartMs = SystemClock.elapsedRealtime()
            lastReadReturnMs = captureStartMs

            uplinkStartMs = captureStartMs
            firstReadReported = false
            firstReadAtMs = 0L

            val audioRing = if (keepAliveUplink) FrameRing(config.frameBytes * RING_FRAMES) else null
            ring = audioRing
            silencePaddedFrames = 0
            rootStream = null
            rootActive = false
            rootInFlight.set(false)
            rootAttempts = 0
            rootNonZeroSeen = false
            if (audioRing != null) startPacer(nextSocket, audioRing)
            thread = Thread({

                try {
                    Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
                } catch (error: Throwable) {
                    Log.w(TAG, "microphone thread priority not raised: ${error.message}")
                }
                capture(nextRecorder, nextSocket)
            }, "carplay-mic").apply {
                isDaemon = true
                start()
            }

            startCaptureWatchdog(captureStartMs)
            Log.i(
                TAG,
                "microphone uplink started type=${config.audioType} codec=${config.codec} " +
                    "encoder=$encoderBackend source=$chosenSource rate=${config.sampleRate} " +
                    "channels=${config.channels} frameMs=${config.frameMillis} " +
                    "port=${config.port} native=(${nativeRate}Hz/${nativeChannels}ch) " +
                    "recState=${runCatching { nextRecorder.recordingState }.getOrDefault(-1)} " +
                    "session=${runCatching { nextRecorder.audioSessionId }.getOrDefault(-1)} $effects",
            )

            diagnostics?.invoke(
                "Microphone uplink started type=${config.audioType} codec=${config.codec} " +
                    "encoder=$encoderBackend source=$chosenSource rate=${config.sampleRate} " +
                    "channels=${config.channels} frameMs=${config.frameMillis} " +
                    "native=(${nativeRate}Hz/${nativeChannels}ch) $effects",
            )
            true
        } catch (error: Exception) {
            Log.e(TAG, "microphone recording failed | ${error.boundedTrace()}")
            fail("recording failed to start: ${error.message}")
            release()
            false
        }
    }

    private fun sourcesFor(audioType: String): List<Int> = when (audioType) {
        "telephony" -> listOf(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            MediaRecorder.AudioSource.MIC,
            MediaRecorder.AudioSource.VOICE_COMMUNICATION,
        )
        "speechrecognition" -> listOf(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            MediaRecorder.AudioSource.MIC,
        )
        else -> listOf(MediaRecorder.AudioSource.MIC)
    }

    private class OpenedRecorder(
        val recorder: AudioRecord,
        val source: Int,
        val rate: Int,
        val channels: Int,
    )

    private fun openRecorder(excludeSources: Set<Int> = emptySet()): OpenedRecorder? {
        val sources = sourcesFor(config.audioType).filter { it !in excludeSources }
        val requestedMask = if (config.channels >= 2) {
            AndroidAudioFormat.CHANNEL_IN_STEREO
        } else {
            AndroidAudioFormat.CHANNEL_IN_MONO
        }
        val rates = intArrayOf(config.sampleRate, 48_000, 16_000, 8_000).distinct().toIntArray()
        val masks = intArrayOf(requestedMask, AndroidAudioFormat.CHANNEL_IN_MONO, AndroidAudioFormat.CHANNEL_IN_STEREO).distinct().toIntArray()
        val attempts = StringBuilder()
        val winner = tryOpen(sources, rates, masks, attempts)
        if (winner != null) {
            if (attempts.isNotEmpty()) {
                diagnostics?.invoke(
                    "microphone fallback matrix winner source=${winner.source} rate=${winner.rate} " +
                        "channels=${winner.channels} (negotiated rate=${config.sampleRate} " +
                        "channels=${config.channels}) attempts:$attempts",
                )
            }
        } else {

            diagnostics?.invoke(
                "microphone fallback matrix exhausted (negotiated rate=${config.sampleRate} " +
                    "channels=${config.channels}) attempts:$attempts",
            )
        }
        return winner
    }

    private fun tryOpen(
        sources: List<Int>,
        rates: IntArray,
        masks: IntArray,
        attempts: StringBuilder,
    ): OpenedRecorder? {

        for (source in sources) {
            for (rate in rates) {
                for (mask in masks) {
                    val opened = openCandidate(source, rate, mask, attempts) ?: continue
                    return opened
                }
            }
        }
        return null
    }

    private fun openCandidate(
        source: Int,
        rate: Int,
        mask: Int,
        attempts: StringBuilder,
    ): OpenedRecorder? {
        val minBuffer = AudioRecord.getMinBufferSize(rate, mask, AndroidAudioFormat.ENCODING_PCM_16BIT)
        if (minBuffer <= 0) {
            attempts.append(" s$source/r$rate/minbuf<=0")
            return null
        }
        val bufferSize = maxOf(minBuffer * 2, config.frameBytes * 4)
        val candidate = try {
            AudioRecord(source, rate, mask, AndroidAudioFormat.ENCODING_PCM_16BIT, bufferSize)
        } catch (error: Throwable) {
            attempts.append(" s$source/r$rate/ex=${error.javaClass.simpleName}")
            return null
        }
        if (candidate.state != AudioRecord.STATE_INITIALIZED) {
            attempts.append(" s$source/r$rate/state${candidate.state}")
            runCatching { candidate.release() }
            return null
        }
        val channels = if (mask == AndroidAudioFormat.CHANNEL_IN_STEREO) 2 else 1
        return OpenedRecorder(candidate, source, rate, channels)
    }

    private class ProbeAudio(val peak: Int, val samples: ByteArray)

    private fun probeAudio(recorder: AudioRecord, rate: Int, channels: Int): ProbeAudio? {
        val peakOut = java.util.concurrent.atomic.AtomicInteger(-1)
        var captured = ByteArray(0)
        val worker = Thread({
            try {
                recorder.startRecording()
                val windowBytes = maxOf(rate * channels * 2 * PROBE_MILLIS / 1000, 1024)
                val buffer = ByteArray(windowBytes)
                val deadline = SystemClock.elapsedRealtime() + PROBE_MILLIS + PROBE_GRACE_MILLIS
                var peak = 0
                var keep = 0
                while (SystemClock.elapsedRealtime() < deadline) {
                    val count = recorder.read(buffer, 0, buffer.size)
                    if (count <= 0) continue
                    keep = count
                    peak = framePeak(buffer, count)
                    if (peak > 0) break
                }
                if (peak > 0 && keep > 0) captured = buffer.copyOf(keep)
                peakOut.set(peak)
            } catch (error: Throwable) {
                Log.w(TAG, "microphone probe failed: ${error.javaClass.simpleName}")
                peakOut.set(0)
            }
        }, "carplay-mic-probe").apply {
            isDaemon = true
            start()
        }
        worker.join(PROBE_MILLIS + PROBE_GRACE_MILLIS + 300L)
        if (worker.isAlive) {

            runCatching { recorder.stop() }
            worker.join(400L)
            return null
        }
        val peak = peakOut.get()
        if (peak > 0) return ProbeAudio(peak, captured)
        runCatching { recorder.stop() }
        return ProbeAudio(peak, ByteArray(0))
    }

    private fun attachAudioEffects(recorder: AudioRecord): String {

        if (!config.aecEnabled) {
            releaseEffects()
            return "effects=off"
        }
        val session = recorder.audioSessionId
        if (session <= 0) return "audioEffect=session-unavailable"

        releaseEffects()
        val aec = enableEffect("AEC", AcousticEchoCanceler.isAvailable()) {
            AcousticEchoCanceler.create(session)
        }
        val ns = enableEffect("NS", NoiseSuppressor.isAvailable()) {
            NoiseSuppressor.create(session)
        }
        echoCanceler = aec
        noiseSuppressor = ns
        return "audioEffect=aec:${if (aec != null) "on" else "off"} " +
            "ns:${if (ns != null) "on" else "off"} sessionId=$session"
    }

    private fun releaseEffects() {
        echoCanceler?.let { effect ->
            try {
                effect.release()
            } catch (error: Throwable) {
                Log.w(TAG, "microphone AEC release failed", error)
            }
        }
        noiseSuppressor?.let { effect ->
            try {
                effect.release()
            } catch (error: Throwable) {
                Log.w(TAG, "microphone NS release failed", error)
            }
        }
        echoCanceler = null
        noiseSuppressor = null
    }

    private fun <T : AudioEffect> enableEffect(
        name: String,
        available: Boolean,
        create: () -> T?,
    ): T? {
        if (!available) {
            diagnostics?.invoke("Microphone $name unavailable on this device")
            return null
        }
        return try {
            create()?.also { effect ->
                effect.enabled = true
                if (!effect.enabled) {
                    diagnostics?.invoke("Microphone $name created but refused to enable")
                }
            }
        } catch (error: Throwable) {
            Log.w(TAG, "microphone $name attach failed", error)
            null
        }
    }

    private fun bindAnyPort(): DatagramSocket {
        config.bindAddress?.let { bind ->
            try {
                val socket = DatagramSocket(null)
                socket.reuseAddress = true
                socket.bind(InetSocketAddress(bind, 0))
                diagnostics?.invoke("microphone socket bound to ${bind.hostAddress}")
                return socket
            } catch (error: Exception) {
                diagnostics?.invoke(
                    "microphone 绑定会话地址 ${bind.hostAddress} 失败，回落通配: ${error.message}",
                )
            }
        }
        val socket = DatagramSocket(null)
        socket.reuseAddress = true
        return try {
            socket.bind(InetSocketAddress(InetAddress.getByName("::"), 0))
            socket
        } catch (error: Exception) {
            diagnostics?.invoke("microphone 端口 IPv6 通配绑定失败，回退 IPv4: ${error.message}")
            runCatching { socket.close() }
            DatagramSocket(null).apply {
                reuseAddress = true
                bind(InetSocketAddress(InetAddress.getByName("0.0.0.0"), 0))
            }
        }
    }

    private fun startCaptureWatchdog(sessionStartMs: Long) {
        val watchdog = Thread({
            var blockStartMs = 0L
            var blockReported = false
            while (running.get()) {
                try {
                    Thread.sleep(WATCHDOG_POLL_MILLIS)
                } catch (_: InterruptedException) {
                    return@Thread
                }
                val current = recorder ?: continue
                val now = SystemClock.elapsedRealtime()
                val calls = readCallCount
                val bytes = totalReadBytes
                val lastReturn = lastReadReturnMs
                val recState = runCatching { current.recordingState }.getOrDefault(-1)

                if (!firstPacketLogged.get() && !firstPacketWatchdogReported &&
                    now - sessionStartMs >= FIRST_PACKET_WATCHDOG_MS
                ) {
                    firstPacketWatchdogReported = true
                    diagnostics?.invoke(
                        "Microphone firstPacketWatchdog: no packet in ${now - sessionStartMs}ms " +
                            "threadAlive=${thread?.isAlive} recorderState=${current.state} " +
                            "recordingState=$recState readCalls=$calls readBytes=$bytes " +
                            "lastReadMsAgo=${if (lastReturn > 0) now - lastReturn else -1} " +
                            "native=${nativeRate}Hz/${nativeChannels}ch type=${config.audioType}",
                    )
                }

                if (lastReturn > 0 && now - lastReturn > READ_BLOCKED_MILLIS) {
                    if (!blockReported) {
                        blockReported = true
                        blockStartMs = lastReturn
                        diagnostics?.invoke(
                            "Microphone read blocked: no return in ${now - lastReturn}ms " +
                                "readCalls=$calls readBytes=$bytes recordingState=$recState",
                        )
                    }
                } else if (blockReported) {
                    blockReported = false
                    diagnostics?.invoke(
                        "Microphone read unblocked after ${now - blockStartMs}ms " +
                            "(readCalls=$calls readBytes=$bytes)",
                    )
                }

                if (!sawNonZeroAudio && !promotionAttempted && rescueCount < MAX_RESCUE_ATTEMPTS &&
                    lastReturn > 0 && now - lastReturn >= RESCUE_BLOCK_MILLIS
                ) {
                    rescueBlockedRead(current, now - lastReturn)
                }

                if (!sawNonZeroAudio) {
                    val blockedLong = lastReturn > 0 && now - lastReturn >= ROOT_FALLBACK_BLOCK_MILLIS
                    val tooLongNoAudio = now - sessionStartMs >= ROOT_FALLBACK_FORCE_MILLIS
                    if (blockedLong || tooLongNoAudio) maybeStartRootFallback()
                }
            }
        }, "carplay-mic-watchdog")
        watchdog.isDaemon = true
        watchdog.start()
    }

    private fun rescueBlockedRead(old: AudioRecord, blockedMs: Long) {
        if (!rescueInFlight.compareAndSet(false, true)) return
        promotionAttempted = true
        rescueCount++
        diagnostics?.invoke(
            "Microphone rescue #$rescueCount: read 未返回 ${blockedMs}ms " +
                "native=${nativeRate}Hz/${nativeChannels}ch → 试换声道/换率重开",
        )
        Thread({
            try {
                if (!promoteChannels(old) && running.get()) {

                    rotateSilentRecorder(old)
                }
            } catch (error: Throwable) {
                Log.e(TAG, "microphone rescue failed | ${error.boundedTrace()}")
                diagnostics?.invoke(
                    "Microphone rescue failed: ${error.javaClass.simpleName}: ${error.message}",
                )
            } finally {
                rescueInFlight.set(false)
            }
        }, "carplay-mic-rescue").apply {
            isDaemon = true
            start()
        }
    }

    private fun capture(initialRecorder: AudioRecord, socket: DatagramSocket) {
        val frame = ByteArray(config.frameBytes)

        val conversionFactor = maxOf(
            1,
            (nativeRate.toLong() * nativeChannels / (config.sampleRate.toLong() * config.channels)).toInt(),
        )
        val readBuffer = ByteArray(maxOf(frame.size, MIN_READ_BYTES) * conversionFactor)

        val counters = MicrophoneCounters(ssrc = 0)
        var filled = 0

        var windowPeak = 0
        var windowBytes = 0
        var lastLevelLog = 0L

        var gainWindowStartMs = 0L
        var gainWindowPrePeak = 0
        var gainWindowPostPeak = 0

        var zeroPeakSeconds = 0

        var zeroReadStreak = 0
        try {

            activeRecorder = initialRecorder
            prefillSink = null
            promotionAttempted = false
            sawNonZeroAudio = false
            rescueCount = 0
            while (running.get()) {
                val currentRecorder = activeRecorder ?: break

                val pending = prefillSink
                if (pending != null) prefillSink = null
                val count = if (pending != null) {

                    val carry = minOf(pending.size, readBuffer.size)
                    pending.copyInto(readBuffer, 0, 0, carry)
                    carry
                } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    currentRecorder.read(readBuffer, 0, readBuffer.size, AudioRecord.READ_BLOCKING)
                } else {
                    currentRecorder.read(readBuffer, 0, readBuffer.size)
                }

                lastReadReturnMs = SystemClock.elapsedRealtime()
                readCallCount++
                if (count > 0) totalReadBytes += count

                if (!firstReadReported && count > 0) {
                    firstReadReported = true
                    firstReadAtMs = SystemClock.elapsedRealtime()
                    val sinceUplink = if (uplinkStartMs > 0) {
                        firstReadAtMs - uplinkStartMs
                    } else {
                        -1L
                    }
                    val firstPeak = framePeak(readBuffer, count)

                    val verdict = when {
                        firstPeak > 0 -> "真采集（ADC 已工作，有底噪）"
                        sinceUplink in 0 until FIRST_READ_SILENCE_MS ->
                            "静音填充（mSilenceBuffer 立刻返回，等于没采）"
                        else ->
                            "首块全零（仅 1 块 ${count}B 不足以代表整段；" +
                                "看 keepalive 的 readCalls 是否继续增长，不增长=β 形态）"
                    }
                    diagnostics?.invoke(
                        "Microphone FIRST read sinceUplink=${sinceUplink}ms bytes=$count " +
                            "peak=$firstPeak native=${nativeRate}Hz/${nativeChannels}ch ⇒ $verdict",
                    )
                }
                if (count < 0) {

                    if (activeRecorder !== currentRecorder) {
                        diagnostics?.invoke(
                            "Microphone capture switched recorder after read error code=$count " +
                                "(old instance retired by rescue)",
                        )
                        continue
                    }
                    if (running.get()) Log.e(TAG, "microphone read failed code=$count")
                    return
                }
                if (count == 0) {

                    if (!healExhausted && ++zeroReadStreak >= ZERO_READ_HEAL_THRESHOLD) {
                        zeroReadStreak = 0
                        diagnostics?.invoke(
                            "Microphone zero-read streak: AudioRecord.read returns 0 x" +
                                "$ZERO_READ_HEAL_THRESHOLD; rotating source",
                        )
                        rotateSilentRecorder(currentRecorder)
                    }
                    continue
                }
                zeroReadStreak = 0
                val data: ByteArray
                val size: Int
                if (nativeRate == config.sampleRate && nativeChannels == config.channels) {
                    data = readBuffer
                    size = count
                } else {
                    data = convertChunk(readBuffer, count)
                    size = data.size
                    if (size == 0) continue
                }

                val sinkRing = ring
                if (sinkRing != null) {

                    if (!rootActive) sinkRing.write(data, size)
                    if (!rootActive) {
                        windowPeak = maxOf(windowPeak, framePeak(data, size))
                        windowBytes += size
                    }
                } else {
                    var offset = 0
                    while (offset < size && running.get()) {
                        val copied = minOf(frame.size - filled, size - offset)
                        data.copyInto(frame, filled, offset, offset + copied)
                        filled += copied
                        offset += copied
                        if (filled == frame.size) {
                            windowPeak = maxOf(windowPeak, framePeak(frame))
                            windowBytes += frame.size
                            sendFrame(socket, counters, frame)
                            filled = 0
                        }
                    }
                }

                val nowMs = System.currentTimeMillis()
                if (nowMs - lastLevelLog >= 1000) {
                    lastLevelLog = nowMs
                    val frames = (windowBytes / frame.size).coerceAtLeast(if (windowBytes > 0) 1 else 0)

                    diagnostics?.invoke(
                        "Microphone level window frames=$frames peak=$windowPeak " +
                            "pad=$silencePaddedFrames root=${if (rootActive) "on" else "off"}",
                    )

                    gainWindowPrePeak = maxOf(gainWindowPrePeak, windowPeak)
                    gainWindowPostPeak = maxOf(gainWindowPostPeak, gainPeakAfter(windowPeak))
                    if (gainWindowStartMs == 0L) gainWindowStartMs = nowMs
                    if (nowMs - gainWindowStartMs >= 5_000) {
                        diagnostics?.invoke(
                            "Microphone gain window mic_gain_db=${micGainDb()} " +
                                "prePeak=$gainWindowPrePeak postPeak=$gainWindowPostPeak " +
                                "spanMs=${nowMs - gainWindowStartMs}",
                        )
                        gainWindowStartMs = nowMs
                        gainWindowPrePeak = 0
                        gainWindowPostPeak = 0
                    }

                    zeroPeakSeconds = if (windowBytes > 0 && windowPeak == 0) {
                        zeroPeakSeconds + 1
                    } else {
                        0
                    }

                    if (windowPeak > 0) sawNonZeroAudio = true
                    if (zeroPeakSeconds >= ZERO_PEAK_PROMOTE_SECONDS && !promotionAttempted) {
                        promotionAttempted = true

                        promoteChannels(currentRecorder)
                    }
                    if (zeroPeakSeconds >= SILENT_HEAL_SECONDS && !healExhausted) {
                        zeroPeakSeconds = 0
                        rotateSilentRecorder(currentRecorder)

                    }

                    maybeStartRootFallback()
                    windowPeak = 0
                    windowBytes = 0
                }
            }
        } catch (error: Exception) {
            if (running.get()) {
                Log.e(TAG, "microphone capture failed | ${error.boundedTrace()}")

                diagnostics?.invoke(
                    "Microphone capture failed: ${error.javaClass.simpleName}: ${error.message}",
                )
            }
        } finally {
            running.set(false)
            release()
        }
    }

    private class FrameRing(private val capacity: Int) {
        private val buf = ByteArray(capacity)
        private var head = 0
        private var size = 0

        fun write(src: ByteArray, length: Int) {
            if (length <= 0) return
            synchronized(this) {
                if (length >= capacity) {
                    src.copyInto(buf, 0, length - capacity, length)
                    head = 0
                    size = capacity
                    return
                }
                val over = size + length - capacity
                if (over > 0) {
                    head = (head + over) % capacity
                    size -= over
                }
                val tail = (head + size) % capacity
                val firstPart = minOf(length, capacity - tail)
                src.copyInto(buf, tail, 0, firstPart)
                if (firstPart < length) src.copyInto(buf, 0, firstPart, length)
                size += length
            }
        }

        fun read(dst: ByteArray, length: Int): Int {
            synchronized(this) {
                val got = minOf(size, length)
                if (got <= 0) return 0
                val firstPart = minOf(got, capacity - head)
                buf.copyInto(dst, 0, head, head + firstPart)
                if (firstPart < got) buf.copyInto(dst, firstPart, 0, got - firstPart)
                head = (head + got) % capacity
                size -= got
                return got
            }
        }

        fun clear() {
            synchronized(this) {
                head = 0
                size = 0
            }
        }
    }

    private fun startPacer(socket: DatagramSocket, ring: FrameRing) {
        val frame = ByteArray(config.frameBytes)

        val counters = MicrophoneCounters(ssrc = 0)
        val periodNs = maxOf(config.frameMillis, 10) * 1_000_000L
        val pacer = Thread({
            try {
                Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            } catch (_: Throwable) {

            }
            var next = System.nanoTime()
            var silentStreak = 0
            var pacerSendFailures = 0
            while (running.get()) {
                next += periodNs
                val got = ring.read(frame, frame.size)
                if (got < frame.size) {
                    java.util.Arrays.fill(frame, got, frame.size, 0)
                    silencePaddedFrames++
                    silentStreak++

                    if (silentStreak == 1 || silentStreak % 100 == 0) {

                        val betaNote = if (firstReadAtMs > 0 && readCallCount <= 1) {
                            " ⇒ β 形态：首块后 " +
                                "${SystemClock.elapsedRealtime() - firstReadAtMs}ms 无新数据（read 永久阻塞）"
                        } else {
                            ""
                        }
                        diagnostics?.invoke(
                            "Microphone keepalive: 无采集数据，发静音帧保活 " +
                                "(streak=$silentStreak padded=$silencePaddedFrames " +
                                "readCalls=$readCallCount readBytes=$totalReadBytes " +
                                "root=${if (rootActive) "on" else "off"} " +
                                "native=${nativeRate}Hz/${nativeChannels}ch)$betaNote",
                        )
                    }
                } else {
                    silentStreak = 0
                }

                try {
                    sendFrame(socket, counters, frame)
                } catch (error: Throwable) {
                    if (!running.get()) break
                    if (pacerSendFailures < MAX_PACER_SEND_FAILURES) {
                        pacerSendFailures++
                        diagnostics?.invoke(
                            "Microphone keepalive send failed #$pacerSendFailures: " +
                                "${error.javaClass.simpleName}: ${error.message}（保活继续）",
                        )
                    }
                }
                val sleepMs = (next - System.nanoTime()) / 1_000_000L
                if (sleepMs > 0) {
                    try {
                        Thread.sleep(sleepMs)
                    } catch (_: InterruptedException) {
                        break
                    }
                } else if (sleepMs < -100L) {

                    next = System.nanoTime()
                }
            }
        }, "carplay-mic-pacer")
        pacer.isDaemon = true
        pacer.start()
        pacerThread = pacer
    }

    private fun preheatRootSource() {
        val source = rootMicSource ?: return
        if (!keepAliveUplink) return
        if (sawNonZeroAudio) return
        if (!preheatStarted.compareAndSet(false, true)) return
        preheatInFlight.set(true)
        diagnostics?.invoke(
            "Microphone root preheat: 上行已建立即预热（su 授权 + 二进制部署），" +
                "不再等 fallback 触发（vc199 实测那时只剩 419ms）",
        )
        Thread({
            val startedMs = SystemClock.elapsedRealtime()
            try {
                if (!source.isAvailable()) {
                    diagnostics?.invoke(
                        "Microphone root preheat: su 不可用或二进制缺失，" +
                            "本会话不再尝试直采（${SystemClock.elapsedRealtime() - startedMs}ms）",
                    )
                    return@Thread
                }
                diagnostics?.invoke(
                    "Microphone root preheat: 授权+部署就绪 ${SystemClock.elapsedRealtime() - startedMs}ms",
                )

                if (!running.get() || sawNonZeroAudio || rootStream != null) return@Thread
                val openedMs = SystemClock.elapsedRealtime()
                val stream = source.open()
                if (stream == null) {
                    diagnostics?.invoke(
                        "Microphone root preheat: 预开直采失败（节点全 EBUSY/无权限，" +
                            "${SystemClock.elapsedRealtime() - openedMs}ms），fallback 时再试",
                    )
                    return@Thread
                }

                synchronized(this) {
                    if (!running.get() || sawNonZeroAudio) {
                        runCatching { stream.close() }
                        return@Thread
                    }
                    prewarmedStream = stream
                }
                diagnostics?.invoke(
                    "Microphone root preheat: 预开就绪 node=${stream.node} " +
                        "${stream.rate}Hz/${stream.channels}ch " +
                        "（授权+部署+预开共 ${SystemClock.elapsedRealtime() - startedMs}ms），等 fallback 接管",
                )
            } catch (error: Throwable) {
                diagnostics?.invoke(
                    "Microphone root preheat error: ${error.javaClass.simpleName}: ${error.message}",
                )
            } finally {

                preheatInFlight.set(false)
            }
        }, "carplay-mic-preheat").apply {
            isDaemon = true
            start()
        }
    }

    private fun maybeStartRootFallback() {

        if (!keepAliveUplink) return
        val source = rootMicSource ?: return
        if (rootActive || rootInFlight.get()) return
        if (rootAttempts >= MAX_ROOT_ATTEMPTS) return
        if (sawNonZeroAudio) return
        if (!running.get()) return

        val nowMs = SystemClock.elapsedRealtime()
        if (lastRootAttemptMs > 0 && nowMs - lastRootAttemptMs < ROOT_RETRY_INTERVAL_MILLIS) return
        lastRootAttemptMs = nowMs
        rootAttempts++
        if (!rootInFlight.compareAndSet(false, true)) return
        diagnostics?.invoke(
            "Microphone root fallback #$rootAttempts: AudioRecord 持续全零/无返回 " +
                "(native=${nativeRate}Hz/${nativeChannels}ch readCalls=$readCallCount " +
                "readBytes=$totalReadBytes) → 试 ALSA 直采绕过 AudioFlinger",
        )
        Thread({

            if (prewarmedStream == null && preheatInFlight.get()) {
                val waitStart = SystemClock.elapsedRealtime()
                while (
                    prewarmedStream == null && preheatInFlight.get() && running.get() &&
                    SystemClock.elapsedRealtime() - waitStart < PREHEAT_WAIT_MILLIS
                ) {
                    try {
                        Thread.sleep(50L)
                    } catch (_: InterruptedException) {
                        break
                    }
                }
                diagnostics?.invoke(
                    "Microphone root fallback: 等预热 ${SystemClock.elapsedRealtime() - waitStart}ms " +
                        (if (prewarmedStream != null) "命中，直接接管" else "未命中，转为现场开"),
                )
            }

            val prewarmed = prewarmedStream
            prewarmedStream = null
            var stream: RootMicStream? = prewarmed
            if (prewarmed != null) {
                diagnostics?.invoke(
                    "Microphone root fallback: 接管预热流 node=${prewarmed.node} " +
                        "${prewarmed.rate}Hz/${prewarmed.channels}ch（已省掉 su 探测+部署+试开）",
                )
            }
            try {
                if (stream == null) {
                    if (!source.isAvailable()) {
                        diagnostics?.invoke("Microphone root fallback skipped: su 不可用或直采二进制缺失")
                        return@Thread
                    }
                    stream = source.open()
                }
                if (stream == null) {
                    diagnostics?.invoke(
                        "Microphone root fallback failed: 直采节点全打不开" +
                            "（EBUSY/无权限，详见 root 诊断行）",
                    )
                    return@Thread
                }
                if (!running.get()) {
                    stream.close()
                    return@Thread
                }
                rootStream = stream
                rootActive = true
                diagnostics?.invoke(
                    "Microphone root fallback active: node=${stream.node} " +
                        "${stream.rate}Hz/${stream.channels}ch → 已接管上行音频",
                )
                pumpRootStream(stream)
            } catch (error: Throwable) {
                diagnostics?.invoke(
                    "Microphone root fallback error: ${error.javaClass.simpleName}: ${error.message}",
                )
            } finally {
                rootActive = false
                rootStream = null
                runCatching { stream?.close() }
                if (running.get() && !rootNonZeroSeen && rootAttempts < MAX_ROOT_ATTEMPTS) {
                    diagnostics?.invoke(
                        "Microphone root capture 无产出，将在下一窗口重试 " +
                            "($rootAttempts/$MAX_ROOT_ATTEMPTS)",
                    )
                }
                rootInFlight.set(false)
            }
        }, "carplay-mic-root").apply {
            isDaemon = true
            start()
        }
    }

    private fun pumpRootStream(stream: RootMicStream) {

        val buf = ByteArray(maxOf(stream.rate * stream.channels * 2 / 20, 4_096))
        val sameRate = stream.rate == config.sampleRate
        val sameChannels = stream.channels == config.channels
        var windowPeak = 0
        var windowBytes = 0
        var lastLog = System.currentTimeMillis()

        var silentWindows = 0
        while (running.get()) {
            val n = try {
                stream.input.read(buf, 0, buf.size)
            } catch (_: Exception) {
                -1
            }
            if (n < 0) break
            if (n == 0) continue
            val out: ByteArray
            val size: Int
            if (sameRate && sameChannels) {
                out = buf
                size = n
            } else {
                out = convertChunkFrom(buf, n, stream.rate, stream.channels)
                size = out.size
            }
            if (size <= 0) continue
            ring?.write(out, size)
            val peak = framePeak(out, size)
            if (peak > 0) {
                if (!rootNonZeroSeen) {
                    rootNonZeroSeen = true
                    diagnostics?.invoke(
                        "Microphone root capture FIRST NON-ZERO peak=$peak node=${stream.node} " +
                            "⇒ 车机侧确实有真实音频，直采已拿到",
                    )
                }
            }
            windowPeak = maxOf(windowPeak, peak)
            windowBytes += size
            val now = System.currentTimeMillis()
            if (now - lastLog >= 1000) {
                lastLog = now
                diagnostics?.invoke(
                    "Microphone root capture window bytes=$windowBytes peak=$windowPeak " +
                        "node=${stream.node}",
                )
                silentWindows = if (windowPeak == 0) silentWindows + 1 else 0
                windowPeak = 0
                windowBytes = 0
                if (silentWindows >= ROOT_SILENT_WINDOWS) {
                    diagnostics?.invoke(
                        "Microphone root capture 连续 ${silentWindows}s 全零，结束本轮 " +
                            "（node=${stream.node}）",
                    )
                    break
                }
            }
        }
        diagnostics?.invoke(
            "Microphone root capture ended: node=${stream.node} nonzero=$rootNonZeroSeen",
        )
    }

    private fun convertChunkFrom(
        src: ByteArray,
        count: Int,
        srcRate: Int,
        srcChannels: Int,
    ): ByteArray {
        val frames = count / (2 * srcChannels)
        if (frames <= 0) return EMPTY_BYTES
        val mono = ShortArray(frames)
        var idx = 0
        for (f in 0 until frames) {
            val l = leShort(src, idx)
            mono[f] = if (srcChannels >= 2) ((l + leShort(src, idx + 2)) / 2).toShort() else l
            idx += 2 * srcChannels
        }
        val monoOut: ShortArray = if (srcRate == config.sampleRate) {
            mono
        } else {
            val step = srcRate.toDouble() / config.sampleRate
            if (step <= 0.0) mono else {
                val outSize = ((mono.size - 1) / step).toInt().coerceAtLeast(0)
                val tmp = ShortArray(outSize)
                var p = 0.0
                var i = 0
                while (i < outSize) {
                    val i0 = p.toInt()
                    if (i0 + 1 >= mono.size) break
                    val frac = p - i0
                    tmp[i] = (mono[i0] * (1.0 - frac) + mono[i0 + 1] * frac).roundToInt().toShort()
                    p += step
                    i++
                }
                tmp
            }
        }
        val out = ByteArray(monoOut.size * config.channels * 2)
        var o = 0
        for (s in monoOut) {
            repeat(config.channels) {
                putLeShort(out, o, s)
                o += 2
            }
        }
        return out
    }

    @Synchronized
    private fun rotateSilentRecorder(old: AudioRecord): AudioRecord? {
        if (!running.get()) return null
        val exclude = synchronized(triedSources) { triedSources.toSet() }
        val opened = openRecorder(excludeSources = exclude)
        if (opened == null) {
            healExhausted = true
            diagnostics?.invoke(
                "Microphone silent-source heal exhausted (all sources peak==0): capture path " +
                    "digitally muted below AudioFlinger — suspect QG DSP arbitration " +
                    "(com.qinggan.audiopolicy setMicMute). qg probe: ${probeQgDsp()}",
            )
            return null
        }
        synchronized(triedSources) { triedSources.add(opened.source) }

        val effects = attachAudioEffects(opened.recorder)
        try {
            opened.recorder.startRecording()
        } catch (error: Exception) {
            Log.e(TAG, "microphone heal restart failed | ${error.boundedTrace()}")

            releaseEffects()
            try {
                opened.recorder.release()
            } catch (_: Throwable) {
            }
            val restoredEffects = attachAudioEffects(old)
            diagnostics?.invoke(
                "Microphone silent-source heal: rotated source=${opened.source} failed to start: " +
                    "${error.message} — rolled back, previous source keeps running " +
                    "(effects re-attached: $restoredEffects)",
            )
            return null
        }
        try {
            old.stop()
        } catch (_: Exception) {
        }
        try {
            old.release()
        } catch (_: Exception) {
        }
        recorder = opened.recorder
        activeRecorder = opened.recorder
        nativeRate = opened.rate
        nativeChannels = opened.channels
        nativeSource = opened.source
        resamplePos = 0.0
        resampleTail = ShortArray(0)
        diagnostics?.invoke(
            "Microphone silent-source heal: rotated to source=${opened.source} " +
                "rate=${opened.rate} channels=${opened.channels} $effects",
        )
        return opened.recorder
    }

    @Synchronized
    private fun promoteChannels(old: AudioRecord): Boolean {
        if (!running.get()) return false
        val source = nativeSource
        val oldRate = nativeRate
        val oldChannels = nativeChannels
        val currentMask =
            if (oldChannels >= 2) AndroidAudioFormat.CHANNEL_IN_STEREO
            else AndroidAudioFormat.CHANNEL_IN_MONO
        val alternateMask =
            if (currentMask == AndroidAudioFormat.CHANNEL_IN_MONO) AndroidAudioFormat.CHANNEL_IN_STEREO
            else AndroidAudioFormat.CHANNEL_IN_MONO

        val candidates = (
            if (oldChannels < 2) {
                listOf(
                    16_000 to AndroidAudioFormat.CHANNEL_IN_STEREO,
                    oldRate to AndroidAudioFormat.CHANNEL_IN_STEREO,
                    48_000 to AndroidAudioFormat.CHANNEL_IN_STEREO,
                )
            } else {
                listOf(
                    16_000 to AndroidAudioFormat.CHANNEL_IN_MONO,
                    oldRate to AndroidAudioFormat.CHANNEL_IN_MONO,
                )
            }
            ).distinct()
        val attempts = StringBuilder()
        for ((rate, mask) in candidates) {
            if (rate <= 0) continue
            if (rate == oldRate && mask == currentMask) continue
            val key = "$source/$rate/$mask"
            val fresh = synchronized(triedChannels) { triedChannels.add(key) }
            if (!fresh) {
                attempts.append(" s$source/r$rate/m$mask=already-tried")
                continue
            }
            val opened = openCandidate(source, rate, mask, attempts) ?: continue
            val probe = probeAudio(opened.recorder, opened.rate, opened.channels)
            if (probe == null || probe.peak <= 0) {
                attempts.append(
                    " s$source/r$rate/c${opened.channels}/" +
                        if (probe == null) "blocked" else "silent",
                )
                runCatching { opened.recorder.release() }
                continue
            }

            try {
                old.stop()
            } catch (_: Exception) {
            }
            try {
                old.release()
            } catch (_: Exception) {
            }

            val promotedEffects = attachAudioEffects(opened.recorder)
            recorder = opened.recorder
            activeRecorder = opened.recorder
            prefillSink = probe.samples
            nativeRate = opened.rate
            nativeChannels = opened.channels
            nativeSource = opened.source
            resamplePos = 0.0
            resampleTail = ShortArray(0)
            sawNonZeroAudio = true
            diagnostics?.invoke(
                "Microphone channel promotion: ${oldRate}Hz/${oldChannels}ch -> " +
                    "${opened.rate}Hz/${opened.channels}ch source=${opened.source} peak=${probe.peak} " +
                    "effects=${if (config.aecEnabled) "on" else "off"} $promotedEffects " +
                    "prefill=${probe.samples.size}B attempts:$attempts",
            )
            return true
        }
        diagnostics?.invoke(
            "Microphone channel promotion failed (常零且换声道/换率均无声，交由源轮换): " +
                "was ${oldRate}Hz/${oldChannels}ch source=$source attempts:$attempts",
        )
        return false
    }

    private fun probeQgDsp(): String = try {
        val process = Runtime.getRuntime().exec(arrayOf("pm", "list", "packages", "qinggan"))
        val output = process.inputStream.bufferedReader().use { reader -> reader.readText().trim() }
        process.destroy()
        if (output.isEmpty()) {
            "com.qinggan.* absent"
        } else {
            output.lineSequence().take(5).joinToString(separator = ",", prefix = "found=[", postfix = "]")
        }
    } catch (error: Throwable) {
        "probe failed: ${error.javaClass.simpleName}: ${error.message}"
    }

    private fun convertChunk(src: ByteArray, count: Int): ByteArray {
        val frames = count / (2 * nativeChannels)
        if (frames <= 0) return EMPTY_BYTES
        val mono = ShortArray(frames)
        var idx = 0
        for (f in 0 until frames) {
            val l = leShort(src, idx)
            mono[f] = if (nativeChannels >= 2) {
                ((l + leShort(src, idx + 2)) / 2).toShort()
            } else {
                l
            }
            idx += 2 * nativeChannels
        }
        val resampled = if (nativeRate == config.sampleRate) mono else resampleMono(mono)
        val out = ByteArray(resampled.size * config.channels * 2)
        var o = 0
        for (s in resampled) {
            repeat(config.channels) {
                putLeShort(out, o, s)
                o += 2
            }
        }
        return out
    }

    private fun resampleMono(src: ShortArray): ShortArray {
        val buffer = if (resampleTail.isEmpty()) src else resampleTail + src
        val step = nativeRate.toDouble() / config.sampleRate
        val out = ShortArray(((buffer.size - 1) / step).toInt() + 1)
        var oi = 0
        var p = resamplePos
        while (p + 1 < buffer.size && oi < out.size) {
            val i0 = p.toInt()
            val frac = p - i0
            val v = buffer[i0] * (1.0 - frac) + buffer[i0 + 1] * frac
            out[oi++] = v.roundToInt().toShort()
            p += step
        }
        val consumed = minOf(p.toInt(), buffer.size - 1)
        resampleTail = buffer.copyOfRange(consumed, buffer.size)
        resamplePos = p - consumed
        return out.copyOf(oi)
    }

    private fun leShort(b: ByteArray, off: Int): Short =
        ((b[off].toInt() and 0xff) or (b[off + 1].toInt() shl 8)).toShort()

    private fun putLeShort(out: ByteArray, off: Int, v: Short) {
        out[off] = (v.toInt() and 0xff).toByte()
        out[off + 1] = ((v.toInt() shr 8) and 0xff).toByte()
    }

    private fun framePeak(frame: ByteArray): Int = framePeak(frame, frame.size)

    private fun framePeak(frame: ByteArray, length: Int): Int {
        var peak = 0
        var index = 0
        while (index + 1 < length) {
            val sample =
                ((frame[index].toInt() and 0xff) or (frame[index + 1].toInt() shl 8)).toShort()
                    .toInt()
            val magnitude = if (sample < 0) -sample else sample
            if (magnitude > peak) peak = magnitude
            index += 2
        }
        return peak
    }

    private fun applyMicGain(frame: ByteArray) {
        val gainDb = micGainDb()
        if (gainDb <= 0) return

        val factor = Math.pow(10.0, gainDb / 20.0).toFloat()
        val knee = MIC_GAIN_KNEE
        val span = FULL_SCALE - knee
        var i = 0
        while (i + 1 < frame.size) {
            val sample = leShort(frame, i).toInt()
            val scaled = (sample * factor).toInt()
            val out = if (scaled >= -knee && scaled <= knee) {
                scaled
            } else {
                val magnitude = if (scaled < 0) -scaled else scaled
                val over = magnitude - knee
                val limited = knee + span * over / (over + span)
                if (scaled < 0) -limited else limited
            }
            frame[i] = (out and 0xff).toByte()
            frame[i + 1] = ((out shr 8) and 0xff).toByte()
            i += 2
        }
    }

    private fun gainPeakAfter(peak: Int): Int {
        val gainDb = micGainDb()
        if (gainDb <= 0) return peak
        val factor = Math.pow(10.0, gainDb / 20.0).toFloat()
        val knee = MIC_GAIN_KNEE
        val span = FULL_SCALE - knee
        val scaled = (peak * factor).toInt()
        return if (scaled <= knee) scaled else knee + span * (scaled - knee) / (scaled - knee + span)
    }

    private fun sendFrame(socket: DatagramSocket, counters: MicrophoneCounters, frame: ByteArray) {

        applyMicGain(frame)
        val bodies = if (config.codec == AudioCodecKind.OPUS) {

            try {
                opusEncoder?.encode(frame).orEmpty()
            } catch (error: Throwable) {
                if (encodeFailureReports < MAX_ENCODE_FAILURE_REPORTS) {
                    encodeFailureReports++
                    Log.w(TAG, "microphone opus encode failed (frame dropped, uplink kept)", error)
                    diagnostics?.invoke(
                        "Microphone opus encode failed: ${error.javaClass.simpleName}: " +
                            "${error.message}（本帧丢弃，会话保持）",
                    )
                }
                emptyList()
            }
        } else {
            listOf(MicrophonePacketizer.toWirePcm(frame))
        }
        bodies.forEach { body ->
            sendPacket(
                socket = socket,
                counters = counters,
                body = body,
                samples = config.samplesPerPacket,
            )
        }
    }

    private fun sendPacket(
        socket: DatagramSocket,
        counters: MicrophoneCounters,
        body: ByteArray,
        samples: Int,
    ) {
        val packet = MicrophonePacketizer.sealPacket(
            key = config.key,
            payloadType = config.payloadType,
            counters = counters,
            body = body,
            samples = samples,
        )
        try {
            socket.send(DatagramPacket(packet, packet.size, config.host, config.port))
            val total = txPackets.incrementAndGet()
            if (firstPacketLogged.compareAndSet(false, true)) {

                val sinceUplink = if (uplinkStartMs > 0) {
                    SystemClock.elapsedRealtime() - uplinkStartMs
                } else {
                    -1L
                }
                diagnostics?.invoke(
                    "Microphone first packet bytes=${packet.size} body=${body.size} " +
                        "head=${packet.copyOf(minOf(packet.size, 16)).toHexString()} " +
                        "ssrc=${counters.ssrc} localPort=${socket.localPort} " +
                        "be=${MicrophonePacketizer.PCM_WIRE_BIG_ENDIAN} " +
                        "host=${config.host.hostAddress} port=${config.port} " +
                        "sinceUplinkMs=$sinceUplink via=${if (ring != null) "pacer" else "record"}",
                )
                Log.i(
                    TAG,
                    "microphone first packet bytes=${packet.size} body=${body.size} " +
                        "head=${packet.copyOf(minOf(packet.size, 16)).toHexString()} " +
                        "port=${config.port}",
                )
                lastTxLogMs = System.currentTimeMillis()
            } else if (total % 50L == 0L) {

                val now = System.currentTimeMillis()
                if (now - lastTxLogMs >= 900) {
                    lastTxLogMs = now
                    diagnostics?.invoke("Microphone uplink tx packets=$total")
                }
            }
        } catch (error: Exception) {
            if (running.get()) {

                diagnostics?.invoke(
                    "Microphone send failed: ${error.javaClass.simpleName}: ${error.message}",
                )
                throw error
            }
        }
    }

    override fun close() {
        if (!running.compareAndSet(true, false)) {
            release()
            return
        }
        try {
            recorder?.stop()
        } catch (_: Exception) {

        }
        try {
            socket?.close()
        } catch (_: Exception) {

        }
        thread?.let { worker ->
            try {
                worker.join(CLOSE_JOIN_MILLIS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
            if (worker.isAlive) worker.interrupt()
        }
        release()
    }

    @Synchronized
    private fun release() {
        running.set(false)

        val currentRootStream = rootStream
        rootStream = null
        rootActive = false

        val currentPrewarmed = prewarmedStream
        prewarmedStream = null
        try {
            currentRootStream?.close()
        } catch (_: Exception) {

        }
        try {
            currentPrewarmed?.close()
        } catch (_: Exception) {

        }
        try {
            rootMicSource?.release()
        } catch (_: Throwable) {

        }
        val currentPacer = pacerThread
        pacerThread = null
        if (currentPacer != null && currentPacer.isAlive) {
            currentPacer.interrupt()
        }
        ring = null
        val currentRecorder = recorder
        recorder = null
        try {
            currentRecorder?.release()
        } catch (_: Exception) {

        }
        val currentSocket = socket
        socket = null
        try {
            currentSocket?.close()
        } catch (_: Exception) {

        }
        val currentEncoder = opusEncoder
        opusEncoder = null
        currentEncoder?.close()
        val currentEcho = echoCanceler
        echoCanceler = null
        try {
            currentEcho?.release()
        } catch (_: Exception) {

        }
        val currentNoise = noiseSuppressor
        noiseSuppressor = null
        try {
            currentNoise?.release()
        } catch (_: Exception) {

        }
    }

    private companion object {
        const val TAG = "xcertplay-usb"
        const val MIN_READ_BYTES = 2_048
        const val CLOSE_JOIN_MILLIS = 500L

        const val FULL_SCALE = 32767

        const val MIC_GAIN_KNEE_RATIO = 0.70
        val MIC_GAIN_KNEE = (FULL_SCALE * MIC_GAIN_KNEE_RATIO).toInt()

        const val SILENT_HEAL_SECONDS = 5

        const val PROBE_MILLIS = 250
        const val PROBE_GRACE_MILLIS = 200L

        const val ZERO_PEAK_PROMOTE_SECONDS = 1

        const val RING_FRAMES = 8

        const val ROOT_FALLBACK_BLOCK_MILLIS = 800L
        const val ROOT_FALLBACK_FORCE_MILLIS = 6_000L

        const val MAX_ROOT_ATTEMPTS = 2

        const val ROOT_SILENT_WINDOWS = 6

        const val ROOT_RETRY_INTERVAL_MILLIS = 4_000L

        const val PREHEAT_WAIT_MILLIS = 900L

        const val MAX_PACER_SEND_FAILURES = 3

        const val FIRST_READ_SILENCE_MS = 20L

        const val RESCUE_BLOCK_MILLIS = 600L
        const val MAX_RESCUE_ATTEMPTS = 3

        const val ZERO_READ_HEAL_THRESHOLD = 50

        const val MAX_ENCODE_FAILURE_REPORTS = 3

        const val FIRST_PACKET_WATCHDOG_MS = 3_000L
        const val READ_BLOCKED_MILLIS = 2_000L
        const val WATCHDOG_POLL_MILLIS = 500L
        val EMPTY_BYTES = ByteArray(0)
    }
}
