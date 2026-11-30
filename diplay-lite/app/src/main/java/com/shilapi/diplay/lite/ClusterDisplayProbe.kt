package com.shilapi.diplay.lite

import android.content.Context
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.os.Build
import android.view.Display

internal object ClusterDisplayProbe {

    private val running = java.util.concurrent.atomic.AtomicBoolean(false)

    fun probe(context: Context) {
        if (!running.compareAndSet(false, true)) return
        Thread {
            try {
                if (Build.VERSION.SDK_INT < 17) {
                    LiteLog.log("cluster", "副屏探测：API ${Build.VERSION.SDK_INT} < 17，系统无 Display 枚举能力")
                    return@Thread
                }
                val dm = context.applicationContext
                    .getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
                if (dm == null) {
                    LiteLog.log("cluster", "副屏探测：系统无 DISPLAY_SERVICE")
                    return@Thread
                }
                val displays = runCatching { dm.displays.toList() }.getOrDefault(emptyList())
                LiteLog.log(
                    "cluster",
                    "副屏探测 begin model=${Build.MODEL.trim()} api=${Build.VERSION.SDK_INT} count=${displays.size}",
                )
                for (d in displays) {
                    val size = Point().also { runCatching { d.getRealSize(it) } }
                    val name = runCatching { d.name?.toString() }.getOrNull()

                    val state = if (Build.VERSION.SDK_INT >= 20) {
                        runCatching { d.state }.getOrDefault(-1)
                    } else {
                        -1
                    }
                    val presentation = d.flags and Display.FLAG_PRESENTATION != 0
                    val primary = d.displayId == Display.DEFAULT_DISPLAY
                    LiteLog.log(
                        "cluster",
                        "display id=${d.displayId} name=$name ${size.x}x${size.y} " +
                            "flags=0x${Integer.toHexString(d.flags)} state=$state " +
                            "presentation=$presentation primary=$primary valid=${d.isValid}",
                    )
                }
                val secondaries = displays.filter { it.displayId != Display.DEFAULT_DISPLAY && it.isValid }
                val verdict = when {
                    secondaries.isEmpty() -> "仅主屏：无副屏可投（仪表/HUD 投射路线不可用）"
                    secondaries.any { it.flags and Display.FLAG_PRESENTATION != 0 } ->
                        "副屏可用：PRESENTATION 屏（Presentation 直投候选=" +
                            secondaries.filter { it.flags and Display.FLAG_PRESENTATION != 0 }
                                .joinToString { "${it.displayId}:${it.name}" } + "）"
                    else ->
                        "副屏可用：普通逻辑屏（overlay/独立窗口候选=" +
                            secondaries.joinToString { "${it.displayId}:${it.name}" } + "）"
                }
                LiteLog.log("cluster", "判定：$verdict")
                dumpsysSummary()
                LiteLog.log("cluster", "副屏探测 end")
            } catch (t: Throwable) {
                LiteLog.log("cluster", "副屏探测异常 ${t.javaClass.simpleName}: ${t.message}")
            } finally {
                running.set(false)
            }
        }.start()
    }

    private fun dumpsysSummary() {
        runCatching {
            val process = ProcessBuilder("sh", "-c", "dumpsys display").redirectErrorStream(true).start()
            val out = StringBuilder()
            Thread({
                runCatching { process.inputStream.bufferedReader().forEachLine { out.appendLine(it) } }
            }, "cluster-dump-pump").apply { isDaemon = true; start() }
            var waited = 0
            while (waited < 6_000) {
                Thread.sleep(100); waited += 100
                try { process.exitValue(); break } catch (_: IllegalThreadStateException) {}
            }
            if (waited >= 6_000) process.destroy()
            val lines = out.toString().lines().filter {
                it.contains("mBaseDisplayInfo") || it.contains("DisplayDeviceInfo") || it.contains("Display #")
            }.take(24)
            if (lines.isEmpty()) {
                LiteLog.log("cluster", "dumpsys display：无匹配行（无 DUMP 权限属预期）")
            } else {
                LiteLog.log("cluster", "dumpsys 摘要 begin")
                lines.forEach { LiteLog.log("cluster", it.trim()) }
                LiteLog.log("cluster", "dumpsys 摘要 end")
            }
        }.onFailure { LiteLog.log("cluster", "dumpsys display：失败 ${it.message}") }
    }
}
