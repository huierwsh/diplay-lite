package com.shilapi.xcertplay.transport

import android.annotation.TargetApi
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.hardware.usb.UsbRequest
import android.os.Build
import android.util.Log
import com.shilapi.xcertplay.CarPlayFailureClass
import java.io.Closeable
import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.Executor
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean

class IphoneUsbMatcher private constructor(
    private val allowedDevices: Set<UsbDeviceId>?,
    private val allowAnyAppleProduct: Boolean,
) {
    constructor(allowedDevices: Collection<UsbDeviceId>) : this(
        allowedDevices.toSet(),
        allowAnyAppleProduct = false,
    )

    init {
        require(allowedDevices == null || allowedDevices.isNotEmpty()) {
            "At least one iPhone USB identity is required when not using Apple-vendor discovery"
        }
        require(allowedDevices == null || allowedDevices.all { it.vendorId == APPLE_VENDOR_ID }) {
            "iPhone USB identities must use Apple vendor ID 0x${APPLE_VENDOR_ID.toString(16)}"
        }
    }

    fun matches(vendorId: Int, productId: Int): Boolean =
        if (allowAnyAppleProduct) vendorId == APPLE_VENDOR_ID
        else UsbDeviceId(vendorId, productId) in allowedDevices.orEmpty()

    companion object {

        const val APPLE_VENDOR_ID = 0x05ac

        fun appleVendor(): IphoneUsbMatcher = IphoneUsbMatcher(null, allowAnyAppleProduct = true)
    }
}

