package com.shilapi.xcertplay.transport

import android.annotation.TargetApi
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbRequest
import android.os.Build
import android.os.Environment
import android.util.Log
import com.shilapi.xcertplay.CarPlayFailureClass
import com.shilapi.xcertplay.usbbt.UsbBtResetCounter
import java.io.Closeable
import java.io.File
import java.io.FileWriter
import java.nio.ByteBuffer
import java.util.ArrayDeque
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean

internal object NcmClaimTrace {
    private val lock = Any()
    private var warned = false

    fun trace(message: String) {
        synchronized(lock) {
            try {
                val dir = File(Environment.getExternalStorageDirectory(), "DiPlayLite")
                if (!dir.exists() && !dir.mkdirs()) return
                FileWriter(File(dir, "ncm-claim-debug.txt"), true).use { writer ->
                    val ts = java.text.SimpleDateFormat("MM-dd HH:mm:ss.SSS", java.util.Locale.US)
                        .format(java.util.Date())
                    writer.write("$ts $message\n")
                }
            } catch (_: Throwable) {
                warned = true
            }
        }
    }
}

class NcmUsbBridge internal constructor(
    private val connection: UsbDeviceConnection,
    private val outEndpoint: UsbEndpoint,
    private val inEndpoint: UsbEndpoint,
    private val statusEndpoint: UsbEndpoint?,
    private val claimedInterfaces: List<UsbInterface>,
    descriptorHostMac: ByteArray?,

    private val ownsConnection: Boolean = true,
) : Closeable {
    private val descriptorMac = descriptorHostMac?.copyOf()
    val hostMac: ByteArray? get() = descriptorMac?.copyOf()
    private val stateLock = Any()
    private val readLock = Any()
    private val writeLock = Any()
    private var closed = false
    private var failure: IphoneUsbException? = null
    private var sequence = 0
    private var loggedWriteTimeout = false
    private val frames = ArrayDeque<ByteArray>()
    private var queuedBytes = 0
    private var buffered = ByteArray(0)
    private var bufferedSize = 0

    private var resyncCount = 0
    private var resyncStreakStartNanos = 0L

    private val recentBlocks = ArrayDeque<String>()
    private val recentReads = ArrayDeque<Int>()
    private val readBuffer = ByteArray(READ_CHUNK_BYTES)

    @Volatile
    private var permanentSyncRead = false
    private var asyncQueueFailures = 0

    private val asyncRead = ownsConnection && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
    private val directReadBuffer = ByteBuffer.allocateDirect(READ_CHUNK_BYTES)
    private var readRequest: UsbRequest? = null
    private var readQueued = false
    private val statusRunning = AtomicBoolean(statusEndpoint != null)
    private val statusThread = statusEndpoint?.let { endpoint ->
        Thread({ drainStatus(endpoint) }, "ncm-status-in").apply {
            isDaemon = true
            start()
        }
    }

    fun send(frame: ByteArray, timeoutMillis: Int) = synchronized(writeLock) {
        checkOpen()
        require(timeoutMillis > 0) { "timeoutMillis must be positive" }

        PcapTap.writeFrame(frame, PcapTap.DIR_OUTBOUND)
        val sequence = synchronized(stateLock) {
            checkOpenLocked()
            this.sequence.also { this.sequence = (this.sequence + 1) and 0xffff }
        }
        val block = Ntb16Codec.build(frame, sequence)
        val transferred = connection.bulkTransfer(outEndpoint, block, block.size, timeoutMillis)

        if (transferred <= 0) {
            if (!loggedWriteTimeout) {
                loggedWriteTimeout = true
                Log.i(IphoneCarPlayConfiguration.TAG, "ncm bulk-out not ready; retaining bridge for retry")
            }
            return@synchronized
        }
        if (transferred != block.size) {
            throw IphoneUsbException.DeviceUnavailable(
                "NCM write transferred $transferred of ${block.size} bytes",
            )
        }
        if (loggedWriteTimeout) {
            loggedWriteTimeout = false
            Log.i(IphoneCarPlayConfiguration.TAG, "ncm bulk-out became ready")
        }
    }

    fun recv(timeoutMillis: Long): ByteArray? {
        require(timeoutMillis > 0) { "timeoutMillis must be positive" }
        synchronized(readLock) {
            checkOpen()
            if (frames.isNotEmpty()) return pollFrame()

            val deadline = System.nanoTime() + timeoutMillis * NANOS_PER_MILLISECOND
            while (true) {
                drainFrames()
                if (frames.isNotEmpty()) return pollFrame()
                val remainingNanos = deadline - System.nanoTime()
                if (remainingNanos <= 0) return null
                val chunkLength =
                    readChunk((remainingNanos + NANOS_PER_MILLISECOND - 1) / NANOS_PER_MILLISECOND)
                        ?: continue
                appendBuffered(readBuffer, chunkLength)
            }
        }
    }

    override fun close() {
        statusRunning.set(false)
        val requestToClose = synchronized(stateLock) {
            if (closed) return
            closed = true
            readRequest
        }

        runCatching { requestToClose?.cancel() }
        statusThread?.let { thread ->
            thread.interrupt()
            try {
                thread.join(STATUS_POLL_TIMEOUT_MILLIS + 250L)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
        for (usbInterface in claimedInterfaces.asReversed()) {
            try {
                connection.releaseInterface(usbInterface)
            } catch (_: RuntimeException) {

            }
        }
        if (ownsConnection) connection.close()

        if (asyncRead) runCatching { requestToClose?.close() }
    }

    fun clearHaltInEndpoints() {
        synchronized(stateLock) {
            if (closed) return
            runCatching {
                connection.controlTransfer(
                     0x02,
                     0x01,
                     0x0000,
                     inEndpoint.address,
                     null,
                     0,
                     100,
                )
            }
        }
    }

    private fun drainStatus(endpoint: UsbEndpoint) {
        val buffer = ByteArray(endpoint.maxPacketSize.coerceAtLeast(64))
        var loggedFirst = false
        while (statusRunning.get()) {

            val transferred = try {
                connection.bulkTransfer(endpoint, buffer, buffer.size, STATUS_POLL_TIMEOUT_MILLIS)
            } catch (_: RuntimeException) {
                return
            }
            if (transferred <= 0) {
                try {
                    Thread.sleep(STATUS_POLL_INTERVAL_MILLIS)
                } catch (_: InterruptedException) {
                    return
                }
                continue
            }
            if (!loggedFirst) {
                loggedFirst = true
                Log.i(
                    IphoneCarPlayConfiguration.TAG,
                    "ncm status notification bytes=$transferred data=${buffer.copyOf(transferred).hex(32)}",
                )
            }
        }
    }

    private fun ByteArray.hex(limit: Int): String =
        take(limit).joinToString("") { byte -> "%02x".format(byte.toInt() and 0xff) }

    private fun drainFrames() {
        while (true) {
            if (bufferedSize < 12) return
            if (readU32(buffered, 0) != Ntb16Codec.NTH16_SIG) {

                val nowNanos = System.nanoTime()
                if (resyncStreakStartNanos == 0L ||
                    nowNanos - resyncStreakStartNanos > RESYNC_STREAK_RESET_NANOS
                ) {
                    resyncCount = 0
                    resyncStreakStartNanos = nowNanos
                }
                if (++resyncCount > RESYNC_STORM_LIMIT) {
                    throw failSession("NTB16 resync storm ($resyncCount)")
                }
                val resynced = resyncToNth16Signature()
                if (!resynced) return
                continue
            }
            val blockLength = readU16(buffered, 8)
            if (blockLength < 28) throw failSession("Invalid NTB16 block length $blockLength")

            if (bufferedSize <= blockLength) return
            var wireLength = blockLength
            if (buffered[blockLength].toInt() == 0) {
                var padEnd = blockLength
                val padLimit = minOf(bufferedSize, blockLength + USB_PACKET_SIZE)
                while (padEnd < padLimit && buffered[padEnd].toInt() == 0) padEnd++
                if (padEnd >= bufferedSize) return
                wireLength = padEnd
            }
            for (frame in Ntb16Codec.parse(buffered, 0, blockLength)) enqueueFrame(frame)
            val remaining = bufferedSize - wireLength

            if (recentBlocks.size >= 8) recentBlocks.removeFirst()
            recentBlocks.addLast(
                "seq=${readU16(buffered, 6)} len=$blockLength wire=$wireLength " +
                    "pad=${wireLength - blockLength} t=${System.nanoTime() / 1000_000 % 100_000}",
            )
            buffered.copyInto(buffered, 0, wireLength, bufferedSize)
            bufferedSize = remaining
        }
    }

    private fun resyncToNth16Signature(): Boolean {
        for (i in 1..bufferedSize - NTH16_SIG_BYTES) {
            if (readU32(buffered, i) == Ntb16Codec.NTH16_SIG) {
                Log.w(
                    IphoneCarPlayConfiguration.TAG,
                    "ncm ntb16 resync #$resyncCount: dropped $i misaligned bytes " +
                        "(head=${buffered.hex(minOf(i, 32))}) " +
                        "newSeq=${readU16(buffered, i + 6)} newLen=${readU16(buffered, i + 8)} " +
                        "next16=${buffered.copyOfRange(i, minOf(i + 16, bufferedSize)).hex(16)} " +
                        "recent=[${recentBlocks.joinToString("; ")}] " +
                        "reads=$recentReads",
                )
                buffered.copyInto(buffered, 0, i, bufferedSize)
                bufferedSize -= i
                return true
            }
        }
        val keep = minOf(NTH16_SIG_BYTES - 1, bufferedSize)
        buffered.copyInto(buffered, 0, bufferedSize - keep, bufferedSize)
        bufferedSize = keep
        return false
    }

    private fun appendBuffered(source: ByteArray, length: Int) {
        if (recentReads.size >= 16) recentReads.removeFirst()
        recentReads.addLast(length)
        val required = bufferedSize + length
        if (required > buffered.size) {
            val capacity = maxOf(required, maxOf(READ_CHUNK_BYTES, buffered.size * 2))
            val grown = ByteArray(capacity)
            buffered.copyInto(grown, 0, 0, bufferedSize)
            buffered = grown
        }
        source.copyInto(buffered, bufferedSize, 0, length)
        bufferedSize += length
    }

    private fun enqueueFrame(frame: ByteArray) {
        if (frames.size >= MAX_QUEUED_FRAMES || queuedBytes + frame.size > MAX_QUEUED_BYTES) {
            throw failSession("NCM frame queue exceeded its bounds")
        }
        frames.addLast(frame)
        queuedBytes += frame.size
    }

    private fun pollFrame(): ByteArray {
        val frame = frames.removeFirst()
        queuedBytes -= frame.size

        PcapTap.writeFrame(frame, PcapTap.DIR_INBOUND)
        return frame
    }

    private fun readChunk(timeoutMillis: Long): Int? {
        checkOpen()
        return if (asyncRead && !permanentSyncRead) readChunkAsync(timeoutMillis) else readChunkSync(timeoutMillis)
    }

    private fun readChunkSync(timeoutMillis: Long): Int? {
        val transferred = try {
            connection.bulkTransfer(inEndpoint, readBuffer, readBuffer.size, timeoutMillis.coerceAtLeast(1).toInt())
        } catch (error: RuntimeException) {
            throw failSession("NCM read failed", error)
        }
        if (transferred <= 0) return null

        try {
            Thread.sleep(READ_SETTLE_MILLIS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        return transferred
    }

    @TargetApi(26)
    private fun readChunkAsync(timeoutMillis: Long): Int? {
        var queueFailed = false
        val request = try {

            synchronized(stateLock) {
                checkOpenLocked()
                val current = readRequest ?: UsbRequest().also {
                    if (!it.initialize(connection, inEndpoint)) {
                        it.close()
                        throw failSession("Android could not initialize the NCM read request")
                    }
                    readRequest = it
                }
                if (!readQueued) {
                    directReadBuffer.clear()

                    val queued = try {
                        current.queue(directReadBuffer)
                    } catch (_: RuntimeException) {
                        false
                    }
                    if (!queued) {
                        asyncQueueFailures += 1

                        if (asyncQueueFailures == 1) {
                            Log.i(
                                IphoneCarPlayConfiguration.TAG,
                                "ncm async queue unavailable; sync fallback engaged this round",
                            )
                        }
                        if (asyncQueueFailures >= ASYNC_QUEUE_FAILURE_LIMIT && !permanentSyncRead) {
                            permanentSyncRead = true
                            Log.w(
                                IphoneCarPlayConfiguration.TAG,
                                "ncm async queue keeps failing (x$asyncQueueFailures); degrading to sync reads",
                            )
                        }
                        queueFailed = true
                    } else {
                        asyncQueueFailures = 0
                        readQueued = true
                    }
                }
                if (queueFailed) null else current
            }
        } catch (error: RuntimeException) {
            throw failSession("NCM read failed", error)
        }
        if (request == null) return readChunkSync(timeoutMillis)
        try {
            val completed = try {
                connection.requestWait(timeoutMillis.coerceAtLeast(1))
            } catch (_: TimeoutException) {

                return null
            } ?: throw failSession("Android returned no NCM read request")
            if (completed !== request) throw failSession("Android completed an unexpected NCM request")
            readQueued = false
            val transferred = directReadBuffer.position()
            if (transferred <= 0) return null
            directReadBuffer.flip()
            directReadBuffer.get(readBuffer, 0, transferred)
            return transferred
        } catch (error: IphoneUsbException) {
            throw error
        } catch (error: RuntimeException) {
            throw failSession("NCM read failed", error)
        }
    }

    private fun failSession(message: String, cause: Throwable? = null): IphoneUsbException.DeviceUnavailable {
        val error = IphoneUsbException.DeviceUnavailable(message, cause)
        synchronized(stateLock) {
            if (failure == null) failure = error
        }
        return error
    }

    private fun checkOpen() {
        synchronized(stateLock) { checkOpenLocked() }
    }

    private fun checkOpenLocked() {
        failure?.let { throw it }
        if (closed) throw IphoneUsbException.DeviceUnavailable("NCM bridge is closed")
    }

    private fun readU16(source: ByteArray, offset: Int): Int =
        (source[offset].toInt() and 0xff) or ((source[offset + 1].toInt() and 0xff) shl 8)

    private fun readU32(source: ByteArray, offset: Int): Int =
        (source[offset].toInt() and 0xff) or
            ((source[offset + 1].toInt() and 0xff) shl 8) or
            ((source[offset + 2].toInt() and 0xff) shl 16) or
            ((source[offset + 3].toInt() and 0xff) shl 24)

    companion object {

        private const val READ_CHUNK_BYTES = 16_384

        private const val READ_SETTLE_MILLIS = 1L
        private const val USB_PACKET_SIZE = 512
        private const val STATUS_POLL_TIMEOUT_MILLIS = 20
        private const val STATUS_POLL_INTERVAL_MILLIS = 500L
        private const val MAX_QUEUED_FRAMES = 256
        private const val MAX_QUEUED_BYTES = 1 shl 20
        private const val NANOS_PER_MILLISECOND = 1_000_000L

        private const val ALT_SETTING_ATTEMPTS = 5
        private const val ALT_SETTING_RETRY_MILLIS = 100L
        private const val ASYNC_QUEUE_FAILURE_LIMIT = 3

        private const val NTH16_SIG_BYTES = 4
        private const val RESYNC_STORM_LIMIT = 256
        private const val RESYNC_STREAK_RESET_NANOS = 30_000_000_000L

        private fun altOf(usbInterface: UsbInterface): Int =
            if (Build.VERSION.SDK_INT >= 24) usbInterface.alternateSetting else 0

        private fun parseNcmConfigValue(raw: ByteArray, controlId: Int, dataId: Int): Int {
            var off = 18
            var pendingConfigValue = -1
            var controlClass = -1
            var controlSub = -1
            var dataClass = -1
            while (off + 2 <= raw.size) {
                val len = raw[off].toInt() and 0xff
                if (len < 2 || off + len > raw.size) break
                when (raw[off + 1].toInt() and 0xff) {
                    0x02 -> if (len >= 9) {

                        if (pendingConfigValue >= 0 &&
                            controlClass == 2 && controlSub == 13 && dataClass == 10
                        ) {
                            return pendingConfigValue
                        }
                        pendingConfigValue = raw[off + 5].toInt() and 0xff
                        controlClass = -1
                        controlSub = -1
                        dataClass = -1
                    }
                    0x04 -> if (len >= 9) {
                        val num = raw[off + 2].toInt() and 0xff
                        if (num == controlId) {
                            controlClass = raw[off + 5].toInt() and 0xff
                            controlSub = raw[off + 6].toInt() and 0xff
                        }
                        if (num == dataId) {
                            dataClass = raw[off + 5].toInt() and 0xff
                        }
                    }
                }
                off += len
            }
            if (pendingConfigValue >= 0 &&
                controlClass == 2 && controlSub == 13 && dataClass == 10
            ) {
                return pendingConfigValue
            }
            return -1
        }

        private fun ByteArray.toHexString(): String = joinToString("") { "%02x".format(it) }

        private fun parseFirstConfigValue(raw: ByteArray): Int {
            if (raw.size < 18 + 9) return -1
            var off = 18
            while (off + 9 <= raw.size) {
                val len = raw[off].toInt() and 0xff
                if (len < 9) break
                val type = raw[off + 1].toInt() and 0xff
                if (type == 0x02) {
                    return raw[off + 5].toInt() and 0xff
                }
                off += len
            }
            return -1
        }

        private fun nativeForceClaim(connection: UsbDeviceConnection, interfaceId: Int): Int {
            if (Build.VERSION.SDK_INT > Build.VERSION_CODES.P) return -1
            val fd = runCatching { connection.fileDescriptor }.getOrDefault(-1)
            if (fd < 0 || !LegacyUsbHostNative.available) return -1
            val errno = try {
                LegacyUsbHostNative.forceClaim(fd, interfaceId)
            } catch (_: LinkageError) {
                return -1
            }
            Log.i(
                IphoneCarPlayConfiguration.TAG,
                "usbfs force-claim iface=$interfaceId errno=$errno",
            )
            return errno
        }

        private fun nativeSetInterface(
            connection: UsbDeviceConnection,
            interfaceId: Int,
            alternateSetting: Int,
        ): Boolean {
            return nativeSetInterfaceErrno(connection, interfaceId, alternateSetting) == 0
        }

        private fun nativeSetInterfaceErrno(
            connection: UsbDeviceConnection,
            interfaceId: Int,
            alternateSetting: Int,
        ): Int {
            if (Build.VERSION.SDK_INT > Build.VERSION_CODES.P) return -1
            val fd = runCatching { connection.fileDescriptor }.getOrDefault(-1)
            if (fd < 0 || !LegacyUsbHostNative.available) return -1
            val errno = try {
                LegacyUsbHostNative.setInterface(fd, interfaceId, alternateSetting)
            } catch (_: LinkageError) {
                return -1
            }
            Log.i(
                IphoneCarPlayConfiguration.TAG,
                "usbfs set-interface iface=$interfaceId alt=$alternateSetting errno=$errno",
            )
            return errno
        }

        internal fun kernelActiveConfiguration(connection: UsbDeviceConnection): Int? {
            val value = ByteArray(1)
            val read = runCatching {
                connection.controlTransfer(
                    UsbConstants.USB_DIR_IN or UsbConstants.USB_TYPE_STANDARD,
                    USB_REQUEST_GET_CONFIGURATION,
                    0,
                    0,
                    value,
                    value.size,
                    USB_CONTROL_TIMEOUT_MILLIS,
                )
            }.getOrDefault(-1)
            return if (read == 1) value[0].toInt() and 0xff else null
        }

        fun open(
            connection: UsbDeviceConnection,
            function: NcmFunctionDiscovery.NcmFunction,
            reopen: (() -> UsbDeviceConnection?)? = null,
            ownsConnection: Boolean = true,
        ): NcmUsbBridge {

            try {
                return openOnce(connection, function, ownsConnection)
            } catch (error: IphoneUsbException.DeviceUnavailable) {
                val message = error.message ?: ""
                if (!message.contains("could not claim") && !message.contains("could not select")) throw error
                if (!RootNcmReclaimer.reclaim(message)) throw error
                try {
                    Thread.sleep(400)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                }

                val retryConnection = if (reopen != null) {
                    reopen()
                        ?: throw IphoneUsbException.DeviceUnavailable(
                            "Could not reopen the iPhone NCM connection after root reclaim",
                        )
                } else {
                    connection
                }
                return openOnce(retryConnection, function, ownsConnection)
            }
        }

        private fun openOnce(
            connection: UsbDeviceConnection,
            function: NcmFunctionDiscovery.NcmFunction,
            ownsConnection: Boolean,
        ): NcmUsbBridge {
            val claimed = ArrayList<UsbInterface>(2)
            try {

                if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.KITKAT &&
                    LegacyUsbHostNative.available &&
                    !function.kernelAligned
                ) {
                    val preFd = runCatching { connection.fileDescriptor }.getOrDefault(-1)
                    val preConfig = parseNcmConfigValue(connection.rawDescriptors, function.control.id, function.data.id)
                    NcmClaimTrace.trace(
                        "vc103n pre-claim config align: fd=$preFd topology-matched" +
                            " ncmConfigValue=$preConfig (kernel active config may differ)",
                    )
                    if (preFd >= 0 && preConfig > 0) {
                        val alignErrno = try {
                            LegacyUsbHostNative.setConfiguration(preFd, preConfig)
                        } catch (_: LinkageError) {
                            -1
                        }

                        val activeAfter = kernelActiveConfiguration(connection)
                        NcmClaimTrace.trace(
                            "vc103n pre-claim setConfiguration($preConfig) errno=$alignErrno" +
                                " readback=$activeAfter" +
                                " (readback==preConfig=kernel re-parsed CarPlay config;" +
                                " EBUSY=claimed, keep going)",
                        )
                        Log.i(
                            IphoneCarPlayConfiguration.TAG,
                            "vc103n pre-claim config align set($preConfig) errno=$alignErrno" +
                                " readback=$activeAfter",
                        )
                    }
                }
                val descriptorHostMac = readNcmHostMac(connection, function.control.id)
                NcmClaimTrace.trace("openOnce control=${function.control.id} data=${function.data.id} hostMac=${descriptorHostMac?.macString() ?: "unavailable"}")

                NcmClaimTrace.trace("raw descriptors: " + connection.rawDescriptors.toHexString())
                Log.i(
                    IphoneCarPlayConfiguration.TAG,
                    "ncm descriptor hostMac=${descriptorHostMac?.macString() ?: "unavailable"}",
                )

                val sameInterface = function.control.id == function.data.id
                val first = if (sameInterface) function.data else function.control

                val firstClaimed = connection.claimInterface(first, true) ||
                    nativeForceClaim(connection, first.id) == 0
                NcmClaimTrace.trace("first claim iface=${first.id} ok=$firstClaimed")
                Log.i(
                    IphoneCarPlayConfiguration.TAG,
                    "claim iface=${first.id}/${altOf(first)} class=${first.interfaceClass}" +
                        " subclass=${first.interfaceSubclass} proto=${first.interfaceProtocol} ok=$firstClaimed",
                )
                if (!firstClaimed) {
                    NcmClaimTrace.trace("first claim FAILED iface=${first.id} -> DeviceUnavailable")
                    throw IphoneUsbException.DeviceUnavailable(
                        "Android could not claim the NCM interface ${first.id}",
                        failureClass = CarPlayFailureClass.ClaimBusy,
                    )
                }
                claimed.add(first)

                var dataIfaceId = function.data.id
                if (!sameInterface) {
                    var dataClaimed = connection.claimInterface(function.data, true)
                    val forceErrno = if (dataClaimed) 0 else nativeForceClaim(connection, function.data.id)
                    dataClaimed = forceErrno == 0
                    Log.i(
                        IphoneCarPlayConfiguration.TAG,
                        "claim iface=${function.data.id}/${altOf(function.data)}" +
                            " class=${function.data.interfaceClass} ok=$dataClaimed" +
                            " errno=$forceErrno",
                    )
                    if (!dataClaimed) {
                        if (forceErrno != 2) {
                            NcmClaimTrace.trace("data claim FAILED iface=${function.data.id} errno=$forceErrno (not ENOENT) -> fail")
                            throw IphoneUsbException.DeviceUnavailable(
                                "Android could not claim the NCM data interface ${function.data.id}",
                                failureClass = CarPlayFailureClass.ClaimBusy,
                            )
                        }

                        var repaired = false
                        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.KITKAT &&
                            LegacyUsbHostNative.available
                        ) {
                            val fd = runCatching { connection.fileDescriptor }.getOrDefault(-1)
                            val configValue =
                                parseNcmConfigValue(connection.rawDescriptors, function.control.id, function.data.id)
                            NcmClaimTrace.trace(
                                "data claim ENOENT iface=${function.data.id} -> config dance 2.0" +
                                    " (kernel active config != framework cached) fd=$fd" +
                                    " ncmConfigValue=$configValue (topology-matched)",
                            )
                            if (fd >= 0 && configValue > 1) {

                                val r1 = try {
                                    LegacyUsbHostNative.releaseInterface(fd, 1)
                                } catch (_: LinkageError) {
                                    -1
                                }
                                val r2 = try {
                                    LegacyUsbHostNative.releaseInterface(fd, function.control.id)
                                } catch (_: LinkageError) {
                                    -1
                                }
                                NcmClaimTrace.trace(
                                    "config dance 2.0 pre-release usbmux1=$r1" +
                                        " control${function.control.id}=$r2 (0=released)",
                                )
                                val danceErrno = try {
                                    LegacyUsbHostNative.setConfiguration(fd, configValue)
                                } catch (_: LinkageError) {
                                    -1
                                }
                                NcmClaimTrace.trace(
                                    "config dance 2.0: set($configValue) errno=$danceErrno" +
                                        " (0=kernel re-parsed CarPlay config)",
                                )

                                if (danceErrno == 16) {
                                    NcmClaimTrace.trace(
                                        "config dance 2.0 EBUSY(16) persists (foreign kernel" +
                                            " driver claims) -> fall through to RESET path",
                                    )
                                } else if (danceErrno == 0) {

                                    val c1 = try {
                                        LegacyUsbHostNative.forceClaim(fd, 1)
                                    } catch (_: LinkageError) {
                                        -1
                                    }
                                    val c2 = try {
                                        LegacyUsbHostNative.forceClaim(fd, function.control.id)
                                    } catch (_: LinkageError) {
                                        -1
                                    }
                                    val c3 = try {
                                        LegacyUsbHostNative.forceClaim(fd, function.data.id)
                                    } catch (_: LinkageError) {
                                        -1
                                    }
                                    NcmClaimTrace.trace(
                                        "config dance 2.0 re-claim usbmux1=$c1 control" +
                                            "${function.control.id}=$c2 data${function.data.id}=$c3",
                                    )
                                    if (c3 == 0) {
                                        dataClaimed = true
                                        dataIfaceId = function.data.id
                                        claimed.add(function.data)
                                        repaired = true
                                    }
                                }
                            }
                        }
                        if (!repaired) {
                            NcmClaimTrace.trace(
                                "data claim ENOENT iface=${function.data.id} -> apple alt-style reuse control iface ${function.control.id}",
                            )
                            Log.i(
                                IphoneCarPlayConfiguration.TAG,
                                "apple alt-style NCM: data iface ${function.data.id} absent in" +
                                    " kernel; reusing control iface ${function.control.id}",
                            )
                            dataIfaceId = function.control.id
                        }
                    } else {
                        claimed.add(function.data)
                    }
                }

                val targetAlt = altOf(function.data).takeIf { it > 0 } ?: 1
                var altSelected = false
                var lastAltErrno: Int? = null
                for (altAttempt in 1..ALT_SETTING_ATTEMPTS) {
                    if (altAttempt > 1) {
                        try {
                            Thread.sleep(ALT_SETTING_RETRY_MILLIS)
                        } catch (_: InterruptedException) {
                            Thread.currentThread().interrupt()
                        }
                    }
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP &&
                        runCatching { connection.setInterface(function.data) }.getOrDefault(false)
                    ) {
                        altSelected = true
                        NcmClaimTrace.trace(
                            "setInterface attempt=$altAttempt framework iface=$dataIfaceId alt=$targetAlt ok=true",
                        )
                        break
                    }
                    val ioctlErrno = nativeSetInterfaceErrno(connection, dataIfaceId, targetAlt)
                    lastAltErrno = ioctlErrno
                    if (ioctlErrno == 0) {
                        altSelected = true
                        NcmClaimTrace.trace(
                            "setInterface attempt=$altAttempt ioctl iface=$dataIfaceId alt=$targetAlt ok=true",
                        )
                        break
                    }
                    val rc = connection.controlTransfer(
                        0x01,
                        0x0B,
                        targetAlt,
                        dataIfaceId,
                        null,
                        0,
                        USB_CONTROL_TIMEOUT_MILLIS,
                    )
                    NcmClaimTrace.trace(
                        "setInterface attempt=$altAttempt iface=$dataIfaceId alt=$targetAlt" +
                            " ioctlErrno=$ioctlErrno ctlRc=$rc (negative=usbfs error)",
                    )
                    if (rc >= 0) {
                        altSelected = true
                        Log.i(
                            IphoneCarPlayConfiguration.TAG,
                            "legacy SET_INTERFACE iface=$dataIfaceId alt=$targetAlt rc=$rc",
                        )
                        break
                    }
                }
                Log.i(
                    IphoneCarPlayConfiguration.TAG,
                    "setInterface iface=$dataIfaceId alt=$targetAlt ok=$altSelected",
                )
                NcmClaimTrace.trace(
                    "setInterface FINAL iface=$dataIfaceId alt=$targetAlt ok=$altSelected" +
                        " lastErrno=$lastAltErrno",
                )

                var bareUrbProbed = false
                if (!altSelected) {
                    val probeFd = runCatching { connection.fileDescriptor }.getOrDefault(-1)
                    if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P &&
                        probeFd >= 0 &&
                        LegacyUsbHostNative.available
                    ) {
                        val epProbe = try {
                            LegacyUsbHostNative.submitUrbProbe(probeFd, function.bulkIn.address)
                        } catch (_: LinkageError) {
                            -1
                        }
                        NcmClaimTrace.trace(
                            "bare URB probe bulkIn=0x${function.bulkIn.address.toString(16)}" +
                                " errno=$epProbe" +
                                " (0=endpoint alive; EINVAL/ENOENT=kernel endpoint table broken)",
                        )
                        Log.i(
                            IphoneCarPlayConfiguration.TAG,
                            "vc103f bare URB probe bulkIn" +
                                " ep=0x${function.bulkIn.address.toString(16)} errno=$epProbe",
                        )
                        bareUrbProbed = true
                        if (epProbe == 0) {
                            NcmClaimTrace.trace(
                                "bare URB probe OK -> endpoint alive; proceeding without SET_INTERFACE",
                            )
                        } else {

                            val resetFd = runCatching { connection.fileDescriptor }.getOrDefault(-1)

                            UsbBtResetCounter.note("ncm-ep-probe")
                            val resetErrno = try {
                                LegacyUsbHostNative.portReset(resetFd)
                            } catch (_: LinkageError) {
                                -1
                            }
                            NcmClaimTrace.trace(
                                "bare URB probe REJECTED errno=$epProbe -> USBDEVFS_RESET" +
                                    " fd=$resetFd errno=$resetErrno" +
                                    " (0|19=reset done, reopen next; -1=native unavailable)",
                            )

                            if (resetErrno == 0 || resetErrno == 19) {
                                throw IphoneUsbException.DeviceUnavailable(
                                    "KERNEL_RESET_DONE: endpoint table repaired by USBDEVFS_RESET," +
                                        " reopen required (bare URB probe errno=$epProbe)",
                                )
                            }
                            throw IphoneUsbException.DeviceUnavailable(
                                "Kernel USB endpoint table broken" +
                                    " (bare URB probe errno=$epProbe, reset errno=$resetErrno)",
                            )
                        }
                    }
                }
                if (!altSelected && !bareUrbProbed && Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                    throw IphoneUsbException.DeviceUnavailable(
                        "Android could not select the NCM data alternate setting",
                    )
                }
                Log.i(
                    IphoneCarPlayConfiguration.TAG,
                    "ncm status endpoint=${function.statusIn?.address?.let { "0x${it.toString(16)}" } ?: "none"}",
                )
                return NcmUsbBridge(
                    connection,
                    function.bulkOut,
                    function.bulkIn,
                    function.statusIn,
                    claimed,
                    descriptorHostMac,
                    ownsConnection,
                )
            } catch (error: Throwable) {
                for (usbInterface in claimed.asReversed()) {
                    try {
                        connection.releaseInterface(usbInterface)
                    } catch (_: RuntimeException) {

                    }
                }
                if (ownsConnection) connection.close()
                if (error is IphoneUsbException) throw error

                val topFrame = error.stackTrace.firstOrNull()?.let { "${it.methodName}:${it.lineNumber}" } ?: "?"
                NcmClaimTrace.trace("openOnce UNEXPECTED ${error.javaClass.simpleName}: ${error.message} @ $topFrame")
                throw IphoneUsbException.DeviceUnavailable(
                    "Android NCM open failed: ${error.javaClass.simpleName}: ${error.message} @ $topFrame",
                    error,
                )
            }
        }

        private fun readNcmHostMac(connection: UsbDeviceConnection, controlInterfaceId: Int): ByteArray? {
            val index = ethernetMacStringIndex(connection.rawDescriptors, controlInterfaceId) ?: return null
            val buffer = ByteArray(256)
            val length = connection.controlTransfer(
                UsbConstants.USB_DIR_IN or UsbConstants.USB_TYPE_STANDARD,
                USB_REQUEST_GET_DESCRIPTOR,
                (USB_STRING_DESCRIPTOR_TYPE shl 8) or index,
                USB_ENGLISH_US,
                buffer,
                buffer.size,
                USB_CONTROL_TIMEOUT_MILLIS,
            )
            if (length < 4 || (buffer[1].toInt() and 0xff) != USB_STRING_DESCRIPTOR_TYPE) return null
            val descriptorLength = (buffer[0].toInt() and 0xff).coerceAtMost(length)
            if (descriptorLength < 4) return null
            val value = buffer.copyOfRange(2, descriptorLength).toString(Charsets.UTF_16LE)
            val hex = value.filter { it.digitToIntOrNull(16) != null }
            if (hex.length != 12) return null
            return ByteArray(6) { offset -> hex.substring(offset * 2, offset * 2 + 2).toInt(16).toByte() }
        }

        private fun ethernetMacStringIndex(raw: ByteArray, controlInterfaceId: Int): Int? {
            var offset = 0
            var currentInterface = -1
            while (offset + 2 <= raw.size) {
                val length = raw[offset].toInt() and 0xff
                val type = raw[offset + 1].toInt() and 0xff
                if (length < 2 || offset + length > raw.size) return null
                if (type == USB_INTERFACE_DESCRIPTOR_TYPE && length >= 9) {
                    currentInterface = raw[offset + 2].toInt() and 0xff
                } else if (
                    type == CDC_FUNCTIONAL_DESCRIPTOR_TYPE &&
                    length >= 4 &&
                    currentInterface == controlInterfaceId &&
                    (raw[offset + 2].toInt() and 0xff) == CDC_ETHERNET_SUBTYPE
                ) {
                    return (raw[offset + 3].toInt() and 0xff).takeIf { it != 0 }
                }
                offset += length
            }
            return null
        }

        private fun ByteArray.macString(): String =
            joinToString(":") { byte -> "%02x".format(byte.toInt() and 0xff) }

        private const val USB_INTERFACE_DESCRIPTOR_TYPE = 0x04
        private const val USB_REQUEST_GET_DESCRIPTOR = 0x06
        private const val USB_STRING_DESCRIPTOR_TYPE = 0x03
        private const val CDC_FUNCTIONAL_DESCRIPTOR_TYPE = 0x24
        private const val CDC_ETHERNET_SUBTYPE = 0x0f
        private const val USB_ENGLISH_US = 0x0409
        private const val USB_CONTROL_TIMEOUT_MILLIS = 1_000
        private const val USB_REQUEST_GET_CONFIGURATION = 8
    }
}
