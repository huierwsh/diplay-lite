
package com.shilapi.diplay.lite

import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.Process
import android.os.SystemClock
import com.shilapi.xcertplay.root.SuShell
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicReference

internal object Fe6VoiceProbe {

    private const val TAG = "micprobe"

    private const val SU_TIMEOUT_MILLIS = 8_000L
    private const val MATRIX_SECONDS = 3

    private const val MATRIX_STOP_GRACE_MILLIS = 1_200L

    private const val OPEN_TIMEOUT_MILLIS = 4_000L

    private const val CLOSE_DEADLINE_MILLIS = 1_500L

    private const val SCAN_WATCHDOG_MILLIS = 600_000L

    private const val HEARTBEAT_MILLIS = 5_000L

    private const val CAPTURE_SAMPLE_DELAY_MILLIS = 1_000L

    private const val CAPTURE_SAMPLE_GAP_MILLIS = 1_200L
    private const val CAPTURE_SAMPLE_ROUNDS = 2

    private const val CAPTURE_SAMPLE_WAIT_MILLIS = 20_000L

    private const val R1_SCAN_SEGMENT_TIMEOUT_MILLIS = 75_000L

    private const val R1_CAPTURE_TIMEOUT_MILLIS = 30_000L

    private const val R1_MAX_NODES = 4

    private const val R1_SECONDS = 2

    @Volatile var running: Boolean = false
        private set
    @Volatile var lastConclusion: String = "-"
        private set
    @Volatile var lastSuState: String = "未探测（点「只做拓扑侦察」可单测）"
        private set
    @Volatile var progress: String = ""
        private set

    @Volatile var aborted: Boolean = false
        private set

    @Volatile var summary: String = "尚未体检"
        private set

    private val reportLines = ArrayList<String>()
    private val reportLock = Any()

    @Volatile private var duringMixer: String = ""
    @Volatile private var duringOccupancy: String = ""
    @Volatile private var samplerRef: Thread? = null

    private final val scanGeneration = java.util.concurrent.atomic.AtomicLong(0)

    private fun startScanWatchdog(onUpdate: (String) -> Unit) {
        val generation = scanGeneration.incrementAndGet()
        val dog = Thread({
            val deadline = SystemClock.elapsedRealtime() + SCAN_WATCHDOG_MILLIS
            while (true) {
                if (scanGeneration.get() != generation) return@Thread
                if (!running) return@Thread
                val left = deadline - SystemClock.elapsedRealtime()
                if (left <= 0) break
                runCatching { Thread.sleep(minOf(HEARTBEAT_MILLIS, left)) }
                if (scanGeneration.get() != generation || !running) return@Thread

                val stage = progress.ifEmpty { "…" }
                report("HEARTBEAT left=${(deadline - SystemClock.elapsedRealtime()) / 1000}s stage=$stage")
            }
            if (scanGeneration.get() != generation) return@Thread
            aborted = true
            running = false
            report("ABORT watchdog=$SCAN_WATCHDOG_MILLIS stage=$progress")
            LiteLog.log(TAG, "scan aborted by watchdog at stage=$progress")
            runCatching { samplerRef?.interrupt() }
            emit(onUpdate, "体检超过 ${SCAN_WATCHDOG_MILLIS / 1000}s 已强制中止（卡在：$progress）")
        }, "micprobe-watchdog")
        dog.isDaemon = true
        dog.start()
    }

    private fun stopScanWatchdog() {
        scanGeneration.incrementAndGet()
        runCatching { samplerRef?.interrupt() }
    }

    fun runFullScan(context: Context, allowWrite: Boolean, onUpdate: (String) -> Unit) {
        if (!startGuard(onUpdate)) return
        startScanWatchdog(onUpdate)
        val app = context.applicationContext
        val started = System.currentTimeMillis()
        try {
            val dir = reportDir(app, started)
            emit(onUpdate, "开始体检（root 取证 + 矩阵），报告目录 ${dir.name}")
            report("BEGIN version=${BuildConfig.VERSION_NAME} vc=${BuildConfig.VERSION_CODE} " +
                "abi=${abi()} sdk=${Build.VERSION.SDK_INT} ts=$started")

            val su = probeSu()
            lastSuState = su
            emit(onUpdate, "root 状态：$su")
            if (!su.contains("uid=0")) {
                lastConclusion = "无 root（$su）—— B2/B3/B5 与 R1-R3 全部无法取证，只能跑 L0-L6"
                emit(onUpdate, lastConclusion)
                runAudioRecordMatrix(onUpdate)
                finish(app, dir, onUpdate)
                return
            }

            val b2 = reportStage("B2", onUpdate) { collectOccupancy() }
            val b4 = reportStage("B4", onUpdate) { collectPolicy() }
            reportStage("B1", onUpdate) { collectTopology() }
            reportStage("B3", onUpdate) { collectAudioFlinger() }
            val b5 = reportStage("B5", onUpdate) { collectMixer() }

            val matrix = runAudioRecordMatrix(onUpdate)
            val bestTier = bestProbeTier(matrix)

            startCaptureSampler(bestTier, onUpdate)
            val bestSnapshot = probeOneTier(bestTier)
            report("MATRIX ${bestTier.name}-snapshot $bestSnapshot")
            emit(onUpdate, "能读档 ${bestTier.name} 复采 → ${verdictOf(bestSnapshot)}")
            awaitCaptureSampler()
            val duringEvidence = mixerDiff(b5, duringMixer)
            report("B5-DIFF $duringEvidence")
            emit(onUpdate, "采集期 mixer 对比：${duringEvidence.take(160)}")
            if (duringOccupancy.isNotBlank()) {
                report("B2T-CAPTURED ${duringOccupancy.lineSequence().count()} lines")
            }
            val rootR1 = probeRootCapture(app, dir, onUpdate)

            var afterR2: String? = null
            var afterR3: String? = null
            if (allowWrite) {
                val occupant = pickOccupant(b4)
                if (occupant != null) {
                    afterR2 = attemptStopOccupant(occupant, bestTier, onUpdate)
                } else {
                    emit(onUpdate, "R2 跳过：B2/B4 未识别出可白名单停用的占用者")
                    report("R2 SKIP no whitelist occupant")
                }

                val preR3 = reportStage("B5R", onUpdate) { collectMixer("B5R") }
                val beforeValues = mixerValueMap(preR3)
                val r3Targets = pickR3Targets(preR3)
                if (r3Targets.isNotEmpty()) {
                    afterR3 = attemptUnmute(r3Targets, beforeValues, bestTier, onUpdate)
                } else {
                    emit(onUpdate, "R3 跳过：B5R 未发现静音位/零增益/关断的 ADC")
                    report("R3 SKIP no target control")
                }
            } else {
                emit(onUpdate, "R2/R3 未授权（写操作）：可在设置页勾选「允许修改车机音频」后重跑")
                report("R2/R3 SKIP not authorized")
            }

            lastConclusion = conclusionOf(
                matrix, rootR1, b2, b5, duringEvidence, afterR2, afterR3,
                bestTier.name, bestSnapshot,
            )
            emit(onUpdate, lastConclusion)
            report("CONCLUSION $lastConclusion")
            finish(app, dir, onUpdate)
        } catch (error: Throwable) {
            stopScanWatchdog()
            lastConclusion = "体检异常：${error.javaClass.simpleName}: ${error.message}"
            LiteLog.log(TAG, "full scan failed ${error.javaClass.simpleName}: ${error.message}")
            emit(onUpdate, lastConclusion)
            running = false
        }
    }

