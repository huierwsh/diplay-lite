package com.shilapi.xcertplay.usbbt

import android.content.Context
import android.util.Log
import com.shilapi.xcertplay.CarPlayClassifiedException
import com.shilapi.xcertplay.CarPlayFailureClass
import com.shilapi.xcertplay.diag.AnchorLog
import com.shilapi.xcertplay.transport.BlockingDuplexByteStream

class UsbBtBootstrapStream private constructor() : BlockingDuplexByteStream {
    override fun send(data: ByteArray) {
        throw UnsupportedOperationException("usbbt 接入缝不可实例化（仅用 open() 静态入口）")
    }

    override fun recv(maxBytes: Int, timeoutMillis: Long): ByteArray? {
        throw UnsupportedOperationException("usbbt 接入缝不可实例化（仅用 open() 静态入口）")
    }

    override fun close() = Unit

    companion object {
        private const val TAG = UsbBtSession.TAG

        private const val INIT_TIMEOUT_MILLIS = 15_000L
        private const val LINK_TIMEOUT_MILLIS = 90_000L
        private const val TAKE_SLICE_MILLIS = 1000L

        private const val HANDOFF_SLICE_MILLIS = 1_000L

        private const val KICK_RETRY_MILLIS = 2_000L

        private const val HANDSHAKE_TIMEOUT_MILLIS = 20_000L

        private const val PERMISSION_WAIT_MILLIS = 90_000L

        @Volatile
        var lastStatusText: String = ""
            private set

        @Volatile
        var lastBdAddr: String? = null
            private set

        fun open(
            context: Context,
            name: String,
            onDiagnostic: (String) -> Unit = {},
        ): BlockingDuplexByteStream {
            if (UsbBtStandby.isRunning) {
                status("等待常驻广播交出 iPhone 链路…")

                UsbBtHost.controllerWaitingForLink = true
                val startedAt = System.currentTimeMillis()
                try {

                    val paired = UsbBtHost.hasActiveReconnectCandidate()
                    if (!paired && UsbBtHost.pairStateSnapshot == PairState.PAIRED) {
                        diagSink("usbbt: 已配对但 key 本轮被拒，不主动 page（等 iPhone 回连或重新配对）")
                    }
                    val deadline = startedAt + HANDSHAKE_TIMEOUT_MILLIS
                    var nextKickAt = 0L
                    var kickLogState: String? = null
                    while (true) {
                        val now = System.currentTimeMillis()
                        if (paired && now >= nextKickAt && UsbBtStandby.isHostReady) {
                            val kicked = UsbBtHost.requestActiveConnect()
                            nextKickAt = now + KICK_RETRY_MILLIS
                            val state = "kicked=$kicked"
                            if (kickLogState != state) {
                                diagSink("usbbt: 已配对，主动回连已配对 iPhone（$state）")
                                kickLogState = state
                            }
                        } else if (paired && kickLogState == null && !UsbBtStandby.isHostReady) {

                            diagSink("usbbt: 等待常驻广播 host 初始化完成后回连（当前 ${UsbBtStandby.describe()}）")
                            kickLogState = "wait-host"
                            nextKickAt = now
                        }
                        val stream = UsbBtStandby.awaitStream(HANDOFF_SLICE_MILLIS)
                        if (stream != null) return stream
                        if (!UsbBtStandby.isRunning) {
                            return fail("常驻广播已停止，未交出 iPhone 链路（${UsbBtStandby.describe()}）")
                        }

                        if (handshakeRejected()) {
                            diagSink("usbbt: 本轮认证被拒，握手立即结束")
                            return fail("iAP2 握手失败：${handshakeReason(startedAt)}")
                        }
                        if (System.currentTimeMillis() >= deadline) {
                            return fail("iAP2 握手超时（${HANDSHAKE_TIMEOUT_MILLIS / 1000}s）：${handshakeReason(startedAt)}（${UsbBtStandby.describe()}）")
                        }
                    }
                } finally {
                    UsbBtHost.controllerWaitingForLink = false
                }
            }
            return openDirect(context, name, onDiagnostic, LINK_TIMEOUT_MILLIS)
        }

        internal fun openDirect(
            context: Context,
            name: String,
            onDiagnostic: (String) -> Unit = {},
            linkTimeoutMillis: Long = LINK_TIMEOUT_MILLIS,
            onHostInitialized: (() -> Unit)? = null,
        ): BlockingDuplexByteStream {

            diagSink = { line ->
                Log.i(TAG, line)
                runCatching { onDiagnostic(line) }
            }

            val identity = UsbBtIdentity(
                name = name.ifBlank { "DiPlay CarPlay" },
                classOfDevice = 2098184,
                iap2RfcommChannel = 1,
                ioCapability = 1,
            )

            val managerStartedMs = System.currentTimeMillis()
            val usb = UsbBtSession.manager(context) ?: fail("USB 服务不可用")
            noteBinderSpan("UsbManager", managerStartedMs)
            val findStartedMs = System.currentTimeMillis()
            val dongle = UsbBtSession.findDongle(usb)
                ?: fail("未检测到 USB 蓝牙 dongle（请确认已插入）")
            noteBinderSpan("getDeviceList", findStartedMs)
            status("已检测到 dongle（${UsbBtSession.deviceLabel(dongle)}）")
            diagSink(AnchorLog.mark("dongle-detected"))
            val permissionStartedMs = System.currentTimeMillis()
            if (!UsbBtSession.hasPermission(context, dongle)) {
                noteBinderSpan("hasPermission", permissionStartedMs)

                status("等待 USB 授权（请在系统弹窗中点允许）…")
                if (!UsbBtSession.awaitPermission(context, dongle, PERMISSION_WAIT_MILLIS)) {
                    fail("USB 授权未完成（弹窗未出现/被拒绝/超时），请重试连接并在弹窗中点允许")
                }
                status("USB 授权完成，继续建链")
            } else {
                noteBinderSpan("hasPermission", permissionStartedMs)
            }

            val hostRef = arrayOfNulls<UsbBtHost>(1)
            val forward = object : UsbBtDriver.Listener {
                override fun onHciEvent(event: HciEvent) {
                    hostRef[0]?.onHciEvent(event)
                }

                override fun onAclPacket(packet: UsbBtDriver.AclPacket) {
                    hostRef[0]?.onAclPacket(packet)
                }

                override fun onTick() {
                    hostRef[0]?.onTick()
                }

                override fun onTransportFailure(reason: String) {
                    status("传输中断：$reason")
                    hostRef[0]?.onTransportFailure(reason)
                }
            }
            var host: UsbBtHost? = null
            var driver: UsbBtDriver? = null
            try {

                var retried = false
                while (true) {
                    val ready = java.util.concurrent.CountDownLatch(1)
                    driver = UsbBtDriver.open(context, dongle, forward, diagSink, portResetFirst = retried)
                        ?: fail("打开 dongle 失败：设备刚重枚举或打开被拒")
                    status(if (retried) "端口复位完成，重试初始化…" else "已打开 dongle（${UsbBtSession.deviceLabel(dongle)}）")

                    val fw = driver!!.loadFirmware(context.assets)
                    if (fw is UsbBtFirmwareLoader.LoadResult.Failed) {
                        fail("固件加载失败：${fw.reason}，不继续初始化")
                    }
                    status("固件加载：$fw")
                    diagSink("usbbt: firmware load result=$fw")
                    host = UsbBtHost(identity, driver!!, { msg -> Log.i(TAG, msg); diagSink("host: $msg") }).also {
                        it.onStatus = { text -> status(text) }
                        it.onReady = {

                            ready.countDown()
                            runCatching { onHostInitialized?.invoke() }
                        }
                        hostRef[0] = it
                    }
                    host!!.start()

                    UsbBtHost.restorePairing()
                    if (ready.await(INIT_TIMEOUT_MILLIS, java.util.concurrent.TimeUnit.MILLISECONDS)) break
                    if (retried || !UsbBtDriver.claimPortResetFallback()) {
                        fail(
                            if (retried) {
                                "dongle 初始化超时（dongle 不应答，已尝试端口复位）"
                            } else {
                                "dongle 初始化超时（${host?.statusText}）"
                            },
                        )
                    }
                    retried = true
                    diagSink("usbbt: 初始化首轮超时，执行端口复位兜底（每进程一次）后重试初始化")
                    try {
                        host?.stop()
                    } catch (_: Throwable) {
                    }
                    try {
                        driver?.close()
                    } catch (_: Throwable) {
                    }
                    host = null
                    driver = null
                }
                val readyHost = host ?: fail("dongle 初始化超时（host 缺失）")
                diagSink(AnchorLog.mark("init-done"))
                readyHost.localAddress()?.let { lastBdAddr = it.toString() }

                status("广播中「${identity.name}」，等待 iPhone 配对（请在手机蓝牙设置中选择该名称）…")
                val deadline = System.currentTimeMillis() + linkTimeoutMillis
                while (true) {
                    when (readyHost.phase) {
                        UsbBtHost.Phase.FAILED -> fail(
                            "建链失败：${readyHost.statusText}",
                            readyHost.failureClass,
                        )
                        UsbBtHost.Phase.STOPPED -> fail(
                            "dongle 已停止",
                            CarPlayFailureClass.Unknown,
                        )
                        else -> Unit
                    }
                    val remain = deadline - System.currentTimeMillis()
                    if (remain <= 0) fail("等待 iPhone 连接超时（${readyHost.statusText}）")
                    val dlc = readyHost.awaitIap2Dlc(minOf(remain, TAKE_SLICE_MILLIS))
                    if (dlc != null) {
                        return UsbBtRfcommStream(dlc, readyHost)
                    }
                }
            } catch (e: Throwable) {
                try {
                    host?.stop()
                } catch (_: Throwable) {
                }
                driver?.let {
                    try {
                        it.close()
                    } catch (_: Throwable) {
                    }
                }
                throw e
            }
        }

        fun probeHci(context: Context, onDiagnostic: (String) -> Unit = {}): String? {
            if (UsbBinderGate.suspect) return "D 态门禁生效（${UsbBinderGate.reason}），请重启车机"
            val usb = UsbBtSession.manager(context) ?: return "USB 服务不可用"
            val dongle = UsbBtSession.findDongle(usb) ?: return "未检测到 USB 蓝牙 dongle"
            if (!usb.hasPermission(dongle)) return "无 USB 访问权限（请重新插拔并允许授权）"
            val driver = UsbBtDriver.open(context, dongle, onDiagnostic = onDiagnostic)
                ?: return "打开 dongle 失败（${UsbBtSession.deviceLabel(dongle)}）"
            return try {
                val reply = driver.hciCommand(
                    HciCommands.READ_LOCAL_VERSION_INFORMATION,
                    ByteArray(0),
                    3_000,
                )
                if (reply == null) {
                    "HCI 初始化无应答（ReadLocalVersion 超时，${UsbBtSession.deviceLabel(dongle)}）"
                } else {
                    null
                }
            } catch (e: Throwable) {
                "HCI 初始化异常（${e.javaClass.simpleName}: ${e.message}）"
            } finally {
                runCatching { driver.close() }
            }
        }

        fun describe(context: Context): String {
            lastStatusText.takeIf { it.isNotBlank() }?.let { return it }
            val usb = UsbBtSession.manager(context)
                ?: return "USB 服务不可用"
            val dongle = UsbBtSession.findDongle(usb)
                ?: return "未检测到 USB 蓝牙 dongle（请确认已插入）"
            return "已检测到 dongle（${UsbBtSession.deviceLabel(dongle)}），待连接时探活"
        }

        fun dongleVidPid(context: Context): String? {
            val usb = UsbBtSession.manager(context) ?: return null
            val dongle = UsbBtSession.findDongle(usb) ?: return null
            return "%04x:%04x".format(dongle.vendorId, dongle.productId)
        }

        @Volatile
        private var diagSink: (String) -> Unit = { line -> Log.i(TAG, line) }

        private fun status(text: String) {
            lastStatusText = text

            diagSink(text)
        }

        private fun noteBinderSpan(source: String, startedMs: Long) {
            val elapsed = System.currentTimeMillis() - startedMs
            if (UsbBinderGate.noteCall(source, elapsed)) {
                diagSink(
                    "usb_246_03: layer=usb trigger=binder-slow holder=none" +
                        " gen=${UsbBtStandby.generationSnapshot} present=true" +
                        " next=forbid-open detail=$source ${elapsed}ms",
                )
            }
        }

        private fun handshakeRejected(): Boolean =
            UsbBtHost.pairStateSnapshot == PairState.PAIRED &&
                !UsbBtHost.hasActiveReconnectCandidate()

        private fun handshakeReason(startedAt: Long): String = when {
            handshakeRejected() ->
                "iPhone 拒绝配对：请在 iPhone 蓝牙设置中忽略本机后重新配对"
            UsbBtHost.lastLinkReadyAtMs >= startedAt ->
                "蓝牙已连上但 CarPlay 未响应：请在 iPhone 上打开 CarPlay 后重试"
            else ->
                "未收到 iPhone 响应：请确认手机蓝牙已开启，并在蓝牙列表中点选本机"
        }

        private fun fail(
            reason: String,
            failureClass: CarPlayFailureClass = CarPlayFailureClass.BtNoResponse,
        ): Nothing {
            status(reason)
            throw CarPlayClassifiedException(reason, failureClass)
        }
    }
}
