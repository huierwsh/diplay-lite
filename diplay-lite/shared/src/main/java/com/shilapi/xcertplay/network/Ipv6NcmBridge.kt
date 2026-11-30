package com.shilapi.xcertplay.network

import android.os.ParcelFileDescriptor
import android.util.Log
import com.shilapi.xcertplay.transport.EthernetIpv6Codec
import com.shilapi.xcertplay.transport.NcmUsbBridge
import java.io.Closeable
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.net.InetAddress
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.LockSupport

class Ipv6NcmBridge(
    private val ncm: NcmUsbBridge,
    private val tun: ParcelFileDescriptor,
    private val hostMac: ByteArray,
    private val onError: (Throwable) -> Unit,

    private val onDiagnostic: (String) -> Unit = {},

    private val stallFatalMillis: Long = STALL_FATAL_MILLIS,

    private val usbmuxAlive: () -> Boolean = { false },
) : Closeable {
    init {
        require(hostMac.size == EthernetIpv6Codec.MAC_BYTES) { "hostMac must be 6 bytes" }
    }

    @Volatile
    private var peerMac: ByteArray? = null
    private var loggedInbound = false
    private var loggedOutbound = false
    private var loggedWaitingForPeer = false

    private var inboundLogBudget = 4000
    private var nonIpv6DropCount = 0
    private var outboundLogBudget = 24
    private val running = AtomicBoolean(false)
    private lateinit var ncmToTunThread: Thread
    private lateinit var tunToNcmThread: Thread

    private var tunOutput: FileOutputStream? = null

    @Volatile
    var inboundFrameTap: ((ByteArray) -> Unit)? = null

    fun start() {
        check(running.compareAndSet(false, true)) { "bridge is already started" }
        tunOutput = FileOutputStream(tun.fileDescriptor)
        ncmToTunThread = Thread(::runNcmToTun, "ncm-ipv6-in").apply {
            isDaemon = true
            start()
        }
        tunToNcmThread = Thread(::runTunToNcm, "ncm-ipv6-out").apply {
            isDaemon = true
            start()
        }
    }

    override fun close() {
        if (!running.compareAndSet(true, false)) return

        runCatching { tunOutput?.write(DUMMY_TUN_PACKET) }
        runCatching { ncm.close() }
        runCatching { tunOutput?.close() }
        runCatching { tun.close() }
        join(ncmToTunThread)
        join(tunToNcmThread)
    }

    private fun runNcmToTun() {
        val output = FileOutputStream(tun.fileDescriptor)

        var lastFrameAt = System.nanoTime()
        var windowStart = 0L
        var framesThisWindow = 0
        var streamingSeen = false
        var clearHaltSent = false
        try {
            while (running.get()) {
                val frame = ncm.recv(READ_TIMEOUT_MILLIS)
                if (frame == null) {
                    if (streamingSeen) {
                        val idleMs = (System.nanoTime() - lastFrameAt) / 1_000_000L
                        if (idleMs > STALL_CLEAR_HALT_MILLIS && !clearHaltSent) {
                            clearHaltSent = true
                            onDiagnostic("ncm inbound stalled ${idleMs}ms mid-stream; attempting clear halt")
                            ncm.clearHaltInEndpoints()
                        }

                        val fatalThreshold =
                            if (usbmuxAlive()) stallFatalMillis
                            else maxOf(stallFatalMillis, STALL_GRACE_CONTROL_DEAD_MILLIS)
                        if (idleMs > fatalThreshold) {
                            onDiagnostic(
                                "ncm inbound stalled ${idleMs}ms mid-stream; closing bridge " +
                                    "(usbmuxAlive=${usbmuxAlive()} threshold=${fatalThreshold}ms)",
                            )
                            onError(IOException("ncm inbound stalled ${idleMs}ms mid-stream (usb wedge)"))
                            close()
                            return
                        }
                    }
                    continue
                }
                lastFrameAt = System.nanoTime()
                val nowMs = System.nanoTime() / 1_000_000L
                if (nowMs - windowStart >= 1_000) {
                    windowStart = nowMs
                    framesThisWindow = 0
                }
                framesThisWindow++
                if (!streamingSeen && framesThisWindow >= STREAMING_FRAMES_PER_WINDOW) {
                    streamingSeen = true
                    onDiagnostic("ncm streaming detected; inbound stall watchdog armed")
                }
                val ipv6 = EthernetIpv6Codec.parseIpv6View(frame)
                if (ipv6 == null) {

                    nonIpv6DropCount++
                    if (nonIpv6DropCount <= 64) {
                        val head = frame.take(20).joinToString("") { "%02x".format(it) }
                        Log.i(TAG, "ncm non-ipv6 frame #%d size=%d head=%s".format(nonIpv6DropCount, frame.size, head))
                    }
                    continue
                }
                peerMac = ipv6.sourceMac
                if (!loggedInbound) {
                    loggedInbound = true
                    Log.i(
                        TAG,
                        "ncm first inbound ipv6 bytes=${ipv6.payloadLength} " +
                            "peer=${ipv6.sourceMac.macString()}",
                    )
                }
                if (inboundLogBudget > 0) {
                    inboundLogBudget--
                    Log.i(TAG, "ncm inbound ${frame.summary(ipv6.payloadOffset)}")
                }
                inboundFrameTap?.invoke(frame)
                output.write(frame, ipv6.payloadOffset, ipv6.payloadLength)
            }
        } catch (error: IOException) {
            if (running.get()) onError(error)
        } catch (error: RuntimeException) {
            if (running.get()) onError(error)
        }
    }

    private fun runTunToNcm() {
        val input = FileInputStream(tun.fileDescriptor)
        val buffer = ByteArray(TUN_READ_BYTES)
        try {
            while (running.get()) {
                val length = input.read(buffer)
                if (length == -1) {
                    if (running.get()) onError(IOException("NCM IPv6 tunnel closed"))
                    return
                }

                if (length == 0) {
                    LockSupport.parkNanos(ZERO_READ_BACKOFF_NANOS)
                    continue
                }
                val tunPacket = buffer.copyOf(length)

                if (!running.get()) return
                val ipv6 = EthernetIpv6Codec.addNeighborAdvertisementTargetMac(tunPacket, hostMac)
                if (ipv6.size != tunPacket.size) {
                    Log.i(TAG, "ncm added target-link-layer option to neighbor advertisement")
                }
                if (outboundLogBudget > 0) {
                    outboundLogBudget--
                    Log.i(TAG, "ncm outbound ${ipv6.summary(0)}")
                }
                val multicastMac = EthernetIpv6Codec.multicastDestinationMac(ipv6)
                val mac = multicastMac ?: peerMac
                if (mac == null) {
                    if (!loggedWaitingForPeer) {
                        loggedWaitingForPeer = true
                        Log.i(TAG, "ncm deferred outbound unicast bytes=$length until peer MAC is learned")
                    }
                    continue
                }
                if (!loggedOutbound) {
                    loggedOutbound = true
                    Log.i(
                        TAG,
                        "ncm first outbound ipv6 bytes=$length destination=${mac.macString()} multicast=${multicastMac != null}",
                    )
                }
                val frame = EthernetIpv6Codec.build(hostMac, mac, ipv6)
                ncm.send(frame, WRITE_TIMEOUT_MILLIS)
            }
        } catch (error: IOException) {
            if (running.get()) onError(error)
        } catch (error: RuntimeException) {
            if (running.get()) onError(error)
        }
    }

    private fun join(thread: Thread) {
        if (thread === Thread.currentThread()) return
        try {
            thread.join(JOIN_TIMEOUT_MILLIS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        if (thread.isAlive) thread.interrupt()
    }

    private fun ByteArray.macString(): String =
        joinToString(":") { byte -> "%02x".format(byte.toInt() and 0xff) }

    private fun ByteArray.summary(offset: Int): String {
        val payloadBytes = size - offset
        if (payloadBytes < 40) return "truncated bytes=$payloadBytes"
        val source = InetAddress.getByAddress(copyOfRange(offset + 8, offset + 24)).hostAddress
        val destination = InetAddress.getByAddress(copyOfRange(offset + 24, offset + 40)).hostAddress
        val nextHeader = this[offset + 6].toInt() and 0xff
        val detail = when {
            nextHeader == 6 && payloadBytes >= 44 -> " tcp=${u16(offset + 40)}->${u16(offset + 42)}"
            nextHeader == 17 && payloadBytes >= 44 -> " udp=${u16(offset + 40)}->${u16(offset + 42)}"
            nextHeader == 58 && payloadBytes >= 41 -> " icmp6=${this[offset + 40].toInt() and 0xff}"
            else -> ""
        }
        return "bytes=$payloadBytes src=$source dst=$destination next=$nextHeader$detail"
    }

    private fun ByteArray.u16(offset: Int): Int =
        ((this[offset].toInt() and 0xff) shl 8) or (this[offset + 1].toInt() and 0xff)

    private companion object {
        const val TAG = "xcertplay-usb"
        const val READ_TIMEOUT_MILLIS = 1_000L
        const val WRITE_TIMEOUT_MILLIS = 2_000
        const val TUN_READ_BYTES = 4_096
        const val ZERO_READ_BACKOFF_NANOS = 1_000_000L
        const val JOIN_TIMEOUT_MILLIS = 2_000L

        val DUMMY_TUN_PACKET = ByteArray(40).apply {
            this[0] = 0x60
            this[6] = 0x3b
            this[7] = 0x01
            this[8] = 0xfe.toByte()
            this[9] = 0x80.toByte()
            this[23] = 0x02
            this[24] = 0xff.toByte()
            this[25] = 0x02
            this[39] = 0x01
        }

        const val STREAMING_FRAMES_PER_WINDOW = 40
        const val STALL_CLEAR_HALT_MILLIS = 2_500L
        const val STALL_FATAL_MILLIS = 6_000L

        const val STALL_GRACE_CONTROL_DEAD_MILLIS = 20_000L
    }
}