    fun runTopologyOnly(context: Context, onUpdate: (String) -> Unit) {
        if (!startGuard(onUpdate)) return
        val app = context.applicationContext
        try {
            val dir = reportDir(app, System.currentTimeMillis())
            report("BEGIN(TOPOLOGY ONLY) version=${BuildConfig.VERSION_NAME}")
            val su = probeSu()
            lastSuState = su
            emit(onUpdate, "root 状态：$su")
            if (!su.contains("uid=0")) {
                lastConclusion = "无 root（$su）"
                emit(onUpdate, lastConclusion)
                finish(app, dir, onUpdate)
                return
            }
            reportStage("B1", onUpdate) { collectTopology() }
            val b2 = reportStage("B2", onUpdate) { collectOccupancy() }
            reportStage("B3", onUpdate) { collectAudioFlinger() }
            reportStage("B4", onUpdate) { collectPolicy() }
            reportStage("B5", onUpdate) { collectMixer() }
            lastConclusion = "拓扑侦察完成：${summarizeOccupancy(b2)}"
            emit(onUpdate, lastConclusion)
            report("CONCLUSION $lastConclusion")
            finish(app, dir, onUpdate)
        } catch (error: Throwable) {
            lastConclusion = "拓扑侦察异常：${error.javaClass.simpleName}: ${error.message}"
            emit(onUpdate, lastConclusion)
            running = false
        }
    }

    private fun startGuard(onUpdate: (String) -> Unit): Boolean {
        if (running) {
            emit(onUpdate, "已有体检在跑，请等它结束")
            return false
        }
        running = true
        aborted = false
        reportLines.clear()
        progress = ""
        return true
    }

    private fun reportStage(
        name: String,
        onUpdate: (String) -> Unit,
        block: () -> String,
    ): String {
        progress = "$name 采集中…"
        val text = try {
            block()
        } catch (error: Throwable) {
            val msg = "[$name] 异常 ${error.javaClass.simpleName}: ${error.message}"
            report(msg)
            msg
        }
        emit(onUpdate, "[$name] done (${text.length} chars)")
        return text
    }

    private fun probeSu(): String {
        val out = suExec("id", 5_000L).trim()
        return when {
            out.isEmpty() -> "su 无响应（未授权/无 su）"
            out.contains("uid=0") -> "uid=0（已获得 root）"
            else -> "可能被降权输出=${out.take(80)}"
        }
    }

    private fun runSuScript(context: Context, name: String, body: String, timeoutMillis: Long): String {
        val path = File(context.filesDir, "micprobe-$name.sh")
        return try {
            path.writeText(body)
            suExec("sh ${path.absolutePath}", timeoutMillis)
        } catch (error: Throwable) {
            report("[$name] script write failed: ${error.javaClass.simpleName}")
            ""
        }
    }

    private fun suExec(command: String, timeoutMillis: Long = SU_TIMEOUT_MILLIS): String {
        val result = SuShell.su(command, timeoutMillis, mergeError = true)
        if (result.waitError != null) {
            report("su 调用异常: ${result.waitError} cmd=${command.take(40)}")
        } else if (result.timedOut) {
            report("su timeout after ${timeoutMillis}ms cmd=${command.take(40)}")
        } else if (result.launchError != null) {
            report("su 启动失败: ${result.launchError} cmd=${command.take(40)}")
        }
        return result.stdout.trim()
    }

    private fun collectTopology(): String {
        val ctx = appCtx() ?: return "".also { report("[B1] no app context") }
        val body = """
            echo "[B1] uid=$(id -u)"
            echo "[B1] --- /proc/asound/cards"
            cat /proc/asound/cards
            echo "[B1] --- /proc/asound/pcm"
            cat /proc/asound/pcm
            echo "[B1] --- /dev/snd"
            ls -l /dev/snd
            echo "[B1] --- tinyalsa tools"
            ls /system/bin/tinycap /system/bin/tinymix /system/bin/tinypcminfo /system/xbin/tinycap /system/xbin/tinymix
            echo "[B1] --- done"
        """.trimIndent()
        val out = runSuScript(ctx, "b1", body, 10_000L)
        out.lineSequence().filter { it.isNotBlank() }.forEach { report(it) }
        return out
    }

    private fun collectOccupancy(tag: String = "B2"): String {
        val ctx = appCtx() ?: return "".also { report("[$tag] no app context") }
        val body = """
            echo "[$tag] uid=$(id -u)"
            echo "[$tag] --- capture dirs"
            ls -d /proc/asound/card*/pcm*c/sub* 2>/dev/null
            echo "[$tag] --- detail"
            for d in /proc/asound/card*/pcm*c/sub*; do
              if [ -d "${'$'}d" ]; then
                echo "[$tag] dir=${'$'}d"
                cat ${'$'}d/status 2>/dev/null
                cat ${'$'}d/hw_params 2>/dev/null
                echo "[$tag] enddir"
              fi
            done
            echo "[$tag] done"
        """.trimIndent()
        val out = runSuScript(ctx, tag.lowercase(), body, 12_000L)
        out.lineSequence().filter { it.isNotBlank() }.forEach { report(it) }
        return out
    }

    private fun collectAudioFlinger(): String {
        val out = suExec("dumpsys media.audio_flinger", 12_000L)
        if (out.isEmpty()) {
            report("[B3] dumpsys media.audio_flinger 无输出")
            return ""
        }
        val keep = out.lineSequence()
            .filter { line ->
                val l = line.lowercase()
                l.contains("input") || l.contains("active") || l.contains("pid") ||
                    l.contains("client") || l.contains("thread") || l.contains("record")
            }
            .take(90)
            .toList()
        keep.forEach { report("[B3] ${it.trim()}") }
        report("[B3] total_lines=${out.lineSequence().count()} kept=${keep.size}")
        return keep.joinToString("\n")
    }

