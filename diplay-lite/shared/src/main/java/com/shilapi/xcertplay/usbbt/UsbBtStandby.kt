package com.shilapi.xcertplay.usbbt

import android.content.Context
import android.util.Log
import com.shilapi.xcertplay.diag.AnchorLog
import com.shilapi.xcertplay.transport.BlockingDuplexByteStream

object UsbBtStandby {
    private const val TAG = UsbBtSession.TAG

    internal const val PAIRING_PREFS = "usbbt_pairing"

    const val LINK_WINDOW_MILLIS = 10 * 60_000L

    const val HANDOFF_WAIT_MILLIS = 120_000L

    private const val RETRY_DELAY_MILLIS = 2_000L

    private const val PAIR_CLEANUP_VC = 247

    private const val HANDOFF_POLL_MILLIS = 1_000L

    private const val PREV_HANDOFF_CLOSE_WAIT_MILLIS = 15_000L

    private const val RECLAIM_SETTLE_MILLIS = 500L

    private val lock = java.lang.Object()

    @Volatile
    var isRunning: Boolean = false
        private set

    @Volatile
    private var thread: Thread? = null

    @Volatile
    private var generation = 0

    @Volatile
    private var hostReadyGeneration = 0

    @Volatile
    private var linkName: String = "DiPlay 车机"

    @Volatile
    var statusText: String = ""
        private set

    @Volatile
    private var onLinkReady: (() -> Unit)? = null

    @Volatile
    private var keepAliveBroadcast = true

    private var slot: BlockingDuplexByteStream? = null

    @Volatile
    private var handedOff: HandoffStream? = null

    @Volatile
    var onPairSuccess: (() -> Unit)? = null

    fun start(
        context: Context,
        name: String,
        onDiagnostic: ((String) -> Unit)? = null,
        onLinkReady: (() -> Unit)? = null,
        keepAlive: Boolean = true,
    ) {
        UsbBtPairingBus.onPairSuccess = { onPairSuccess?.invoke() }
        linkName = name.ifBlank { "DiPlay 车机" }
        this.onLinkReady = onLinkReady
        this.keepAliveBroadcast = keepAlive

        val store = SharedPrefsPairingStore(context.applicationContext)
        UsbBtHost.pairingStore = store
        runCatching {
            val cleared = store.cleanupLegacyMultiDevice(PAIR_CLEANUP_VC)
            if (cleared != null && cleared > 1) {
                UsbBtHost.clearPairingMemory()
                diag(
                    onDiagnostic,
                    "pair-cleanup vc247：仅清外置 dongle 配对表，clearCount=$cleared，未触碰系统蓝牙",
                )
            }
        }.onFailure {
            Log.w(TAG, "pair-cleanup vc247: 失败（不阻断启动）${it.message}")
        }
        UsbBtHost.restorePairing()
        val myGeneration: Int
        synchronized(lock) {
            if (isRunning) {
                lock.notifyAll()
                return
            }
            isRunning = true
            generation++
            hostReadyGeneration = 0
            myGeneration = generation
        }
        val appContext = context.applicationContext ?: context
        val worker = Thread({ loop(appContext, onDiagnostic, myGeneration) }, "usbbt-standby").apply {
            isDaemon = true
        }
        thread = worker
        worker.start()
        diag(onDiagnostic, "usbbt-standby: 常驻广播启动，广播名「$linkName」")
    }

    fun stop() {
        val worker: Thread?
        synchronized(lock) {
            if (!isRunning) return
            isRunning = false
            generation++
            hostReadyGeneration = 0
            val pending = slot
            slot = null
            runCatching { pending?.close() }

            handedOff?.let {
                Log.i(TAG, "usbbt-standby: 停止时链路仍归控制器所有（close 由控制器负责）")
            }
            lock.notifyAll()
            worker = thread
            thread = null
        }
        statusText = "常驻广播已停止"
        runCatching { worker?.join(1000) }
    }

    val generationSnapshot: Int
        get() = synchronized(lock) { generation }

