package com.shilapi.xcertplay.transport

import java.io.Closeable
import java.io.IOException
import java.util.ArrayDeque
import kotlin.math.min

class Iap2LinkChannel private constructor(
    private val underlying: BlockingDuplexByteStream,
    private val linkConfig: Iap2LinkConfig,
    private val initiateNegotiation: Boolean,
    private val sendMarkerOnStart: Boolean = true,
) : Closeable {
    private data class Command(val control: ByteArray)

    private val lock = Object()
    private val commands = ArrayDeque<Command>()
    private var commandBytes = 0
    private val controls = ArrayDeque<ByteArray>()
    private var controlBytes = 0

    private var ready = false
    private var peerMaxControlPayloadBytes: Int? = null
    private var closing = false
    private var terminated = false
    private var terminalFailure: Throwable? = null
    private var streamCloseStarted = false

    private val linkTraceNotes = ArrayDeque<String>()
    private var workerStartNanos = 0L

    private val worker = Thread(::runPump, "xcertplay-iap2-link").apply {
        isDaemon = true
    }

    fun awaitReady(timeoutMillis: Long): Boolean {
        require(timeoutMillis >= 0) { "timeoutMillis must not be negative" }
        synchronized(lock) {
            waitFor(timeoutMillis) { (ready && !terminated) || terminated }
            throwTerminalFailureLocked()
            return ready && !terminated
        }
    }

    fun peerMaxControlPayloadBytes(): Int? = synchronized(lock) { peerMaxControlPayloadBytes }

    fun recentLinkTrace(): List<String> = synchronized(lock) { linkTraceNotes.toList() }

    private fun noteLink(event: String) = synchronized(lock) { noteLinkLocked(event) }

    private fun noteLinkLocked(event: String) {
        if (linkTraceNotes.size >= LINK_TRACE_MAX) linkTraceNotes.removeFirst()
        val elapsedMs = if (workerStartNanos == 0L) {
            0L
        } else {
            (System.nanoTime() - workerStartNanos) / NANOS_PER_MILLISECOND
        }
        linkTraceNotes += "+${elapsedMs}ms $event"
    }

    fun sendControl(bytes: ByteArray): Boolean {
        require(bytes.size <= Iap2LinkEngine.MAX_PAYLOAD_BYTES) {
            "iAP2 control payload exceeds ${Iap2LinkEngine.MAX_PAYLOAD_BYTES} bytes"
        }
        val copy = bytes.copyOf()
        synchronized(lock) {
            if (terminated || closing) return false
            return enqueueCommandLocked(copy)
        }
    }

    internal fun sendControlAwaitCapacity(bytes: ByteArray, timeoutMillis: Long): Boolean {
        require(bytes.size <= Iap2LinkEngine.MAX_PAYLOAD_BYTES) {
            "iAP2 control payload exceeds ${Iap2LinkEngine.MAX_PAYLOAD_BYTES} bytes"
        }
        require(timeoutMillis >= 0) { "timeoutMillis must not be negative" }
        val copy = bytes.copyOf()
        synchronized(lock) {
            waitFor(timeoutMillis) {
                terminated || closing || hasCommandCapacityLocked(copy.size)
            }
            throwTerminalFailureLocked()
            if (terminated || closing) return false
            return enqueueCommandLocked(copy)
        }
    }

    fun recvControl(timeoutMillis: Long): ByteArray? {
        require(timeoutMillis >= 0) { "timeoutMillis must not be negative" }
        synchronized(lock) {
            waitFor(timeoutMillis) { controls.isNotEmpty() || terminated }
            throwTerminalFailureLocked()
            if (controls.isEmpty()) return null
            val bytes = controls.removeFirst()
            controlBytes -= bytes.size
            return bytes
        }
    }

    override fun close() {
        synchronized(lock) {
            if (!closing) {
                closing = true
                terminalLocked(null)
            }
        }

        var failure = closeUnderlyingOnce()
        if (failure != null) {
            synchronized(lock) {
                terminalFailure = combineFailures(terminalFailure, failure)
                lock.notifyAll()
            }
        }

        synchronized(lock) {
            lock.notifyAll()
        }
        try {

            worker.join(CLOSE_JOIN_MILLIS)
        } catch (interrupted: InterruptedException) {
            Thread.currentThread().interrupt()
            failure = combineFailures(failure, interrupted)
        }
        if (worker.isAlive) {
            failure = combineFailures(failure, IOException("iAP2 link worker did not stop after close"))
        }
        synchronized(lock) {
            failure = combineFailures(failure, terminalFailure)
        }
        val toThrow = failure
        if (toThrow != null) throw toThrow
    }

    private fun runPump() {
        val engine = Iap2LinkEngine(linkConfig)
        try {
            workerStartNanos = System.nanoTime()
            noteLink("start initiator=$initiateNegotiation marker=$sendMarkerOnStart")
            engine.start(
                wiredInitiator = initiateNegotiation,
                nowMillis = nowMillis(),
                sendMarker = sendMarkerOnStart,
            )
            while (!isClosing()) {
                drainCommands(engine)
                engine.advanceTime(nowMillis())
                flush(engine)
                if (!drainEvents(engine)) return
                if (isClosing()) return

                val next = engine.nextDeadlineMillis()
                val waitMillis = min(
                    RECEIVE_POLL_MILLIS,
                    next?.let { (it - nowMillis()).coerceAtLeast(0) } ?: RECEIVE_POLL_MILLIS,
                ).coerceAtLeast(MINIMUM_RECEIVE_POLL_MILLIS)
                val received = underlying.recv(RECEIVE_CHUNK_BYTES, waitMillis)
                if (isClosing()) return
                when {
                    received == null -> Unit
                    received.isEmpty() -> {
                        noteLink("rx EOF (peer closed stream)")
                        engine.feedEof()
                    }
                    else -> {
                        noteLink("rx ${received.size}B")
                        engine.feed(received, nowMillis())
                    }
                }
            }
            finish(null)
        } catch (failure: Throwable) {
            noteLink("worker failure: ${failure.message ?: failure.javaClass.simpleName}")
            if (failure is Error) {
                finish(failure)
                throw failure
            }
            if (isClosing()) finish(null) else finish(failure)
        }
    }

    private fun drainCommands(engine: Iap2LinkEngine) {
        while (engine.writable()) {
            val command = synchronized(lock) {
                if (commands.isEmpty()) {
                    null
                } else {
                    commands.removeFirst().also {
                        commandBytes -= it.control.size
                        lock.notifyAll()
                    }
                }
            } ?: return
            engine.sendControl(command.control, nowMillis())
            if (isClosing()) return
        }
    }

    private fun flush(engine: Iap2LinkEngine) {
        val bytes = engine.takeOutput()
        if (bytes.isNotEmpty()) {
            noteLink("tx ${bytes.size}B")
            underlying.send(bytes)
        }
    }

    private fun drainEvents(engine: Iap2LinkEngine): Boolean {
        while (true) {
            when (val event = engine.pollEvent() ?: return true) {
                is Iap2LinkEngine.Event.Writable -> synchronized(lock) {
                    if (event.value) {

                        peerMaxControlPayloadBytes = engine.peerSynchronization().maxLength - 10
                    }
                    ready = event.value && !terminated
                    noteLinkLocked("ready=${event.value} peerMax=$peerMaxControlPayloadBytes")
                    lock.notifyAll()
                }

                is Iap2LinkEngine.Event.Control -> {
                    val overflow = synchronized(lock) {
                        if (controls.size >= MAX_PENDING_CONTROLS ||
                            event.bytes.size > MAX_PENDING_CONTROL_BYTES - controlBytes
                        ) {
                            true
                        } else {
                            controls += event.bytes
                            controlBytes += event.bytes.size
                            lock.notifyAll()
                            false
                        }
                    }
                    if (overflow) {
                        finish(IOException("iAP2 received-control queue limit exceeded"))
                        return false
                    }
                }

                is Iap2LinkEngine.Event.Dead -> {
                    finish(IOException(event.reason ?: "iAP2 link ended"))
                    return false
                }
            }
        }
    }

    private fun finish(failure: Throwable?) {
        synchronized(lock) {
            finishLocked(failure)
        }
        closeUnderlyingOnce()?.let { closeFailure ->
            synchronized(lock) {
                terminalFailure = combineFailures(terminalFailure, closeFailure)
                lock.notifyAll()
            }
        }
    }

    private fun finishLocked(failure: Throwable?) {
        if (!terminated) terminalLocked(failure) else if (failure != null) {
            terminalFailure = combineFailures(terminalFailure, failure)
            lock.notifyAll()
        }
    }

    private fun terminalLocked(failure: Throwable?) {
        val first = !terminated
        terminated = true
        ready = false
        commands.clear()
        commandBytes = 0
        controls.clear()
        controlBytes = 0
        if (first) noteLinkLocked("terminal: ${failure?.message ?: "closed"}")
        terminalFailure = combineFailures(terminalFailure, failure)
        lock.notifyAll()
    }

    private fun throwTerminalFailureLocked() {
        terminalFailure?.let { throw it }
    }

    private fun isClosing(): Boolean = synchronized(lock) { closing || terminated }

    private fun closeUnderlyingOnce(): Throwable? {
        synchronized(lock) {
            if (streamCloseStarted) return null
            streamCloseStarted = true
        }
        return try {
            underlying.close()
            null
        } catch (failure: Throwable) {
            failure
        }
    }

    private fun hasCommandCapacityLocked(bytes: Int): Boolean =
        commands.size < MAX_PENDING_COMMANDS && bytes <= MAX_PENDING_COMMAND_BYTES - commandBytes

    private fun enqueueCommandLocked(bytes: ByteArray): Boolean {
        if (!hasCommandCapacityLocked(bytes.size)) return false
        commands += Command(bytes)
        commandBytes += bytes.size
        lock.notifyAll()
        return true
    }

    private fun waitFor(timeoutMillis: Long, readyPredicate: () -> Boolean): Boolean {
        if (readyPredicate()) return true
        if (timeoutMillis == 0L) return false
        val budgetNanos = timeoutMillis.coerceAtMost(MAX_WAIT_MILLIS) * NANOS_PER_MILLISECOND
        val startedNanos = System.nanoTime()
        while (!readyPredicate()) {
            val elapsedNanos = System.nanoTime() - startedNanos
            if (elapsedNanos >= budgetNanos) return false
            val remainingNanos = budgetNanos - elapsedNanos
            try {
                lock.wait(
                    remainingNanos / NANOS_PER_MILLISECOND,
                    (remainingNanos % NANOS_PER_MILLISECOND).toInt(),
                )
            } catch (interrupted: InterruptedException) {
                Thread.currentThread().interrupt()
                return false
            }
        }
        return true
    }

    private fun combineFailures(first: Throwable?, second: Throwable?): Throwable? {
        if (first == null) return second
        if (second == null) return first
        return if (second is Error) second else first
    }

    companion object {
        private const val RECEIVE_CHUNK_BYTES = 8_192
        private const val RECEIVE_POLL_MILLIS = 100L
        private const val MINIMUM_RECEIVE_POLL_MILLIS = 1L

        private const val CLOSE_JOIN_MILLIS = 3_000L
        private const val NANOS_PER_MILLISECOND = 1_000_000L
        private const val MAX_WAIT_MILLIS = Long.MAX_VALUE / NANOS_PER_MILLISECOND
        private const val MAX_PENDING_COMMANDS = 64
        private const val MAX_PENDING_COMMAND_BYTES = 1_048_576
        private const val MAX_PENDING_CONTROLS = 64
        private const val MAX_PENDING_CONTROL_BYTES = 1_048_576
        private const val LINK_TRACE_MAX = 48

        private val WIRED_LINK_CONFIG = Iap2LinkConfig(
            maxOutgoing = 4,
            controlSessionVersion = 2,
            zeroAcknowledgements = true,
        )
        private val WIRELESS_LINK_CONFIG = Iap2LinkConfig(
            maxOutgoing = 4,
            controlSessionVersion = 2,
        )

        fun open(underlying: BlockingDuplexByteStream): Iap2LinkChannel =
            Iap2LinkChannel(underlying, WIRED_LINK_CONFIG, initiateNegotiation = true)
                .also { it.worker.start() }

        fun openWireless(underlying: BlockingDuplexByteStream): Iap2LinkChannel =
            Iap2LinkChannel(underlying, WIRELESS_LINK_CONFIG, initiateNegotiation = false)
                .also { it.worker.start() }

        fun openWirelessProbe(underlying: BlockingDuplexByteStream, probeMode: Int): Iap2LinkChannel =
            when (probeMode) {
                1 -> Iap2LinkChannel(
                    underlying,
                    WIRELESS_LINK_CONFIG,
                    initiateNegotiation = false,
                    sendMarkerOnStart = false,
                )
                2 -> Iap2LinkChannel(underlying, WIRELESS_LINK_CONFIG, initiateNegotiation = true)
                else -> Iap2LinkChannel(underlying, WIRELESS_LINK_CONFIG, initiateNegotiation = false)
            }.also { it.worker.start() }

        fun openTunnel(underlying: BlockingDuplexByteStream): Iap2LinkChannel =
            Iap2LinkChannel(underlying, WIRED_LINK_CONFIG, initiateNegotiation = true)
                .also { it.worker.start() }

        private fun nowMillis(): Long = System.nanoTime() / NANOS_PER_MILLISECOND
    }
}
