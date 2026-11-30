package com.shilapi.diplay.lite

import android.content.Context
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.SystemClock
import android.util.Log
import com.shilapi.xcertplay.usbbt.UsbBinderGate
import com.shilapi.xcertplay.usbbt.UsbBtBootstrapStream
import com.shilapi.xcertplay.usbbt.UsbBtStandby
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

object UsbDongleGuard {
    const val VENDOR_ID = 0x0a12
    const val PRODUCT_ID = 0x0001

    const val OPEN_TIMEOUT_MS = 3_000L

    const val CHECK_TIMEOUT_MS = 25_000L

    private const val STANDBY_READY_WAIT_MS = 15_000L

    enum class Status { OK, ABSENT, NO_PERMISSION, OPEN_TIMEOUT, OPEN_FAILED, HCI_NO_RESPONSE, SKIPPED }

    data class Report(val status: Status, val detail: String, val alert: Boolean = false)

    private const val ALERT_THRESHOLD = 2

    @Volatile private var consecutiveFailures = 0
    @Volatile private var alertShown = false

    private val checkRunning = AtomicBoolean(false)

    private const val PRESENCE_TTL_MS = 2_000L
    @Volatile private var presenceCache = false
    @Volatile private var presenceCacheAt = 0L

    val sysfsPresent: Boolean
        get() {
            val now = SystemClock.elapsedRealtime()
            if (presenceCacheAt != 0L && now - presenceCacheAt < PRESENCE_TTL_MS) return presenceCache
            val present = runCatching { sysfsNode() != null }.getOrDefault(false)
            presenceCache = present
            presenceCacheAt = now
            return present
        }

    fun invalidatePresence() {
        presenceCacheAt = 0L
        presenceAnyAt = 0L
    }

    @Volatile private var presenceBinder = false
    @Volatile private var presenceSysfs = false
    @Volatile private var presenceAnyAt = 0L
    private var lastPresenceKey: String? = null

    fun isPresent(context: Context): Boolean {

        if (UsbBtStandby.isHostReady) {

            notePresence(true, null, null)
            return true
        }

        if (presenceAnyAt == 0L) {

            val manager = context.getSystemService(Context.USB_SERVICE) as? UsbManager
            presenceBinder = manager != null && findDongle(manager) != null
            presenceSysfs = sysfsPresent
            presenceAnyAt = SystemClock.elapsedRealtime()
        }
        notePresence(false, presenceBinder, presenceSysfs)
        return presenceBinder || presenceSysfs
    }

    private fun notePresence(running: Boolean, binder: Boolean?, sysfs: Boolean?) {
        val key = "$running/$binder/$sysfs"
        if (key == lastPresenceKey) return
        lastPresenceKey = key
        val src = when {
            running -> "standby"
            binder == true -> "binder"
            sysfs == true -> "sysfs"
            else -> "none"
        }
        LiteLog.log("bt", "B-104 src=$src running=$running binder=$binder sysfs=$sysfs | 在场判定")
    }

    fun sysfsId(): String? {
        val dir = sysfsNode() ?: return null
        val vendor = readHex(File(dir, "idVendor")) ?: return null
        val product = readHex(File(dir, "idProduct")) ?: return null
        return "%04x:%04x".format(vendor, product)
    }

    fun findDongle(manager: UsbManager): UsbDevice? {
        val list = manager.deviceList?.values ?: return null
        return list.firstOrNull { it.vendorId == VENDOR_ID && it.productId == PRODUCT_ID }
            ?: list.firstOrNull { it.vendorId == VENDOR_ID }
    }

    fun check(
        context: Context,
        tag: String,
        timeoutMs: Long = CHECK_TIMEOUT_MS,
        expectStandby: Boolean = false,
    ): Report {

        if (!checkRunning.compareAndSet(false, true)) {
            val skipped = Report(Status.SKIPPED, "自检已跳过（已有自检在跑）")
            log(tag, skipped)
            val generation = UsbBtStandby.generationSnapshot
            logStage(tag, skipped, generation, generation)
            return skipped
        }
        try {
            val generationAtStart = UsbBtStandby.generationSnapshot
            val latch = CountDownLatch(1)
            val result = AtomicReference<Report?>(null)
            val abandoned = AtomicReference(false)
            val worker = Thread {
                val report = try {
                    boundedOpen(context.applicationContext, abandoned, expectStandby)
                } catch (error: Throwable) {
                    Report(Status.OPEN_FAILED, "自检异常 ${error.javaClass.simpleName}: ${error.message}")
                }
                result.set(report)
                latch.countDown()
            }
            worker.isDaemon = true
            worker.start()
            val finished = runCatching { latch.await(timeoutMs, TimeUnit.MILLISECONDS) }.getOrDefault(false)
            if (!finished) {
                abandoned.set(true)
                val report = Report(
                    Status.OPEN_TIMEOUT,
                    "自检 ${timeoutMs}ms 未返回：可能内核态 usbdev_open 卡住，App 层无解，需重启车机",
                )
                return finish(tag, report, generationAtStart, expectStandby)
            }
            val report = result.get() ?: Report(Status.OPEN_FAILED, "自检未产出结果")
            return finish(tag, report, generationAtStart, expectStandby)
        } finally {
            checkRunning.set(false)
        }
    }

