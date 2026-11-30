package com.shilapi.diplay.lite

import android.content.Context
import android.os.Build
import android.os.SystemClock
import com.shilapi.xcertplay.media.RootMicSource
import com.shilapi.xcertplay.media.RootMicStream
import com.shilapi.xcertplay.root.SuShell
import java.io.File
import java.io.PushbackInputStream

class Fe6RootMicSource(
    private val context: Context,
    private val diagnostics: (String) -> Unit,
) : RootMicSource {

    private var availability: Boolean? = null
    private var deployNote = ""

    @Volatile private var suBinary: String? = null

    @Volatile private var suReport: String = "尚未探测"

    val lastReport: String get() = suReport

    @Volatile private var cachedSpec: IntArray? = null

    private val children = ArrayList<Process>()

    @Synchronized
    override fun isAvailable(): Boolean {
        availability?.let { return it }
        val rootOk = probeRoot()
        if (!rootOk) {
            availability = false
            deployNote = suReport
            diagnostics("root mic: root 不可用 —— $deployNote")
            return false
        }
        val deployed = ensureDeployed()
        availability = deployed
        if (!deployed) diagnostics("root mic: 二进制部署失败 ($deployNote)")
        return deployed
    }

    @Synchronized
    fun invalidate() {
        availability = null
        suBinary = null
        suReport = "尚未探测"
        deployNote = ""
    }

    override fun open(): RootMicStream? {
        if (!isAvailable()) return null

        val candidates = ArrayList<IntArray>()
        cachedSpec?.let { candidates.add(it) }
        for (spec in defaultCandidates()) {
            if (candidates.none { it.contentEquals(spec) }) candidates.add(spec)
        }
        val deadline = SystemClock.elapsedRealtime() + PROBE_TOTAL_MILLIS
        var silentFallback: RootMicStream? = null
        var silentFallbackSpec: IntArray? = null
        for (spec in candidates) {
            if (SystemClock.elapsedRealtime() > deadline) {
                diagnostics("root mic: 探测总时长用尽，停止试开")
                break
            }
            val card = spec[0]
            val device = spec[1]
            val rate = spec[2]
            val channels = spec[3]
            var probe = tryOpen(card, device, rate, channels)
            if (probe == null && silentFallbackSpec != null &&
                silentFallbackSpec!![0] == card && silentFallbackSpec!![1] == device
            ) {

                diagnostics("root mic: card$card/d$device 被全零兜底占用，放掉兜底重试本档")
                silentFallback?.close()
                silentFallback = null
                silentFallbackSpec = null
                probe = tryOpen(card, device, rate, channels)
            }
            if (probe == null) continue
            if (probe.peak > 0) {
                diagnostics(
                    "root mic: 命中 card$card/d$device ${rate}Hz/${channels}ch " +
                        "peak=${probe.peak}（真实音频）",
                )
                silentFallback?.close()
                return probe.stream
            }
            diagnostics(
                "root mic: card$card/d$device ${rate}Hz/${channels}ch 可读但全零" +
                    "（${probe.bytes}B），继续试下一档",
            )
            if (silentFallback == null) {
                silentFallback = probe.stream
                silentFallbackSpec = spec
            } else {
                probe.stream.close()
            }
        }
        if (silentFallback != null) {
            diagnostics("root mic: 没有一档出数，接受「可读但全零」的节点（不比 AudioRecord 差）")
        } else {
            diagnostics("root mic: 所有候选节点都打不开（EBUSY/无权限，见上面各档 errno）")
        }
        return silentFallback
    }

    override fun release() {
        synchronized(children) {
            children.forEach { proc ->
                runCatching { proc.destroy() }
            }
            children.clear()
        }
    }

    fun selfTest(): String {
        invalidate()
        val lines = ArrayList<String>()

        val rootOk = probeRoot(PROBE_SU_TIMEOUT_MILLIS)
        lines.add("① 授权：" + suReport.trim())
        if (!rootOk) {
            lines.add("结论：root 不可用 ⇒ 语音兜底不会生效。请到车机授权管理器把 DiPlay Lite 设为允许。")
            return lines.joinToString("\n")
        }
        val deployed = ensureDeployed()
        lines.add("② 部署：" + deployNote.trim())
        if (!deployed) {
            lines.add("结论：采集二进制没能就位 ⇒ 语音兜底不会生效。")
            return lines.joinToString("\n")
        }
        val probes = defaultCandidates()
        var best: String? = null
        var readableSpec: IntArray? = null
        var readableNote = ""
        val detail = StringBuilder()
        for (spec in probes) {
            val probe = tryOpen(spec[0], spec[1], spec[2], spec[3]) ?: continue
            val note = "card${spec[0]}/d${spec[1]} ${spec[2]}Hz/${spec[3]}ch " +
                "${probe.bytes}B peak=${probe.peak}"
            runCatching { probe.stream.close() }
            detail.append("\n   ").append(note)
            if (probe.peak > 0) {
                cachedSpec = spec
                best = note
                detail.append("  ← 命中，已存为会话首选")
                break
            }
            if (readableSpec == null) {
                readableSpec = spec
                readableNote = note
            }
        }

        if (best == null && readableSpec != null) {
            cachedSpec = readableSpec
            detail.append("\n   （无真音，但 $readableNote 可读，已存为会话首选）")
        }
        lines.add("③ 试采：$detail")
        lines.add(
            if (best != null) {
                "结论：直采拿到真音（$best）⇒ 语音兜底可用，去连 CarPlay 试 Siri"
            } else {
                "结论：直采可读但全零 ⇒ 车机此刻确实没有音频可采。" +
                    "试着对着麦克风连续说话再点一次；仍全零则上「一键体检」看 DSP 状态。"
            },
        )
        return lines.joinToString("\n")
    }

    private fun defaultCandidates(): List<IntArray> = listOf(
        intArrayOf(0, 1, 16_000, 2),
        intArrayOf(0, 1, 48_000, 1),
        intArrayOf(0, 16, 16_000, 2),
        intArrayOf(0, 1, 24_000, 1),
    )

    private class Opened(val stream: RootMicStream, val peak: Int, val bytes: Int)

    private fun tryOpen(card: Int, device: Int, rate: Int, channels: Int): Opened? {
        val cmd = "$REMOTE -W -D $card -d $device -r $rate -c $channels -t $CAPTURE_SECONDS"
        val proc = try {
            ProcessBuilder(suArgv(cmd)).start()
        } catch (error: Throwable) {
            diagnostics(
                "root mic: 启动 su 失败 ${error.javaClass.simpleName}: ${error.message}" +
                    "（su=${suBinary ?: "su"}）",
            )
            return null
        }
        synchronized(children) { children.add(proc) }

        val errLines = StringBuilder()
        Thread({
            runCatching {
                proc.errorStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        if (errLines.length < 4_000) errLines.append(line).append('\n')
                        if (line.startsWith("TIMEOUT") || line.startsWith("RAW_ERROR")) {
                            diagnostics("root mic card$card/d$device stderr: $line")
                        }
                    }
                }
            }
        }, "fe6-rootmic-err").apply {
            isDaemon = true
            start()
        }

        val input = proc.inputStream
        val collected = java.io.ByteArrayOutputStream(PROBE_BYTES)
        val scratch = ByteArray(8 * 1_024)
        val windowEnd = SystemClock.elapsedRealtime() + PROBE_WINDOW_MILLIS
        var peak = 0
        while (SystemClock.elapsedRealtime() < windowEnd && collected.size() < PROBE_BYTES) {
            val available = runCatching { input.available() }.getOrDefault(-1)
            if (available < 0) break
            if (available == 0) {
                if (hasExited(proc)) break
                try {
                    Thread.sleep(20L)
                } catch (_: InterruptedException) {
                    break
                }
                continue
            }
            val want = minOf(available, scratch.size)
            val read = runCatching { input.read(scratch, 0, want) }.getOrDefault(-1)
            if (read <= 0) break
            collected.write(scratch, 0, read)
            peak = maxOf(peak, peakOf(scratch, read))
        }

        val total = collected.size()
        if (total == 0) {
            val alive = !hasExited(proc)
            runCatching { proc.destroy() }
            synchronized(children) { children.remove(proc) }
            diagnostics(
                "root mic: card$card/d$device ${rate}Hz/${channels}ch 无数据" +
                    "(alive=$alive ${if (errLines.isNotEmpty()) "stderr=${errLines.toString().trim()}" else ""})",
            )
            return null
        }

        val pushback = PushbackInputStream(input, maxOf(total + 4_096, 32 * 1_024))
        pushback.unread(collected.toByteArray())

        val stream = RootMicStream(
            input = pushback,
            rate = rate,
            channels = channels,
            node = "card$card/d$device",
            closer = {
                runCatching { proc.destroy() }
                synchronized(children) { children.remove(proc) }
            },
        )
        return Opened(stream, peak, total)
    }

    private fun suExec(argv: List<String>, timeoutMs: Long): SuShell.Result =
        SuShell.run(argv, timeoutMs)

    private fun probeRoot(timeoutMs: Long = PROBE_SU_TIMEOUT_SESSION_MILLIS): Boolean {
        val report = StringBuilder()
        for (candidate in suCandidates()) {
            val result = suExec(listOf(candidate, "-c", "id"), timeoutMs)
            report.append("  ").append(result.summary()).append('\n')

            if (result.launchError != null) continue

            if (result.waitError != null) {
                suReport = "su 调用本身异常（不是授权问题）：${result.waitError}\n$report"
                diagnostics("root mic: su 调用异常 —— ${result.waitError}\n$report")
                return false
            }
            if (result.isRoot) {
                suBinary = candidate
                suReport = "uid=0（$candidate，${result.elapsedMs}ms）"
                diagnostics(
                    "root mic: su 可用 [$candidate] ${result.elapsedMs}ms " +
                        "${result.stdout.trim().replace('\n', ' ').take(80)}",
                )
                return true
            }
            suBinary = candidate
            suReport = if (result.timedOut) {
                "su 已就位但 ${timeoutMs}ms 内无响应（授权弹窗可能没弹出，或没点「允许」）：\n$report"
            } else {
                "su 已就位但未授权（$candidate）：\n$report"
            }
            diagnostics("root mic: root 探测失败，实测过程:\n$report")
            return false
        }
        suReport = "找不到可执行的 su，实测过程:\n$report"
        diagnostics("root mic: root 探测失败，实测过程:\n$report")
        return false
    }

    private fun suCandidates(): List<String> {
        val list = ArrayList<String>()
        list.add("su")
        for (path in SU_ABSOLUTE_PATHS) {
            if (!list.contains(path) && runCatching { File(path).exists() }.getOrDefault(false)) {
                list.add(path)
            }
        }
        return list
    }

    private fun ensureDeployed(): Boolean {
        val abi = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP && Build.SUPPORTED_ABIS.isNotEmpty()) {
                Build.SUPPORTED_ABIS[0]
            } else {
                @Suppress("DEPRECATION") Build.CPU_ABI
            }
        }.getOrDefault("armeabi-v7a")
        val asset = "tinycap/diplay-pcmcap-" + if (abi.contains("64")) "arm64-v8a" else "armeabi-v7a"
        val local = File(context.filesDir, "pcmcap/diplay-pcmcap")
        try {
            local.parentFile?.mkdirs()
            context.assets.open(asset).use { input ->
                local.outputStream().use { output -> input.copyTo(output) }
            }
        } catch (error: Throwable) {
            deployNote = "asset 缺失($asset): ${error.javaClass.simpleName}"
            return false
        }
        val command = "cp ${local.absolutePath} $REMOTE && chmod 755 $REMOTE && ls -l $REMOTE"

        val result = SuShell.run(suArgv(command), DEPLOY_SU_TIMEOUT_MILLIS, mergeError = true)
        if (!result.stdout.contains("diplay-pcmcap")) {
            deployNote = "cp/chmod 失败: ${result.summary()}"
            diagnostics("root mic: 二进制部署失败 —— $deployNote")
            return false
        }
        deployNote = result.stdout.trim()
        diagnostics("root mic: 二进制就位 [$deployNote]")
        return true
    }

    private fun suArgv(command: String): List<String> {
        val bin = suBinary ?: "su"
        return listOf(bin, "-c", command)
    }

    private fun hasExited(proc: Process): Boolean = try {
        proc.exitValue()
        true
    } catch (_: IllegalThreadStateException) {
        false
    }

    private fun peakOf(buf: ByteArray, length: Int): Int {
        var peak = 0
        var i = 0
        while (i + 1 < length) {
            val sample = ((buf[i].toInt() and 0xff) or (buf[i + 1].toInt() shl 8)).toShort().toInt()
            val magnitude = if (sample < 0) -sample else sample
            if (magnitude > peak) peak = magnitude
            i += 2
        }
        return peak
    }

    private companion object {

        const val REMOTE = "/data/local/tmp/diplay-pcmcap"

        const val CAPTURE_SECONDS = 900

        const val PROBE_WINDOW_MILLIS = 400L

        const val PROBE_BYTES = 32 * 1_024

        const val PROBE_TOTAL_MILLIS = 2_500L

        val SU_ABSOLUTE_PATHS = listOf(
            "/system/xbin/su",
            "/system/bin/su",
            "/sbin/su",
            "/su/bin/su",
            "/magisk/bin/su",
            "/data/local/tmp/su",
        )

        const val PROBE_SU_TIMEOUT_MILLIS = 20_000L

        const val PROBE_SU_TIMEOUT_SESSION_MILLIS = 6_000L

        const val DEPLOY_SU_TIMEOUT_MILLIS = 8_000L
    }
}