    val isHostReady: Boolean
        get() = synchronized(lock) { isRunning && hostReadyGeneration == generation && generation != 0 }

    fun awaitStream(timeoutMillis: Long): BlockingDuplexByteStream? {
        val deadline = System.currentTimeMillis() + timeoutMillis
        synchronized(lock) {
            while (true) {
                slot?.let {
                    slot = null
                    lock.notifyAll()
                    return it
                }
                val remain = deadline - System.currentTimeMillis()
                if (remain <= 0 || !isRunning) return null
                try {
                    lock.wait(minOf(remain, 1_000L))
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return null
                }
            }
        }
    }

    fun describe(): String = when {
        !isRunning -> "常驻广播未启动（需在设置里选「外置蓝牙」）"
        statusText.isNotBlank() -> statusText
        else -> "常驻广播启动中…"
    }

    val isUsable: Boolean
        get() = isRunning && UsbBtHost.pairStateSnapshot == PairState.PAIRED

    @Volatile var failStreak: Int = 0
        private set

    var pairConfirmHandler: ((addr: String, digits: String, answer: (Boolean) -> Unit) -> Unit)?
        get() = UsbBtHost.pairConfirmHandler
        set(value) {
            UsbBtHost.pairConfirmHandler = value
        }

    val pairState: PairState
        get() = UsbBtHost.pairStateSnapshot

    val pairedRemote: String?
        get() = UsbBtHost.pairedRemoteSnapshot

    fun enterPairingMode() = UsbBtHost.requestPairingMode(LINK_WINDOW_MILLIS)

    fun exitPairingMode() = UsbBtHost.cancelPairingMode()

    fun setDiscoverable(enabled: Boolean): Boolean {
        if (controllerHoldsLink()) {
            Log.i(TAG, "usbbt standby: discoverable switch refused（控制器占用中，保持原状态）")
            return false
        }
        UsbBtHost.setDiscoverableEnabled(enabled)
        val applied = UsbBtHost.applyScanModeNow()
        Log.i(
            TAG,
            "usbbt standby: discoverable ${if (enabled) "on" else "off"}" +
                "（Write_Scan_Enable=0x${if (enabled) "03" else "02"}，立即下发=$applied）",
        )
        return true
    }

    fun restoreDiscoverable(enabled: Boolean) {
        UsbBtHost.setDiscoverableEnabled(enabled)
        Log.i(TAG, "usbbt standby: restore discoverable=${if (enabled) "on" else "off"}（按配置）")
    }

    private fun controllerHoldsLink(): Boolean {
        val hold = handedOff
        if (hold != null && !hold.isClosed) return true

        val pending = synchronized(lock) { slot != null }
        if (pending) return true
        if (UsbBtHost.pairStateSnapshot == PairState.PAIRING) return true
        return UsbBtHost.isLinkBusy()
    }

    fun pairingRemainingMillis(): Long = UsbBtHost.pairingRemainingMillis()

    fun pairedDevices(): List<PairedDevice> = UsbBtHost.pairedDevicesSnapshot()

    fun hasSavedPairing(context: Context): Boolean {
        val prefs = context.getSharedPreferences(PAIRING_PREFS, Context.MODE_PRIVATE)
        for ((k, v) in prefs.all) {
            if (!k.startsWith("key_") || v !is String) continue
            if (v.length == 32) return true
        }
        return false
    }

    fun clearPairing() = UsbBtHost.clearPairing()

    fun dongleAddress(): String? = UsbBtHost.localAddressSnapshot

    fun discoveredDevices(): List<DiscoveredDevice> = UsbBtHost.discoveredDevicesSnapshot()

    val inquiryActive: Boolean get() = UsbBtHost.isInquiryActive()

    fun startPairing(address: String): Boolean = UsbBtHost.startPairing(address)

    val pairTarget: String? get() = UsbBtHost.pairTargetSnapshot()

    fun dongleInfo(): String? = UsbBtHost.dongleInfoSnapshot