    private fun collectPolicy(): String {
        val ctx = appCtx() ?: return "".also { report("[B4] no app context") }
        val body = """
            echo "[B4] uid=$(id -u)"
            echo "[B4] --- audio/mic props"
            getprop
            echo "[B4] --- settings global mic"
            settings list global
            echo "[B4] --- settings system mic"
            settings list system
            echo "[B4] --- packages"
            pm list packages
            echo "[B4] --- ps audio/voice"
            ps
            echo "[B4] done"
        """.trimIndent()
        val raw = runSuScript(ctx, "b4", body, 15_000L)

        var section = ""
        val kept = ArrayList<String>()
        raw.lineSequence().forEach { line ->
            when {
                line.startsWith("[B4] ---") -> {
                    section = line.removePrefix("[B4] ---").trim()
                    report("[B4] section=$section")
                }
                line.startsWith("[B4]") -> kept.add(line)
                section.startsWith("audio/mic props") -> {
                    val l = line.lowercase()
                    if (l.contains("audio") || l.contains("mic") || l.contains("voice") ||
                        l.contains("qg") || l.contains("ecarx")
                    ) {
                        kept.add("[B4-prop] ${line.trim()}")
                    }
                }
                section.startsWith("settings") -> {
                    if (line.lowercase().contains("mic")) kept.add("[B4-set] ${section}: ${line.trim()}")
                }
                section.startsWith("packages") -> {
                    val l = line.lowercase()
                    if (l.contains("qinggan") || l.contains("speech") || l.contains("voice") ||
                        l.contains("assistant") || l.contains("recorder") || l.contains("audio")
                    ) {
                        kept.add("[B4-pkg] ${line.trim()}")
                    }
                }
                section.startsWith("ps audio") -> {
                    val l = line.lowercase()
                    if (l.contains("audio") || l.contains("voice") || l.contains("assistant") ||
                        l.contains("qinggan") || l.contains("speech")
                    ) {
                        kept.add("[B4-ps] ${line.trim()}")
                    }
                }
            }
        }
        kept.take(120).forEach { report(it) }
        report("[B4] kept=${kept.size} rawLen=${raw.length}")
        return kept.joinToString("\n")
    }

    private fun collectMixer(tag: String = "B5"): String {
        val out = suExec("tinymix", 10_000L)
        if (out.isEmpty()) {
            report("[$tag] tinymix 无输出（工具不存在或 ROM 无此节点）")
            return ""
        }
        val filtered = out.lineSequence()
            .filter { line ->
                val l = line.lowercase()
                l.contains("mic") || l.contains("adc") || l.contains("mute") ||
                    l.contains("capture") || l.contains("input")
            }
            .take(80)
            .toList()
        filtered.forEach { report("[$tag] ${it.trim()}") }
        report("[$tag] total=${out.lineSequence().count()} kept=${filtered.size}")
        return filtered.joinToString("\n")
    }

    private fun startCaptureSampler(target: Tier, onUpdate: (String) -> Unit) {
        duringMixer = ""
        duringOccupancy = ""
        val sampler = Thread({
            val snapshots = ArrayList<String>()
            for (round in 1..CAPTURE_SAMPLE_ROUNDS) {
                val delay = if (round == 1) CAPTURE_SAMPLE_DELAY_MILLIS else CAPTURE_SAMPLE_GAP_MILLIS
                runCatching { Thread.sleep(delay) }
                if (Thread.currentThread().isInterrupted) break
                progress = "采集中快照 B5T$round（${target.name}）…"
                val snap = runCatching { collectMixer("B5T$round") }.getOrDefault("")
                if (snap.isNotBlank()) snapshots.add(snap)
                if (round == 1) {
                    duringOccupancy = runCatching { collectOccupancy("B2T") }.getOrDefault("")
                }
            }
            duringMixer = snapshots.joinToString("\n")
        }, "micprobe-sampler")
        sampler.isDaemon = true
        samplerRef = sampler
        sampler.start()
        emit(
            onUpdate,
            "已挂采集期快照采样器：${target.name} 采集期间抓 ${CAPTURE_SAMPLE_ROUNDS} 次 mixer",
        )
    }

    private fun awaitCaptureSampler() {
        val sampler = samplerRef ?: return
        runCatching { sampler.join(CAPTURE_SAMPLE_WAIT_MILLIS) }
        samplerRef = null
    }

    private fun mixerDiff(idle: String, during: String): String {
        if (during.isBlank()) return "B5T 无数据（采样器未完成或 tinymix 失败）"
        val before = mixerValueMap(idle)
        val afterMap = mixerValueMap(during)
        if (before.isEmpty() || afterMap.isEmpty()) {
            return "diff 跳过（idle=${before.size} during=${afterMap.size} 项，解析不足）"
        }
        val changed = ArrayList<String>()
        for ((name, value) in afterMap) {
            val old = before[name] ?: continue
            if (old != value) changed.add("$name: $old -> $value")
        }
        return if (changed.isEmpty()) {
            "采集期与空闲态**完全一致**（${afterMap.size} 项无变化）⇒ HAL 未为第三方 input 配置 ADC"
        } else {
            "采集期变化 ${changed.size} 项：" + changed.joinToString(" | ")
        }
    }

    private data class Tier(val name: String, val source: Int, val rate: Int, val channels: Int)

    private fun tiers(): List<Tier> = listOf(
        Tier("L0", MediaRecorder.AudioSource.VOICE_RECOGNITION, 48_000, 1),
        Tier("L1", MediaRecorder.AudioSource.VOICE_RECOGNITION, 16_000, 1),
        Tier("L2", MediaRecorder.AudioSource.MIC, 48_000, 1),
        Tier("L3", MediaRecorder.AudioSource.MIC, 16_000, 1),
        Tier("L4", MediaRecorder.AudioSource.CAMCORDER, 48_000, 1),
        Tier("L5", MediaRecorder.AudioSource.VOICE_COMMUNICATION, 48_000, 1),
        Tier("L6", MediaRecorder.AudioSource.DEFAULT, 44_100, 1),

        Tier("L7", MediaRecorder.AudioSource.VOICE_RECOGNITION, 24_000, 1),
        Tier("L8", MediaRecorder.AudioSource.VOICE_RECOGNITION, 24_000, 2),
        Tier("L9", MediaRecorder.AudioSource.VOICE_RECOGNITION, 16_000, 2),
        Tier("L10", MediaRecorder.AudioSource.DEFAULT, 16_000, 2),
        Tier("L11", MediaRecorder.AudioSource.MIC, 24_000, 1),
        Tier("L12", MediaRecorder.AudioSource.VOICE_COMMUNICATION, 24_000, 1),
    )

    private fun runAudioRecordMatrix(onUpdate: (String) -> Unit): String {
        val sb = StringBuilder()
        val all = tiers()
        report("MATRIX_BEGIN tiers=${all.size} seconds=$MATRIX_SECONDS openTimeout=$OPEN_TIMEOUT_MILLIS")
        emit(onUpdate, "AudioRecord 矩阵开始（${all.size} 档，每档 ≤ ${OPEN_TIMEOUT_MILLIS / 1000 + MATRIX_SECONDS + 2}s）")
        for ((index, tier) in all.withIndex()) {
            if (aborted) {
                report("MATRIX_ABORT at ${tier.name}")
                break
            }
            progress = "矩阵 ${tier.name}（${index + 1}/${all.size}）采集中…"

            report("MATRIX_ENTER ${tier.name} src=${tier.source} rate=${tier.rate} ch=${tier.channels}")
            val tierStart = SystemClock.elapsedRealtime()
            val line = probeOneTier(tier)
            sb.append(line).append('\n')
            report("MATRIX $line")
            emit(onUpdate, "矩阵 ${tier.name} → ${verdictOf(line)}")
            LiteLog.log(TAG, "tier ${tier.name} done in ${SystemClock.elapsedRealtime() - tierStart}ms")
        }
        report("MATRIX_END")
        return sb.toString()
    }

