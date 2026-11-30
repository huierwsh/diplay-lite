package com.shilapi.xcertplay.usbbt

import android.util.Log
import com.shilapi.xcertplay.CarPlayFailureClass
import com.shilapi.xcertplay.diag.AnchorLog
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

enum class PairState { UNPAIRED, PAIRING, PAIRED }

class PairedDevice(val address: String, val name: String?)

class DiscoveredDevice(
    val address: String,
    val name: String?,
    val rssi: Int?,
    val classOfDevice: Int,
    val lastSeenMillis: Long,
)

internal interface UsbBtPairingStore {
    fun loadAll(): Map<String, Pair<ByteArray, String?>>
    fun saveName(addrKey: String, name: String)
    fun clear()

    fun remove(addrKey: String)

    fun saveExclusive(addrKey: String, linkKey: ByteArray, name: String?)
}

internal class UsbBtHost(
    private val identity: UsbBtIdentity,
    private val driver: UsbBtDriver,
    private val log: (String) -> Unit,
) : UsbBtDriver.Listener {

    enum class Phase { IDLE, STARTING, DISCOVERABLE, FAILED, STOPPED }

    private class Step(
        val name: String,
        val opcode: Int,
        val required: Boolean,
        val build: () -> ByteArray,
    )

    private class AuthRetry(val attempts: Int, val nextAt: Long)

    companion object {
        private const val STEP_TIMEOUT_MILLIS = 3000L
        private const val AUTH_RETRY_BASE_MILLIS = 1000L
        private const val AUTH_RETRY_MAX_MILLIS = 10000L
        private const val ACL_CREDITS_MAX = 64
        private const val PAGE_TIMEOUT_MILLIS = 30000L

        private const val PAGE_RETRY_MAX = 3
        private const val PAGE_RETRY_GAP_MILLIS = 2000L

        private const val IAP2_RETRY_MAX = 8
        private const val IAP2_RETRY_GAP_MILLIS = 1500L

        private const val AUTO_RECONNECT_AFTER_RESTORE_MILLIS = 1500L
        private const val AUTO_RECONNECT_AFTER_DROP_MILLIS = 3000L

        private const val PAIR_CONFIRM_TIMEOUT_MILLIS = 30000L

        private const val INQUIRY_LISTEN_GAP_MILLIS = 6000L

        private const val STATUS6_HEAL_WINDOW_MILLIS = 60_000L
        private const val STATUS6_HEAL_MIN_GAP_MILLIS = 60_000L
        private const val STATUS6_HEAL_FUSE_WINDOW_MILLIS = 5 * 60_000L
        private const val STATUS6_HEAL_FUSE_MAX = 3

        private const val RECONNECT_BUFFER_MILLIS = 60_000L

        private const val PSM_SDP = 1
        private const val PSM_RFCOMM = 3

        @Volatile
        var pairStateSnapshot: PairState = PairState.UNPAIRED
            private set

        @Volatile
        var pairedRemoteSnapshot: String? = null
            private set

        private val sharedLinkKeys = ConcurrentHashMap<String, ByteArray>()

        @Volatile
        var discoverableEnabled: Boolean = true
            private set

        internal fun setDiscoverableEnabled(enabled: Boolean) {
            discoverableEnabled = enabled
        }

        fun isDiscoverableEnabled(): Boolean = discoverableEnabled

        fun isLinkBusy(): Boolean {
            val host = activeHost ?: return false
            return host.hasAclLink || host.isPaging
        }

        internal fun applyScanModeNow(): Boolean = activeHost?.pushScanModeNow() == true

        @Volatile
        internal var pairingStore: UsbBtPairingStore? = null

        private val rejectedKeyAddrs: MutableSet<String> =
            Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())

        internal fun hasActiveReconnectCandidate(): Boolean =
            pairStateSnapshot == PairState.PAIRED && sharedLinkKeys.keys.any { it !in rejectedKeyAddrs }

        @Volatile
        var lastLinkReadyAtMs = 0L
            private set

        @Volatile
        private var linkReadyAtMs = 0L

        @Volatile
        private var lastLinkLostAtMs = 0L

        internal fun evaluateScanMode(): Int {
            val now = System.currentTimeMillis()
            if (now < discoveryWindowUntil) return 3
            if (!discoverableEnabled) return 2
            if (sharedLinkKeys.isNotEmpty()) {
                val since = maxOf(linkReadyAtMs, lastLinkLostAtMs)
                return if (now - since < RECONNECT_BUFFER_MILLIS) 3 else 2
            }
            return 3
        }

        private val pairedNames = ConcurrentHashMap<String, String>()

        @Volatile
        var localAddressSnapshot: String? = null
            private set

        @Volatile
        private var discoveryWindowUntil = 0L

        fun pairedDevicesSnapshot(): List<PairedDevice> = sharedLinkKeys.keys.sorted().map { key ->
            PairedDevice(key.chunked(2).joinToString(":"), pairedNames[key])
        }

        internal fun restorePairing() {
            val store = pairingStore ?: return

            if (pairStateSnapshot == PairState.PAIRING) {
                Log.i(UsbBtSession.TAG, "pair restore: 跳过（配对进行中）")
                return
            }
            val saved = try {
                store.loadAll()
            } catch (t: Throwable) {
                Log.w(UsbBtSession.TAG, "pair restore: 读取持久化失败 ${t.message}")
                return
            }
            if (saved.isEmpty()) return
            var lastAddr: BdAddr? = null
            for ((key, pair) in saved) {
                if (pair.first.size != 16) continue
                sharedLinkKeys[key] = pair.first
                if (!pair.second.isNullOrEmpty()) pairedNames[key] = pair.second!!
                lastAddr = try {
                    BdAddr(key.toLong(16))
                } catch (_: Throwable) {
                    null
                }
            }
            if (sharedLinkKeys.isEmpty()) return
            pairStateSnapshot = PairState.PAIRED
            pairedRemoteSnapshot = lastAddr?.redacted()
            Log.i(
                UsbBtSession.TAG,
                "host: pair restore: bonded（尚未本轮认证，secured 为空）" +
                    " addr=${lastAddr?.redacted() ?: "-"} count=${sharedLinkKeys.size}",
            )

            activeHost?.armAutoReconnect(lastAddr, AUTO_RECONNECT_AFTER_RESTORE_MILLIS)
        }

        fun clearPairing() {
            clearPairingMemory()
            try {
                pairingStore?.clear()
            } catch (_: Throwable) {
            }
            Log.i(UsbBtSession.TAG, "host: pair state=UNPAIRED remote=-（清除配对，含持久化）")
        }

        internal fun clearPairingMemory() {
            sharedLinkKeys.clear()
            pairedNames.clear()
            pairStateSnapshot = PairState.UNPAIRED
            pairedRemoteSnapshot = null
        }

        fun requestPairingMode(windowMillis: Long) {
            discoveryWindowUntil = System.currentTimeMillis() + windowMillis

            Log.i(UsbBtSession.TAG, AnchorLog.mark("pair-window-open"))
        }

        fun cancelPairingMode() {

            if (discoveryWindowUntil != 0L) Log.i(UsbBtSession.TAG, AnchorLog.mark("pair-window-close"))
            discoveryWindowUntil = 0L
        }

        fun pairingRemainingMillis(): Long = discoveryWindowUntil - System.currentTimeMillis()

        private val discoveredDevices = ConcurrentHashMap<String, DiscoveredDevice>()

        @Volatile
        private var activeHost: UsbBtHost? = null

        @Volatile
        private var pairTarget: String? = null

        @Volatile
        var dongleInfoSnapshot: String? = null
            private set

        fun discoveredDevicesSnapshot(): List<DiscoveredDevice> =
            discoveredDevices.values.sortedByDescending { it.lastSeenMillis }

        fun isInquiryActive(): Boolean = activeHost?.inquiryRunning == true

        fun pairTargetSnapshot(): String? = pairTarget

        @Volatile
        internal var controllerWaitingForLink: Boolean = false

        fun isHostReady(): Boolean = activeHost?.phase == Phase.DISCOVERABLE

        fun startPairing(address: String): Boolean = activeHost?.pageForPairing(address) ?: false

        internal fun requestActiveConnect(): Boolean {
            val host = activeHost ?: return false

            if (host.phase != Phase.DISCOVERABLE) return false

            if (host.hasAclLink) {
                Log.i(UsbBtSession.TAG, "host: 链路已在（incoming/outgoing 已建立），跳过 page（角色=被叫方）")
                return true
            }
            if (host.isPaging) {
                Log.i(UsbBtSession.TAG, "host: page 已在飞，不重复发起（角色=主叫方）")
                return true
            }

            val key = sharedLinkKeys.keys.firstOrNull { it !in rejectedKeyAddrs }
            if (key == null) {
                if (sharedLinkKeys.isNotEmpty()) {
                    Log.i(UsbBtSession.TAG, "host: 已存 key 本轮均被拒，不再主动 page（等对端回连或重新配对）")
                }
                return false
            }
            val addr = try {
                BdAddr(key.toLong(16))
            } catch (_: Throwable) {
                return false
            }
            return host.connectTo(addr)
        }

        @Volatile
        var pairConfirmHandler: ((addr: String, digits: String, answer: (Boolean) -> Unit) -> Unit)? = null

        private fun btVersionName(v: Int): String = when (v) {
            0 -> "1.0"; 1 -> "1.1"; 2 -> "1.2"; 3 -> "2.0"; 4 -> "2.1"; 5 -> "3.0"
            6 -> "4.0"; 7 -> "4.1"; 8 -> "4.2"; 9 -> "5.0"; 10 -> "5.1"; 11 -> "5.2"
            12 -> "5.3"; 13 -> "5.4"
            else -> "0x%02x".format(v)
        }

        private fun btManufacturerName(id: Int): String = when (id) {
            0x0002 -> "Intel"; 0x000a -> "CSR"; 0x000f -> "Broadcom"
            0x001d -> "Qualcomm"; 0x0000 -> "Ericsson"
            else -> "厂商0x%04x".format(id)
        }

        private fun recordDongleInfo(payload: ByteArray) {
            if (payload.size < 8) return
            val hciVer = payload[0].toInt() and 0xff
            val hciRev = (payload[1].toInt() and 0xff) or ((payload[2].toInt() and 0xff) shl 8)
            val lmpVer = payload[3].toInt() and 0xff
            val mfr = (payload[4].toInt() and 0xff) or ((payload[5].toInt() and 0xff) shl 8)
            dongleInfoSnapshot = btManufacturerName(mfr) +
                " · HCI " + btVersionName(hciVer) + "(rev 0x" + "%04x".format(hciRev) + ")" +
                " · LMP " + btVersionName(lmpVer)
        }
    }

    @Volatile
    var phase: Phase = Phase.IDLE
        private set

    internal val hasAclLink: Boolean get() = connections.isNotEmpty()

    internal val isPaging: Boolean get() = paging.get() != null

    private fun settlePairStateAfterFailure(addr: BdAddr?) {
        if (linkKeys.isEmpty()) {
            updatePairState(PairState.UNPAIRED, addr)
        } else if (pairStateSnapshot != PairState.PAIRED) {

            pairStateSnapshot = PairState.PAIRED
            log("pair state=PAIRED remote=${pairedRemoteSnapshot ?: "-"}（存在已保存 link key，本次失败不回退）")
        }
    }

    @Volatile
    var statusText: String = "未启动"
        private set

    @Volatile
    var failureClass: CarPlayFailureClass = CarPlayFailureClass.Unknown
        private set

    private fun setStatus(text: String) {
        statusText = text
        log(text)
        onStatus?.invoke(text)
    }

    private fun updatePairState(state: PairState, remote: BdAddr?) {
        val remoteText = remote?.redacted()
        val previous = pairStateSnapshot
        if (previous == state && pairedRemoteSnapshot == remoteText) return
        pairStateSnapshot = state
        pairedRemoteSnapshot = remoteText
        log("pair state=$state remote=${remoteText ?: "-"}")
        if (state == PairState.PAIRED) {

            log(AnchorLog.mark("pair-done"))

            if (previous == PairState.PAIRING) UsbBtPairingBus.onPairSuccess?.invoke()
        }
    }

    @Volatile
    var onStatus: ((String) -> Unit)? = null

    fun localAddress(): BdAddr? = localAddr

    fun awaitIap2Dlc(timeoutMillis: Long): RfcommDlc? = iap2Link.take(timeoutMillis)

    private var steps: List<Step> = emptyList()
    private var stepIndex = 0

    private class PendingCommand(val opcode: Int, val params: ByteArray)

    private val commandQueue = ArrayDeque<PendingCommand>()

    @Volatile
    private var commandThreadRunning = false
    private var commandThread: Thread? = null

    @Volatile
    private var localAddr: BdAddr? = null

    @Volatile
    private var currentScanMode = -1
    @Volatile
    private var aclPackets = 1
    @Volatile
    private var aclDataLength = 27
    @Volatile
    private var inquiryTxPower: Int? = null

    private val linkKeys: ConcurrentHashMap<String, ByteArray> get() = sharedLinkKeys

    private val connections = ConcurrentHashMap<Int, BdAddr>()

    private val outgoing = Collections.newSetFromMap(ConcurrentHashMap<Int, Boolean>())
    private val securing = Collections.newSetFromMap(ConcurrentHashMap<Int, Boolean>())
    private val secured = Collections.newSetFromMap(ConcurrentHashMap<Int, Boolean>())
    private val startedIap2 = Collections.newSetFromMap(ConcurrentHashMap<Int, Boolean>())
    private val authRetries = ConcurrentHashMap<Int, AuthRetry>()

    @Volatile
    private var inquiryRunning = false

    @Volatile
    private var lastInquiryCompleteAt = 0L

    private val paging = AtomicReference<BdAddr?>(null)
    @Volatile
    private var pagingSince = 0L

    @Volatile
    private var pageRetryAddr: BdAddr? = null
    @Volatile
    private var pageRetryLeft = 0
    @Volatile
    private var pageRetryAt = 0L

    private var healLastAddrKey: String? = null
    private var healLastAddrAt = 0L
    private var healLastGlobalAt = 0L
    private var healFuseStartAt = 0L
    private var healFuseCount = 0

    @Volatile
    private var iap2RetryHandle = -1
    @Volatile
    private var iap2RetryAt = 0L
    @Volatile
    private var iap2RetryCount = 0

    @Volatile
    private var pendingConfirm: BdAddr? = null
    @Volatile
    private var pendingConfirmSince = 0L

    private fun answerPairConfirm(addr: BdAddr, ok: Boolean) {
        val pending = pendingConfirm
        if (pending == null || pending.value != addr.value) return
        pendingConfirm = null
        pendingConfirmSince = 0
        if (ok) {
            enqueueCommand(HciCommands.USER_CONFIRMATION_REQUEST_REPLY, addr.toLittleEndian())
            log("pair confirm accepted for ${addr.redacted()}")
        } else {
            enqueueCommand(HciCommands.USER_CONFIRMATION_REQUEST_NEGATIVE_REPLY, addr.toLittleEndian())
            settlePairStateAfterFailure(addr)
            log("pair confirm cancel（用户取消）${addr.redacted()}")
        }
    }

    private val aclLock = Object()
    private val aclQueue = ArrayDeque<Pair<Int, ByteArray>>()

    @Volatile
    private var aclCredits = 1
    private val aclOutstanding = ConcurrentHashMap<Int, Int>()

    private val l2capLock = Object()
    private val reassembler = L2capReassembler()
    private val iap2Link = UsbBtIap2Link()

    private fun newRfcommService(connectTo: Int?): RfcommL2capService =
        RfcommL2capService(
            serverChannels = setOf(identity.iap2RfcommChannel),
            log = log,
            onOpen = { dlc ->

                resetIap2Retry()
                setStatus("iAP2 流已就绪")
                iap2Link.offer(dlc)
            },
            connectTo = connectTo,
        )

    private val l2cap = L2capLayer(

        services = mapOf(
            PSM_SDP to SdpServer(identity.iap2RfcommChannel, log = log),
            PSM_RFCOMM to newRfcommService(connectTo = null),
        ),
        send = { handle, payload -> sendAclFlow(handle, payload) },
        observer = object : L2capLayer.Observer {
            override fun onPeerService(handle: Int, addr: BdAddr?, psm: Int, supported: Boolean) {
                log("l2cap: peer uses psm=$psm supported=$supported")
            }
        },
    )

    @Volatile
    var onReady: (() -> Unit)? = null

    fun start() {
        if (phase != Phase.IDLE) return
        phase = Phase.STARTING
        setStatus("正在初始化 USB 蓝牙 dongle…")
        steps = buildSteps()
        stepIndex = 0
        log("usbbt: init sequence: ${steps.joinToString("→") { it.name }}（无 Reset 步）")
        log("start entered，steps=${steps.size}")
        commandThreadRunning = true
        commandThread = Thread({ commandLoop() }, "usb-bt-commands").apply {
            isDaemon = true
            start()
        }

        steps.firstOrNull()?.let {
            log("enqueue first command 0x%04x".format(it.opcode))
            enqueueCommand(it.opcode, it.build())
        }
    }

    private fun buildSteps(): List<Step> = listOf(
        Step("ReadLocalVersion", HciCommands.READ_LOCAL_VERSION_INFORMATION, false) { ByteArray(0) },
        Step("ReadLocalFeatures", HciCommands.READ_LOCAL_SUPPORTED_FEATURES, false) { ByteArray(0) },
        Step("ReadBdAddr", HciCommands.READ_BD_ADDR, true) { ByteArray(0) },
        Step("ReadBufferSize", HciCommands.READ_BUFFER_SIZE, true) { ByteArray(0) },
        Step("SetEventMask", HciCommands.SET_EVENT_MASK, true) { UsbBtIdentity.eventMask() },
        Step("WriteSimplePairingMode", HciCommands.WRITE_SIMPLE_PAIRING_MODE, true) { byteArrayOf(1) },
        Step("WriteInquiryMode", HciCommands.WRITE_INQUIRY_MODE, false) { byteArrayOf(2) },
        Step(
            "WriteDefaultLinkPolicy",
            HciCommands.WRITE_DEFAULT_LINK_POLICY_SETTINGS,
            false,
        ) { HciCommands.le16(5) },
        Step("WriteClassOfDevice", HciCommands.WRITE_CLASS_OF_DEVICE, true) {
            byteArrayOf(
                (identity.classOfDevice and 0xff).toByte(),
                ((identity.classOfDevice ushr 8) and 0xff).toByte(),
                ((identity.classOfDevice ushr 16) and 0xff).toByte(),
            )
        },
        Step("WriteLocalName", HciCommands.WRITE_LOCAL_NAME, true) {
            (HciCommands.utf8Prefix(247, identity.name) + ByteArray(248)).copyOf(248)
        },
        Step("ReadInquiryResponseTxPower", HciCommands.READ_INQUIRY_RESPONSE_TX_POWER, false) { ByteArray(0) },
        Step("WriteExtendedInquiryResponse", HciCommands.WRITE_EXTENDED_INQUIRY_RESPONSE, false) {
            val eir = identity.extendedInquiryResponse(inquiryTxPower)
            byteArrayOf(1) + eir.copyOf(240)
        },
        Step("WriteInquiryScanType", HciCommands.WRITE_INQUIRY_SCAN_TYPE, false) { byteArrayOf(1) },
        Step("WritePageScanType", HciCommands.WRITE_PAGE_SCAN_TYPE, false) { byteArrayOf(1) },

        Step("WriteScanEnable", HciCommands.WRITE_SCAN_ENABLE, true) { byteArrayOf(2) },
    )

    private fun commandLoop() {
        while (commandThreadRunning) {
            val pending = synchronized(commandQueue) { commandQueue.removeFirstOrNull() }
            if (pending == null) {
                try {
                    Thread.sleep(50)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                }
                continue
            }
            var status = -1
            var payload: ByteArray? = null
            try {
                val ret = driver.hciCommand(pending.opcode, pending.params, STEP_TIMEOUT_MILLIS)
                if (ret != null) {
                    status = 0
                    payload = ret
                }
            } catch (e: UsbBtDriver.HciStatusException) {
                status = e.status
            } catch (e: Throwable) {
                log("command 0x%04x failed: $e".format(pending.opcode))
            }
            onCommandResult(pending.opcode, status, payload)
        }
    }

    private fun enqueueCommand(opcode: Int, params: ByteArray) {
        synchronized(commandQueue) { commandQueue.addLast(PendingCommand(opcode, params)) }
    }

    private fun onCommandResult(opcode: Int, status: Int, payload: ByteArray?) {
        if (phase != Phase.STARTING) return
        val step = steps.getOrNull(stepIndex) ?: return
        if (step.opcode != opcode) return
        if (status == 0) {
            absorb(opcode, payload)
        } else if (step.required) {
            val reason = if (status < 0) "timeout:${step.name}" else "${step.name} status 0x%02x".format(status)
            failWith(reason)
            return
        }
        stepIndex++
        if (stepIndex >= steps.size) {
            phase = Phase.DISCOVERABLE
            currentScanMode = 2
            aclCredits = aclPackets
            activeHost = this
            setStatus("dongle 就绪（${localAddr ?: "地址未知"}），等待 iPhone 连接")

            if (controllerWaitingForLink && requestActiveConnect()) {
                Log.i(UsbBtSession.TAG, "host: 初始化完成且控制器在等链路 → 补踢回连")
            }
            onReady?.invoke()
        } else {

            val next = steps[stepIndex]
            enqueueCommand(next.opcode, next.build())
        }
    }

    private fun absorb(opcode: Int, payload: ByteArray?) {
        if (payload == null) return
        when (opcode) {
            HciCommands.READ_BD_ADDR ->
                if (payload.size >= 6) {
                    localAddr = BdAddr.of(payload, 0)
                    localAddressSnapshot = localAddr?.toString()
                }
            HciCommands.READ_BUFFER_SIZE ->
                if (payload.size >= 4) {
                    aclPackets = maxOf(1, le16(payload, 0))
                    aclDataLength = maxOf(27, le16(payload, 2))
                    log("buffer size: aclPackets=$aclPackets aclDataLength=$aclDataLength")
                }
            HciCommands.READ_INQUIRY_RESPONSE_TX_POWER ->
                if (payload.isNotEmpty()) {
                    inquiryTxPower = payload[0].toInt()
                }

            HciCommands.READ_LOCAL_VERSION_INFORMATION -> recordDongleInfo(payload)
        }
    }

    private fun le16(b: ByteArray, off: Int): Int =
        (b[off].toInt() and 0xff) or ((b[off + 1].toInt() and 0xff) shl 8)

    fun failWith(reason: String, failure: CarPlayFailureClass = CarPlayFailureClass.BtNoResponse) {
        if (phase == Phase.STOPPED) return
        phase = Phase.FAILED
        statusText = reason
        failureClass = failure
        log("host failed: $reason")

        if (sharedLinkKeys.isEmpty()) {
            updatePairState(PairState.UNPAIRED, null)
        } else {
            log("host: 已有持久化 link key，host 失败不回退 pair state")
        }
        iap2Link.reset()
    }

    fun stop() {
        if (phase == Phase.STOPPED) return
        phase = Phase.STOPPED
        statusText = "已停止"
        inquiryRunning = false
        pageRetryAddr = null
        pageRetryLeft = 0
        pageRetryAt = 0
        if (activeHost === this) activeHost = null

        commandThreadRunning = false
        synchronized(commandQueue) { commandQueue.clear() }
        for (handle in connections.keys.toList()) {
            try {

                driver.hciSend(HciCommands.DISCONNECT, HciCommands.le16(handle and 0xfff) + byteArrayOf(0x13))
            } catch (_: Throwable) {
            }
        }
        try {

            driver.hciCommand(HciCommands.WRITE_SCAN_ENABLE, byteArrayOf(0), 150)
        } catch (_: Throwable) {
        }

        try {
            driver.hciCommand(HciCommands.RESET, ByteArray(0), 150)
        } catch (_: Throwable) {
        }
        iap2Link.reset()
        driver.close()
        commandThread?.let {
            if (Thread.currentThread() !== it) {
                try {
                    it.join(3500)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                }
            }
        }
    }

    fun connectTo(addr: BdAddr): Boolean {
        if (phase != Phase.DISCOVERABLE) return false

        if (hasAclLink || isPaging) {
            log(
                "host: 跳过 page（角色=" +
                    (if (hasAclLink) "被叫方：链路已在" else "主叫方：page 在飞") + "）",
            )
            return true
        }
        if (!linkKeys.containsKey(addr.key())) {
            setStatus("未与 ${addr.redacted()} 配对过，等待对端回连")
            return false
        }
        if (!paging.compareAndSet(null, addr)) return false

        if (inquiryRunning) {
            inquiryRunning = false
            driver.hciSend(HciCommands.INQUIRY_CANCEL)
            log("inquiry cancel（主动回连，射频让给 page）")
        }
        pageRetryAddr = addr
        pageRetryLeft = PAGE_RETRY_MAX
        pageRetryAt = 0
        pagingSince = System.currentTimeMillis()
        setStatus("正在连接 ${addr.redacted()}…")

        driver.hciSend(
            HciCommands.CREATE_CONNECTION,
            addr.toLittleEndian() + HciCommands.le16(52248) + byteArrayOf(1, 0) + HciCommands.le16(0) + byteArrayOf(1),
        )
        return true
    }

    fun openIap2OnLink(handle: Int) {
        if (!connections.containsKey(handle)) return
        if (secured.contains(handle)) {
            startIap2(handle)
        } else {
            securing.add(handle)

            driver.hciSend(HciCommands.AUTHENTICATION_REQUESTED, HciCommands.le16(handle and 0xfff))
        }
    }

    private fun startIap2(handle: Int) {
        if (!startedIap2.add(handle)) return
        iap2RetryAt = 0
        setStatus("正在查询 iAP2 服务…")
        val onFailed = { code: Int ->
            startedIap2.remove(handle)
            setStatus("iAP2 服务查询失败（l2cap result=$code）")
            scheduleIap2Retry(handle, "l2cap refused result=$code")
        }
        val query = SdpRfcommChannelQuery(UsbBtIdentity.IAP2_IPHONE_UUID) { channel ->
            if (channel == null) {
                startedIap2.remove(handle)
                setStatus("对端未提供 iAP2 RFCOMM 服务")
                scheduleIap2Retry(handle, "SDP 未返回信道")
                return@SdpRfcommChannelQuery
            }
            if (!iap2Link.isOpen()) {
                setStatus("正在建立 RFCOMM（信道 $channel）…")
                synchronized(l2capLock) {
                    l2cap.connect(handle, PSM_RFCOMM, newRfcommService(channel), onFailed)
                }
            }
        }
        synchronized(l2capLock) {
            l2cap.connect(handle, PSM_SDP, query, onFailed)
        }
    }

    private fun scheduleIap2Retry(handle: Int, reason: String) {
        if (iap2RetryCount >= IAP2_RETRY_MAX) {
            log("iAP2 放弃：$reason（已重试 $iap2RetryCount 次）")
            iap2RetryHandle = -1
            iap2RetryAt = 0
            iap2RetryCount = 0
            setStatus("iAP2 建链失败（$reason）")
            return
        }
        iap2RetryCount++
        iap2RetryHandle = handle
        iap2RetryAt = System.currentTimeMillis() + IAP2_RETRY_GAP_MILLIS
        log("iAP2 retry 排程 $iap2RetryCount/$IAP2_RETRY_MAX：$reason → ${IAP2_RETRY_GAP_MILLIS}ms 后重试")
    }

    private fun resetIap2Retry() {
        iap2RetryHandle = -1
        iap2RetryAt = 0
        iap2RetryCount = 0
    }

    internal fun armAutoReconnect(addr: BdAddr?, delayMillis: Long) {
        if (addr == null || phase != Phase.DISCOVERABLE) return

        if (!discoverableEnabled) {
            log("host: 总闸关闭，跳过自动回连排程 ${addr.redacted()}")
            return
        }
        if (!linkKeys.containsKey(addr.key())) return
        pageRetryAddr = addr
        pageRetryLeft = PAGE_RETRY_MAX
        pageRetryAt = System.currentTimeMillis() + delayMillis
        log("host: 自动回连排程 ${addr.redacted()}（${delayMillis}ms 后，最多 $PAGE_RETRY_MAX 次）")
    }

    internal fun pushScanModeNow(): Boolean {
        if (phase != Phase.DISCOVERABLE || currentScanMode < 0) return false
        val want = evaluateScanMode()
        if (want == currentScanMode) return false
        currentScanMode = want
        enqueueCommand(HciCommands.WRITE_SCAN_ENABLE, byteArrayOf(want.toByte()))
        log("host: 扫描模式立即切换 -> $want（总闸${if (discoverableEnabled) "开" else "关"}）")
        return true
    }

    private fun sendAclFlow(handle: Int, payload: ByteArray) {
        synchronized(aclLock) {
            aclQueue.addLast(handle to payload)
            flushAclLocked()
        }
    }

    private fun flushAclLocked() {
        while (aclQueue.isNotEmpty() && aclCredits > 0) {
            val (handle, payload) = aclQueue.first()
            val segments = ArrayList<ByteArray>()
            var off = 0
            do {
                val len = minOf(aclDataLength, payload.size - off)
                segments.add(payload.copyOfRange(off, off + len))
                off += len
            } while (off < payload.size)
            if (segments.size > aclCredits) break
            aclQueue.removeFirst()
            segments.forEachIndexed { index, segment ->

                driver.sendAcl(handle, segment, if (index == 0) 0x2 else 0x1)
                aclCredits--
                aclOutstanding[handle] = (aclOutstanding[handle] ?: 0) + 1

                if (index == 0 && segment.size >= 4) {
                    val cid = ((segment[3].toInt() and 0xff) shl 8) or (segment[2].toInt() and 0xff)
                    log("acl tx handle=0x%03x cid=%d len=%d credits=%d".format(handle, cid, segment.size, aclCredits))
                }
            }
        }
    }

    override fun onHciEvent(event: HciEvent) {

        if (event is HciEvent.CommandComplete) return
        when (event) {
            is HciEvent.CommandStatus -> {
                if (event.opcode == HciCommands.CREATE_CONNECTION && event.status != 0) {
                    paging.set(null)
                    pagingSince = 0
                    pairTarget = null
                    setStatus("连接请求被控制器拒绝（status 0x%02x）".format(event.status))
                }
            }
            is HciEvent.ConnectionComplete -> onConnectionComplete(event)
            is HciEvent.ConnectionRequest -> onConnectionRequest(event)
            is HciEvent.DisconnectionComplete -> onDisconnectionComplete(event)
            is HciEvent.LinkKeyRequest -> {
                val key = linkKeys[event.addr.key()]
                if (key != null && key.size == 16) {

                    updatePairState(PairState.PAIRED, event.addr)
                    enqueueCommand(HciCommands.LINK_KEY_REQUEST_REPLY, event.addr.toLittleEndian() + key)
                } else {
                    updatePairState(PairState.PAIRING, event.addr)
                    enqueueCommand(HciCommands.LINK_KEY_REQUEST_NEGATIVE_REPLY, event.addr.toLittleEndian())
                    setStatus("${event.addr.redacted()} 请求配对…")
                }
            }
            is HciEvent.LinkKeyNotification -> {
                if (event.key.size == 16) {
                    val newKey = event.addr.key()

                    val replaced = linkKeys.keys.filter { it != newKey }
                    if (replaced.isNotEmpty()) {
                        replaced.forEach { linkKeys.remove(it) }
                        val keepName = pairedNames[newKey]
                        pairedNames.clear()
                        if (keepName != null) pairedNames[newKey] = keepName
                        pageRetryAddr = null
                        pageRetryLeft = 0
                        pageRetryAt = 0
                        if (pairTarget != null && pairTarget != newKey) pairTarget = null
                        log(
                            AnchorLog.mark("pair-single") +
                                ": 顶替旧台 old=${replaced.joinToString(",")} new=$newKey（内存与持久化已清旧）",
                        )
                    }
                    linkKeys[newKey] = event.key

                    try {
                        pairingStore?.saveExclusive(newKey, event.key, pairedNames[newKey])
                    } catch (_: Throwable) {
                    }

                    if (discoveryWindowUntil != 0L) log(AnchorLog.mark("pair-window-close"))
                    discoveryWindowUntil = 0L
                    if (newKey == pairTarget) pairTarget = null
                    updatePairState(PairState.PAIRED, event.addr)
                    log("link key stored for ${event.addr.redacted()} (type ${event.keyType})")
                }
            }
            is HciEvent.PinCodeRequest ->
                enqueueCommand(HciCommands.PIN_CODE_REQUEST_NEGATIVE_REPLY, event.addr.toLittleEndian())
            is HciEvent.UserPasskeyRequest ->
                enqueueCommand(HciCommands.USER_PASSKEY_REQUEST_NEGATIVE_REPLY, event.addr.toLittleEndian())
            is HciEvent.IoCapabilityRequest -> {
                val auth = if (identity.ioCapability == 3) 4 else 5
                enqueueCommand(
                    HciCommands.IO_CAPABILITY_REQUEST_REPLY,
                    event.addr.toLittleEndian() + byteArrayOf(
                        identity.ioCapability.toByte(),
                        0,
                        auth.toByte(),
                    ),
                )
            }
            is HciEvent.UserConfirmationRequest -> {

                val handler = pairConfirmHandler
                if (handler == null) {
                    enqueueCommand(
                        HciCommands.USER_CONFIRMATION_REQUEST_NEGATIVE_REPLY,
                        event.addr.toLittleEndian(),
                    )
                    log("pair confirm cancel（无 UI 接管，拒绝对端 ${event.addr.redacted()}）")
                } else {
                    pendingConfirm = event.addr
                    pendingConfirmSince = System.currentTimeMillis()
                    val digits = "%06d".format(event.passkey)
                    log("pair confirm request ${event.addr.redacted()} digits=$digits（等待用户确认，30s 超时）")
                    handler.invoke(event.addr.toString(), digits) { ok -> answerPairConfirm(event.addr, ok) }
                }
            }
            is HciEvent.SimplePairingComplete -> {
                pendingConfirm = null
                pendingConfirmSince = 0
                if (event.status != 0) {
                    if (event.addr.key() == pairTarget) pairTarget = null
                    settlePairStateAfterFailure(event.addr)
                    setStatus("与 ${event.addr.redacted()} 配对失败（status ${event.status}）")
                }
            }
            is HciEvent.AuthenticationComplete -> onAuthenticationComplete(event)
            is HciEvent.EncryptionChange -> {

                if (event.status == 0 && event.enabled) {
                    securing.remove(event.handle)
                    secured.add(event.handle)
                    startIap2(event.handle)
                }
            }
            is HciEvent.HardwareError -> failWith("controller hardware error 0x%02x".format(event.errorCode))
            is HciEvent.NumberOfCompletedPackets -> onNumberOfCompletedPackets(event.params)
            is HciEvent.RemoteNameRequestComplete ->
                if (event.status == 0) {
                    pairedNames[event.addr.key()] = event.name

                    try {
                        if (linkKeys.containsKey(event.addr.key())) {
                            pairingStore?.saveName(event.addr.key(), event.name)
                        }
                    } catch (_: Throwable) {
                    }
                    log("peer name: ${event.name}")
                }

            is HciEvent.InquiryComplete -> {
                inquiryRunning = false
                lastInquiryCompleteAt = System.currentTimeMillis()
                log("inquiry complete status=${event.status}（累计 ${discoveredDevices.size} 台，监听 6s 后续探）")
            }
            is HciEvent.InquiryResult -> onInquiryResult(event)
            else -> log("hci event 0x%02x ignored".format(event.code))
        }
    }

    private fun onConnectionComplete(event: HciEvent.ConnectionComplete) {
        if (event.linkType != 1) return
        if (event.status != 0) {
            paging.set(null)
            pagingSince = 0
            if (event.addr.key() == pairTarget) pairTarget = null

            val retryAddr = pageRetryAddr
            if (retryAddr != null && retryAddr.value == event.addr.value && pageRetryLeft > 0) {
                pageRetryLeft--
                pageRetryAt = System.currentTimeMillis() + PAGE_RETRY_GAP_MILLIS
                setStatus("回连未应答（status ${event.status}），2s 后重试（剩 $pageRetryLeft 次）")
                log("host: active reconnect page failed status=${event.status} addr=${event.addr.redacted()}（待重试，剩 $pageRetryLeft）")
                return
            }
            pageRetryAddr = null
            pageRetryLeft = 0
            pageRetryAt = 0
            setStatus("连接失败（status ${event.status}）")
            return
        }
        connections[event.handle] = event.addr

        linkReadyAtMs = System.currentTimeMillis()
        lastLinkReadyAtMs = linkReadyAtMs

        if (!discoverableEnabled) {
            log("gate-off: ACL 链路建立 addr=${event.addr.redacted()} scan=$currentScanMode " +
                "（关闭期已配对设备主动回连成功）")
        }
        pageRetryAddr = null
        pageRetryLeft = 0
        pageRetryAt = 0

        val pending = paging.get()
        if (pending != null && pending.value == event.addr.value && paging.compareAndSet(pending, null)) {
            pagingSince = 0
            outgoing.add(event.handle)
            driver.hciSend(HciCommands.AUTHENTICATION_REQUESTED, HciCommands.le16(event.handle and 0xfff))
            log("host: 主动链路已起，发 AuthenticationRequested 触发 SSP")
        }
        if (event.encryptionEnabled) {
            secured.add(event.handle)
            startIap2(event.handle)
        } else {
            setStatus("已连接 ${event.addr.redacted()}，等待认证/加密…")
        }
    }

    private fun onConnectionRequest(event: HciEvent.ConnectionRequest) {

        if (phase != Phase.DISCOVERABLE || event.linkType != 1) {
            driver.hciSend(
                HciCommands.REJECT_CONNECTION_REQUEST,
                event.addr.toLittleEndian() + byteArrayOf(13),
            )
            return
        }

        val soleKey = sharedLinkKeys.keys.firstOrNull()
        val windowOpen = System.currentTimeMillis() < discoveryWindowUntil
        if (!windowOpen && soleKey != null && event.addr.key() != soleKey) {
            driver.hciSend(
                HciCommands.REJECT_CONNECTION_REQUEST,
                event.addr.toLittleEndian() + byteArrayOf(0x0E),
            )
            log(
                AnchorLog.mark("pair-gate-reject") +
                    ": addr=${event.addr.redacted()} sole=${soleKey.chunked(2).joinToString(":")} window=closed",
            )
            return
        }

        if (!discoverableEnabled) {
            log("gate-off: iPhone 主动连接/寻呼 addr=${event.addr.redacted()} " +
                "（可发现关闭：inquiry scan=关 / scan=$currentScanMode，page scan 保留）")
        }

        val pending = paging.get()
        if (pending != null && pending.value == event.addr.value && paging.compareAndSet(pending, null)) {
            pagingSince = 0
            pageRetryAddr = null
            pageRetryLeft = 0
            pageRetryAt = 0
            driver.hciSend(HciCommands.CREATE_CONNECTION_CANCEL, event.addr.toLittleEndian())
            log("host: incoming 抢占在飞 page（角色=被叫方）→ 已发 CreateConnectionCancel 让给 iPhone")
        } else {
            log("host: incoming connection request from ${event.addr.redacted()}（角色=被叫方，我方未发起 page）")
        }
        driver.hciSend(HciCommands.ACCEPT_CONNECTION_REQUEST, event.addr.toLittleEndian() + byteArrayOf(1))
        updatePairState(PairState.PAIRING, event.addr)

        log("配对引导：请在 iPhone 上选择「${identity.name}」而非本机蓝牙名")
        setStatus("接受 ${event.addr.redacted()} 的连接请求")
    }

    private fun onDisconnectionComplete(event: HciEvent.DisconnectionComplete) {

        lastLinkLostAtMs = System.currentTimeMillis()
        val addr = connections.remove(event.handle)
        outgoing.remove(event.handle)

        if (addr != null && pendingConfirm?.value == addr.value) {
            pendingConfirm = null
            pendingConfirmSince = 0
        }
        securing.remove(event.handle)
        secured.remove(event.handle)
        startedIap2.remove(event.handle)
        authRetries.remove(event.handle)
        aclOutstanding.remove(event.handle)

        if (iap2RetryHandle == event.handle) resetIap2Retry()
        synchronized(l2capLock) { l2cap.onLinkDisconnected(event.handle) }
        log("link 0x%03x disconnected (reason 0x%02x)".format(event.handle, event.reason))

        armAutoReconnect(addr, AUTO_RECONNECT_AFTER_DROP_MILLIS)
    }

    private fun onAuthenticationComplete(event: HciEvent.AuthenticationComplete) {
        val addr = connections[event.handle] ?: return
        when {
            event.status == 0 -> {
                authRetries.remove(event.handle)

                if (rejectedKeyAddrs.remove(addr.key())) {
                    log(AnchorLog.mark("pair-key-accepted") + ": key=${addr.redacted()}（本轮认证通过，恢复可直连）")
                }

                driver.hciSend(
                    HciCommands.SET_CONNECTION_ENCRYPTION,
                    HciCommands.le16(event.handle and 0xfff) + byteArrayOf(1),
                )
            }
            event.status == 6 -> {
                healAfterStatus6(addr, event.handle)
            }
            else -> {

                if (event.status == 5) {
                    rejectedKeyAddrs.add(addr.key())
                    log(
                        AnchorLog.mark("pair-key-rejected") +
                            ": key=${addr.redacted()} status=5（bonded 但本轮认证被拒，不再当可直连）",
                    )
                }
                val attempts = (authRetries[event.handle]?.attempts ?: 0) + 1
                val delay = minOf(AUTH_RETRY_BASE_MILLIS shl (attempts - 1), AUTH_RETRY_MAX_MILLIS)
                authRetries[event.handle] = AuthRetry(attempts, System.currentTimeMillis() + delay)
                log("auth failed on 0x%03x (status ${event.status}); retry in ${delay}ms".format(event.handle))
            }
        }
    }

    private fun healAfterStatus6(addr: BdAddr, handle: Int) {
        val key = addr.key()
        val hadKey = linkKeys.remove(key) != null
        rejectedKeyAddrs.remove(key)
        runCatching { pairingStore?.remove(key) }
        enqueueCommand(HciCommands.DISCONNECT, HciCommands.le16(handle and 0xfff) + byteArrayOf(0x13))

        val remaining = linkKeys.keys.toList()
        if (remaining.isNotEmpty()) {
            val keep = runCatching { BdAddr(remaining.first().toLong(16)) }.getOrNull()
            updatePairState(PairState.PAIRED, keep)
            log(
                AnchorLog.mark("pair-status6-heal") +
                    ": 只删不开 key=$key hadKey=$hadKey 其余=${remaining.size} 台（不开窗）",
            )
            return
        }
        updatePairState(PairState.UNPAIRED, addr)
        if (!hadKey) {
            log(AnchorLog.mark("pair-status6-heal") + ": 只删不开 key=$key（原本无 key，不开窗）")
            return
        }
        val (opened, reason) = openStatus6Window(key)
        log(
            AnchorLog.mark("pair-status6-heal") +
                ": key=$key hadKey=true ${if (opened) "开窗 60s" else "未开窗"} —— $reason",
        )
    }

    private fun openStatus6Window(addrKey: String): Pair<Boolean, String> {
        val now = System.currentTimeMillis()
        if (healFuseStartAt != 0L && now - healFuseStartAt > STATUS6_HEAL_FUSE_WINDOW_MILLIS) {
            healFuseStartAt = 0L
            healFuseCount = 0
        }
        if (healFuseCount >= STATUS6_HEAL_FUSE_MAX) {
            return false to "熔断（5min 内已开 $healFuseCount 次）"
        }
        if (healLastAddrKey == addrKey && now - healLastAddrAt < STATUS6_HEAL_MIN_GAP_MILLIS) {
            return false to "同址限频 60s（上次 ${now - healLastAddrAt}ms 前）"
        }
        if (healLastGlobalAt != 0L && now - healLastGlobalAt < STATUS6_HEAL_MIN_GAP_MILLIS) {
            return false to "全局限频 60s（上次 ${now - healLastGlobalAt}ms 前）"
        }
        healLastAddrKey = addrKey
        healLastAddrAt = now
        healLastGlobalAt = now
        if (healFuseStartAt == 0L) healFuseStartAt = now
        healFuseCount += 1
        discoveryWindowUntil = maxOf(discoveryWindowUntil, now + STATUS6_HEAL_WINDOW_MILLIS)
        return true to "同址/全局均未限频，未熔断"
    }

    private fun onNumberOfCompletedPackets(params: ByteArray) {
        if (params.isEmpty()) return
        val count = params[0].toInt() and 0xff
        var off = 1
        var freed = 0
        synchronized(aclLock) {
            repeat(count) {
                if (off + 4 > params.size) return
                val handle = le16(params, off) and 0xfff
                val completed = le16(params, off + 2)
                off += 4
                freed += completed
                aclOutstanding[handle] = maxOf(0, (aclOutstanding[handle] ?: 0) - completed)
            }
            aclCredits = minOf(ACL_CREDITS_MAX, aclCredits + freed)
            flushAclLocked()
        }
    }

    override fun onAclPacket(packet: UsbBtDriver.AclPacket) {
        val frame = reassembler.accept(packet) ?: return

        if (frame.size >= 4) {
            val cid = ((frame[3].toInt() and 0xff) shl 8) or (frame[2].toInt() and 0xff)
            log("acl rx handle=0x%03x cid=%d len=%d".format(packet.handle, cid, frame.size))
        }
        synchronized(l2capLock) { l2cap.onFrame(packet.handle, frame) }
    }

    override fun onTick() {

        val now = System.currentTimeMillis()

        if (phase == Phase.DISCOVERABLE && currentScanMode >= 0) {

            val want = evaluateScanMode()
            if (want != currentScanMode) {
                currentScanMode = want
                enqueueCommand(HciCommands.WRITE_SCAN_ENABLE, byteArrayOf(want.toByte()))
                log(
                    "scan mode -> $want（" + when {
                        now < discoveryWindowUntil -> "配对窗口·可发现"
                        !discoverableEnabled -> "总闸关闭·不可被搜索（仅 page scan 可回连）"
                        sharedLinkKeys.isEmpty() -> "无配对·常驻可发现"
                        want == 3 -> "已配对·60s 重连缓冲内可发现"
                        else -> "已配对·缓冲超时（仅 page scan 可回连）"
                    } + "）",
                )
            }

            if (discoveryWindowUntil != 0L && now >= discoveryWindowUntil) {
                discoveryWindowUntil = 0L
                log(AnchorLog.mark("pair-window-close"))
            }
        }

        if (phase == Phase.DISCOVERABLE) {

            val wantInquiry = discoverableEnabled && now < discoveryWindowUntil

            val pairingBusy = paging.get() != null || pairTarget != null || pageRetryAddr != null
            if (wantInquiry && !inquiryRunning && !pairingBusy && now - lastInquiryCompleteAt >= INQUIRY_LISTEN_GAP_MILLIS) {
                startInquiry()
            } else if (!wantInquiry && inquiryRunning) {
                inquiryRunning = false
                driver.hciSend(HciCommands.INQUIRY_CANCEL)
                log("inquiry cancel（配对窗口关闭）")
            }
        }

        val retryTarget = pageRetryAddr
        if (!discoverableEnabled) {
            if (retryTarget != null) {
                pageRetryAddr = null
                log("host: 总闸关闭，停止主动回连重试 ${retryTarget.redacted()}")
            }
        } else if (
            retryTarget != null && pageRetryAt > 0 && now >= pageRetryAt &&
            paging.get() == null && !inquiryRunning && phase == Phase.DISCOVERABLE
        ) {
            pageRetryAt = 0
            if (paging.compareAndSet(null, retryTarget)) {
                pagingSince = now
                setStatus("正在重试连接 ${retryTarget.redacted()}…")
                driver.hciSend(
                    HciCommands.CREATE_CONNECTION,
                    retryTarget.toLittleEndian() + HciCommands.le16(52248) + byteArrayOf(1, 0) + HciCommands.le16(0) + byteArrayOf(1),
                )
                log("host: active reconnect page retry ${retryTarget.redacted()}（剩 $pageRetryLeft 次）")
            }
        }

        val iap2Handle = iap2RetryHandle
        if (iap2Handle >= 0 && iap2RetryAt > 0 && now >= iap2RetryAt) {
            iap2RetryAt = 0
            if (connections.containsKey(iap2Handle) && secured.contains(iap2Handle)) {
                log("iAP2 retry ${iap2RetryCount}/${IAP2_RETRY_MAX}：重新查 SDP + 建 RFCOMM")
                startIap2(iap2Handle)
            } else {
                log("iAP2 retry 作废：链路已不在（handle=0x%03x）".format(iap2Handle))
                iap2RetryHandle = -1
                iap2RetryCount = 0
            }
        }
        for ((handle, retry) in authRetries) {
            if (now >= retry.nextAt && connections.containsKey(handle)) {

                driver.hciSend(HciCommands.AUTHENTICATION_REQUESTED, HciCommands.le16(handle and 0xfff))
                log("auth retry #${retry.attempts + 1} on 0x%03x".format(handle))
                return
            }
        }
        val pageStart = pagingSince
        if (pageStart > 0 && now - pageStart > PAGE_TIMEOUT_MILLIS) {
            val timedOut = paging.getAndSet(null)
            pagingSince = 0
            if (pairTarget != null) {
                log("host: pair target page 超时")
                pairTarget = null
            }

            val retryAddr = pageRetryAddr
            if (timedOut != null && retryAddr != null && retryAddr.value == timedOut.value && pageRetryLeft > 0) {
                pageRetryLeft--
                pageRetryAt = now + PAGE_RETRY_GAP_MILLIS
                setStatus("回连 page 超时，2s 后重试（剩 $pageRetryLeft 次）")
                log("host: active reconnect page timeout ${timedOut.redacted()}（待重试，剩 $pageRetryLeft）")
            } else {
                pageRetryAddr = null
                pageRetryLeft = 0
                pageRetryAt = 0
                setStatus("连接超时")
            }
        }

        val confirmStart = pendingConfirmSince
        val confirmAddr = pendingConfirm
        if (confirmAddr != null && confirmStart > 0 && now - confirmStart > PAIR_CONFIRM_TIMEOUT_MILLIS) {
            pendingConfirm = null
            pendingConfirmSince = 0
            enqueueCommand(
                HciCommands.USER_CONFIRMATION_REQUEST_NEGATIVE_REPLY,
                confirmAddr.toLittleEndian(),
            )
            settlePairStateAfterFailure(confirmAddr)
            log("pair confirm timeout（30s 未确认）${confirmAddr.redacted()}")
        }
    }

    private fun startInquiry() {
        if (phase != Phase.DISCOVERABLE) return
        inquiryRunning = true

        driver.hciSend(
            HciCommands.INQUIRY,
            byteArrayOf(0x33, 0x8B.toByte(), 0x9E.toByte(), 0x08, 0x00),
        )
        log("inquiry start（发现附近设备，约 10s 一轮）")
    }

    private fun onInquiryResult(event: HciEvent.InquiryResult) {
        val now = System.currentTimeMillis()
        for (dev in event.devices) {
            val key = dev.addr.key()
            val name = parseEirName(dev.eir) ?: pairedNames[key] ?: discoveredDevices[key]?.name
            discoveredDevices[key] = DiscoveredDevice(
                address = dev.addr.toString(),
                name = name,
                rssi = dev.rssi,
                classOfDevice = dev.classOfDevice,
                lastSeenMillis = now,
            )
            if (name != null) pairedNames[key] = name
        }

        val detail = event.devices.joinToString("；") { dev ->
            val shown = discoveredDevices[dev.addr.key()]?.name ?: "?"
            "name=$shown addr=${dev.addr.redacted()} rssi=${dev.rssi ?: "-"}"
        }
        log("inquiry 结果 +${event.devices.size}（累计 ${discoveredDevices.size} 台）$detail")
    }

    private fun parseEirName(eir: ByteArray?): String? {
        if (eir == null) return null
        var off = 0
        while (off + 1 < eir.size) {
            val len = eir[off].toInt() and 0xff
            if (len == 0) break
            val type = eir[off + 1].toInt() and 0xff
            val dataOff = off + 2
            val dataLen = len - 1
            if (dataOff + dataLen > eir.size) break
            if ((type == 0x09 || type == 0x08) && dataLen > 0) {
                val text = String(eir, dataOff, dataLen, Charsets.UTF_8).trim()
                if (text.isNotEmpty()) return text
            }
            off += 1 + len
        }
        return null
    }

    fun pageForPairing(address: String): Boolean {
        if (phase != Phase.DISCOVERABLE) return false
        val target = BdAddr.parseColon(address) ?: return false
        val hasKey = linkKeys[target.key()] != null
        if (!paging.compareAndSet(null, target)) return false

        if (inquiryRunning) {
            inquiryRunning = false
            driver.hciSend(HciCommands.INQUIRY_CANCEL)
            log("inquiry cancel（发起配对，射频让给 page）")
        }
        pairTarget = target.key()
        pagingSince = System.currentTimeMillis()

        driver.hciSend(
            HciCommands.CREATE_CONNECTION,
            target.toLittleEndian() + byteArrayOf(0x18, 0xcc.toByte(), 0x01, 0x00, 0x00, 0x00, 0x01),
        )
        updatePairState(PairState.PAIRING, target)
        log(
            "host: pair connectTo: addr=${target.redacted()}（" +
                (if (hasKey) "有 link key，将快速回连" else "无 key，连上后触发 SSP 配对") + "）",
        )
        return true
    }

    override fun onTransportFailure(reason: String) {
        failWith(reason)
    }
}

object UsbBtPairingBus {
    @Volatile
    var onPairSuccess: (() -> Unit)? = null
}
