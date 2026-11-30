package com.shilapi.xcertplay.airplay

import android.util.Log
import com.shilapi.xcertplay.diag.CarPlayStageLog
import com.shilapi.xcertplay.diag.boundedTrace
import com.shilapi.xcertplay.mfi.MfiAuthenticator
import com.shilapi.xcertplay.media.TouchLatencyProbe
import com.shilapi.xcertplay.transport.BlockingDuplexByteStream
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.Closeable
import java.math.BigInteger
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

data class AirPlayDeviceInfo(
    val name: String,
    val deviceId: String,
    val wifiMac: String,
    val model: String,
)

interface AirPlaySessionListener {

    fun onControlConnectionAccepted(session: AirPlaySession) {}
    fun onSessionActive(session: AirPlaySession) {}
    fun onSessionEnded(session: AirPlaySession) {}
    fun onVideoFrameRendered(session: AirPlaySession) {}
    fun onTransportError(message: String) {}
    fun onDeviceInfo(session: AirPlaySession, info: AirPlayDeviceInfo) {}
    fun onHostUiRequested(session: AirPlaySession) {}
    fun onCommand(session: AirPlaySession, type: String, params: Map<String, Any?>) {}
    fun onDebugLog(message: String) {}

    fun onPortBound(port: Int, isTcp: Boolean) {}

    fun onSiriAudioStall(session: AirPlaySession) {}
}

interface AirPlayMediaHandler {
    fun onScreen(session: AirPlaySession, type: Int, stream: Map<String, Any?>): Int? = null
    fun onAudio(session: AirPlaySession, type: Int, stream: Map<String, Any?>): Map<String, Any?>? = null
    fun onDataStream(session: AirPlaySession, stream: Map<String, Any?>): Map<String, Any?>? = null
    fun onFeedback(session: AirPlaySession): Map<String, Any?>? = null
    fun onTeardown(session: AirPlaySession, type: Int) {}
    fun onSessionClosed(session: AirPlaySession) {}
    fun setIapTunnelHandler(handler: ((BlockingDuplexByteStream) -> Boolean)?) {}
    fun onSetupResponseSent(session: AirPlaySession) {}
}