    private fun probeOneTier(tier: Tier): String {
        val mask = if (tier.channels >= 2) {
            AudioFormat.CHANNEL_IN_STEREO
        } else {
            AudioFormat.CHANNEL_IN_MONO
        }
        val minBuffer = runCatching {
            AudioRecord.getMinBufferSize(tier.rate, mask, AudioFormat.ENCODING_PCM_16BIT)
        }.getOrDefault(-1)
        if (minBuffer <= 0) {
            return "${tier.name} verdict=OPEN_FAIL src=${tier.source} rate=${tier.rate} " +
                "ch=${tier.channels} stage=minBuffer note=\"minBuffer=$minBuffer\""
        }
        val bufferSize = maxOf(minBuffer * 2, 4096)

        val executor = Executors.newSingleThreadExecutor { r -> Thread(r, "micprobe-${tier.name}") }
        val holder = AtomicReference<AudioRecord?>(null)
        var openMs = -1L
        var openBlocked = false
        var openError = ""
        var startBlocked = false
        var startMs = -1L

        val openStart = SystemClock.elapsedRealtime()
        val openFuture: Future<Unit> = executor.submit(Callable {
            val rec = AudioRecord(
                tier.source,
                tier.rate,
                mask,
                AudioFormat.ENCODING_PCM_16BIT,
                bufferSize,
            )
            openMs = SystemClock.elapsedRealtime() - openStart
            holder.set(rec)
        })
        try {
            openFuture.get(OPEN_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)
        } catch (timeout: TimeoutException) {
            openBlocked = true
        } catch (failure: Throwable) {
            val cause = failure.cause ?: failure
            openError = "${cause.javaClass.simpleName}:${cause.message ?: ""}".take(90)
        }

        if (openBlocked) {
            report("MATRIX_OPEN_BLOCKED ${tier.name} src=${tier.source} rate=${tier.rate} " +
                "waitedMs=$OPEN_TIMEOUT_MILLIS")

            runCatching { holder.get()?.let { closeRecordWithDeadline(it) } }
            runCatching { executor.shutdownNow() }
            return "${tier.name} verdict=OPEN_BLOCKED src=${tier.source} rate=${tier.rate} " +
                "ch=${tier.channels} stage=construct waitedMs=$OPEN_TIMEOUT_MILLIS " +
                "minBuf=$minBuffer openMs=-1"
        }
        if (openError.isNotEmpty()) {
            runCatching { executor.shutdownNow() }
            return "${tier.name} verdict=OPEN_FAIL src=${tier.source} rate=${tier.rate} " +
                "ch=${tier.channels} stage=construct openMs=$openMs note=\"$openError\""
        }

        val record = holder.get()
        if (record == null) {
            runCatching { executor.shutdownNow() }
            return "${tier.name} verdict=OPEN_FAIL src=${tier.source} rate=${tier.rate} " +
                "ch=${tier.channels} stage=construct note=\"null record\""
        }
        if (record.state != AudioRecord.STATE_INITIALIZED) {
            val state = record.state
            closeRecordWithDeadline(record)
            runCatching { executor.shutdownNow() }
            return "${tier.name} verdict=OPEN_FAIL src=${tier.source} rate=${tier.rate} " +
                "ch=${tier.channels} stage=construct openMs=$openMs state=$state " +
                "note=\"STATE_UNINITIALIZED\""
        }

        val startedAt = SystemClock.elapsedRealtime()
        var readCalls = 0
        var bytes = 0L
        var peak = 0
        var firstByteMs = -1L
        var readError = 0
        val readFuture: Future<Unit> = executor.submit(Callable {
            val buffer = ByteArray(2048)
            val startAt = SystemClock.elapsedRealtime()
            record.startRecording()
            startMs = SystemClock.elapsedRealtime() - startAt
            while (!Thread.currentThread().isInterrupted) {
                val n = record.read(buffer, 0, buffer.size)
                if (n < 0) {
                    readError = n
                    break
                }
                if (n == 0) continue
                readCalls++
                if (firstByteMs < 0) firstByteMs = SystemClock.elapsedRealtime() - startedAt
                bytes += n
                val p = peakOf(buffer, n)
                if (p > peak) peak = p
            }
        })

        var blocked = false
        try {
            readFuture.get(MATRIX_SECONDS * 1000L + MATRIX_STOP_GRACE_MILLIS, TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
            blocked = true
            if (startMs < 0) startBlocked = true
        } catch (_: Throwable) {

        } finally {

            closeRecordWithDeadline(record)
            runCatching { readFuture.cancel(true) }
            runCatching { executor.shutdownNow() }
        }

        val elapsed = SystemClock.elapsedRealtime() - startedAt

        val closeArtifact = blocked && readError < 0
        val verdict = when {
            startBlocked -> "START_BLOCKED"
            blocked && readCalls == 0 -> "BLOCKED"
            blocked && bytes == 0L -> "BLOCKED"
            readError < 0 -> "READ_FAIL"
            bytes == 0L -> "EMPTY"
            peak > 0 -> "OK"
            else -> "SILENT"
        }
        return "${tier.name} verdict=$verdict src=${tier.source} rate=${tier.rate} " +
            "ch=${tier.channels} minBuf=$minBuffer openMs=$openMs startMs=$startMs " +
            "readCalls=$readCalls bytes=$bytes firstByteMs=$firstByteMs peak=$peak " +
            "elapsedMs=$elapsed readError=$readError blocked=$blocked closeArtifact=$closeArtifact"
    }

    private fun closeRecordWithDeadline(record: AudioRecord, deadlineMillis: Long = CLOSE_DEADLINE_MILLIS) {
        val closer = Thread({
            runCatching { record.stop() }
            runCatching { record.release() }
        }, "micprobe-close")
        closer.isDaemon = true
        closer.start()
        runCatching { closer.join(deadlineMillis) }
    }

    private fun verdictOf(matrixLine: String): String =
        Regex("verdict=([A-Z_]+)").find(matrixLine)?.groupValues?.get(1) ?: "?"

    private fun peakOf(buffer: ByteArray, length: Int): Int {
        var peak = 0
        var i = 0
        while (i + 1 < length) {
            val sample = ((buffer[i].toInt() and 0xFF) or ((buffer[i + 1].toInt() and 0xFF) shl 8))
                .toShort().toInt()
            val abs = if (sample < 0) -sample else sample
            if (abs > peak) peak = abs
            i += 2
        }
        return peak
    }

    private fun probeRootCapture(context: Context, dir: File, onUpdate: (String) -> Unit): String {
        progress = "R1 root 直采…"
        val assetName = "tinycap/diplay-pcmcap-${abi()}"
        val local = File(context.filesDir, "pcmcap/diplay-pcmcap")
        try {
            local.parentFile?.mkdirs()
            context.assets.open(assetName).use { input ->
                local.outputStream().use { output -> input.copyTo(output) }
            }
        } catch (error: Throwable) {
            report("R1 SKIP asset missing ($assetName): ${error.javaClass.simpleName}")
            emit(onUpdate, "R1 跳过：包内未找到 $assetName")
            return "R1 verdict=SKIP note=\"asset absent\""
        }

        val remote = "/data/local/tmp/diplay-pcmcap"
        val copy = suExec("cp ${local.absolutePath} $remote", 6_000L)
        val chmod = suExec("chmod 755 $remote", 5_000L)
        report("R1 deploy copy=[$copy] chmod=[$chmod]")
        val verify = suExec("ls -l $remote", 5_000L)
        if (!verify.contains("diplay-pcmcap")) {
            emit(onUpdate, "R1 跳过：拷贝失败（$verify）")
            return "R1 verdict=SKIP note=\"copy failed\""
        }

        progress = "R1a 采集节点扫描…"
        emit(onUpdate, "R1a 扫描采集节点（先 16000Hz/2ch，分 3 段）…")
        val scanSpecs = listOf(
            intArrayOf(16_000, 2),
            intArrayOf(48_000, 1),
            intArrayOf(24_000, 1),
            intArrayOf(16_000, 1),
        )
        report("R1A_BEGIN rate=${scanSpecs[0][0]} ch=${scanSpecs[0][1]} segment=8")
        val hwNodes = LinkedHashMap<Pair<Int, Int>, CaptureNode>()
        val allStalls = ArrayList<String>()
        var usedSpec = scanSpecs[0]
        for ((specIndex, spec) in scanSpecs.withIndex()) {
            val scanBuf = StringBuilder()
            for (start in listOf(0, 8, 16)) {
                suExec("pkill diplay-pcmcap", 3_000L)
                val out = suExec(
                    "$remote -S -D 0 -d $start -r ${spec[0]} -c ${spec[1]}",
                    R1_SCAN_SEGMENT_TIMEOUT_MILLIS,
                )
                report(
                    "R1A_SEG start=$start rate=${spec[0]} ch=${spec[1]} " +
                        "lines=${out.lineSequence().count()}",
                )
                out.lineSequence().filter { it.isNotBlank() }.forEach { report("R1A $it") }
                scanBuf.append(out).append('\n')
                out.lineSequence()
                    .filter { it.startsWith("TIMEOUT") }
                    .forEach { if (!allStalls.contains(it)) allStalls.add(it) }
            }
            val scan = scanBuf.toString()
            Regex("""PROBE card=(\d+) device=(\d+) open=ok pversion=ok hw=ok""")
                .findAll(scan)
                .forEach { match ->
                    val card = match.groupValues[1].toInt()
                    val device = match.groupValues[2].toInt()
                    hwNodes.getOrPut(card to device) {
                        CaptureNode(card, device, spec[0], spec[1])
                    }
                }
            if (hwNodes.isNotEmpty()) {
                usedSpec = spec
                break
            }
            if (specIndex < scanSpecs.lastIndex) {
                val next = scanSpecs[specIndex + 1]
                emit(onUpdate, "R1a ${spec[0]}Hz/${spec[1]}ch 无节点接受，换 ${next[0]}Hz/${next[1]}ch 重扫…")
                report("R1A_RETRY next rate=${next[0]} ch=${next[1]}")
            }
        }
        val hwOk = hwNodes.keys.toList()
        report(
            "R1A_SUMMARY hw_ok=${hwOk.size} stall=${allStalls.size} " +
                "nodes=${hwOk.joinToString(",") { "D${it.second}" }} " +
                "rate=${usedSpec[0]} ch=${usedSpec[1]} " +
                "stalls=${allStalls.joinToString(";") { it.removePrefix("TIMEOUT ").trim() }}",
        )
        emit(
            onUpdate,
            "R1a：${hwOk.size} 个节点参数可用（${usedSpec[0]}Hz/${usedSpec[1]}ch），" +
                "${allStalls.size} 次阶段阻塞",
        )
        if (hwOk.isEmpty()) {
            val note = if (allStalls.isNotEmpty()) "hw_params 阶段阻塞" else "无可打开节点"
            emit(onUpdate, "R1 无可用采集节点（$note）⇒ 直采这条路在此车机上不通")
            return "R1 verdict=NO_NODE hwOk=0 stall=${allStalls.size} note=\"$note\""
        }

        val ordered = orderCaptureNodes(hwOk)
        report("R1B_ORDER ${ordered.joinToString(",") { "c${it.first}d${it.second}" }}")
        var okLine = ""
        var silentLine = ""
        var blockedLine = ""
        val wavs = ArrayList<String>()
        for ((c, d) in ordered.take(R1_MAX_NODES)) {

            val node = hwNodes[c to d] ?: CaptureNode(c, d, usedSpec[0], usedSpec[1])
            progress = "R1b 直采 card$c/device$d…"
            emit(
                onUpdate,
                "R1b 直采 card$c device$d（${R1_SECONDS}s，${node.rate}Hz/${node.channels}ch）…",
            )
            val wav = File(dir, "r1-c${c}d${d}.wav")
            wavs.add(wav.absolutePath)
            val out = suExec(
                "$remote -D $c -d $d -r ${node.rate} -c ${node.channels} " +
                    "-t $R1_SECONDS -o \"${wav.absolutePath}\"",
                R1_CAPTURE_TIMEOUT_MILLIS,
            )
            out.lineSequence().filter { it.isNotBlank() }.forEach { report("R1B $it") }
            val res = out.lineSequence().lastOrNull { it.startsWith("RESULT") } ?: ""
            val stall = out.lineSequence().firstOrNull { it.startsWith("TIMEOUT") } ?: ""
            val peak = Regex("peak=(\\d+)").find(res)?.groupValues?.get(1)?.toIntOrNull() ?: 0
            val frames = Regex("frames=(\\d+)").find(res)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
            val code = Regex("code=(\\d+)").find(res)?.groupValues?.get(1)?.toIntOrNull() ?: -1
            val verdict = when {
                peak > 0 -> "OK"
                frames > 0 -> "SILENT"
                stall.isNotEmpty() -> "BLOCKED"
                res.contains("no frames") -> "BLOCKED"
                res.isNotEmpty() -> "OPEN_FAIL"
                else -> "NO_OUTPUT"
            }
            val line = "R1b card=$c device=$d rate=${node.rate} ch=${node.channels} " +
                "verdict=$verdict peak=$peak frames=$frames code=$code" +
                (if (stall.isNotEmpty()) " stall=\"${stall.removePrefix("TIMEOUT ").trim()}\"" else "") +
                (if (res.isNotEmpty()) " detail=\"${res.take(200)}\"" else " note=\"无 RESULT 行\"")
            report("MATRIX $line")
            emit(onUpdate, "R1b D$d → $verdict（peak=$peak frames=$frames）")
            when (verdict) {
                "OK" -> { okLine = line; break }
                "SILENT" -> if (silentLine.isEmpty()) silentLine = line
                "BLOCKED" -> if (blockedLine.isEmpty()) blockedLine = line
                else -> Unit
            }
        }

        if (wavs.isNotEmpty()) chownToApp(wavs)

        var sysLine = ""
        if (okLine.isEmpty()) {
            val (c, d) = ordered.first()

            val node = hwNodes[c to d] ?: CaptureNode(c, d, usedSpec[0], usedSpec[1])
            val sysWav = File(dir, "r1-sys-c${c}d${d}.wav")
            progress = "R1c 系统 tinycap 交叉…"
            report(
                "R1C_BEGIN card=$c device=$d rate=${node.rate} ch=${node.channels} " +
                    "path=${sysWav.absolutePath}",
            )
            val script = """
                #!/system/bin/sh
                BIN=/system/bin/tinycap
                if [ ! -x ${'$'}BIN ]; then echo "TINYCAP_ABSENT"; exit 1; fi
                rm -f "${sysWav.absolutePath}"
                ${'$'}BIN "${sysWav.absolutePath}" -D $c -d $d -c ${node.channels} -r ${node.rate} &
                pid=${'$'}!
                sleep ${R1_SECONDS + 2}
                kill ${'$'}pid 2>/dev/null
                wait ${'$'}pid 2>/dev/null
                echo "TINYCAP_EXIT"
            """.trimIndent()
            val tcOut = runSuScript(context, "r1c", script, 40_000L)
            report("R1C out=${tcOut.replace('\n', '|').take(300)}")
            chownToApp(listOf(sysWav.absolutePath))
            val (peak, bytes) = peakOfWav(sysWav)
            val verdict = when {
                tcOut.contains("TINYCAP_ABSENT") -> "SKIP"
                peak > 0 -> "OK"
                bytes > 0 -> "SILENT"
                else -> "BLOCKED"
            }
            sysLine = "R1c verdict=$verdict peak=$peak bytes=$bytes card=$c device=$d"
            report("MATRIX $sysLine")
            emit(onUpdate, "R1c 系统 tinycap → $verdict（peak=$peak bytes=$bytes）")
        }

        val finalLine = when {
            okLine.isNotEmpty() -> "R1 verdict=OK $okLine"
            sysLine.contains("verdict=OK") -> "R1 verdict=OK via=\"system-tinycap\" $sysLine"
            silentLine.isNotEmpty() -> "R1 verdict=SILENT $silentLine"
            sysLine.contains("verdict=SILENT") -> "R1 verdict=SILENT via=\"system-tinycap\" $sysLine"
            blockedLine.isNotEmpty() -> "R1 verdict=BLOCKED $blockedLine"
            else -> "R1 verdict=UNKNOWN nodes=${hwOk.size} $sysLine"
        }
        report("MATRIX $finalLine")
        return finalLine
    }

    private data class CaptureNode(val card: Int, val device: Int, val rate: Int, val channels: Int)

    private fun orderCaptureNodes(nodes: List<Pair<Int, Int>>): List<Pair<Int, Int>> {
        val preferred = listOf(1, 16, 0, 2, 3, 4, 5)
        return nodes.sortedWith(
            compareBy(
                { (_, d) -> preferred.indexOf(d).let { if (it < 0) preferred.size else it } },
                { (c, _) -> c },
                { (_, d) -> d },
            ),
        )
    }

    private fun chownToApp(paths: List<String>) {
        val uid = Process.myUid()
        val list = paths.joinToString(" ") { "\"$it\"" }
        suExec("chown $uid:$uid $list; chmod 640 $list", 8_000L)
    }

    private fun peakOfWav(file: File): Pair<Int, Long> {
        if (!file.exists() || file.length() <= 44L) return 0 to 0L
        return try {
            file.inputStream().use { input ->
                var skipped = 0L
                while (skipped < 44L) {
                    val n = input.skip(44L - skipped)
                    if (n <= 0) break
                    skipped += n
                }
                val buf = ByteArray(8192)
                var peak = 0
                var total = 0L
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    total += n
                    val p = peakOf(buf, n)
                    if (p > peak) peak = p
                }
                peak to total
            }
        } catch (_: Throwable) {
            0 to 0L
        }
    }

