package com.shilapi.xcertplay.network

import android.util.Log
import com.shilapi.xcertplay.transport.IphoneCarPlayConfiguration
import java.io.Closeable
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

class WiredNcmGuard(private val onDiagnostic: (String) -> Unit = {}) : Closeable {
    private val running = AtomicBoolean(false)
    private var worker: Thread? = null
    private var rootAvailable = true

    fun start() {
        if (!running.compareAndSet(false, true)) return
        worker = Thread(::runGuard, "ncm-guard").apply {
            isDaemon = true
            start()
        }
    }

    override fun close() {
        if (!running.compareAndSet(true, false)) return
        val thread = worker
        worker = null
        if (thread != null && thread !== Thread.currentThread()) {
            try {
                thread.join(JOIN_TIMEOUT_MILLIS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
    }

    private fun runGuard() {
        while (running.get()) {
            try {
                if (rootAvailable) scanOnce()
            } catch (error: Throwable) {

                rootAvailable = false
                Log.w(TAG, "ncm guard degraded: ${error.javaClass.simpleName}: ${error.message}")
                onDiagnostic("ncm guard degraded: ${error.message}")
            }
            try {
                Thread.sleep(POLL_MILLIS)
            } catch (_: InterruptedException) {
                return
            }
        }
    }

    private fun scanOnce() {
        val root = File(SYS_USB_DEVICES)
        val entries = root.listFiles() ?: throw IllegalStateException("sysfs usb devices unreadable")
        for (entry in entries) {
            if (!CONFIG6_INTERFACE.matches(entry.name)) continue
            val driverDir = File(entry, "driver")
            if (!driverDir.exists()) continue

            val driverName = File(entry, "driver/uevent")
                .takeIf { it.isFile }
                ?.bufferedReader()?.useLines { lines ->
                    lines.firstOrNull { it.startsWith("DRIVER=") }?.removePrefix("DRIVER=")?.trim()
                }
            if (driverName == null || driverName !in DETACHABLE_DRIVERS) {
                Log.w(
                    TAG,
                    "ncm guard skip ${entry.name}: driver=${driverName ?: "unknown"} not in allowlist",
                )
                onDiagnostic("ncm guard skip ${entry.name} driver=${driverName ?: "unknown"} (not allowlisted)")
                continue
            }
            val unbind = File(driverDir, "unbind")
            if (!unbind.isFile) continue
            val sh = ProcessBuilder("su", "-c", "echo -n '${entry.name}' > '${unbind.absolutePath}'")
                .redirectErrorStream(true)
                .start()

            val output = StringBuilder()
            val pump = Thread({
                runCatching { sh.inputStream.bufferedReader().forEachLine { output.appendLine(it) } }
            }, "ncm-guard-su-pump").apply {
                isDaemon = true
                start()
            }
            var exit: Int? = null
            var waited = 0
            while (exit == null && waited < SU_TIMEOUT_MILLIS) {
                Thread.sleep(100)
                waited += 100
                try {
                    exit = sh.exitValue()
                } catch (_: IllegalThreadStateException) {
                }
            }
            pump.join(500)
            if (exit == null) {
                sh.destroy()
                Log.w(TAG, "ncm guard unbind ${entry.name} su timed out (${SU_TIMEOUT_MILLIS}ms)")
                onDiagnostic("ncm guard unbind ${entry.name} su timed out (${SU_TIMEOUT_MILLIS}ms)")
            } else if (exit == 0) {
                Log.i(TAG, "ncm guard unbound $driverName from ${entry.name}")
                onDiagnostic("ncm guard unbound $driverName from ${entry.name}")
            } else {
                Log.w(TAG, "ncm guard unbind ${entry.name} failed exit=$exit $output")
            }
        }
    }

    private companion object {
        const val TAG = IphoneCarPlayConfiguration.TAG
        const val SYS_USB_DEVICES = "/sys/bus/usb/devices"
        const val POLL_MILLIS = 2_000L
        const val JOIN_TIMEOUT_MILLIS = 2_000L

        const val SU_TIMEOUT_MILLIS = 5_000

        val CONFIG6_INTERFACE = Regex(".+:6\\.3$")

        val DETACHABLE_DRIVERS = setOf("cdc_ncm", "cdc_ether")
    }
}
