package com.shilapi.diplay.lite

import android.content.Context
import java.util.concurrent.atomic.AtomicBoolean

internal object T3NetProbe {

    private const val ENABLED = true

    private val running = AtomicBoolean(false)

    fun schedule(context: Context, reason: String, delayMs: Long = 10_000L) {
        if (!ENABLED) return
        val app = context.applicationContext ?: context
        Thread({
            try {
                Thread.sleep(delayMs)
                capture(app, reason)
            } catch (_: InterruptedException) {
            } catch (t: Throwable) {
                LiteLog.log("t3probe", "取证异常 ${t.javaClass.simpleName}: ${t.message}")
            }
        }, "t3netprobe-schedule").apply { isDaemon = true; start() }
    }

    private fun capture(context: Context, reason: String) {
        if (!running.compareAndSet(false, true)) return
        try {
            val id = execAsRoot("id", 3_000).trim()
            if (!id.contains("uid=0")) {
                LiteLog.log("t3probe", "[$reason] 非 root（id=$id），跳过")
                return
            }
            LiteLog.log("t3probe", "[$reason] begin root=$id model=${android.os.Build.MODEL}")
            dump(reason, "arp", "cat /proc/net/arp")
            dump(reason, "igmp", "cat /proc/net/igmp")
            dump(reason, "maddr", "ip maddr show")
            dump(reason, "addr", "ip -4 addr show")
            dump(reason, "route", "ip route show table all")
            dump(reason, "rule", "ip rule")
            dump(reason, "udp", "cat /proc/net/udp")
            dump(reason, "tcp", "cat /proc/net/tcp")
            dump(reason, "iface-sta", "iw dev wlan0 station dump", limit = 20)
            dump(reason, "iptables-filter", "iptables -L -n -v", limit = 40)
            dump(reason, "iptables-nat", "iptables -t nat -L -n -v", limit = 40)

            dump(reason, "tcpdump-5353", "tcpdump -i wlan0 -n -c 60 udp port 5353", 15_000, 60)
            dump(reason, "tcpdump-7100", "tcpdump -i wlan0 -n -c 40 tcp port 7100", 15_000, 40)
            LiteLog.log("t3probe", "[$reason] end")
        } finally {
            running.set(false)
        }
    }

    private fun dump(
        reason: String,
        label: String,
        command: String,
        timeoutMs: Long = 6_000,
        limit: Int = 60,
    ) {
        val startedAt = System.currentTimeMillis()
        val output = execAsRoot(command, timeoutMs)
        val elapsed = System.currentTimeMillis() - startedAt
        val lines = output.lines().filter { it.isNotBlank() }
        if (lines.isEmpty()) {
            LiteLog.log("t3probe", "[$reason] $label empty (elapsed=${elapsed}ms)")
            return
        }
        LiteLog.log("t3probe", "[$reason] $label lines=${lines.size} elapsed=${elapsed}ms")
        lines.take(limit).forEach { line ->
            LiteLog.log("t3probe", "[$reason] $label | ${line.trim().take(220)}")
        }
    }

    private fun execAsRoot(command: String, timeoutMs: Long): String {
        val proc = try {
            ProcessBuilder("su", "-c", command).redirectErrorStream(true).start()
        } catch (t: Throwable) {
            return "exec-failed ${t.javaClass.simpleName}: ${t.message}"
        }
        return try {
            val out = StringBuilder()
            val pump = Thread({
                runCatching {
                    proc.inputStream.bufferedReader().forEachLine { line ->
                        if (out.length < 200_000) out.appendLine(line)
                    }
                }
            }, "t3probe-pump").apply { isDaemon = true; start() }
            var waited = 0L
            while (waited < timeoutMs) {
                Thread.sleep(100)
                waited += 100
                try {
                    proc.exitValue()
                    break
                } catch (_: IllegalThreadStateException) {
                }
            }
            if (waited >= timeoutMs) {
                runCatching { proc.destroy() }
                if (command.contains("tcpdump")) {
                    runCatching { ProcessBuilder("su", "-c", "killall tcpdump").start().waitFor() }
                }
            }
            pump.join(500)
            out.toString()
        } catch (t: Throwable) {
            "exec-failed ${t.javaClass.simpleName}: ${t.message}"
        } finally {
            runCatching { proc.destroy() }
        }
    }
}
