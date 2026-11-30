package com.shilapi.diplay.lite

import com.shilapi.xcertplay.root.SuShell
import java.io.File
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

internal object WiredUsbForensics {

    private const val TAG = "usbfx"
    private const val POLL_INTERVAL_MILLIS = 2_000L
    private const val SU_TIMEOUT_MILLIS = 5_000L

    private const val DMESG_FILTER =
        "usb|USB|cdc_ncm|cdc_ether|musb|chipidea|dwc3|ehci|reset|disconnect"

    private val TS_PATTERN = Regex("\\[\\s*(\\d+\\.\\d+)\\]")

    private const val MAX_LIVE_TASKS = 2

    private val running = AtomicBoolean(false)

    private val epoch = AtomicLong(0L)

    private val liveTasks = AtomicInteger(0)

    private val threads = Collections.synchronizedList(mutableListOf<Thread>())

    private val stateLock = Any()

    @Volatile
    private var suOk = false

    fun start(
        onlyUsb: Boolean,
        slowSuMillis: Long = 0L,
        report: (String) -> Unit = { LiteLog.log(TAG, it) },
    ) {
        if (!onlyUsb) {
            report("probe skipped: channel not usb")
            return
        }

        val myEpoch = synchronized(stateLock) {
            if (!running.compareAndSet(false, true)) return
            if (liveTasks.get() >= MAX_LIVE_TASKS) {
                running.set(false)
                return@synchronized -1L
            }
            liveTasks.incrementAndGet()
            epoch.incrementAndGet()
        }
        if (myEpoch < 0L) {
            report("probe skipped: too many live tasks")
            return
        }
        val worker = Thread({
            var stale = false
            try {
                if (slowSuMillis > 0L) {

                    try {
                        Thread.sleep(slowSuMillis)
                    } catch (_: InterruptedException) {
                        return@Thread
                    }
                }

                val id = suExec("id")
                val rootGranted = synchronized(stateLock) {
                    if (myEpoch != epoch.get()) {
                        stale = true
                        false
                    } else {
                        suOk = id.contains("uid=0")
                        suOk
                    }
                }
                if (stale) return@Thread
                if (!rootGranted) {
                    report("probe disabled: su unavailable")
                    return@Thread
                }
                if (myEpoch != epoch.get()) {
                    stale = true
                    return@Thread
                }
                report("probe started (epoch=$myEpoch dmesg usb filter every ${POLL_INTERVAL_MILLIS / 1000}s)")

                var maxTsMillis = -1.0
                var polls = 0
                while (running.get() && myEpoch == epoch.get()) {
                    try {
                        val dmesg = suExec("dmesg")
                        if (myEpoch != epoch.get()) {
                            stale = true
                            break
                        }
                        if (dmesg.isNotEmpty()) {
                            val fresh = dmesg.lines()
                                .filter { it.isNotBlank() && Regex(DMESG_FILTER).containsMatchIn(it) }
                                .filter { line ->
                                    val ts = TS_PATTERN.find(line)?.groupValues?.get(1)?.toDoubleOrNull()
                                    if (ts == null) return@filter true
                                    if (ts <= maxTsMillis) return@filter false
                                    maxTsMillis = ts
                                    true
                                }
                            if (fresh.isNotEmpty()) {
                                if (myEpoch != epoch.get()) {
                                    stale = true
                                    break
                                }
                                fresh.take(60).forEach { report("dmesg: ${it.trim()}") }
                                if (fresh.size > 60) report("dmesg: ... ${fresh.size - 60} more lines suppressed")
                            }
                        }
                        polls++

                        if (polls % 30 == 0) {
                            if (myEpoch != epoch.get()) {
                                stale = true
                                break
                            }
                            report("heartbeat polls=$polls")
                        }
                    } catch (error: Throwable) {
                        if (myEpoch == epoch.get()) report("poll error: ${error.javaClass.simpleName}: ${error.message}")
                    }
                    try {
                        Thread.sleep(POLL_INTERVAL_MILLIS)
                    } catch (_: InterruptedException) {
                        return@Thread
                    }
                }
            } finally {
                synchronized(stateLock) {

                    if (myEpoch == epoch.get()) {
                        suOk = false
                        running.set(false)
                    }

                    liveTasks.decrementAndGet()
                    threads.remove(Thread.currentThread())
                }
                if (stale) report("probe stale task exited epoch=$myEpoch")
            }
        }, "usbfx-boot-$myEpoch").apply { isDaemon = true }
        threads.add(worker)
        worker.start()
    }

    fun snapshot(reason: String, report: (String) -> Unit = { LiteLog.log(TAG, it) }) {
        if (!suOk) return
        try {
            report("snapshot begin reason=$reason")
            val devices = suExec(
                "for d in /sys/bus/usb/devices/*; do " +
                    "n=\${d##*/}; " +
                    "v=\$(cat \$d/idVendor 2>/dev/null); p=\$(cat \$d/idProduct 2>/dev/null); " +
                    "s=\$(cat \$d/power/runtime_status 2>/dev/null); " +
                    "drv=\$(readlink \$d/driver 2>/dev/null); " +
                    "echo \"\$n vid=\$v pid=\$p drv=\${drv##*/}\"; done",
            )
            devices.lines().filter { it.isNotBlank() }.take(30).forEach { report("sysfs: $it") }

            val tail = suExec("dmesg").lines()
                .filter { it.isNotBlank() }
                .takeLast(120)
            val usbTail = tail.filter { Regex(DMESG_FILTER).containsMatchIn(it) }
            report("snapshot dmesg-tail lines=${usbTail.size}")
            usbTail.take(80).forEach { report("tail: ${it.trim()}") }
            report("snapshot end")
        } catch (error: Throwable) {
            report("snapshot error: ${error.javaClass.simpleName}: ${error.message}")
        }
    }

    fun stop() {

        val toInterrupt = synchronized(stateLock) {
            epoch.incrementAndGet()
            if (!running.getAndSet(false)) return
            threads.toList()
        }

        toInterrupt.forEach { it.interrupt() }
        LiteLog.log(TAG, "probe stopped")
    }

    private fun suExec(command: String): String =
        SuShell.su(command, SU_TIMEOUT_MILLIS, mergeError = true).stdout
}