    private fun loop(context: Context, onDiagnostic: ((String) -> Unit)?, myGeneration: Int) {
        var failures = 0
        failStreak = 0
        while (isRunning && myGeneration == generation) {

            val stale = handedOff
            if (stale != null) {
                if (stale.isClosed) {
                    handedOff = null
                } else {

                    val waitStartMs = System.currentTimeMillis()
                    diag(onDiagnostic, "usbbt-standby: 上一代交接流未释放，先等其 close 再重开（limit=${PREV_HANDOFF_CLOSE_WAIT_MILLIS}ms）")
                    awaitPreviousHandoffClosed(stale, myGeneration)
                    val waitedMs = System.currentTimeMillis() - waitStartMs
                    if (!isRunning || myGeneration != generation) break
                    if (!stale.isClosed) {
                        diag(onDiagnostic, "usbbt-standby: 等待超时，交接流仍未释放（elapsed=${waitedMs}ms，limit=${PREV_HANDOFF_CLOSE_WAIT_MILLIS}ms），本轮不重开广播")
                        sleepQuietly(RETRY_DELAY_MILLIS, myGeneration)
                        continue
                    }
                    handedOff = null
                    diag(onDiagnostic, "usbbt-standby: 上一代交接流已 close（elapsed=${waitedMs}ms）")

                    sleepQuietly(RECLAIM_SETTLE_MILLIS, myGeneration)
                    if (!isRunning || myGeneration != generation) break
                    diag(onDiagnostic, "usbbt-standby: 上一代链路已释放，重新开播")
                }
            }
            try {
                val raw = UsbBtBootstrapStream.openDirect(
                    context,
                    linkName,
                    onDiagnostic ?: {},
                    LINK_WINDOW_MILLIS,
                    onHostInitialized = {
                        synchronized(lock) {
                            if (isRunning && myGeneration == generation) hostReadyGeneration = myGeneration

                            failStreak = 0
                            lock.notifyAll()
                        }
                    },
                )
                failures = 0
                failStreak = 0

                val stream = HandoffStream(raw) { synchronized(lock) { lock.notifyAll() } }
                if (!publish(stream, myGeneration)) {
                    runCatching { stream.close() }
                    continue
                }
                diag(onDiagnostic, "usbbt-standby: iPhone 链路已就绪，等待控制器取用")

                val linkReadyAnchor = AnchorLog.linkReady()
                Log.i(TAG, linkReadyAnchor)
                onDiagnostic?.let { runCatching { it(linkReadyAnchor) } }
                runCatching { onLinkReady?.invoke() }

                val taken = awaitTaken(HANDOFF_WAIT_MILLIS, myGeneration)
                if (!isRunning || myGeneration != generation) {
                    closeSlot(stream)
                    break
                }
                if (!taken) {

                    if (!keepAliveBroadcast) {
                        diag(onDiagnostic, "usbbt-standby: 「保持常驻广播」已关，链路放弃")
                        closeSlot(stream)
                        isRunning = false
                        break
                    }

                    diag(onDiagnostic, "usbbt-standby: iPhone 链路暂无人取，保持就绪（slot 不释放）")
                    synchronized(lock) {
                        while (isRunning && myGeneration == generation && slot === stream) {
                            try {
                                lock.wait(HANDOFF_POLL_MILLIS)
                            } catch (_: InterruptedException) {
                                Thread.currentThread().interrupt()
                                break
                            }
                        }
                    }
                    if (!isRunning || myGeneration != generation) {
                        closeSlot(stream)
                        break
                    }
                }

                handedOff = stream
                diag(onDiagnostic, "usbbt-standby: 流已交出，暂停迭代（等控制器 close 后恢复常驻广播）")

                val handoffBeginAnchor = AnchorLog.mark("handoff-begin")
                Log.i(TAG, handoffBeginAnchor)
                onDiagnostic?.let { runCatching { it(handoffBeginAnchor) } }
                awaitHandoffClosed(stream, myGeneration)

                if (stream.isClosed) handedOff = null
                if (!isRunning || myGeneration != generation) {
                    Log.i(TAG, "usbbt-standby: 交接期间已停止（g=$myGeneration/当前 g=$generation），不再重开广播")
                    break
                }
                diag(onDiagnostic, "usbbt-standby: 流 close，恢复常驻广播")

                val handoffEndAnchor = AnchorLog.mark("handoff-end")
                Log.i(TAG, handoffEndAnchor)
                onDiagnostic?.let { runCatching { it(handoffEndAnchor) } }

                sleepQuietly(RECLAIM_SETTLE_MILLIS, myGeneration)
                if (!isRunning || myGeneration != generation) {
                    Log.i(TAG, "usbbt-standby: 静默窗期间已停止（g=$myGeneration/当前 g=$generation），不再重开广播")
                    break
                }
            } catch (error: Throwable) {

                if (error.message?.startsWith("等待 iPhone 连接超时") == true) {

                    sleepQuietly(RECLAIM_SETTLE_MILLIS, myGeneration)
                    continue
                }
                failures++
                failStreak = failures
                statusText = error.message ?: "常驻广播失败"

                val delay = UsbBtRetryPolicy.delayAfterFailure(failures)
                diag(
                    onDiagnostic,
                    "usbbt-standby: 本轮失败（第 $failures/${UsbBtRetryPolicy.MAX_ATTEMPTS} 次）: ${error.message}，" +
                        (if (failures >= UsbBtRetryPolicy.MAX_ATTEMPTS) "停止自动重试" else "${delay}ms 后重试"),
                )
                if (failures >= UsbBtRetryPolicy.MAX_ATTEMPTS) {
                    statusText = "连续 ${UsbBtRetryPolicy.MAX_ATTEMPTS} 次重开失败，已停止自动重试（可插拔 dongle 或重启车机）"

                    synchronized(lock) {
                        isRunning = false
                        hostReadyGeneration = 0
                    }
                    break
                }
                sleepQuietly(delay, myGeneration)
            }
        }
        if (myGeneration != generation) {
            Log.i(TAG, "usbbt-standby: 旧代际（g=$myGeneration）循环退出（当前 g=$generation）")
        }

        if (failures < UsbBtRetryPolicy.MAX_ATTEMPTS) statusText = "常驻广播已停止"
        diag(onDiagnostic, "usbbt-standby: 线程退出")
    }