    private fun attemptStopOccupant(pkg: String, retest: Tier, onUpdate: (String) -> Unit): String {
        progress = "R2 停占用者 $pkg…"
        emit(onUpdate, "R2 停止占用者：$pkg")
        val stop = suExec("am force-stop $pkg", 10_000L)
        report("R2 force-stop $pkg out=[$stop]")
        Thread.sleep(800)
        val after = probeOneTier(retest)
        report("MATRIX R2-after-stop(retest=${retest.name}) $after")
        emit(onUpdate, "R2 重测 ${retest.name} → ${verdictOf(after)}")
        return after
    }

    private fun parseTinymixLine(line: String): Pair<String, String>? {
        val raw = line.replace(Regex("""\[B5[A-Z]?\d?\]"""), "").trim()
        if (raw.isEmpty()) return null
        val cols = raw.split('\t')
        if (cols.size >= 5) {
            val name = cols[3].trim()
            val value = cols[4].trim()
            return if (name.isEmpty()) null else name to value
        }

        val m = Regex("""^\d+\s+\w+\s+\d+\s+(.+?)\s{2,}(\S+)$""").find(raw) ?: return null
        return m.groupValues[1].trim() to m.groupValues[2].trim()
    }

    private fun mixerValueMap(dump: String): Map<String, String> {
        val map = LinkedHashMap<String, String>()
        for (line in dump.lineSequence()) {
            val (name, value) = parseTinymixLine(line) ?: continue
            map[name] = value
        }
        return map
    }

