package com.shilapi.xcertplay.usbbt

import android.content.Context
import android.content.res.AssetManager
import android.hardware.usb.UsbConstants
import android.os.Build
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.util.Log
import com.shilapi.xcertplay.transport.LegacyUsbHostNative
import java.io.Closeable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

internal class UsbBtDriver private constructor(
    private val connection: UsbDeviceConnection,
    private val iface: UsbInterface,
    private val events: UsbEndpoint,
    private val aclIn: UsbEndpoint?,
    private val aclOut: UsbEndpoint?,
    private val listener: Listener,

    private val onDiagnostic: (String) -> Unit = {},

    private val vendorId: Int,
    private val productId: Int,
) : Closeable {

    interface Listener {
        fun onHciEvent(event: HciEvent)

        fun onAclPacket(packet: AclPacket)

        fun onTick()

        fun onTransportFailure(reason: String)
    }

    class AclPacket(val handle: Int, val pbFlag: Int, val data: ByteArray)

    companion object {
        private const val TAG = UsbBtSession.TAG

        val NO_OP: Listener = object : Listener {
            override fun onHciEvent(event: HciEvent) {}
            override fun onAclPacket(packet: AclPacket) {}
            override fun onTick() {}
            override fun onTransportFailure(reason: String) {}
        }

        private const val MAX_CONSECUTIVE_TRANSFER_FAILURES = 20

        private const val IDLE_PROBE_TIMEOUT_MILLIS = 1500L

        private const val INSTANT_FAIL_ELAPSED_MILLIS = 10L
        private const val INSTANT_FAIL_BACKOFF_MILLIS = 50L

        fun open(
            context: Context,
            device: UsbDevice,
            listener: Listener = NO_OP,
            onDiagnostic: (String) -> Unit = {},
            portResetFirst: Boolean = false,
        ): UsbBtDriver? {
            val latch = CountDownLatch(1)
            val result = AtomicReference<UsbBtDriver?>()

            if (UsbBinderGate.suspect) {
                onDiagnostic("usbbt: D 态门禁生效（${UsbBinderGate.reason}），拒绝 open，请重启车机")
                return null
            }
            val worker = Thread({
                try {
                    result.set(openInternal(context, device, listener, onDiagnostic, portResetFirst))
                } catch (error: Throwable) {
                    onDiagnostic(
                        "usbbt: open 异常 ${error.javaClass.simpleName}: ${error.message}",
                    )
                } finally {
                    latch.countDown()
                }
            }, "usbbt-open")
            worker.isDaemon = true
            worker.start()
            val finished = runCatching {
                latch.await(OPEN_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            }.getOrDefault(false)
            if (!finished) {

                UsbBinderGate.noteCall("usbbt-open-watchdog", OPEN_TIMEOUT_MS)
                onDiagnostic(
                    "usbbt: open 超时 ${OPEN_TIMEOUT_MS}ms → 判失败（调用可能滞留内核 D 态）",
                )
                return null
            }
            return result.get()
        }

        const val OPEN_TIMEOUT_MS = 15_000L

        private fun openInternal(
            context: Context,
            device: UsbDevice,
            listener: Listener = NO_OP,
            onDiagnostic: (String) -> Unit = {},
            portResetFirst: Boolean = false,
        ): UsbBtDriver? {
            val usb = UsbBtSession.manager(context) as? UsbManager ?: return null
            val iface = UsbBtSession.hciInterface(device) ?: return null

            val openStartedMs = System.currentTimeMillis()
            var connection = usb.openDevice(device) ?: return null
            val openElapsedMs = System.currentTimeMillis() - openStartedMs
            if (UsbBinderGate.noteCall("openDevice", openElapsedMs)) {
                onDiagnostic(
                    "usb_246_03: layer=usb trigger=binder-slow holder=none" +
                        " gen=${UsbBtStandby.generationSnapshot} present=${UsbBinderGate.suspect}" +
                        " next=forbid-open detail=openDevice ${openElapsedMs}ms",
                )
            }
            val kkNative = Build.VERSION.SDK_INT <= Build.VERSION_CODES.KITKAT &&
                LegacyUsbHostNative.available

            onDiagnostic(
                "usbbt: open ${UsbBtSession.deviceLabel(device)} iface=${iface.id}" +
                    " class=${iface.interfaceClass}/${iface.interfaceSubclass}/${iface.interfaceProtocol}" +
                    " nativeAvailable=${LegacyUsbHostNative.available} api=${Build.VERSION.SDK_INT}",
            )

            if (portResetFirst) {

                UsbBtResetCounter.note("init-timeout-fallback")
                onDiagnostic("usb_246_reset: src=init-timeout-fallback count=${UsbBtResetCounter.portResets}")
                val reopened = portResetAndReopen(usb, device, connection, onDiagnostic)
                    ?: return null
                connection = reopened
            }

            if (kkNative) {
                val topology = parseHciTopology(connection.rawDescriptors)
                val targetConfig = topology?.configValue ?: -1
                val active = kernelActiveConfiguration(connection)
                onDiagnostic(
                    "usbbt: topology=${topology?.describe() ?: "unparsed"}" +
                        " activeConfig=$active targetConfig=$targetConfig",
                )
                if (targetConfig > 0 && active != targetConfig) {
                    val fd = runCatching { connection.fileDescriptor }.getOrDefault(-1)

                    val relErrno = if (fd >= 0 && topology != null) {
                        runCatching {
                            LegacyUsbHostNative.releaseInterface(fd, topology.interfaceNumber)
                        }.getOrDefault(-1)
                    } else {
                        -1
                    }
                    val cfgErrno = if (fd >= 0) {
                        runCatching {
                            LegacyUsbHostNative.setConfiguration(fd, targetConfig)
                        }.getOrDefault(-1)
                    } else {
                        -1
                    }

                    val after = kernelActiveConfiguration(connection)
                    onDiagnostic(
                        "usbbt: setConfiguration($targetConfig) errno=$cfgErrno readback=$after" +
                            " (releaseErrno=$relErrno)",
                    )
                } else {

                    onDiagnostic("usbbt: config already aligned; skip setConfiguration (vc103o guard)")
                }
            }
            val claimOk = connection.claimInterface(iface, false)
            onDiagnostic("usbbt: claimInterface(${iface.id}) ok=$claimOk")
            if (!claimOk) {
                var forced = false
                var forceErrno = -1
                if (LegacyUsbHostNative.available) {
                    forceErrno = runCatching {
                        LegacyUsbHostNative.forceClaim(connection.fileDescriptor, iface.id)
                    }.getOrDefault(-1)
                    forced = forceErrno == 0
                }

                onDiagnostic("usbbt: forceClaim(${iface.id}) errno=$forceErrno forced=$forced")
                if (!forced) {
                    try {
                        connection.close()
                    } catch (_: Throwable) {
                    }
                    return null
                }
            } else if (kkNative) {
                val forceErrno = runCatching {
                    LegacyUsbHostNative.forceClaim(connection.fileDescriptor, iface.id)
                }.getOrDefault(-1)
                onDiagnostic(
                    "usbbt: post-claim forceClaim(${iface.id}) errno=$forceErrno" +
                        " (KK claim ok != kernel btusb detached)",
                )
            }

            if (kkNative) {
                val setIfErrno = applySetInterface(connection, iface, onDiagnostic)
                onDiagnostic(
                    "usbbt: setInterface(${iface.id},0) errno=$setIfErrno" +
                        " (KK ep-table sync; see std-request line above)",
                )
            }

            val activeCfg = runCatching { kernelActiveConfiguration(connection) }.getOrDefault(-99)
            onDiagnostic("usbbt: post-open activeConfig=$activeCfg（期望 1；-1/-99=回读失败）")

            var aclIn: UsbEndpoint? = null
            var aclOut: UsbEndpoint? = null
            for (i in 0 until iface.endpointCount) {
                val ep = iface.getEndpoint(i)
                if (ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK) {
                    if (ep.direction == UsbConstants.USB_DIR_IN && aclIn == null) aclIn = ep
                    if (ep.direction == UsbConstants.USB_DIR_OUT && aclOut == null) aclOut = ep
                }
            }
            val events = findEvents(iface)
            onDiagnostic(
                "usbbt: endpoints events=0x${hexOf(events.address)}(type=${events.type},mps=${events.maxPacketSize})" +
                    " aclIn=${aclIn?.let { "0x${hexOf(it.address)}(mps=${it.maxPacketSize})" } ?: "none"}" +
                    " aclOut=${aclOut?.let { "0x${hexOf(it.address)}(mps=${it.maxPacketSize})" } ?: "none"}",
            )
            val driver = UsbBtDriver(
                connection, iface, events, aclIn, aclOut, listener, onDiagnostic,
                device.vendorId, device.productId,
            )

            onDiagnostic(
                "usb_246_reset: src=none gen=${UsbBtStandby.generationSnapshot} count=${UsbBtResetCounter.portResets}",
            )

            val previous: UsbBtDriver?
            synchronized(activeDriverLock) {
                previous = activeDriver
                activeDriver = driver
            }
            if (previous != null) {
                onDiagnostic("usbbt: open 抢占：顶掉上一个活实例（vc207 进程级互斥）")
                runCatching { previous.close() }
            }
            return driver
        }

        private fun hexOf(value: Int): String =
            (value and 0xff).toString(16).padStart(2, '0')

        private class HciTopology(
            val configValue: Int,
            val interfaceNumber: Int,
            val interruptIn: Int?,
            val bulkIn: Int?,
            val bulkOut: Int?,
        ) {
            fun describe(): String =
                "cfg=$configValue if=$interfaceNumber intIn=${interruptIn?.let { "0x" + hexOf(it) } ?: "-"}" +
                    " bulkIn=${bulkIn?.let { "0x" + hexOf(it) } ?: "-"}" +
                    " bulkOut=${bulkOut?.let { "0x" + hexOf(it) } ?: "-"}"
        }

        private fun parseHciTopology(raw: ByteArray?): HciTopology? {
            if (raw == null || raw.size < 9) return null
            var i = 0
            var configValue = -1
            var ifaceNumber = -1
            var ifaceIsHci = false
            var endpointsLeft = 0
            var intIn: Int? = null
            var bulkIn: Int? = null
            var bulkOut: Int? = null
            while (i + 1 < raw.size) {
                val len = raw[i].toInt() and 0xff
                val type = raw[i + 1].toInt() and 0xff
                if (len < 2 || i + len > raw.size) break
                when (type) {
                    2 -> {
                        if (len >= 6) configValue = raw[i + 5].toInt() and 0xff
                        ifaceNumber = -1
                        ifaceIsHci = false
                        endpointsLeft = 0
                    }
                    4 -> {
                        if (len >= 8) {
                            ifaceNumber = raw[i + 2].toInt() and 0xff
                            val cls = raw[i + 5].toInt() and 0xff
                            val sub = raw[i + 6].toInt() and 0xff
                            val proto = raw[i + 7].toInt() and 0xff
                            ifaceIsHci = cls == 0xe0 && sub == 1 && proto == 1
                            endpointsLeft = raw[i + 4].toInt() and 0xff
                        }
                    }
                    5 -> {
                        if (len >= 4 && endpointsLeft > 0 && ifaceIsHci) {
                            val addr = raw[i + 2].toInt() and 0xff
                            val attr = raw[i + 3].toInt() and 0xff
                            val xfer = attr and 0x03
                            val dirIn = (addr and 0x80) != 0
                            when {
                                xfer == 3 && dirIn -> if (intIn == null) intIn = addr
                                xfer == 2 && dirIn -> if (bulkIn == null) bulkIn = addr
                                xfer == 2 && !dirIn -> if (bulkOut == null) bulkOut = addr
                            }
                            endpointsLeft--
                        }
                    }
                }
                i += len

                if (ifaceIsHci && endpointsLeft == 0 && intIn != null && configValue > 0) {
                    return HciTopology(configValue, ifaceNumber, intIn, bulkIn, bulkOut)
                }
            }
            return if (configValue > 0 && ifaceNumber >= 0 && intIn != null) {
                HciTopology(configValue, ifaceNumber, intIn, bulkIn, bulkOut)
            } else {
                null
            }
        }

        private fun kernelActiveConfiguration(connection: UsbDeviceConnection): Int {
            val buf = ByteArray(1)
            val n = runCatching {
                connection.controlTransfer(0x80, 8, 0, 0, buf, 1, 1000)
            }.getOrDefault(-1)
            return if (n > 0) buf[0].toInt() and 0xff else -1
        }

        private fun tryOpenDongle(usb: UsbManager, device: UsbDevice): UsbDeviceConnection? {
            runCatching { usb.openDevice(device) }.getOrNull()?.let { return it }
            for (cand in usb.deviceList.values) {
                if (cand.vendorId == device.vendorId && cand.productId == device.productId) {
                    runCatching { usb.openDevice(cand) }.getOrNull()?.let { return it }
                }
            }
            return null
        }

        private fun portResetAndReopen(
            usb: UsbManager,
            device: UsbDevice,
            connection: UsbDeviceConnection,
            onDiagnostic: (String) -> Unit,
        ): UsbDeviceConnection? {
            val resetErrno = try {
                LegacyUsbHostNative.portReset(connection.fileDescriptor)
            } catch (_: Throwable) {
                -1
            }
            onDiagnostic("usbbt: portReset errno=$resetErrno (0/19=reset done, fd invalidated)")
            if (resetErrno != 0 && resetErrno != 19) return null
            try {
                connection.close()
            } catch (_: Throwable) {
            }
            var reopened: UsbDeviceConnection? = null
            var attempt = 0
            while (attempt < 40 && reopened == null) {
                reopened = tryOpenDongle(usb, device)
                if (reopened == null) {
                    try {
                        Thread.sleep(100)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                    }
                    attempt++
                }
            }
            if (reopened == null) {
                onDiagnostic("usbbt: reopen after portReset failed after $attempt attempts")
                return null
            }
            onDiagnostic("usbbt: reopened after portReset (attempts=$attempt)")
            return reopened
        }

        private val activeDriverLock = Any()
        private var activeDriver: UsbBtDriver? = null

        private val portResetFallbackUsed = java.util.concurrent.atomic.AtomicBoolean(false)

        fun claimPortResetFallback(): Boolean =
            portResetFallbackUsed.compareAndSet(false, true)

        private fun applySetInterface(
            connection: UsbDeviceConnection,
            iface: UsbInterface,
            onDiagnostic: (String) -> Unit,
        ): Int {

            val stdRet = runCatching {
                connection.controlTransfer(0x01, 0x0B, 0, iface.id, null, 0, 5000)
            }.getOrDefault(-1)
            onDiagnostic(
                "usbbt: setInterface(alt=0) std-request ret=$stdRet" +
                    " (vc191 B fallback; bmReq=0x01 bReq=0x0B wIndex=${iface.id})",
            )
            if (stdRet >= 0) return 0

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP &&
                runCatching { connection.setInterface(iface) }.getOrDefault(false)
            ) {
                return 0
            }
            return if (LegacyUsbHostNative.available) {
                runCatching {
                    LegacyUsbHostNative.setInterface(connection.fileDescriptor, iface.id, 0)
                }.getOrDefault(-1)
            } else {
                -1
            }
        }

        private fun findEvents(iface: UsbInterface): UsbEndpoint {
            for (i in 0 until iface.endpointCount) {
                val ep = iface.getEndpoint(i)
                if (ep.type == UsbConstants.USB_ENDPOINT_XFER_INT &&
                    ep.direction == UsbConstants.USB_DIR_IN
                ) {
                    return ep
                }
            }
            throw IllegalStateException("HCI interface has no interrupt IN endpoint")
        }
    }

    @Volatile
    private var running = true

    @Volatile
    private var closed = false

    private val idleProbeInFlight = AtomicBoolean(false)

    @Volatile
    private var idleProbeGeneration = 0L

    private val writeLock = Object()

    private val pendingCommands = ConcurrentHashMap<Int, PendingCommand>()

    @Volatile
    var consecutiveReadFailures: Int = 0
        private set

    private class PendingCommand {
        val latch = CountDownLatch(1)

        @Volatile
        var complete: HciEvent.CommandComplete? = null
    }

    private val eventThread = Thread({ readLoop(events, EVENT_HEADER_BYTES, true) }, "usb-bt-events").apply {
        isDaemon = true
    }

    private val aclThread = aclIn?.let {
        Thread({ readLoop(it, ACL_HEADER_BYTES, false) }, "usb-bt-acl").apply { isDaemon = true }
    }

    init {
        eventThread.start()
        aclThread?.start()
    }

    fun hciSend(opcode: Int, params: ByteArray = ByteArray(0)): Boolean {
        if (!running) return false
        val packet = HciCommands.command(opcode, params)
        val t0 = System.currentTimeMillis()
        val sent = synchronized(writeLock) {
            connection.controlTransfer(0x20, 0, 0, 0, packet, packet.size, 1000)
        }
        val writeElapsedMs = System.currentTimeMillis() - t0
        onDiagnostic("usbbt: hci cmd 0x%04x sent=$sent writeElapsedMs=$writeElapsedMs（只发不等）".format(opcode))
        return sent >= 0
    }

    fun hciCommand(opcode: Int, params: ByteArray = ByteArray(0), timeoutMillis: Long = 2000L): ByteArray? {
        val packet = HciCommands.command(opcode, params)
        val pending = PendingCommand()
        val waiter = pendingCommands.putIfAbsent(opcode, pending) ?: pending
        if (waiter !== pending) {

            Log.w(TAG, "concurrent hci command 0x%04x rejected".format(opcode))
            return null
        }
        try {

            val t0 = System.currentTimeMillis()
            val sent = synchronized(writeLock) {
                connection.controlTransfer(
                    0x20,
                    0, 0, 0,
                    packet, packet.size,
                    1000,
                )
            }
            val writeElapsedMs = System.currentTimeMillis() - t0
            onDiagnostic("usbbt: hci cmd 0x%04x sent=$sent writeElapsedMs=$writeElapsedMs".format(opcode))
            if (sent < 0) return null
            if (!waiter.latch.await(timeoutMillis, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                onDiagnostic("usbbt: hci cmd 0x%04x await timeout %dms（无 Command Complete）".format(opcode, timeoutMillis))
                return null
            }
            val complete = waiter.complete ?: return null
            val ret = complete.returnParams
            if (ret.isEmpty()) return null
            if (ret[0].toInt() != 0) throw HciStatusException("0x%04x".format(opcode), ret[0].toInt() and 0xff)
            return ret.copyOfRange(1, ret.size)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            return null
        } finally {
            pendingCommands.remove(opcode, pending)
        }
    }

    fun readBdAddr(): String? {
        hciCommand(HciCommands.RESET) ?: return null
        val params = hciCommand(HciCommands.READ_BD_ADDR) ?: return null
        return HciReturnParameters.bdAddrOfReadBdAddr(params)
    }

    fun loadFirmware(assetManager: AssetManager): UsbBtFirmwareLoader.LoadResult {
        val loader = UsbBtFirmwareLoader(
            command = { opcode, params, timeout -> hciToFirmwareResult(opcode, params, timeout.toLong()) },
            assets = assetManager,
        )
        return runCatching { loader.loadForDevice(vendorId, productId) }
            .getOrDefault(UsbBtFirmwareLoader.LoadResult.Failed("firmware loader crashed"))
            .also { onDiagnostic("usbbt: firmware load $it (vid=0x${vendorId.toString(16)} pid=0x${productId.toString(16)})") }
    }

    private fun hciToFirmwareResult(
        opcode: Int,
        params: ByteArray,
        timeoutMs: Long,
    ): UsbBtFirmwareLoader.HciResult<ByteArray> = try {
        val ret = hciCommand(opcode, params, timeoutMs)
        if (ret == null) {
            UsbBtFirmwareLoader.HciResult.Failed("no reply / timeout")
        } else {

            UsbBtFirmwareLoader.HciResult.Ok(byteArrayOf(0) + ret)
        }
    } catch (e: HciStatusException) {
        UsbBtFirmwareLoader.HciResult.Failed("status 0x%02x".format(e.status))
    } catch (e: Throwable) {
        UsbBtFirmwareLoader.HciResult.Failed(e.message ?: e.javaClass.simpleName)
    }

    fun sendAcl(handle: Int, data: ByteArray, pbFlag: Int = 0x2): Boolean {
        val aclOut = aclOut ?: return false
        if (data.size > 0xffff) return false

        val header = ByteArray(4)
        val flags = (handle and 0xfff) or (pbFlag shl 12)
        header[0] = (flags and 0xff).toByte()
        header[1] = ((flags ushr 8) and 0xff).toByte()
        header[2] = (data.size and 0xff).toByte()
        header[3] = ((data.size ushr 8) and 0xff).toByte()
        val packet = header + data
        return synchronized(writeLock) {
            connection.bulkTransfer(aclOut, packet, packet.size, 1000) >= 0
        }
    }

    private fun readLoop(endpoint: UsbEndpoint, headerBytes: Int, isEvent: Boolean) {
        var maxPacketSize = endpoint.maxPacketSize
        if (maxPacketSize < 16) maxPacketSize = 16
        val buffer = ByteArray(maxPacketSize)
        var acc = ByteArray(0)
        var failures = 0
        var lastTickMillis = 0L
        var probeGenerationSeen = 0L
        while (running) {

            val t0 = System.currentTimeMillis()
            val n = connection.bulkTransfer(endpoint, buffer, maxPacketSize, 500)
            val readElapsedMs = System.currentTimeMillis() - t0
            if (!running) return
            if (n > 0) {
                failures = 0
                consecutiveReadFailures = 0
                acc += buffer.copyOfRange(0, n)
                while (acc.size >= headerBytes) {
                    val total = when (headerBytes) {
                        EVENT_HEADER_BYTES -> (acc[1].toInt() and 0xff) + 2
                        else -> le16Of(acc, 2) + 4
                    }
                    if (total < headerBytes) {
                        acc = ByteArray(0)
                        break
                    }
                    if (acc.size < total) break
                    val frame = acc.copyOfRange(0, total)
                    acc = acc.copyOfRange(total, acc.size)
                    if (isEvent) {
                        dispatchEvent(frame)
                    } else {
                        dispatchAcl(frame)
                    }
                }
            } else if (n < 0) {
                failures++

                consecutiveReadFailures = failures
                if (failures > MAX_CONSECUTIVE_TRANSFER_FAILURES) {

                    if (probeGenerationSeen != idleProbeGeneration) {

                        probeGenerationSeen = idleProbeGeneration
                        failures = 0
                    } else if (pendingCommands.isEmpty() && idleProbeInFlight.compareAndSet(false, true)) {
                        startIdleProbe()
                    }
                }

                if (readElapsedMs < INSTANT_FAIL_ELAPSED_MILLIS && running) {
                    try {
                        Thread.sleep(INSTANT_FAIL_BACKOFF_MILLIS)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        return
                    }
                }
            }
            if (isEvent) {
                val now = System.currentTimeMillis()
                if (now - lastTickMillis >= 1000) {
                    lastTickMillis = now
                    if (running) listener.onTick()
                }
            }
        }
    }

    private fun startIdleProbe() {
        Thread({
            var alive = false
            try {
                alive = hciCommand(
                    HciCommands.READ_LOCAL_VERSION_INFORMATION,
                    ByteArray(0),
                    IDLE_PROBE_TIMEOUT_MILLIS,
                ) != null
            } catch (_: HciStatusException) {
                alive = true
            } catch (_: Throwable) {
            }
            if (alive) {
                idleProbeGeneration++
                Log.i(TAG, "host: idle probe ok (cleared)")
                onDiagnostic("host: idle probe ok (cleared)")
            } else if (running) {
                Log.w(TAG, "host: idle probe failed -> offline")
                onDiagnostic("host: idle probe failed -> offline")
                listener.onTransportFailure("idle 探测无应答（dongle 掉线）")
                running = false
            }
            idleProbeInFlight.set(false)
        }, "usb-bt-idle-probe").apply { isDaemon = true }.start()
    }

    private fun dispatchEvent(frame: ByteArray) {
        val event = HciEvents.parse(frame) ?: return
        if (event is HciEvent.CommandComplete) {
            val pending = pendingCommands[event.opcode]
            if (pending != null) {
                pending.complete = event
                pending.latch.countDown()
            }
            if (event.returnParams.isNotEmpty() && event.returnParams[0].toInt() != 0) {
                Log.i(
                    TAG,
                    "command 0x%04x status 0x%02x".format(event.opcode, event.returnParams[0].toInt() and 0xff),
                )
            }
        } else if (event is HciEvent.CommandStatus && event.status != 0) {
            Log.i(TAG, "command 0x%04x status 0x%02x".format(event.opcode, event.status))
        }
        try {
            listener.onHciEvent(event)
        } catch (e: Throwable) {
            Log.w(TAG, "hci event dispatch failed: $e")
        }
    }

    private fun dispatchAcl(frame: ByteArray) {
        if (frame.size < ACL_HEADER_BYTES) return
        val flags = le16Of(frame, 0)
        val dataLen = le16Of(frame, 2)
        if (frame.size < dataLen + ACL_HEADER_BYTES) return
        val packet = AclPacket(flags and 0xfff, (flags ushr 12) and 0x3, frame.copyOfRange(4, dataLen + 4))
        try {
            listener.onAclPacket(packet)
        } catch (e: Throwable) {
            Log.w(TAG, "acl dispatch failed: $e")
        }
    }

    private fun le16Of(b: ByteArray, off: Int): Int =
        (b[off].toInt() and 0xff) or ((b[off + 1].toInt() and 0xff) shl 8)

    class HciStatusException(step: String, val status: Int) :
        Exception("$step status 0x%02x".format(status))

    override fun close() {
        synchronized(this) {
            if (closed) return
            closed = true
            running = false
        }
        if (Thread.currentThread() !== eventThread) {
            try {
                eventThread.join(1500L)
            } catch (_: Throwable) {
            }
        }
        aclThread?.let {
            if (Thread.currentThread() !== it) {
                try {
                    it.join(1500L)
                } catch (_: Throwable) {
                }
            }
        }
        synchronized(writeLock) {
            try {
                val packet = HciCommands.command(HciCommands.RESET)
                connection.controlTransfer(0x20, 0, 0, 0, packet, packet.size, 1000)
            } catch (_: Throwable) {
            }
        }
        try {
            connection.releaseInterface(iface)
        } catch (_: Throwable) {
        }
        try {
            connection.close()
        } catch (_: Throwable) {
        }

        synchronized(activeDriverLock) {
            if (activeDriver === this) activeDriver = null
        }
        Log.i(TAG, "driver stopped; interface #${iface.id} released")
    }
}

private const val EVENT_HEADER_BYTES = 2
private const val ACL_HEADER_BYTES = 4