    private fun finish(tag: String, report: Report, generationAtStart: Int, tracked: Boolean): Report {
        val generationNow = UsbBtStandby.generationSnapshot
        val effective = if (
            report.status != Status.OK &&
            generationNow != generationAtStart &&
            UsbBtStandby.isRunning
        ) {
            Report(Status.SKIPPED, "自检已跳过（代际交接中）gen=$generationAtStart->$generationNow")
        } else {
            report
        }
        val out = if (tracked) track(effective) else effective
        log(tag, out)
        logStage(tag, out, generationAtStart, generationNow)
        return out
    }

    private fun logStage(tag: String, report: Report, generationAtStart: Int, generationNow: Int) {
        val outcome = when (report.status) {
            Status.OK -> "ok"
            Status.HCI_NO_RESPONSE -> "no-response"
            else -> "unavailable"
        }
        runCatching {
            LiteLog.stage(
                LiteLog.Stage.UsbEnum,
                "role=dongle check=$outcome status=${report.status} context=$tag " +
                    "gen=$generationAtStart->$generationNow",
            )
        }
    }

    private fun track(report: Report): Report {
        when (report.status) {
            Status.OK -> {
                consecutiveFailures = 0
                alertShown = false
                return report
            }
            Status.SKIPPED -> return report
            else -> Unit
        }
        consecutiveFailures += 1
        val alert = consecutiveFailures >= ALERT_THRESHOLD && !alertShown
        if (alert) alertShown = true
        LiteLog.log(
            "usbdongle",
            "self-check fail streak=$consecutiveFailures threshold=$ALERT_THRESHOLD alert=$alert",
        )
        return report.copy(alert = alert)
    }

    private fun boundedOpen(
        context: Context,
        abandoned: AtomicReference<Boolean>,
        expectStandby: Boolean,
    ): Report {
        val manager = context.getSystemService(Context.USB_SERVICE) as? UsbManager
            ?: return Report(Status.ABSENT, "UsbManager 不可用")

        val listStarted = System.currentTimeMillis()
        val device = findDongle(manager)
            ?: return Report(Status.ABSENT, "设备列表未发现 vendor 0x0a12 的 dongle")
        noteBinderSpan("getDeviceList", listStarted)
        val permissionStarted = System.currentTimeMillis()
        val permitted = manager.hasPermission(device)
        noteBinderSpan("hasPermission", permissionStarted)
        if (!permitted) return Report(Status.NO_PERMISSION, "设备在列表但无 USB 授权")

        if (expectStandby || UsbBtStandby.isRunning) {
            val deadline = System.currentTimeMillis() + STANDBY_READY_WAIT_MS
            while (System.currentTimeMillis() < deadline && !UsbBtStandby.isHostReady) {
                if (abandoned.get()) return Report(Status.OPEN_TIMEOUT, "自检超时（已放弃）")
                if (!UsbBtStandby.isRunning && !expectStandby) break
                try {
                    Thread.sleep(200)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                }
            }
            return if (UsbBtStandby.isHostReady) {
                Report(Status.OK, "常驻广播 host 已初始化（HCI 已应答）${device.deviceName}")
            } else {
                Report(
                    Status.HCI_NO_RESPONSE,
                    "常驻广播 ${STANDBY_READY_WAIT_MS / 1000}s 内未完成 HCI 初始化（${UsbBtStandby.describe()}）",
                )
            }
        }
        val openStarted = System.currentTimeMillis()
        val connection = manager.openDevice(device)
        noteBinderSpan("openDevice", openStarted)
        if (connection == null) return Report(Status.OPEN_FAILED, "openDevice 返回 null")
        runCatching { connection.close() }

        if (abandoned.get()) return Report(Status.OPEN_TIMEOUT, "open 在超时后才返回（已 close）")

        val hciError = UsbBtBootstrapStream.probeHci(context)
        return if (hciError == null) {
            Report(Status.OK, "HCI 初始化成功（ReadLocalVersion 有应答）${device.deviceName}")
        } else {
            Report(Status.HCI_NO_RESPONSE, hciError)
        }
    }

    private fun noteBinderSpan(source: String, startedMs: Long) {
        val elapsed = System.currentTimeMillis() - startedMs
        if (UsbBinderGate.noteCall(source, elapsed)) {
            val line = "usb_246_03: layer=usb trigger=binder-slow holder=none" +
                " gen=${UsbBtStandby.generationSnapshot} present=${sysfsId() ?: "absent"}" +
                " next=forbid-open detail=$source ${elapsed}ms"
            LiteLog.log("usbdongle", line)
            Log.w("usbdongle", line)
        }
    }

    fun sysfsNode(): File? {
        val entries = File("/sys/bus/usb/devices").listFiles() ?: return null
        for (dir in entries) {
            val vendor = readHex(File(dir, "idVendor"))

            if (vendor == VENDOR_ID) return dir
        }
        return null
    }

    private fun log(tag: String, report: Report) {
        val line = "usbdongle [$tag] ${report.status} ${report.detail}"
        LiteLog.log("usbdongle", line)
        Log.i("usbdongle", line)
    }

    private fun readHex(file: File): Int? = runCatching {
        file.readText().trim().toInt(16)
    }.getOrNull()
}