    private fun closeSlot(stream: BlockingDuplexByteStream) {
        synchronized(lock) {
            if (slot === stream) slot = null
        }
        runCatching { stream.close() }
        synchronized(lock) { lock.notifyAll() }
    }

    private fun awaitHandoffClosed(stream: HandoffStream, myGeneration: Int) {
        synchronized(lock) {
            while (isRunning && myGeneration == generation && !stream.isClosed) {
                try {
                    lock.wait(HANDOFF_POLL_MILLIS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return
                }
            }
        }
    }

    private fun awaitPreviousHandoffClosed(stream: HandoffStream, myGeneration: Int) {
        val deadline = System.currentTimeMillis() + PREV_HANDOFF_CLOSE_WAIT_MILLIS
        synchronized(lock) {
            while (isRunning && myGeneration == generation && !stream.isClosed) {
                val remain = deadline - System.currentTimeMillis()
                if (remain <= 0) return
                try {
                    lock.wait(minOf(remain, HANDOFF_POLL_MILLIS))
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return
                }
            }
        }
    }

    private fun publish(stream: BlockingDuplexByteStream, myGeneration: Int): Boolean {
        synchronized(lock) {
            if (!isRunning || myGeneration != generation) return false
            slot = stream
            lock.notifyAll()
            return true
        }
    }

    private fun awaitTaken(maxMillis: Long, myGeneration: Int): Boolean {
        val deadline = System.currentTimeMillis() + maxMillis
        synchronized(lock) {
            while (slot != null && isRunning && myGeneration == generation) {
                val remain = deadline - System.currentTimeMillis()
                if (remain <= 0) return false
                try {
                    lock.wait(minOf(remain, 1_000L))
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return false
                }
            }
            return slot == null
        }
    }

    private fun sleepQuietly(millis: Long, myGeneration: Int) {
        val deadline = System.currentTimeMillis() + millis
        while (isRunning && myGeneration == generation) {
            val remain = deadline - System.currentTimeMillis()
            if (remain <= 0) return
            try {
                Thread.sleep(minOf(remain, 200L))
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return
            }
        }
    }

    private fun diag(onDiagnostic: ((String) -> Unit)?, line: String) {
        statusText = line
        Log.i(TAG, line)
        if (onDiagnostic != null) runCatching { onDiagnostic(line) }
    }

    private class HandoffStream(
        private val delegate: BlockingDuplexByteStream,
        private val onClosed: () -> Unit,
    ) : BlockingDuplexByteStream {
        @Volatile
        var isClosed: Boolean = false
            private set

        private val closing = java.util.concurrent.atomic.AtomicBoolean(false)

        override fun send(data: ByteArray) = delegate.send(data)

        override fun recv(maxBytes: Int, timeoutMillis: Long): ByteArray? =
            delegate.recv(maxBytes, timeoutMillis)

        override fun close() {
            if (!closing.compareAndSet(false, true)) return
            try {
                delegate.close()
            } finally {

                isClosed = true
                runCatching { onClosed() }
            }
        }
    }
}

private class SharedPrefsPairingStore(context: Context) : UsbBtPairingStore {
    private val prefs = context.getSharedPreferences("usbbt_pairing", Context.MODE_PRIVATE)

