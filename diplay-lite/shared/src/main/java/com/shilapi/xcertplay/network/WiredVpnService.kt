package com.shilapi.xcertplay.network

import android.content.Intent
import android.net.VpnService
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.util.Log
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class WiredVpnService : VpnService() {
    override fun onBind(intent: Intent?): IBinder? = super.onBind(intent)

    override fun onCreate() {
        super.onCreate()
        synchronized(lock) { serviceAlive = true }
    }

    override fun onDestroy() {
        synchronized(lock) { serviceAlive = false }
        super.onDestroy()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val linkLocal = intent?.getStringExtra(EXTRA_LINK_LOCAL) ?: DEFAULT_LINK_LOCAL

        val environment = probeTunEnvironment()
        var failure: String? = null
        val tun: ParcelFileDescriptor? = try {
            val builder = Builder()
                .addAddress(linkLocal, 64)
                .addRoute("fe80::", 64)
                .setSession("DiPlay Wired CarPlay")
                .setMtu(MTU)

            try {
                VpnService.Builder::class.java
                    .getMethod("allowFamily", Int::class.javaPrimitiveType)
                    .invoke(builder, 2 )
                Log.i(TAG, "wired vpn allowFamily(AF_INET) applied")
            } catch (error: Throwable) {
                Log.w(TAG, "wired vpn allowFamily unavailable: ${error.message}")
            }
            var fd = builder.establish()
            if (fd == null) {

                val pending = try {
                    prepare(this)
                } catch (error: Throwable) {
                    Log.w(TAG, "wired vpn prepare() recheck threw ${error.javaClass.simpleName}: ${error.message}")
                    null
                }
                if (pending == null) {
                    fd = try {
                        builder.establish()
                    } catch (error: Throwable) {
                        Log.w(
                            TAG,
                            "wired vpn establish retry threw ${error.javaClass.simpleName}: ${error.message}",
                        )
                        null
                    }
                    if (fd == null) {
                        failure =
                            "establish returned null twice while package reports prepared " +
                                "(stale VPN stub not cleared by the system)"
                    } else {
                        Log.i(TAG, "wired vpn establish succeeded on reopen retry")
                    }
                } else {
                    failure =
                        "establish returned null: VPN is not prepared for this package, " +
                            "or the calling UID does not match"
                }
            }
            fd
        } catch (error: Throwable) {
            Log.w(TAG, "wired vpn establish failed: ${error.message}")
            failure = "establish threw ${error.javaClass.simpleName}: ${error.message}"
            null
        }
        if (failure != null) {
            failure = "$failure; environment: $environment"
            Log.w(TAG, "wired vpn unavailable: $failure")
        }
        if (tun != null) {

            Thread {
                ensureFe80Route()
                ensureTunMulticast()
            }.start()
        }
        synchronized(lock) {

            established?.let { runCatching { it.close() } }
            established = tun
            lastFailure = failure
            latch.countDown()
        }

        stopSelf(startId)
        return START_NOT_STICKY
    }

    private fun probeTunEnvironment(): String {
        val legacy = File("/dev/tun")
        val modern = File("/dev/net/tun")
        val node = when {
            legacy.exists() -> "/dev/tun present"
            modern.exists() -> "/dev/net/tun present"
            else -> "no /dev/tun and no /dev/net/tun (kernel CONFIG_TUN missing?)"
        }
        val ipv6 = try {
            val channel = java.nio.channels.DatagramChannel.open()
            val opened = channel.isOpen
            runCatching { channel.close() }
            if (opened) "AF_INET6 socket ok" else "AF_INET6 channel not open"
        } catch (error: Throwable) {
            "AF_INET6 socket unavailable: ${error.message}"
        }
        return "$node; $ipv6"
    }

    private fun ensureFe80Route() {
        try {
            val dev = findTunInterface()
            if (dev == null) {
                Log.w(TAG, "wired vpn route check: no tun interface found")
                return
            }
            if (hasFe80Route(dev)) {
                Log.i(TAG, "wired vpn fe80 route present on $dev")
                return
            }
            val add = "ip -6 route add fe80::/64 dev $dev"
            var repaired = false
            for (shell in arrayOf(arrayOf("su", "-c", add), arrayOf("/system/xbin/su", "-c", add))) {
                try {
                    val exit = execWithTimeout(shell, 4_000)
                    if (hasFe80Route(dev)) {
                        Log.i(TAG, "wired vpn fe80 route repaired via ${shell[0]} exit=$exit")
                        repaired = true
                        break
                    }
                } catch (error: Throwable) {
                    Log.w(TAG, "wired vpn route repair attempt failed: ${error.message}")
                }
            }
            if (!repaired) {
                Log.w(TAG, "wired vpn fe80 route still missing on $dev; AirPlay connect will stall")
            }
        } catch (error: Throwable) {
            Log.w(TAG, "wired vpn route check failed: ${error.message}")
        }
    }

    private fun ensureTunMulticast() {
        try {
            val dev = findTunInterface()
            if (dev == null) return
            if (hasMulticastFlag(dev)) {
                Log.i(TAG, "wired vpn multicast flag present on $dev")
                return
            }
            for (shell in arrayOf(
                arrayOf("su", "-c", "ip link set $dev multicast on"),
                arrayOf("/system/xbin/su", "-c", "ip link set $dev multicast on"),
            )) {
                try {
                    execWithTimeout(shell, 4_000)
                    if (hasMulticastFlag(dev)) {
                        Log.i(TAG, "wired vpn multicast flag repaired on $dev")
                        return
                    }
                } catch (_: Throwable) {
                }
            }
            Log.w(TAG, "wired vpn multicast flag still missing on $dev; mdns queries undeliverable")
        } catch (error: Throwable) {
            Log.w(TAG, "wired vpn multicast check failed: ${error.message}")
        }
    }

    private fun execWithTimeout(shell: Array<String>, timeoutMillis: Long): Int? {
        val proc = Runtime.getRuntime().exec(shell)
        var exit: Int? = null
        var waited = 0L
        while (exit == null && waited < timeoutMillis) {
            Thread.sleep(100)
            waited += 100
            try {
                exit = proc.exitValue()
            } catch (_: IllegalThreadStateException) {
            }
        }
        if (exit == null) proc.destroy()
        return exit
    }

    private fun hasMulticastFlag(dev: String): Boolean {
        return try {
            val proc = Runtime.getRuntime().exec(arrayOf("ip", "link", "show", dev))

            var exited = false
            var waited = 0L
            while (!exited && waited < 2_000L) {
                Thread.sleep(100)
                waited += 100
                try {
                    proc.exitValue()
                    exited = true
                } catch (_: IllegalThreadStateException) {
                }
            }
            if (!exited) {
                proc.destroy()
                return false
            }
            val out = proc.inputStream.bufferedReader().use { it.readText() }
            out.contains("MULTICAST")
        } catch (_: Throwable) {
            false
        }
    }

    private fun findTunInterface(): String? {
        val dev = java.io.File("/proc/net/dev")
        return dev.takeIf { it.canRead() }?.bufferedReader()?.useLines { lines ->
            lines.map { it.substringBefore(':').trim() }
                .firstOrNull { it.startsWith("tun") }
        }
    }

    private fun hasFe80Route(dev: String): Boolean {
        val route = java.io.File("/proc/net/ipv6_route")
        return route.takeIf { it.canRead() }?.bufferedReader()?.useLines { lines ->
            lines.any { line ->
                val fields = line.trim().split(Regex("\\s+"))
                fields.size >= 10 &&
                    fields[0] == "fe800000000000000000000000000000" &&
                    fields[1] == "40" &&
                    fields[9] == dev
            }
        } ?: false
    }

    companion object {
        private const val TAG = "xcertplay-usb"
        const val EXTRA_LINK_LOCAL = "link_local"
        const val DEFAULT_LINK_LOCAL = "fe80::2"
        const val MTU = 1500

        private val lock = Any()
        private var established: ParcelFileDescriptor? = null
        private var latch = CountDownLatch(0)

        private var serviceAlive = false

        private var lastFailure: String? = null

        fun hasResidual(): Boolean = synchronized(lock) { established != null || serviceAlive }

        fun lastFailure(): String? = synchronized(lock) { lastFailure }

        fun tunDevicePresent(): Boolean = File("/dev/tun").exists() || File("/dev/net/tun").exists()

        fun request(linkLocal: String): CountDownLatch {
            synchronized(lock) {
                established?.let { old ->
                    runCatching { old.close() }
                    established = null
                }
                lastFailure = null
                latch = CountDownLatch(1)
                return latch
            }
        }

        fun awaitTun(timeoutMillis: Long): ParcelFileDescriptor? {
            latch.await(timeoutMillis, TimeUnit.MILLISECONDS)
            synchronized(lock) { return established }
        }

        fun shutdownTun() {
            synchronized(lock) {
                established?.let { runCatching { it.close() } }
                established = null
            }
        }
    }
}