class AirPlaySession(
    private val socket: Socket,
    private val config: AirPlayConfig,
    private val identity: AirPlayIdentity,
    private val pairings: PairingStore,
    private val mfi: MfiAuthenticator?,
    private val listener: AirPlaySessionListener,
    private val media: AirPlayMediaHandler,

    private val handshakeIdleTimeoutMillis: Int = 0,
) : Closeable {
    internal val pairSetup = PairSetup(identity, pairings)
    internal val pairVerify = PairVerify(identity, pairings)
    internal var cipher: ControlCipher? = null
    internal var encBuf = ByteArray(0)
    internal var deviceBtMac = ""
    internal val activeStreams = linkedSetOf<Int>()

    private val closed = AtomicBoolean(false)
    private val notified = AtomicBoolean(false)
    private var eventServer: ServerSocket? = null
    private var eventSocket: Socket? = null
    private var eventCipher: ControlCipher? = null
    private var eventCseq = 0

    @Volatile private var controlOutput: BufferedOutputStream? = null
    private var controlCseq = 0
    @Volatile private var presentationUri: String? = null
    private var pendingNightMode: Boolean? = null
    private val firstTouchSendLogged = AtomicBoolean(false)

    private val firstTouchReportLogged = AtomicBoolean(false)
    private val touchSendFailureLogged = AtomicBoolean(false)

    private var slowTouchWindowStartNs = 0L
    private var slowTouchWindowLogs = 0

    private val initialKeyFrameRequested = AtomicBoolean(false)

    @Volatile private var siriAudioSeen = false
    private val siriWatchdogGeneration = AtomicInteger(0)

    private val activeAudioKinds = ConcurrentHashMap<Int, String>()
    private val ntp = NtpClock { message -> debugLog("airplay ntp $message") }
    private var keepAliveSocket: DatagramSocket? = null
    private var keepAliveThread: Thread? = null
    private val eventWriteLock = Any()
    private val eventThreads = CopyOnWriteArrayList<Thread>()

    val host: String = socket.inetAddress?.hostAddress ?: ""
    val localAddress: InetAddress? = socket.localAddress
    private val peerAddress: InetAddress? = socket.inetAddress
    internal val remoteAddress: InetAddress?
        get() = (socket.remoteSocketAddress as? InetSocketAddress)?.address
    val controllerId: String? get() = pairVerify.verifiedControllerId
    val sharedSecret: ByteArray? get() = pairVerify.shared?.copyOf()

    fun syncedNtp(): BigInteger = ntp.syncedNtp()

    internal fun logDebug(message: String) = debugLog(message)

    var lastCloseReason = "session closed"
        private set

    internal fun videoFrameRendered() {
        if (!closed.get()) listener.onVideoFrameRendered(this)
    }

    internal fun logTrace(message: String) = trace(message)

    fun start() {
        Thread(::runControl, "airplay-control").apply {
            isDaemon = true
            start()
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return

        sendTeardownBestEffort()
        safeClose(socket)
        try {
            media.onSessionClosed(this)
        } catch (error: Exception) {
            Log.w(TAG, "airplay media stream teardown failed", error)
        }
        teardown()
        if (notified.compareAndSet(false, true)) listener.onSessionEnded(this)
    }

    fun sendCommand(command: Map<String, Any?>): Boolean {

        val lockReqNs = System.nanoTime()
        synchronized(eventWriteLock) {
            val lockAcqNs = System.nanoTime()
            return sendCommandLocked(command, lockAcqNs = lockAcqNs)
        }
    }

    private fun sendCommandLocked(
        command: Map<String, Any?>,
        timing: EventSendTiming? = null,
        lockAcqNs: Long = 0L,
        bodyTrace: Boolean = true,
    ): Boolean {
        val socket = eventSocket ?: return false
        val cipher = eventCipher ?: return false
        eventCseq++
        val body = BplistCodec.encode(command)
        val head = "POST /command RTSP/1.0\r\n" +
            "Content-Type: $PLIST_CONTENT_TYPE\r\n" +
            "Content-Length: ${body.size}\r\n" +
            "CSeq: $eventCseq\r\n\r\n"

        var traceNs = 0L
        if (bodyTrace) {
            val traceStartNs = System.nanoTime()
            trace("airplay event tx headers=$head bodyHex=${body.toHex()}")
            traceNs = System.nanoTime() - traceStartNs
        }
        return try {
            val bytes = cipher.encrypt(head.toByteArray(Charsets.US_ASCII) + body)
            if (timing != null) {
                val postDoneNs = System.nanoTime()
                timing.postLockNs = (postDoneNs - lockAcqNs - traceNs).coerceAtLeast(0L)
            }
            val output = socket.getOutputStream()
            val writeStartNs = System.nanoTime()
            output.write(bytes)
            output.flush()
            if (timing != null) timing.socketWriteNs = System.nanoTime() - writeStartNs
            true
        } catch (error: Exception) {
            Log.w(TAG, "airplay event command failed type=${command["type"]}", error)
            close()
            false
        }
    }

    private fun requestInitialKeyFrame() {
        if (!initialKeyFrameRequested.compareAndSet(false, true)) return
        val sent = sendCommand(mapOf("type" to "forceKeyFrame"))
        debugLog("airplay initial keyframe requested at session establishment sent=$sent")
    }

    fun sendTouch(contacts: List<AirPlayContact>, sticky: Boolean, queueWaitNs: Long = 0L): Boolean {
        val scaled = contacts.map {
            it.copy(x = it.x * config.main.widthPixels, y = it.y * config.main.heightPixels)
        }
        val report = AirPlayHid.touchReport(scaled)
        val timing = EventSendTiming()
        val sendStartNs = System.nanoTime()

        val fullBodyTrace = sticky || !firstTouchReportLogged.get()
        val sent = sendTouchHidReport(AirPlayHid.TOUCH_HID_UID, report, timing, fullBodyTrace)

        val sendTotalNs = System.nanoTime() - sendStartNs
        if (sent) {
            if (fullBodyTrace) firstTouchReportLogged.set(true)
            TouchLatencyProbe.onTouchSent(sendStartNs, sendTotalNs)
            TouchLatencyProbe.onSendPhases(
                queueWaitNs = queueWaitNs,
                lockWaitNs = timing.lockWaitNs,
                postLockNs = timing.postLockNs,
                socketWriteNs = timing.socketWriteNs,
                totalNs = sendTotalNs,
            )

            if (!sticky && sendTotalNs >= TouchLatencyProbe.SLOW_SEND_THRESHOLD_NS) {
                logSlowTouchMove(queueWaitNs, timing, sendTotalNs)
            }
        }
        if (sent && firstTouchSendLogged.compareAndSet(false, true)) {
            val first = scaled.firstOrNull()
            Log.i(
                TAG,
                "airplay touch report sent contacts=${scaled.size} first=" +
                    "(${first?.x},${first?.y},down=${first?.down}) report=${report.toHexString()}",
            )
        } else if (!sent && touchSendFailureLogged.compareAndSet(false, true)) {
            Log.w(TAG, "airplay touch dropped: event channel is not ready")
        }
        return sent
    }

    private fun sendTouchHidReport(
        uid: Int,
        report: ByteArray,
        timing: EventSendTiming,
        bodyTrace: Boolean,
    ): Boolean {
        val command = linkedMapOf<String, Any?>(
            "type" to "hidSendReport",
            "uuid" to uid.toString(16),
            "hidReport" to report,
        )
        val lockReqNs = System.nanoTime()
        synchronized(eventWriteLock) {
            val lockAcqNs = System.nanoTime()
            timing.lockWaitNs = lockAcqNs - lockReqNs
            return sendCommandLocked(command, timing, lockAcqNs, bodyTrace)
        }
    }

    private fun logSlowTouchMove(queueWaitNs: Long, timing: EventSendTiming, sendTotalNs: Long) {
        val now = System.nanoTime()
        if (now - slowTouchWindowStartNs >= TOUCH_SLOW_LOG_WINDOW_NS) {
            slowTouchWindowStartNs = now
            slowTouchWindowLogs = 0
        }
        if (slowTouchWindowLogs >= MAX_SLOW_TOUCH_LOGS) return
        slowTouchWindowLogs++
        trace(
            "airplay touch slow move total=${sendTotalNs / 1_000_000}ms " +
                "queueWait=${queueWaitNs / 1_000_000}ms lockWait=${timing.lockWaitNs / 1_000_000}ms " +
                "postLock=${timing.postLockNs / 1_000_000}ms sockWrite=${timing.socketWriteNs / 1_000_000}ms",
        )
    }

    private class EventSendTiming {
        var lockWaitNs = 0L
        var postLockNs = 0L
        var socketWriteNs = 0L
    }

    fun sendKnob(state: AirPlayKnobState, momentary: Boolean = true) {
        sendHidReport(AirPlayHid.KNOB_HID_UID, AirPlayHid.knobReport(state))
        if (momentary) sendHidReport(AirPlayHid.KNOB_HID_UID, AirPlayHid.knobReport(AirPlayKnobState()))
    }

    fun sendKnobSelect(down: Boolean) =
        sendHidReport(AirPlayHid.KNOB_HID_UID, AirPlayHid.knobReport(AirPlayKnobState(select = down)))

    fun sendMedia(index: Int) {
        sendHidReport(AirPlayHid.MEDIA_HID_UID, AirPlayHid.mediaReport(index))
        sendHidReport(AirPlayHid.MEDIA_HID_UID, AirPlayHid.mediaReport(0))
    }

    fun sendTelephony(index: Int) {
        sendHidReport(AirPlayHid.TELEPHONY_HID_UID, AirPlayHid.telephonyReport(index))
        sendHidReport(AirPlayHid.TELEPHONY_HID_UID, AirPlayHid.telephonyReport(0))
    }

    fun invokeSiri() {
        sendCommand(linkedMapOf("type" to "requestSiri", "params" to linkedMapOf("siriAction" to 2)))
        sendCommand(linkedMapOf("type" to "requestSiri", "params" to linkedMapOf("siriAction" to 3)))
    }

    fun sendIapMessage(data: ByteArray, timeoutMillis: Long = 0L): Boolean {
        require(timeoutMillis >= 0) { "timeoutMillis must not be negative" }
        val command = linkedMapOf<String, Any?>(
            "type" to "iAPSendMessage",
            "params" to linkedMapOf("data" to data),
        )
        if (timeoutMillis == 0L) return sendCommand(command)

        val deadlineNanos = System.nanoTime() + timeoutMillis * NANOS_PER_MILLISECOND
        while (true) {
            val sent = synchronized(eventWriteLock) {
                if (eventSocket == null || eventCipher == null) {
                    null
                } else {
                    sendCommandLocked(command)
                }
            }
            if (sent != null) return sent
            if (closed.get()) return false

            val remainingNanos = deadlineNanos - System.nanoTime()
            if (remainingNanos <= 0) return false
            val sleepMillis = minOf(
                EVENT_READY_POLL_MILLIS,
                (remainingNanos + NANOS_PER_MILLISECOND - 1) / NANOS_PER_MILLISECOND,
            ).coerceAtLeast(1)
            try {
                Thread.sleep(sleepMillis)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return false
            }
        }
    }

    fun setNightMode(night: Boolean): Boolean = synchronized(eventWriteLock) {
        pendingNightMode = night
        sendPendingNightModeLocked()
    }

    private fun sendPendingNightModeLocked(): Boolean {
        val night = pendingNightMode ?: return true
        val sent = sendCommandLocked(
            linkedMapOf("type" to "setNightMode", "params" to linkedMapOf("nightMode" to night)),
        )
        if (sent) pendingNightMode = null
        return sent
    }

    private fun sendHidReport(uid: Int, report: ByteArray): Boolean =
        sendCommand(
            linkedMapOf(
                "type" to "hidSendReport",
                "uuid" to uid.toString(16),
                "hidReport" to report,
            ),
        )

    private fun runControl() {
        com.shilapi.xcertplay.network.TcpLiveness.configure(socket) { debugLog(it) }
        val input = BufferedInputStream(socket.getInputStream())
        val output = BufferedOutputStream(socket.getOutputStream())

        controlOutput = output
        var accumulated = ByteArray(0)
        val buffer = ByteArray(READ_CHUNK_BYTES)

        var handshakeByteBounded = false
        if (handshakeIdleTimeoutMillis > 0) {
            handshakeByteBounded = runCatching {
                socket.soTimeout = handshakeIdleTimeoutMillis
                true
            }.getOrDefault(false)
            if (handshakeByteBounded) {
                debugLog(
                    "airplay handshake zero-byte watchdog on (wireless): " +
                        "${handshakeIdleTimeoutMillis}ms for first byte",
                )
            } else {
                debugLog("airplay handshake zero-byte watchdog unavailable; keeping blocking read")
            }
        } else {
            debugLog("airplay handshake zero-byte watchdog off (wired); blocking read for first byte")
        }
        try {
            while (!closed.get()) {
                val count = try {
                    input.read(buffer)
                } catch (timeout: SocketTimeoutException) {
                    if (!handshakeByteBounded) throw timeout
                    lastCloseReason =
                        "handshake idle timeout: no RTSP bytes within " +
                            "${handshakeIdleTimeoutMillis}ms"
                    debugLog("airplay $lastCloseReason")
                    break
                }
                if (count < 0) {
                    lastCloseReason = "peer EOF"
                    break
                }
                if (handshakeByteBounded) {
                    handshakeByteBounded = false

                    socket.soTimeout = 0
                    debugLog("airplay handshake bytes arrived; control read restored to blocking")
                }
                var plaintext = buffer.copyOf(count)
                val activeCipher = cipher
                if (activeCipher != null) {
                    encBuf += plaintext
                    val decrypted = try {
                        activeCipher.decrypt(encBuf)
                    } catch (error: Exception) {
                        lastCloseReason = "control decrypt failed: ${error.message ?: error.javaClass.simpleName}"
                        Log.e(TAG, "airplay $lastCloseReason encrypted=${encBuf.size} | ${error.boundedTrace()}")
                        break
                    }
                    encBuf = decrypted.rest
                    plaintext = decrypted.data
                }
                accumulated += plaintext
                val parsed = RtspMessage.parseMessages(accumulated)
                accumulated = parsed.rest
                for (request in parsed.messages) {
                    val cseq = request.headers["cseq"] ?: "-"
                    val path = request.path.lowercase()
                    val showInDebugOverlay =
                        !path.endsWith("/feedback") &&
                            !(request.method == "POST" && path.endsWith("/command"))
                    debugLog(
                        "airplay rx ${request.method} ${request.path} cseq=$cseq body=${request.body.size}",
                        showInDebugOverlay,
                    )
                    trace(
                        "airplay control rx headers=${request.headers} " +
                            "bodyHex=${request.body.toHex()}",
                    )
                    val response = try {
                        handle(request)
                    } catch (error: Exception) {
                        Log.e(
                            TAG,
                            "airplay handler failed ${request.method} ${request.path} cseq=$cseq | " +
                                error.boundedTrace(),
                        )

                        debugLog(
                            "airplay handler failed ${request.method} ${request.path} cseq=$cseq: " +
                                error.boundedTrace(),
                        )
                        RtspMessage.Response(status = 500)
                    }
                    debugLog(
                        "airplay tx status=${response.status ?: 200} cseq=$cseq body=${response.body.size}",
                        showInDebugOverlay,
                    )
                    val wire = RtspMessage.buildResponse(request, response)
                    trace("airplay control tx wireHex=${wire.toHex()}")
                    output.write(cipher?.encrypt(wire) ?: wire)
                    if (cipher == null && pairVerify.controlKeys != null) {
                        val keys = pairVerify.controlKeys!!
                        cipher = ControlCipher(keys.readKey, keys.writeKey)
                        debugLog("airplay control encryption enabled")
                    }
                }
                output.flush()
                notifySetupResponseSent()
            }
        } catch (error: Exception) {
            lastCloseReason = "control I/O failed: ${error.message ?: error.javaClass.simpleName}"
            if (!closed.get()) Log.e(TAG, "airplay $lastCloseReason | ${error.boundedTrace()}")
        } finally {
            debugLog("airplay control closing reason=$lastCloseReason activeStreams=$activeStreams")
            close()
        }
    }

    private fun handle(request: RtspMessage.Request): RtspMessage.Response {
        when (request.method) {
            "SETUP" -> {

                if (presentationUri == null) presentationUri = request.path
                return handleSetup(request)
            }
            "RECORD" -> {
                listener.onSessionActive(this)
                requestInitialKeyFrame()
                return RtspMessage.Response(status = 200)
            }
            "TEARDOWN" -> return handleTeardown(request)
        }

        val path = request.path.lowercase()
        return when {
            path.endsWith("/pair-setup") -> RtspMessage.Response(
                headers = mapOf("Content-Type" to PAIRING_CONTENT_TYPE),
                body = pairSetup.handle(request.body),
            )
            path.endsWith("/pair-verify") -> RtspMessage.Response(
                headers = mapOf("Content-Type" to PAIRING_CONTENT_TYPE),
                body = pairVerify.handle(request.body),
            )
            path.endsWith("/auth-setup") -> {
                val body = mfi?.let { MfiSapAuthSetup.handle(request.body, it) }
                if (body == null) RtspMessage.Response(status = 400)
                else RtspMessage.Response(headers = mapOf("Content-Type" to OCTET_CONTENT_TYPE), body = body)
            }
            path.endsWith("/info") -> {
                val info = AirPlayInfoPlist.build(config)
                if (request.body.isNotEmpty()) {
                    val requestInfo = try {
                        BplistCodec.decode(request.body).toString()
                    } catch (_: Exception) {
                        "<unparseable ${request.body.size} bytes>"
                    }
                    debugLog("airplay /info request=$requestInfo")
                }
                Log.i(
                    TAG,
                    "airplay /info features=${info["features"]} " +
                        "audioFormats=${(info["audioFormats"] as? List<*>)?.size ?: 0} " +
                        "audioLatencies=${(info["audioLatencies"] as? List<*>)?.size ?: 0}",
                )
                debugLog("airplay /info displays=${info["displays"]}")

                val audioFormatDump = (info["audioFormats"] as? List<*>)?.joinToString(separator = " ") { raw ->
                    val entry = raw as? Map<*, *> ?: return@joinToString "?"
                    val out = (entry["audioOutputFormats"] as? Int)?.toUInt()?.toString(16) ?: "?"
                    val input = (entry["audioInputFormats"] as? Int)?.toUInt()?.toString(16)
                    val audioType = entry["audioType"]
                    "type=${entry["type"]}" + (if (audioType != null) "/$audioType" else "") +
                        " out=0x$out" + (if (input != null) " in=0x$input" else "")
                }
                debugLog("airplay /info audioFormats=$audioFormatDump")
                RtspMessage.Response(
                    headers = mapOf("Content-Type" to PLIST_CONTENT_TYPE),
                    body = BplistCodec.encode(info),
                )
            }
            request.method == "POST" && path.endsWith("/command") -> handleCommand(request)
            request.method == "POST" && path.endsWith("/feedback") -> {
                val body = media.onFeedback(this)
                if (body == null) {
                    RtspMessage.Response(status = 200)
                } else {
                    RtspMessage.Response(
                        headers = mapOf("Content-Type" to PLIST_CONTENT_TYPE),
                        body = BplistCodec.encode(body),
                    )
                }
            }
            else -> RtspMessage.Response(status = 200)
        }
    }

    private fun notifySetupResponseSent() {
        try {
            media.onSetupResponseSent(this)
        } catch (error: Exception) {
            Log.w(TAG, "airplay SETUP response callback failed", error)
        }
    }

    private fun debugLog(message: String, uiVisible: Boolean = true) {
        Log.i(TAG, message)
        if (!uiVisible) return
        try {
            listener.onDebugLog(message)
        } catch (error: Exception) {
            Log.w(TAG, "debug log callback failed", error)
        }
    }

    private fun trace(message: String) {
        try {
            listener.onDebugLog("TRACE $message")
        } catch (error: Exception) {
            Log.w(TAG, "trace log callback failed", error)
        }
    }

    private fun handleSetup(request: RtspMessage.Request): RtspMessage.Response {
        val dict = try {
            asMap(BplistCodec.decode(request.body)) ?: return RtspMessage.Response(status = 400)
        } catch (error: Exception) {
            Log.e(TAG, "airplay SETUP plist decode failed body=${request.body.size} | ${error.boundedTrace()}")
            return RtspMessage.Response(status = 400)
        }
        debugLog("airplay SETUP keys=${dict.keys.sorted()}")
        val streams = dict["streams"] as? List<*>
        if (streams != null) {
            val responseStreams = handleStreams(streams)
            debugLog("airplay SETUP response streams=$responseStreams")
            val body = BplistCodec.encode(linkedMapOf("streams" to responseStreams))
            trace("airplay SETUP response bplistHex=${body.toHex()}")
            return RtspMessage.Response(headers = mapOf("Content-Type" to PLIST_CONTENT_TYPE), body = body)
        }

        val name = string(dict["name"])
        val deviceId = string(dict["deviceID"])
        val wifiMac = string(dict["macAddress"]).lowercase()
        val model = string(dict["model"])
        debugLog(AirPlayPeerDiagnostics.summary(model, string(dict["osVersion"]), string(dict["sourceVersion"])))
        if (deviceId.isNotEmpty()) deviceBtMac = deviceId
        if (name.isNotEmpty() || deviceId.isNotEmpty() || wifiMac.isNotEmpty()) {
            listener.onDeviceInfo(this, AirPlayDeviceInfo(name, deviceId, wifiMac, model))
        }

        val peerTimingPort = long(dict["timingPort"])?.toInt() ?: 0
        val response = linkedMapOf<String, Any?>(
            "timingPort" to openTiming(peerTimingPort),
            "eventPort" to openEvent(),
        )
        if (dict["keepAliveLowPower"] == true || dict["keepAliveLowPower"] == 1L) {
            response["keepAlivePort"] = openKeepAlive()
        }
        val requested = (dict["features"] as? List<*>).orEmpty().mapNotNull { it as? String }

        val features = linkedSetOf<String>()
        if (config.hevc) features.add("hevc")
        features.add("iAPChannel")
        features.add("viewAreas")
        if (config.cluster != null) features.add("altScreen")
        response["enabledFeatures"] = features.toList()
        debugLog(
            "airplay SETUP enabledFeatures=${features.joinToString(",")} " +
                "requested=${requested.joinToString(",")}",
        )
        return RtspMessage.Response(
            headers = mapOf("Content-Type" to PLIST_CONTENT_TYPE),
            body = BplistCodec.encode(response),
        )
    }

    private fun handleStreams(streams: List<*>): List<Any?> {
        val result = arrayListOf<Any?>()
        for (entry in streams) {
            val stream = asMap(entry) ?: continue
            val type = long(stream["type"])?.toInt() ?: continue
            debugLog("airplay SETUP stream type=$type payload=$stream")
            when (type) {
                STREAM_TYPE_MAIN_SCREEN, STREAM_TYPE_ALT_SCREEN -> {
                    val port = media.onScreen(this, type, stream)
                    debugLog("airplay screen stream type=$type dataPort=${port ?: "rejected"}")
                    if (port != null) {
                        activeStreams.add(type)
                        listener.onPortBound(port, isTcp = true)
                        result.add(linkedMapOf("type" to type, "dataPort" to port))
                    }
                }
                STREAM_TYPE_MAIN_AUDIO, STREAM_TYPE_ALT_AUDIO, STREAM_TYPE_MAIN_HIGH_AUDIO -> {
                    val audioKind = stream["audioType"]?.toString()?.lowercase().orEmpty()
                    if (audioKind == "speechrecognition") {
                        siriAudioSeen = true
                    }

                    siriWatchdogGeneration.incrementAndGet()
                    val streamResponse = media.onAudio(this, type, stream)
                    debugLog(
                        "airplay audio stream type=$type accepted=${streamResponse != null} " +
                            "dataPort=${streamResponse?.get("dataPort") ?: "none"} " +
                            "controlPort=${streamResponse?.get("controlPort") ?: "none"}",
                    )
                    if (streamResponse != null) {
                        activeStreams.add(type)
                        activeAudioKinds[type] = audioKind
                        (streamResponse["dataPort"] as? Number)?.toInt()?.let { listener.onPortBound(it, isTcp = false) }
                        (streamResponse["controlPort"] as? Number)?.toInt()?.let { listener.onPortBound(it, isTcp = false) }
                        result.add(streamResponse)
                    }
                }
                STREAM_TYPE_DATA -> {
                    val streamResponse = media.onDataStream(this, stream)
                    debugLog(
                        "airplay data stream type=$type accepted=${streamResponse != null} " +
                            "dataPort=${streamResponse?.get("dataPort") ?: "none"}",
                    )
                    if (streamResponse != null) {
                        activeStreams.add(type)
                        (streamResponse["dataPort"] as? Number)?.toInt()?.let { listener.onPortBound(it, isTcp = true) }
                        result.add(streamResponse)
                    }
                }
                else -> debugLog("airplay unsupported stream type=$type")
            }
        }
        return result
    }

    private fun handleCommand(request: RtspMessage.Request): RtspMessage.Response {
        val body = try {
            asMap(BplistCodec.decode(request.body)) ?: emptyMap()
        } catch (_: Exception) {
            emptyMap<String, Any?>()
        }
        val type = string(body["type"])
        val params = asMap(body["params"]) ?: emptyMap()
        debugLog("airplay command type=$type keys=${params.keys.sorted()}")
        if (type == "requestUI") listener.onHostUiRequested(this)
        listener.onCommand(this, type, params)
        val response = RtspMessage.Response(status = 200)
        debugLog("airplay command response type=$type status=200 body=${response.body.size} params=${params.keys.sorted()}")
        return response
    }

    private fun handleTeardown(request: RtspMessage.Request): RtspMessage.Response {
        var decodedBody: Any? = null
        val types = try {
            val decoded = BplistCodec.decode(request.body)
            decodedBody = decoded
            val dict = asMap(decoded)
            (dict?.get("streams") as? List<*>)
                ?.mapNotNull { entry -> long(asMap(entry)?.get("type"))?.toInt() }
                ?: emptyList()
        } catch (_: Exception) {
            emptyList()
        }

        debugLog(
            "airplay TEARDOWN types=$types activeBefore=$activeStreams " +
                "body=${request.body.size} bytes payload=$decodedBody",
        )
        trace("airplay TEARDOWN raw${request.body.size}Hex=${request.body.toHex()}")

        if (types.isEmpty()) {
            activeStreams.toList().forEach { media.onTeardown(this, it) }
            activeStreams.clear()
            activeAudioKinds.clear()
        } else {
            val removed = types.filter { activeStreams.remove(it) }
            removed.forEach { type -> media.onTeardown(this, type) }
            removed.forEach { type -> activeAudioKinds.remove(type) }
            maybeArmSiriRestoreWatchdog(removed)
        }
        return RtspMessage.Response(status = 200)
    }

    private fun maybeArmSiriRestoreWatchdog(removedTypes: List<Int>) {
        if (!siriAudioSeen) return
        if (removedTypes.none { it in AUDIO_STREAM_TYPES }) return

        if (activeAudioKinds.containsValue("media")) return
        val generation = siriWatchdogGeneration.incrementAndGet()
        debugLog(
            "airplay Siri audio torn down; media-restore watchdog armed " +
                "${SIRI_AUDIO_RESTORE_TIMEOUT_MS}ms",
        )
        Thread(
            {
                try {
                    Thread.sleep(SIRI_AUDIO_RESTORE_TIMEOUT_MS)
                } catch (_: InterruptedException) {
                    return@Thread
                }
                if (closed.get() || generation != siriWatchdogGeneration.get()) return@Thread
                if (activeAudioKinds.containsValue("media")) return@Thread

                if (activeStreams.contains(STREAM_TYPE_MAIN_SCREEN)) {
                    debugLog(
                        "airplay Siri audio stall: no audio SETUP after " +
                            "${SIRI_AUDIO_RESTORE_TIMEOUT_MS}ms; video stream still active " +
                            "— session kept (teardown costs the whole link)",
                    )
                    return@Thread
                }
                debugLog(
                    "airplay Siri audio stall: no audio SETUP after " +
                        "${SIRI_AUDIO_RESTORE_TIMEOUT_MS}ms; requesting session recovery",
                )
                try {
                    listener.onSiriAudioStall(this)
                } catch (error: Exception) {
                    Log.w(TAG, "siri audio stall callback failed", error)
                }
            },
            "airplay-siri-restore",
        ).apply { isDaemon = true; start() }
    }

    private fun openTiming(peerPort: Int): Int {
        val port = ntp.listen()
        if (peerPort > 0) peerAddress?.let { ntp.start(it, peerPort) }
        listener.onPortBound(port, isTcp = false)
        return port
    }

    private fun openKeepAlive(): Int {

        val socket = try {
            DatagramSocket(null).apply {
                reuseAddress = true
                bind(InetSocketAddress(0))
            }
        } catch (error: Exception) {
            debugLog("airplay keepalive 端口通配绑定失败，回退 IPv4: ${error.message}")
            DatagramSocket(null).apply {
                reuseAddress = true
                bind(InetSocketAddress(InetAddress.getByName("0.0.0.0"), 0))
            }
        }
        keepAliveSocket = socket
        keepAliveThread = Thread({ runKeepAlive(socket) }, "airplay-keepalive").apply {
            isDaemon = true
            start()
        }
        val port = socket.localPort
        listener.onPortBound(port, isTcp = false)
        return port
    }

    private fun runKeepAlive(socket: DatagramSocket) {
        val buffer = ByteArray(512)

        val soTimeoutApplied = runCatching {
            socket.soTimeout = KEEPALIVE_SO_TIMEOUT_MILLIS
        }.isSuccess
        if (!soTimeoutApplied) {
            debugLog("airplay keepalive soTimeout 设置失败，保持原有阻塞读")
        }
        var consecutiveFailures = 0

        var lastKeepAliveNanos: Long? = null

        var timeoutReported = false
        while (!closed.get()) {
            try {
                socket.receive(DatagramPacket(buffer, buffer.size))
                consecutiveFailures = 0
                lastKeepAliveNanos = System.nanoTime()
                timeoutReported = false
            } catch (_: SocketTimeoutException) {

                val last = lastKeepAliveNanos
                if (last != null && System.nanoTime() - last >= KEEPALIVE_TIMEOUT_NANOS) {
                    if (!timeoutReported) {
                        timeoutReported = true
                        val silentMillis = (System.nanoTime() - last) / 1_000_000L

                        val action =
                            if (KEEPALIVE_TIMEOUT_TEARDOWN_ENABLED) "teardown" else "observe-only"
                        val detail = "keepalive timeout no-packet ${silentMillis}ms" +
                            " threshold=${KEEPALIVE_TIMEOUT_MILLIS}ms" +
                            " period=${KEEPALIVE_PERIOD_MILLIS}ms" +
                            " action=$action"
                        if (KEEPALIVE_TIMEOUT_TEARDOWN_ENABLED) {
                            CarPlayStageLog.failure("tunnel", "tunnel-timeout", detail)
                        } else {

                            CarPlayStageLog.stage(
                                "tunnel-observe",
                                "$detail note=expected-in-degraded-mode" +
                                    "(no type-130 tunnel; experimental MFi identity)",
                            )
                        }
                    }
                    if (KEEPALIVE_TIMEOUT_TEARDOWN_ENABLED) {

                        Thread({ runCatching { close() } }, "airplay-keepalive-teardown").apply {
                            isDaemon = true
                            start()
                        }
                        return
                    }
                }
            } catch (error: Exception) {
                if (closed.get()) return
                consecutiveFailures += 1
                if (consecutiveFailures >= KEEPALIVE_MAX_CONSECUTIVE_FAILURES) {
                    debugLog(
                        "airplay keepalive socket failed $consecutiveFailures times, " +
                            "stop thread: ${error.message}",
                    )
                    return
                }
            }
        }
    }

    private fun openEvent(): Int {

        val server = try {
            ServerSocket(0, 50)
        } catch (error: Exception) {
            debugLog("airplay event 端口通配绑定失败，回退 IPv4: ${error.message}")
            ServerSocket(0, 50, InetAddress.getByName("0.0.0.0"))
        }
        eventServer = server
        spawnEvent("airplay-event-accept") { acceptEvent(server) }
        val port = server.localPort
        listener.onPortBound(port, isTcp = true)
        return port
    }

    private fun sendTeardownBestEffort() {
        val output = controlOutput ?: return
        try {
            controlCseq++
            val uri = presentationUri ?: "rtsp://$host/"
            val head = "TEARDOWN $uri RTSP/1.0\r\n" +
                "Content-Type: $PLIST_CONTENT_TYPE\r\n" +
                "Content-Length: 0\r\n" +
                "CSeq: $controlCseq\r\n\r\n"
            val wire = head.toByteArray(Charsets.US_ASCII)
            output.write(cipher?.encrypt(wire) ?: wire)
            output.flush()
            debugLog("airplay control sent TEARDOWN to phone (best effort) cseq=$controlCseq uri=$uri")
        } catch (error: Exception) {
            debugLog("airplay control TEARDOWN send failed: ${error.message}")
        }
    }

    private fun teardown() {
        ntp.close()
        safeClose(keepAliveSocket)
        keepAliveSocket = null
        keepAliveThread?.interrupt()
        keepAliveThread = null
        safeClose(eventServer)
        eventServer = null
        safeClose(eventSocket)
        eventSocket = null
        eventCipher = null
        eventThreads.forEach { it.interrupt() }
        eventThreads.clear()
    }

    private fun acceptEvent(server: ServerSocket) {
        try {
            val socket = server.accept()
            socket.setSoLinger(true, 0)
            debugLog("airplay event connection accepted from ${socket.remoteSocketAddress}")

            socket.tcpNoDelay = true
            socket.keepAlive = true
            eventSocket = socket
            val shared = pairVerify.shared
            if (shared == null) {
                Log.e(TAG, "airplay event rejected: pair-verify shared secret unavailable")
                safeClose(socket)
                close()
                return
            }
            val writeKey = AirPlayCrypto.hkdfSha512(
                shared,
                "Events-Salt".asciiBytes(),
                "Events-Write-Encryption-Key".asciiBytes(),
                32,
            )
            val readKey = AirPlayCrypto.hkdfSha512(
                shared,
                "Events-Salt".asciiBytes(),
                "Events-Read-Encryption-Key".asciiBytes(),
                32,
            )
            eventCipher = ControlCipher(readKey, writeKey)
            synchronized(eventWriteLock) {
                sendPendingNightModeLocked()
            }
            runEventRead(socket)
        } catch (error: Exception) {
            if (!closed.get()) {
                Log.e(TAG, "airplay event accept failed | ${error.boundedTrace()}")
                close()
            }
        }
    }

    private fun runEventRead(socket: Socket) {

        var lastInboundAt = System.currentTimeMillis()
        try {
            val input = BufferedInputStream(socket.getInputStream())
            val output = BufferedOutputStream(socket.getOutputStream())
            var encrypted = ByteArray(0)
            var plaintext = ByteArray(0)
            val buffer = ByteArray(READ_CHUNK_BYTES)
            while (!closed.get()) {
                val count = input.read(buffer)
                if (count < 0) {
                    debugLog(
                        "airplay event connection closed reason=peer-eof " +
                            "idleMs=${System.currentTimeMillis() - lastInboundAt}",
                    )
                    break
                }
                lastInboundAt = System.currentTimeMillis()
                val cipher = eventCipher ?: break
                encrypted += buffer.copyOf(count)
                val decrypted = try {
                    cipher.decrypt(encrypted)
                } catch (error: Exception) {
                    Log.e(TAG, "airplay event decrypt failed encrypted=${encrypted.size} | ${error.boundedTrace()}")
                    break
                }
                encrypted = decrypted.rest
                plaintext += decrypted.data
                val parsed = RtspMessage.parseMessages(plaintext)
                plaintext = parsed.rest
                for (message in parsed.messages) {
                    if (message.method.startsWith("RTSP/") || message.method.startsWith("HTTP/")) continue
                    debugLog(
                        "airplay event rx ${message.method} ${message.path} cseq=${message.headers["cseq"] ?: "-"} body=${message.body.size}",
                    )
                    val response = RtspMessage.buildResponse(message, RtspMessage.Response(status = 200))
                    trace(
                        "airplay event rx headers=${message.headers} " +
                            "bodyHex=${message.body.toHex()}",
                    )
                    trace("airplay event tx wireHex=${response.toHex()}")
                    synchronized(eventWriteLock) {
                        output.write(cipher.encrypt(response))
                        output.flush()
                    }
                }
            }
        } catch (error: Exception) {
            if (!closed.get()) Log.e(TAG, "airplay event read failed | ${error.boundedTrace()}")
        } finally {
            debugLog("airplay event connection closed idleMs=${System.currentTimeMillis() - lastInboundAt}")
            if (eventSocket === socket) eventSocket = null
            eventCipher = null
            safeClose(socket)
            if (!closed.get()) close()
        }
    }

    private fun spawnEvent(name: String, body: () -> Unit) {
        val thread = Thread(body, name).apply { isDaemon = true }
        eventThreads.add(thread)
        thread.start()
    }

    private companion object {
        const val TAG = "xcertplay-usb"

        const val TOUCH_SLOW_LOG_WINDOW_NS = 5_000_000_000L
        const val MAX_SLOW_TOUCH_LOGS = 3
        const val PLIST_CONTENT_TYPE = "application/x-apple-binary-plist"
        const val PAIRING_CONTENT_TYPE = "application/pairing+tlv8"
        const val OCTET_CONTENT_TYPE = "application/octet-stream"

        const val STREAM_TYPE_MAIN_SCREEN = 110
        const val STREAM_TYPE_ALT_SCREEN = 111
        const val STREAM_TYPE_MAIN_AUDIO = 100
        const val STREAM_TYPE_ALT_AUDIO = 101
        const val STREAM_TYPE_MAIN_HIGH_AUDIO = 102
        const val STREAM_TYPE_DATA = 130

        private val AUDIO_STREAM_TYPES =
            setOf(STREAM_TYPE_MAIN_AUDIO, STREAM_TYPE_ALT_AUDIO, STREAM_TYPE_MAIN_HIGH_AUDIO)

        const val SIRI_AUDIO_RESTORE_TIMEOUT_MS = 20_000L

        const val READ_CHUNK_BYTES = 16 * 1024
        const val EVENT_READY_POLL_MILLIS = 25L
        const val NANOS_PER_MILLISECOND = 1_000_000L

        const val KEEPALIVE_SO_TIMEOUT_MILLIS = 500
        const val KEEPALIVE_MAX_CONSECUTIVE_FAILURES = 3

        const val KEEPALIVE_PERIOD_MILLIS = 5_000L

        const val KEEPALIVE_TIMEOUT_MILLIS = KEEPALIVE_PERIOD_MILLIS * 3

        const val KEEPALIVE_TIMEOUT_TEARDOWN_ENABLED = false
        private const val KEEPALIVE_TIMEOUT_NANOS = KEEPALIVE_TIMEOUT_MILLIS * 1_000_000L
    }
}

internal fun safeClose(closeable: Closeable?) {
    try {
        closeable?.close()
    } catch (_: Exception) {

    }
}

internal fun safeClose(socket: Socket?) {
    try {
        socket?.close()
    } catch (_: Exception) {

    }
}

internal fun safeClose(server: ServerSocket?) {
    try {
        server?.close()
    } catch (_: Exception) {

    }
}

internal fun safeClose(datagramSocket: DatagramSocket?) {
    try {
        datagramSocket?.close()
    } catch (_: Exception) {

    }
}

private fun ByteArray.toHex(): String =
    joinToString(separator = "") { byte -> "%02x".format(byte.toInt() and 0xff) }

private fun asMap(value: Any?): Map<String, Any?>? {
    val map = value as? Map<*, *> ?: return null
    val result = LinkedHashMap<String, Any?>(map.size)
    for ((key, entry) in map) result[key.toString()] = entry
    return result
}

private fun string(value: Any?): String = value as? String ?: ""

private fun long(value: Any?): Long? = (value as? Number)?.toLong()

internal const val AIRPLAY_HANDSHAKE_ZERO_BYTE_TIMEOUT_MILLIS = 30_000