class IphoneUsbHost(
    context: Context,
    private val usbManager: UsbManager,
    private val matcher: IphoneUsbMatcher,
    private val permissionAction: String = "${context.packageName}.IPHONE_USB_PERMISSION",
) {
    private val appContext = context.applicationContext

    @Volatile var debugSink: ((String) -> Unit)? = null

    private fun report(message: String) {
        Log.i("IphoneUsbHost", message)
        debugSink?.invoke(message)
    }

    sealed class PermissionRequest {
        data class AlreadyGranted(val device: UsbDevice) : PermissionRequest()
        data class Requested(val device: UsbDevice) : PermissionRequest()
    }

    sealed class PermissionResult {
        data class Granted(val device: UsbDevice) : PermissionResult()
        data class Denied(val device: UsbDevice) : PermissionResult()
    }

    sealed class TransitionResult {

        data class ReenumerationRequested(val vendorResponseByte: Int) : TransitionResult()

        data class Failed(val error: IphoneUsbException) : TransitionResult()
    }

    sealed class Iap2SessionResult {
        data class Connected(val session: Iap2UsbSession) : Iap2SessionResult()
        data class Failed(val error: IphoneUsbException) : Iap2SessionResult()
    }

    fun discover(): List<UsbDevice> =
        usbManager.deviceList.values.filter { matcher.matches(it.vendorId, it.productId) }

    @Throws(IphoneUsbException::class)
    fun requestPermission(device: UsbDevice): PermissionRequest {
        requireConfiguredDevice(device)
        if (usbManager.hasPermission(device)) return PermissionRequest.AlreadyGranted(device)

        usbManager.requestPermission(device, permissionPendingIntent())
        return PermissionRequest.Requested(device)
    }

    fun parsePermissionResult(intent: Intent): PermissionResult? {
        if (intent.action != permissionAction) return null
        val device = intent.usbDevice() ?: return null
        if (!matcher.matches(device.vendorId, device.productId)) return null
        return if (intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)) {
            PermissionResult.Granted(device)
        } else {
            PermissionResult.Denied(device)
        }
    }

    fun parseAttachedDevice(intent: Intent): UsbDevice? {
        if (intent.action != UsbManager.ACTION_USB_DEVICE_ATTACHED) return null
        val device = intent.usbDevice() ?: return null
        return device.takeIf { matcher.matches(it.vendorId, it.productId) }
    }

    fun registerPermissionReceiver(onResult: (PermissionResult) -> Unit): Closeable =
        registerReceiver(IntentFilter(permissionAction)) { parsePermissionResult(it)?.let(onResult) }

    fun registerAttachReceiver(onAttached: (UsbDevice) -> Unit): Closeable =
        registerReceiver(IntentFilter(UsbManager.ACTION_USB_DEVICE_ATTACHED)) {
            parseAttachedDevice(it)?.let(onAttached)
        }

    fun requestCarPlayReenumerationAsync(
        device: UsbDevice,
        executor: Executor,
        callback: (TransitionResult) -> Unit,
    ) {
        executor.execute {
            callback(runTransition(device) { connection ->

                report("wired probe usb: " + describeRawUsb(connection))
                var lastTransferred = -1
                var lastErrno = 0
                var responseByte = 0

                val useNative = LegacyUsbHostNative.available
                val fd = if (useNative) runCatching { connection.fileDescriptor }.getOrDefault(-1) else -1
                for (attempt in 0 until CARPLAY_CONFIG_MAX_ATTEMPTS) {
                    val response = ByteArray(VENDOR_RESPONSE_LENGTH)
                    val nativeR = if (useNative && fd >= 0) {
                        runCatching {
                            LegacyUsbHostNative.controlTransferErrno(
                                fd, USB_VENDOR_DEVICE_IN, CARPLAY_CONFIGURATION_REQUEST,
                                0, CARPLAY_CONFIGURATION_INDEX, response, response.size,
                                CONTROL_TRANSFER_TIMEOUT_MILLIS,
                            )
                        }.getOrElse { -1 }
                    } else {
                        connection.controlTransfer(
                            USB_VENDOR_DEVICE_IN, CARPLAY_CONFIGURATION_REQUEST,
                            0, CARPLAY_CONFIGURATION_INDEX, response, response.size,
                            CONTROL_TRANSFER_TIMEOUT_MILLIS,
                        )
                    }
                    lastTransferred = if (nativeR >= 0) nativeR else -1
                    lastErrno = if (nativeR < 0) -nativeR else 0
                    if (lastTransferred == response.size) {
                        responseByte = response[0].toInt() and 0xff

                        report(
                            "wired CarPlay vendor request 0x52 response=0x" +
                                responseByte.toString(16) +
                                " (0x6=already configured; 0x0=accepted)" +
                                if (useNative && fd >= 0) " [native usbfs]" else " [framework]"
                        )
                        break
                    }
                    report(
                        "wired 0x52 attempt ${attempt + 1}/$CARPLAY_CONFIG_MAX_ATTEMPTS " +
                            "transferred=$lastTransferred" +
                            if (lastErrno != 0) " errno=${lastErrno}(${errnoName(lastErrno)})" else "" +
                            " (timeout=${CONTROL_TRANSFER_TIMEOUT_MILLIS}ms)" +
                            if (useNative && fd >= 0) " [native usbfs]" else " [framework]"
                    )
                    if (attempt < CARPLAY_CONFIG_MAX_ATTEMPTS - 1) {
                        Thread.sleep(CARPLAY_CONFIG_RETRY_DELAY_MILLIS.toLong())
                    }
                }
                if (lastTransferred != VENDOR_RESPONSE_LENGTH) {
                    throw IphoneUsbException.Protocol(
                        "CarPlay configuration request transferred $lastTransferred of " +
                            "$VENDOR_RESPONSE_LENGTH bytes" +
                            if (lastErrno != 0) " (errno=${lastErrno} ${errnoName(lastErrno)})" else ""
                    )
                }
                TransitionResult.ReenumerationRequested(responseByte)
            })
        }
    }

    private fun describeRawUsb(connection: UsbDeviceConnection): String {
        val raw = runCatching { connection.rawDescriptors }.getOrNull()
        if (raw == null || raw.size < 18) {
            return "rawDescriptors=unavailable(len=${raw?.size ?: -1})"
        }
        val vid = ((raw[9].toInt() and 0xff) shl 8) or (raw[8].toInt() and 0xff)
        val pid = ((raw[11].toInt() and 0xff) shl 8) or (raw[10].toInt() and 0xff)
        val bcdDevice = ((raw[13].toInt() and 0xff) shl 8) or (raw[12].toInt() and 0xff)

        val serial = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            runCatching { connection.serial }.getOrNull()
        } else {
            null
        }
        return "vid=0x${vid.toString(16)} pid=0x${pid.toString(16)} " +
            "bcdDevice=0x${"%04x".format(bcdDevice)} " +
            "(guess iosMajor=0x${((bcdDevice shr 8) and 0xff).toString(16)} " +
            "iosMinor=0x${(bcdDevice and 0xff).toString(16)}) " +
            "serial=${serial ?: "-"}"
    }

    private fun errnoName(errno: Int): String = when (errno) {
        19 -> "ENODEV"
        32 -> "EPIPE"
        110 -> "ETIMEDOUT"
        16 -> "EBUSY"
        22 -> "EINVAL"
        5 -> "EIO"
        12 -> "ENOMEM"
        else -> "errno($errno)"
    }

    fun openIap2UsbSessionAsync(
        device: UsbDevice,
        executor: Executor,
        callback: (Iap2SessionResult) -> Unit,
        assumeAlreadyConfigured: Boolean = false,
    ) {
        executor.execute {
            val result = try {
                Iap2SessionResult.Connected(openIap2UsbSession(device, assumeAlreadyConfigured))
            } catch (error: IphoneUsbException) {
                Iap2SessionResult.Failed(error)
            } catch (error: SecurityException) {
                Iap2SessionResult.Failed(
                    IphoneUsbException.PermissionDenied("USB permission was denied", error),
                )
            } catch (error: RuntimeException) {
                Iap2SessionResult.Failed(
                    IphoneUsbException.DeviceUnavailable("iPhone USBMUX operation failed", error),
                )
            }
            try {
                callback(result)
            } catch (error: Throwable) {
                if (result is Iap2SessionResult.Connected) {
                    try {
                        result.session.close()
                    } catch (closeError: Throwable) {

                        if (closeError is Error) throw closeError
                    }
                }
                throw error
            }
        }
    }

    private fun runTransition(
        device: UsbDevice,
        operation: (UsbDeviceConnection) -> TransitionResult,
    ): TransitionResult = try {
        requireConfiguredDevice(device)
        if (!usbManager.hasPermission(device)) {
            throw IphoneUsbException.PermissionDenied("USB permission has not been granted")
        }
        val connection = openConnection(device)
        try {
            operation(connection)
        } finally {
            connection.close()
        }
    } catch (error: IphoneUsbException) {
        TransitionResult.Failed(error)
    } catch (error: SecurityException) {
        TransitionResult.Failed(IphoneUsbException.PermissionDenied("USB permission was denied", error))
    } catch (error: RuntimeException) {
        TransitionResult.Failed(IphoneUsbException.DeviceUnavailable("iPhone USB operation failed", error))
    }

    private fun openIap2UsbSession(
        device: UsbDevice,
        assumeAlreadyConfigured: Boolean = false,
    ): Iap2UsbSession {
        requireConfiguredDevice(device)
        if (!usbManager.hasPermission(device)) {
            throw IphoneUsbException.PermissionDenied("USB permission has not been granted")
        }

        var lastError: IphoneUsbException? = null
        repeat(OPEN_IAP2_ATTEMPTS) { attempt ->
            if (attempt > 0) {
                report("usbmux open retry #$attempt after claim failure")
                Thread.sleep(RETRY_DELAY_MILLIS)
            } else if (assumeAlreadyConfigured) {

                report("usbmux open settle skipped (configuration already live)")
            } else {
                Thread.sleep(CONFIG_SETTLE_DELAY_MILLIS)
            }
            try {
                return openIap2UsbSessionOnce(device, attempt, assumeAlreadyConfigured)
            } catch (error: IphoneUsbException) {

                if (error.message?.contains("no CarPlay USB configuration") == true) throw error
                lastError = error
            }
        }
        throw lastError ?: IphoneUsbException.DeviceUnavailable("could not open iPhone USB data paths")
    }

    private fun openIap2UsbSessionOnce(
        device: UsbDevice,
        attempt: Int,
        assumeAlreadyConfigured: Boolean = false,
    ): Iap2UsbSession =
        runOwnedConnection(device) { connection ->

            val usbMux = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                val configuration = IphoneCarPlayConfiguration.find(device)
                if (configuration == null) {

                    report("attempt#$attempt topology has no CarPlay configuration: " +
                        IphoneCarPlayConfiguration.describeDevice(device))
                    throw IphoneUsbException.Protocol(
                        "Re-enumerated iPhone exposes no CarPlay USB configuration",
                    )
                }
                if (attempt == 0 && assumeAlreadyConfigured) {

                    report(
                        "attempt#$attempt skipping setConfiguration: iPhone already in " +
                            "CarPlay configuration (self-heal retry, config id=${configuration.id})",
                    )
                } else {
                    report("attempt#$attempt target CarPlay configuration id=${configuration.id}")
                    val switched = connection.setConfiguration(configuration)
                    report("attempt#$attempt setConfiguration(${configuration.id}) success=$switched")
                    if (!switched) {

                        report("attempt#$attempt switch returned false; assuming already in CarPlay configuration and continuing")
                    }
                }
                IphoneCarPlayConfiguration.usbMuxInterface(configuration)
                    ?: throw IphoneUsbException.Protocol("CarPlay configuration exposes no USBMUX interface")
            } else {
                IphoneCarPlayConfiguration.usbMuxInterfaceLegacy(device)
                    ?: throw IphoneUsbException.Protocol(
                        "CarPlay configuration exposes no USBMUX interface on this Android version",
                    )
            }
            val endpoints = IphoneCarPlayConfiguration.usbMuxEndpoints(usbMux)
                ?: throw IphoneUsbException.Protocol("USBMUX interface exposes no bulk endpoint pair")
            report(
                "attempt#$attempt usbmux iface=${usbMux.id} " +

                    "alt=${if (Build.VERSION.SDK_INT >= 24) usbMux.alternateSetting else -1} " +
                    "out=0x${endpoints.first.address.toString(16)} in=0x${endpoints.second.address.toString(16)}",
            )

            if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.KITKAT && LegacyUsbHostNative.available) {
                val preFd = runCatching { connection.fileDescriptor }.getOrDefault(-1)
                if (preFd >= 0) {

                    val preReadback0 = NcmUsbBridge.kernelActiveConfiguration(connection)
                    var converged = false
                    var settleStart = 0L
                    var lastRead = preReadback0
                    val convergeDeadline = System.currentTimeMillis() + CONVERGE_TIMEOUT_MILLIS
                    while (System.currentTimeMillis() < convergeDeadline) {
                        Thread.sleep(CONVERGE_POLL_MILLIS)
                        val now = NcmUsbBridge.kernelActiveConfiguration(connection)
                        if (now != null && now == lastRead && now > 0) {
                            if (settleStart == 0L) settleStart = System.currentTimeMillis()
                            if (System.currentTimeMillis() - settleStart >= CONVERGE_SETTLE_MILLIS) {
                                converged = true
                                break
                            }
                        } else {
                            settleStart = 0L
                        }
                        lastRead = now
                    }
                    NcmClaimTrace.trace(
                        "vc111 converge wait: initial=$preReadback0 settled=$lastRead converged=$converged",
                    )
                    report(
                        "vc111 converge wait: initial=$preReadback0 settled=$lastRead converged=$converged",
                    )
                    if (converged && lastRead == CARPLAY_USB_CONFIG_VALUE) {
                        NcmClaimTrace.trace(
                            "vc111 pre-usbmux-claim skip setConfiguration: readback=$lastRead==target",
                        )
                        report(
                            "vc111 pre-usbmux-claim skip setConfiguration: readback=$lastRead==target",
                        )
                    } else {
                        val preErrno = try {
                            LegacyUsbHostNative.setConfiguration(preFd, CARPLAY_USB_CONFIG_VALUE)
                        } catch (_: LinkageError) {
                            -1
                        }
                        val preReadback = NcmUsbBridge.kernelActiveConfiguration(connection)
                        NcmClaimTrace.trace(
                            "vc111 pre-usbmux-claim setConfiguration($CARPLAY_USB_CONFIG_VALUE)" +
                                " errno=$preErrno readback=$preReadback",
                        )
                        report(
                            "vc111 pre-usbmux-claim setConfiguration($CARPLAY_USB_CONFIG_VALUE)" +
                                " errno=$preErrno readback=$preReadback",
                        )
                    }
                }
            }
            if (!connection.claimInterface(usbMux, true)) {
                throw IphoneUsbException.DeviceUnavailable(
                    "Android could not claim USBMUX interface ${usbMux.id} (attempt#$attempt)",
                    failureClass = CarPlayFailureClass.ClaimBusy,
                )
            }
            report("attempt#$attempt usbmux interface claimed")

            Iap2UsbSession(connection, endpoints.first, endpoints.second, usbMux, debugSink)
        }

    private inline fun <T> runOwnedConnection(device: UsbDevice, block: (UsbDeviceConnection) -> T): T {
        val connection = openConnection(device)
        try {
            return block(connection)
        } catch (error: Throwable) {
            runCatching { connection.close() }
            throw error
        }
    }

    private fun requireConfiguredDevice(device: UsbDevice) {
        if (!matcher.matches(device.vendorId, device.productId)) {
            throw IphoneUsbException.DeviceUnavailable("USB device is not a configured iPhone identity")
        }
    }

    private fun openConnection(device: UsbDevice): UsbDeviceConnection {
        usbManager.openDevice(device)?.let { return it }
        val fresh = usbManager.deviceList.values.firstOrNull {
            it.vendorId == device.vendorId && it.productId == device.productId
        }
        Log.w(
            "IphoneUsbHost",
            "openDevice(stale?) returned null for ${device.deviceName} pid=0x" +
                device.productId.toString(16) +
                "; fresh=${fresh?.deviceName ?: "absent"} list=" +
                usbManager.deviceList.values.joinToString(",") { it.deviceName + ":0x" + it.productId.toString(16) },
        )
        if (fresh != null) {
            usbManager.openDevice(fresh)?.let { return it }
        }
        throw IphoneUsbException.DeviceUnavailable("UsbManager could not open the iPhone")
    }

    private fun permissionPendingIntent(): PendingIntent {
        val intent = Intent(permissionAction).setPackage(appContext.packageName)
        return PendingIntent.getBroadcast(
            appContext,
            0,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or
                (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0),
        )
    }

    private fun registerReceiver(filter: IntentFilter, onReceive: (Intent) -> Unit): Closeable {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) = onReceive(intent)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            appContext.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            appContext.registerReceiver(receiver, filter)
        }
        val registered = AtomicBoolean(true)
        return Closeable {
            if (registered.compareAndSet(true, false)) appContext.unregisterReceiver(receiver)
        }
    }

    private fun Intent.usbDevice(): UsbDevice? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
    } else {
        @Suppress("DEPRECATION")
        getParcelableExtra(UsbManager.EXTRA_DEVICE)
    }

    companion object {
        private const val USB_VENDOR_DEVICE_IN = 0xc0
        private const val CARPLAY_CONFIGURATION_REQUEST = 0x52
        private const val CARPLAY_CONFIGURATION_INDEX = 0x0004
        private const val VENDOR_RESPONSE_LENGTH = 1

        private const val CARPLAY_USB_CONFIG_VALUE = 6

        private const val CONVERGE_POLL_MILLIS = 100L
        private const val CONVERGE_SETTLE_MILLIS = 300L
        private const val CONVERGE_TIMEOUT_MILLIS = 5000L
        private const val CONTROL_TRANSFER_TIMEOUT_MILLIS = 1_000

        private const val CARPLAY_CONFIG_MAX_ATTEMPTS = 3
        private const val CARPLAY_CONFIG_RETRY_DELAY_MILLIS = 400

        private const val OPEN_IAP2_ATTEMPTS = 2

        private const val CONFIG_SETTLE_DELAY_MILLIS = 200L
        private const val RETRY_DELAY_MILLIS = 300L
    }

}