    private enum class R3Kind { CLEAR_MUTE, RAISE_GAIN, ENABLE_ADC }

    private data class R3Target(val kind: R3Kind, val name: String)

    private fun pickR3Targets(b5: String): List<R3Target> {
        val targets = ArrayList<R3Target>()
        for (line in b5.lineSequence()) {
            val (name, value) = parseTinymixLine(line) ?: continue
            val lowName = name.lowercase()
            val lowValue = value.lowercase()
            when {

                lowName.contains("mic input volume") && value == "0" ->
                    targets.add(R3Target(R3Kind.RAISE_GAIN, name))

                lowName.startsWith("audio_adc_") && lowName.endsWith("_switch") &&
                    (lowValue == "off" || value == "0") ->
                    targets.add(R3Target(R3Kind.ENABLE_ADC, name))

                lowName.contains("mic") && lowName.contains("mute") &&
                    (value == "1" || lowValue == "on") ->
                    targets.add(R3Target(R3Kind.CLEAR_MUTE, name))
            }
        }
        return targets.distinctBy { it.name }.take(8)
    }

    private fun attemptUnmute(
        targets: List<R3Target>,
        beforeValues: Map<String, String>,
        retest: Tier,
        onUpdate: (String) -> Unit,
    ): String {
        progress = "R3 解静音/提增益/开 ADC…"
        val mixer = "/system/bin/tinymix"

        val rollback = ArrayList<Pair<String, String>>()
        for (target in targets) {
            val detail = suExec("$mixer \"${target.name}\"", 5_000L)
            report("R3 before[${target.kind}] [${target.name}] => " +
                "${detail.replace('\n', '|').take(160)}")
            val desired = when (target.kind) {
                R3Kind.CLEAR_MUTE -> "0"
                R3Kind.ENABLE_ADC -> enumIndexFor(detail, "On") ?: "1"
                R3Kind.RAISE_GAIN -> gainMidpoint(detail)
            }

            val original = beforeValues[target.name]
            val restore = when {
                original.isNullOrBlank() -> null
                original.matches(Regex("""-?\d+""")) -> original
                else -> enumIndexFor(detail, original) ?: original
            }
            if (restore != null) rollback.add(target.name to restore)
            val set = suExec("$mixer \"${target.name}\" $desired", 5_000L)
            report("R3 set[${target.kind}] [${target.name}] <= $desired (was=$original) => " +
                "${set.replace('\n', '|').take(160)}")
        }
        emit(onUpdate, "R3 已调整 ${targets.size} 个控件，正在复测 ${retest.name}…")
        Thread.sleep(500)
        val after = probeOneTier(retest)
        report("MATRIX R3-after(retest=${retest.name}) $after")
        emit(onUpdate, "R3 重测 ${retest.name} → ${verdictOf(after)}")

        if (rollback.isNotEmpty()) {
            for ((name, value) in rollback) {
                val out = suExec("$mixer \"$name\" $value", 5_000L)
                report("R3 ROLLBACK [$name] <= $value => ${out.replace('\n', '|').take(120)}")
            }
            val verify = collectMixer("B5Z")
            val back = mixerValueMap(verify)
            val mismatch = rollback.filter { (name, value) -> back[name] != null && back[name] != value }
            report(
                "R3 ROLLBACK_DONE restored=${rollback.size} mismatch=${mismatch.size} " +
                    "detail=${mismatch.joinToString(";") { "${it.first}:want=${it.second},got=${back[it.first]}" }}",
            )
            emit(onUpdate, "R3 已回滚 ${rollback.size} 个控件（不一致 ${mismatch.size} 个）")
        }
        return after
    }