    private companion object {

        const val KEY_SOLE_ADDR = "sole_addr"

        const val KEY_CLEANUP_VC = "pair_cleanup_vc"
    }

    override fun loadAll(): Map<String, Pair<ByteArray, String?>> {
        val out = LinkedHashMap<String, Pair<ByteArray, String?>>()
        for ((k, v) in prefs.all) {
            if (!k.startsWith("key_") || v !is String) continue
            val key = hexToBytes(v) ?: continue
            if (key.size != 16) continue
            val addrKey = k.substring(4)
            out[addrKey] = key to prefs.getString("name_$addrKey", null)
        }
        return out
    }

    override fun saveName(addrKey: String, name: String) {
        prefs.edit().putString("name_$addrKey", name).apply()
    }

    override fun clear() {

        val e = prefs.edit()
        for (key in prefs.all.keys) {
            if (key.startsWith("key_") || key.startsWith("name_") || key == KEY_SOLE_ADDR) {
                e.remove(key)
            }
        }
        e.apply()
    }

    override fun remove(addrKey: String) {
        val e = prefs.edit().remove("key_$addrKey").remove("name_$addrKey")
        if (prefs.getString(KEY_SOLE_ADDR, null) == addrKey) e.remove(KEY_SOLE_ADDR)
        e.apply()
    }

    override fun saveExclusive(addrKey: String, linkKey: ByteArray, name: String?) {

        val cleanupVc = prefs.getInt(KEY_CLEANUP_VC, 0)
        val e = prefs.edit().clear()
        e.putString("key_$addrKey", toHex(linkKey))
        if (name != null) e.putString("name_$addrKey", name)
        e.putString(KEY_SOLE_ADDR, addrKey)
        if (cleanupVc > 0) e.putInt(KEY_CLEANUP_VC, cleanupVc)
        e.apply()
    }

    fun cleanupLegacyMultiDevice(vc: Int): Int? {
        if (prefs.getInt(KEY_CLEANUP_VC, 0) >= vc) return null
        val count = loadAll().size
        val e = prefs.edit()
        if (count > 1) e.clear()
        e.putInt(KEY_CLEANUP_VC, vc)
        if (!e.commit()) return null
        return count
    }

    private fun toHex(data: ByteArray): String =
        data.joinToString("") { "%02x".format(it.toInt() and 0xff) }

    private fun hexToBytes(hex: String): ByteArray? {
        if (hex.length % 2 != 0) return null
        return try {
            ByteArray(hex.length / 2) { i -> hex.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
        } catch (_: Throwable) {
            null
        }
    }
}