class Iap2UsbSession internal constructor(
    private val connection: UsbDeviceConnection,
    private val outEndpoint: UsbEndpoint,
    private val inEndpoint: UsbEndpoint,
    private val usbMuxInterface: UsbInterface?,
    private val debugSink: ((String) -> Unit)? = null,
) : Closeable {
    private val stateLock = Any()
    private val readLock = Any()
    private val writeLock = Any()
    private var closed = false

    fun suspendUsbmuxClaim(): Boolean {
        val usbInterface = usbMuxInterface ?: return false
        return try {
            connection.releaseInterface(usbInterface).also { ok ->
                debugSink?.invoke("vc103q suspendUsbmuxClaim releaseInterface(${usbInterface.id}) ok=$ok")
            }
        } catch (error: Throwable) {
            debugSink?.invoke("vc103q suspendUsbmuxClaim error=${error.message}")
            false
        }
    }

    internal fun sharedConnection(): UsbDeviceConnection = connection

    fun resumeUsbmuxClaim(): Boolean {
        val usbInterface = usbMuxInterface ?: return false
        return try {
            val claimed = connection.claimInterface(usbInterface, true)
            if (claimed && LegacyUsbHostNative.available) {
                val fd = runCatching { connection.fileDescriptor }.getOrDefault(-1)
                if (fd >= 0) {
                    val errno = LegacyUsbHostNative.setInterface(fd, usbInterface.id, 2)
                    debugSink?.invoke("vc103q resumeUsbmuxClaim SET_INTERFACE(${usbInterface.id},2) errno=$errno")
                }
            }
            debugSink?.invoke("vc103q resumeUsbmuxClaim claimInterface(${usbInterface.id}) ok=$claimed")
            claimed
        } catch (error: Throwable) {
            debugSink?.invoke("vc103q resumeUsbmuxClaim error=${error.message}")
            false
        }
    }

    @Volatile private var asyncReadBroken = false
    private var failure: IphoneUsbException? = null
    private var pendingRead: UsbRequest? = null

    fun write(data: ByteArray, timeoutMillis: Int) = synchronized(writeLock) {
        checkOpen()
        require(timeoutMillis > 0) { "timeoutMillis must be positive" }
        if (data.isEmpty()) return@synchronized
        val transferred = connection.bulkTransfer(outEndpoint, data, data.size, timeoutMillis)
        if (transferred != data.size) {
            throw IphoneUsbException.DeviceUnavailable(
                "USBMUX write transferred $transferred of ${data.size} bytes",
            )
        }
    }

    fun read(timeoutMillis: Long): ByteArray? = synchronized(readLock) {
        checkOpen()
        require(timeoutMillis > 0) { "timeoutMillis must be positive" }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !asyncReadBroken) {
            try {
                return readAsync(timeoutMillis)
            } catch (error: IphoneUsbException) {
                if (closed) throw error
                asyncReadBroken = true
                debugSink?.invoke(
                    "USBMUX async read unavailable (${error.message}); falling back to sync bulkTransfer",
                )
            }
        }
        return readSync(timeoutMillis)
    }

    private fun readSync(timeoutMillis: Long): ByteArray? {
        val buffer = ByteArray(USBMUX_READ_CHUNK_BYTES)
        val transferred = try {
            connection.bulkTransfer(inEndpoint, buffer, buffer.size, timeoutMillis.coerceAtLeast(1).toInt())
        } catch (error: RuntimeException) {
            throw failSession("USBMUX read failed", error)
        }
        if (transferred <= 0) return null
        return buffer.copyOf(transferred)
    }

    @TargetApi(26)
    private fun readAsync(timeoutMillis: Long): ByteArray? {
        val request = UsbRequest()
        var initialized = false
        try {
            if (!request.initialize(connection, inEndpoint)) {
                throw IphoneUsbException.DeviceUnavailable("Android could not initialize USBMUX read request")
            }
            initialized = true
            synchronized(stateLock) {
                checkOpenLocked()
                pendingRead = request
            }
            val buffer = ByteBuffer.allocateDirect(USBMUX_READ_CHUNK_BYTES)
            if (!request.queue(buffer)) {
                throw IphoneUsbException.DeviceUnavailable("Android could not queue USBMUX read request")
            }
            val completed = try {
                connection.requestWait(timeoutMillis)
            } catch (_: TimeoutException) {
                drainCancelledRead(request)
                return null
            }
            if (completed == null) {

                throw IphoneUsbException.DeviceUnavailable("Android returned no USBMUX read request")
            }
            if (completed !== request) {
                throw IphoneUsbException.DeviceUnavailable("Android completed an unexpected USB request")
            }
            return ByteArray(buffer.position()).also {
                buffer.flip()
                buffer.get(it)
            }
        } catch (error: IphoneUsbException) {
            throw error
        } catch (error: RuntimeException) {

            throw IphoneUsbException.DeviceUnavailable(
                "USBMUX async read error: ${error.javaClass.simpleName}: ${error.message}",
                error,
            )
        } finally {
            synchronized(stateLock) {
                if (pendingRead === request) pendingRead = null
            }
            if (initialized) request.cancel()
            request.close()
        }
    }

    override fun close() {
        val requestToCancel = synchronized(stateLock) {
            if (closed) return
            closed = true
            pendingRead
        }
        requestToCancel?.cancel()
        connection.close()
    }

    private fun checkOpen() {
        synchronized(stateLock) { checkOpenLocked() }
    }

    private fun checkOpenLocked() {
        failure?.let { throw it }
        if (closed) throw IphoneUsbException.DeviceUnavailable("USBMUX session is closed")
    }

    @TargetApi(26)
    private fun drainCancelledRead(request: UsbRequest) {
        if (!request.cancel()) {
            throw failSession("Android could not cancel timed out USBMUX read request")
        }
        val completed = try {
            connection.requestWait(CANCEL_DRAIN_TIMEOUT_MILLIS)
        } catch (_: TimeoutException) {
            throw failSession("Timed out draining cancelled USBMUX read request")
        }
        if (completed !== request) {
            throw failSession("Android did not drain the cancelled USBMUX read request")
        }
    }

    private fun failSession(message: String, cause: Throwable? = null): IphoneUsbException.DeviceUnavailable {
        val error = IphoneUsbException.DeviceUnavailable(message, cause)
        synchronized(stateLock) {
            if (failure == null) failure = error
        }
        return error
    }

    private companion object {

        const val USBMUX_READ_CHUNK_BYTES = 16_384
        const val CANCEL_DRAIN_TIMEOUT_MILLIS = 1_000L
    }
}