    private fun enumIndexFor(detail: String, label: String): String? {
        val paren = Regex("""\(([^()]*)\)""").findAll(detail).lastOrNull()?.groupValues?.get(1)?.trim()
        val named = Regex("""(?:Items?|values?)\s*:\s*(.+)""", RegexOption.IGNORE_CASE)
            .find(detail)?.groupValues?.get(1)?.trim()
        val source = named ?: paren ?: return null

        if (source.lowercase().contains("range")) return null
        val items = (if (source.contains(',') || source.contains('|')) {
            source.split(',', '|')
        } else {
            source.split(' ')
        }).map { it.trim() }.filter { it.isNotEmpty() }
        val index = items.indexOfFirst { it.equals(label, ignoreCase = true) }
        return if (index >= 0) index.toString() else null
    }

    private fun bestProbeTier(matrix: String): Tier {
        val all = tiers()
        val rank = mapOf("OK" to 0, "SILENT" to 1, "EMPTY" to 2)
        var best: Tier? = null
        var bestRank = Int.MAX_VALUE
        for (tier in all) {
            val line = matrix.lineSequence().firstOrNull { it.startsWith("${tier.name} verdict=") }
                ?: continue
            val v = verdictOf(line)
            val r = rank[v] ?: continue
            if (r < bestRank) {
                bestRank = r
                best = tier
            }
        }
        val chosen = best ?: all.firstOrNull { it.name == "L6" } ?: all.first()
        report(
            "BEST_TIER ${chosen.name} src=${chosen.source} rate=${chosen.rate} " +
                "rank=${if (best == null) "fallback" else bestRank}",
        )
        return chosen
    }

    private fun gainMidpoint(detail: String): String {
        val nums = Regex("""-?\d+""").findAll(detail).mapNotNull { it.value.toIntOrNull() }.toList()
        if (nums.size >= 2) {
            val min = nums[0]
            val max = nums[1]
            if (max > min) return ((min + max) / 2).toString()
        }
        return "10"
    }

    private fun pickOccupant(b4: String): String? {
        val candidates = b4.lineSequence()
            .filter { it.startsWith("[B4-pkg]") }
            .map { it.substringAfter("package:").trim() }
            .filter { pkg ->
                val l = pkg.lowercase()
                (l.contains("qinggan") || l.contains("speech") || l.contains("voice") ||
                    l.contains("assistant")) && !l.contains("diplay")
            }
            .toList()
        return candidates.firstOrNull()
    }

    private fun summarizeOccupancy(b2: String): String {
        val dirs = ArrayList<String>()
        var current = ""
        for (line in b2.lineSequence()) {
            if (line.contains("dir=")) {
                current = line.substringAfter("dir=").trim()
            } else if (line.contains("state:", ignoreCase = true) &&
                line.lowercase().contains("running")
            ) {
                dirs.add("${current.substringAfterLast("/proc/asound/")}(${line.trim()})")
            }
        }
        if (dirs.isEmpty()) return "捕获期无 RUNNING 的 capture 节点"
        return dirs.joinToString("；")
    }

    private fun conclusionOf(
        matrix: String,
        r1: String,
        b2: String,
        b5: String,
        b5Diff: String,
        afterR2: String?,
        afterR3: String?,
        bestTierName: String,
        bestSnapshot: String,
    ): String {
        val l0 = Regex("L0 verdict=([A-Z_]+)").find(matrix)?.groupValues?.get(1) ?: "?"
        val okTier = Regex("(L\\d) verdict=OK").find(matrix)?.groupValues?.get(1)
        val r1Verdict = Regex("R1 verdict=([A-Z_]+)").find(r1)?.groupValues?.get(1) ?: "?"
        val r1Peak = Regex("R1[^\\n]*?peak=(\\d+)").find(r1)?.groupValues?.get(1)?.toIntOrNull() ?: -1
        val bestVerdict = verdictOf(bestSnapshot)
        val tierLines = matrix.lineSequence().filter { it.contains("verdict=") }.toList()
        val allBlocked = tierLines.isNotEmpty() && tierLines.all { it.contains("verdict=BLOCKED") }
        val silentCount = tierLines.count { it.contains("verdict=SILENT") }

        val diffValid = bestVerdict == "SILENT" || bestVerdict == "OK"
        val adcUntouched = diffValid && b5Diff.contains("完全一致")
        val adcTouched = diffValid && b5Diff.contains("采集期变化")

        return when {
            okTier != null ->
                "【已证实·可修】$okTier 能采到非零音频（L0=$l0）⇒ 只是音源/采样率选错，" +
                    "把 $okTier 参数写进 sourcesFor() 首选即可。"
            afterR3 != null && verdictOf(afterR3) == "OK" ->
                "【已证实·可修】R3 调完 mixer 后 $bestTierName 出音 ⇒ 根因=模拟前端未开" +
                    "（MIC Input Volume=0 / ADC Switch=Off），上行启动前自动查/配 mixer 即可。" +
                    "（R3 已回滚，正式版需保留该配置）"
            afterR2 != null && verdictOf(afterR2) == "OK" ->
                "【已证实·需协同】停掉占用者后 $bestTierName 出音 ⇒ 根因=麦克风被车机语音服务独占，" +
                    "需在启动上行前抢占或提示用户关车机语音唤醒。"
            r1Verdict == "OK" ->
                "【已证实·可修(重)】root 直采 peak=$r1Peak>0 ⇒ 物理麦有音、AudioFlinger/AudioPolicy " +
                    "不给流，唯一确定解=root 直采接管上行。"
            r1Verdict == "SILENT" ->
                "【已证实·车机侧】root 直采绕开 AudioFlinger 后仍是全零 PCM（peak=0）⇒ " +
                    "整车侧无音频（DSP/隐私开关/硬件），App 侧无解。"
            adcUntouched ->
                "【已证实】$bestTierName 确实读到字节但全零，且采集期 mixer 与空闲态完全一致 ⇒ " +
                    "HAL 没为第三方 input 开模拟前端（不是静音位问题），只能 root 直采或代调 mixer 接管。"
            adcTouched ->
                "【已证实·分层】$bestTierName 读到全零，但采集期 HAL 确实改了 mixer（${b5Diff.take(120)}）" +
                    "⇒ 问题在 AudioFlinger 以上的路由/格式协商，优先换 source 与采样率。"
            allBlocked ->
                "【β 形态确认·待证实原因】所有 AudioRecord 档位均 BLOCKED ⇒ 读阻塞、非静音；" +
                    "占用：${summarizeOccupancy(b2)}。mixer 证据不足（$bestTierName=$bestVerdict 无数据流），" +
                    "需 R1 直采或真实 Siri 会话期间再抓。"
            r1Verdict == "NO_NODE" ->
                "【未定型】R1 直采一个节点都打不开（$r1）⇒ 换实现（系统 tinycap）或查 SELinux。" +
                    "矩阵 L0=$l0，$bestTierName=$bestVerdict。"
            r1Verdict == "SKIP" || r1Verdict == "UNKNOWN" ->
                "【未定型】R1 未跑出结果（$r1Verdict）⇒ 「物理麦有没有音」这个问题本次仍未回答。" +
                    "矩阵 L0=$l0，$bestTierName=$bestVerdict。"
            else ->
                "【待判】L0=$l0 $bestTierName=$bestVerdict R1=$r1Verdict；" +
                    "SILENT 档=${silentCount} 个；占用：${summarizeOccupancy(b2)}；" +
                    "R3 候选=${pickR3Targets(b5).size}"
        }
    }

    private var appContextRef: Context? = null

    private fun appCtx(): Context? = appContextRef

    private fun reportDir(context: Context, stamp: Long): File {
        appContextRef = context.applicationContext
        val name = "micprobe-" + SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date(stamp))

        val base = context.getExternalFilesDir(null) ?: context.filesDir
        val dir = File(base, name)
        runCatching { dir.mkdirs() }
        return dir
    }

    private fun report(line: String) {
        synchronized(reportLock) { if (reportLines.size < 4000) reportLines.add(line) }
        LiteLog.log(TAG, line)
    }

    private fun finish(context: Context, dir: File, onUpdate: (String) -> Unit) {
        stopScanWatchdog()
        val text = synchronized(reportLock) { reportLines.joinToString("\n") }
        val lines = text.lineSequence().count()
        val file = File(dir, "report.txt")
        runCatching { file.writeText(text + "\nEND lines=$lines aborted=$aborted\n") }
        summary = buildSummary(text)
        LiteLog.log(TAG, "END lines=$lines aborted=$aborted file=${file.absolutePath}")
        progress = ""
        running = false
        emit(onUpdate, "体检结束，报告：${file.absolutePath}")
    }

    private fun buildSummary(text: String): String {
        val su = Regex("""\[B1\] uid=(\d+)""").find(text)?.groupValues?.get(1)
        val matrix = Regex("""MATRIX (L\d verdict=[A-Z_]+)""")
            .findAll(text).map { it.groupValues[1] }.toList()

        val r1Line = text.lineSequence().firstOrNull { it.contains("MATRIX R1 verdict=") } ?: ""
        val r1Verdict = Regex("""R1 verdict=([A-Z_]+)""").find(r1Line)?.groupValues?.get(1) ?: "未跑"
        val r1Peak = Regex("""peak=(\d+)""").find(r1Line)?.groupValues?.get(1) ?: "-"
        val nodes = Regex("""R1A_SUMMARY hw_ok=(\d+) stall=(\d+) nodes=(\S*)""").find(text)
        val best = Regex("""BEST_TIER (\S+) src=\d+ rate=(\d+)""").find(text)
        val running = Regex("""\[B2\] (card\d+ device\d+ status=RUNNING[^\n]*)""").findAll(text)
            .map { it.groupValues[1] }.toList()
        return buildString {
            append("root=").append(if (su == "0") "uid=0" else (su?.let { "uid=$it" } ?: "未取到"))
            append('\n')
            matrix.forEach { append(it).append('\n') }
            append("能读档=").append(best?.groupValues?.get(1) ?: "-")
                .append(" r=").append(best?.groupValues?.get(2) ?: "-").append('\n')
            append("R1 直采=").append(r1Verdict).append(" peak=").append(r1Peak)
            nodes?.let {
                append(" 节点(hw_ok=").append(it.groupValues[1])
                    .append("/stall=").append(it.groupValues[2])
                    .append(")=").append(it.groupValues[3].ifBlank { "-" })
            }
            append('\n')
            append("占用=").append(if (running.isEmpty()) "无（全 closed）" else running.joinToString(","))
        }
    }

    private fun emit(onUpdate: (String) -> Unit, message: String) {
        runCatching { onUpdate(message) }
        LiteLog.log(TAG, "[ui] $message")
    }

    private fun abi(): String {
        @Suppress("DEPRECATION")
        val primary = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            Build.SUPPORTED_ABIS?.firstOrNull()
        } else {
            Build.CPU_ABI
        } ?: Build.CPU_ABI
        return when {
            primary.contains("arm64") -> "arm64-v8a"
            primary.contains("arm") -> "armeabi-v7a"
            else -> primary
        }
    }
}
