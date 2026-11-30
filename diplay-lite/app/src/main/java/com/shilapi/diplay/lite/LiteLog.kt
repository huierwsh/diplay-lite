package com.shilapi.diplay.lite

import android.util.Log
import com.shilapi.xcertplay.diag.AnchorLog
import java.io.File
import java.io.FileWriter
import java.io.RandomAccessFile
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object LiteLog {
    private const val MAX = 200

    private const val FILE_MAX_BYTES = 8L shl 20
    private const val FILE_PREFIX = "diplay-log-"
    private const val OLD_SUFFIX = "-old.txt"

    private const val UPLOAD_SESSION_LIMIT = 3

    private const val SESSION_KEEP = 10
    private const val TOTAL_KEEP_BYTES = 64L shl 20

    private const val VERDICT_TAIL_BYTES = 16 * 1024

    private val SESSION_NAME = Regex("^diplay-log-(\\d{8})-(\\d{6})\\.txt$")

    enum class Stage(val wire: String) {
        UsbEnum("usb-enum"),
        Permission("permission"),
        ConfigSwitch("config-switch"),
        Iap2Handshake("iap2-handshake"),
        Credential("credential"),

        WifiJoin("wifi-join"),
        Tunnel("tunnel"),
        AirPlayEstablish("airplay-establish"),
        FirstFrame("first-frame");
    }

    enum class FailureClass(val wire: String) {
        BtNoResponse("bt-no-response"),
        ClaimBusy("claim-busy"),
        CredTimeout("cred-timeout"),
        TunnelTimeout("tunnel-timeout"),
        KeyframeStall("keyframe-stall"),
        Iap2Timeout("iap2-timeout"),
        Unknown("unknown");
    }

    private val lines = ArrayDeque<String>()
    private val timeFormat = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)
    private val fileLock = Any()
    private var writer: FileWriter? = null
    private var logDirectory: File? = null
    private var fileBytes = 0L
    private var unflushed = 0
    @Volatile private var currentFile: File? = null

    @Volatile private var lastVerdict: String = "none"

    private val stageLock = Any()
    private var sessionActive = false
    private var sessionStartNanos = 0L
    private var lastStageNanos = 0L
    private val stageFirstNanos = LinkedHashMap<String, Long>()
    private var sessionFailureClass: String? = null

    private var credentialSentBeforeTcp = false
    private var airPlayTcpAcceptedOnce = false

    private var credentialNoAuthSeen = false

    private var credentialStageMarked = false
    private var wifiJoinStageMarked = false

    fun attachFileLog(directory: File) {
        synchronized(fileLock) {
            try {
                directory.mkdirs()
                val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
                val file = File(directory, "$FILE_PREFIX$stamp.txt")
                fileBytes = 0L
                writer = FileWriter(file, true)
                logDirectory = directory
                currentFile = file

                pruneLocked()
            } catch (error: Exception) {
                writer = null
                logDirectory = null
                currentFile = null
                Log.w("LiteLog", "文件日志不可用: ${error.message}")
            }
        }
        val metrics = android.content.res.Resources.getSystem().displayMetrics
        log("log", "文件日志挂载：${currentFile?.absolutePath ?: "(失败)"} " +
            "screen=${metrics.widthPixels}x${metrics.heightPixels} density=${metrics.density}")
    }

    fun directory(): File? = logDirectory

    fun currentFile(): File? = currentFile

    class Session(val name: String, val files: List<File>) {
        val current: File get() = files[files.size - 1]
        val hasOld: Boolean get() = files.size > 1
        val sizeBytes: Long
            get() {
                var total = 0L
                for (file in files) total += file.length()
                return total
            }
    }

    fun flushNow() {
        synchronized(fileLock) {
            try {
                writer?.flush()
            } catch (_: Exception) {
            }
        }
    }

    fun recentSessions(limit: Int = UPLOAD_SESSION_LIMIT): List<Session> {
        val directory = logDirectory ?: return emptyList()
        val sessions = synchronized(fileLock) { listSessionsLocked(directory) }
        return if (sessions.size > limit) sessions.subList(0, limit) else sessions
    }

    fun classifyPreviousSession(directory: File): String {
        val current = currentFile
        val candidates = synchronized(fileLock) {
            listSessionsLocked(directory).filter { it.current != current }
        }
        val text = candidates.firstOrNull()?.let { readTail(it.current, VERDICT_TAIL_BYTES) }
            ?: return "none"
        val verdict = when {
            text.contains("[crash]") -> "crash"
            lastMeaningfulLine(text).contains("会话服务已停止") -> "clean"
            else -> "abnormal"
        }
        lastVerdict = verdict
        return verdict
    }

    fun previousVerdict(): String = lastVerdict

    fun verdictLabel(verdict: String): String = when (verdict) {
        "crash" -> "崩溃"
        "clean" -> "正常退出"
        "abnormal" -> "异常终止"
        else -> "无上一会话"
    }

    private fun listSessionsLocked(directory: File): List<Session> {
        val all = directory.listFiles() ?: return emptyList()
        val names = ArrayList<String>()
        for (file in all) {
            if (file.isDirectory) continue
            if (!SESSION_NAME.matches(file.name)) continue
            names.add(file.name)
        }
        names.sortDescending()
        val sessions = ArrayList<Session>(names.size)
        for (name in names) {
            val main = File(directory, name)
            val old = File(directory, name.removeSuffix(".txt") + OLD_SUFFIX)
            val files = ArrayList<File>(2)
            if (old.isFile && old.length() > 0L) files.add(old)
            if (main.isFile && main.length() > 0L) files.add(main)
            if (files.isEmpty()) continue
            sessions.add(Session(name, files))
        }
        return sessions
    }

    private fun pruneLocked() {
        val directory = logDirectory ?: return
        val current = currentFile
        val sessions = listSessionsLocked(directory)
        if (sessions.isEmpty()) return
        var total = 0L
        for (session in sessions) total += session.sizeBytes
        var remaining = sessions.size
        for (index in sessions.indices.reversed()) {
            if (remaining <= SESSION_KEEP && total <= TOTAL_KEEP_BYTES) break
            val session = sessions[index]
            if (current != null && session.files.contains(current)) continue
            var freed = 0L
            var deleted = true
            for (file in session.files) {
                freed += file.length()
                if (!file.delete()) deleted = false
            }
            if (!deleted) break
            total -= freed
            remaining--
        }
    }

    internal fun readTail(file: File, maxBytes: Int, endOffset: Long = Long.MAX_VALUE): String {
        return try {
            RandomAccessFile(file, "r").use { raf ->
                val length = minOf(raf.length(), endOffset)
                val start = if (length > maxBytes) length - maxBytes else 0L
                raf.seek(start)
                val buffer = ByteArray((length - start).toInt())
                raf.readFully(buffer)
                String(buffer, Charsets.UTF_8)
            }
        } catch (_: Exception) {
            ""
        }
    }

    private fun lastMeaningfulLine(text: String): String {
        val lines = text.split('\n')
        for (index in lines.indices.reversed()) {
            val line = lines[index].trim()
            if (line.isNotEmpty()) return line
        }
        return ""
    }

    fun log(tag: String, message: String) {
        val stamp = synchronized(timeFormat) { timeFormat.format(Date()) }
        val line = "$stamp [$tag] $message"
        synchronized(lines) {
            lines.addLast(line)
            while (lines.size > MAX) lines.removeFirst()
        }
        synchronized(fileLock) {
            val w = writer ?: return
            try {
                w.write(line)
                w.write("\n")

                fileBytes += line.length + 1
                if (++unflushed >= 8 || fileBytes > FILE_MAX_BYTES) {
                    unflushed = 0
                    w.flush()
                }
                if (fileBytes > FILE_MAX_BYTES) rotateLocked()
            } catch (_: Exception) {

            }
        }
    }

    fun stage(stage: Stage, detail: String) = stage(stage.wire, detail)

    fun stage(stageWire: String, detail: String) {
        val nowNanos = System.nanoTime()
        var reenterMs = -1L
        val timing = synchronized(stageLock) {

            if (!sessionActive) {
                sessionActive = true
                sessionStartNanos = nowNanos
                lastStageNanos = nowNanos
            }
            val elapsed = (nowNanos - sessionStartNanos) / 1_000_000L
            val delta = (nowNanos - lastStageNanos) / 1_000_000L
            lastStageNanos = nowNanos
            if (stageFirstNanos.containsKey(stageWire)) {

                reenterMs = elapsed
            } else {
                stageFirstNanos[stageWire] = nowNanos
            }
            " t=$elapsed dt=$delta"
        }
        log("stage", "stage=$stageWire $detail$timing")
        if (reenterMs >= 0) log("stage", "reenter stage=$stageWire t=$reenterMs")
    }

    fun failure(stage: Stage, failureClass: FailureClass, detail: String) =
        failure(stage.wire, failureClass.wire, detail)

    fun failure(stageWire: String, failureClassWire: String, detail: String) {
        synchronized(stageLock) {

            if (sessionActive) sessionFailureClass = failureClassWire
        }
        log("fail", "stage=$stageWire failureClass=$failureClassWire $detail")
    }

    fun beginSession() {
        val nowNanos = System.nanoTime()
        synchronized(stageLock) {
            sessionActive = true
            sessionStartNanos = nowNanos
            lastStageNanos = nowNanos
            stageFirstNanos.clear()
            sessionFailureClass = null
            credentialSentBeforeTcp = false
            airPlayTcpAcceptedOnce = false
            credentialNoAuthSeen = false
            credentialStageMarked = false
            wifiJoinStageMarked = false
        }
    }

    fun credentialNoAuth() {
        synchronized(stageLock) {
            if (!sessionActive) return
            credentialNoAuthSeen = true
        }
    }

    fun credentialIssued(beforeAirPlayTcp: Boolean) {
        val first = synchronized(stageLock) {
            if (!sessionActive) return@synchronized false
            if (beforeAirPlayTcp) credentialSentBeforeTcp = true
            if (credentialStageMarked) return@synchronized false
            credentialStageMarked = true
            true
        }
        if (first) {
            stage(
                Stage.Credential,
                "credential 0x5703 sent beforeAirPlayTcp=$beforeAirPlayTcp",
            )
        }
    }

    fun airPlayTcpAccepted() {
        val first = synchronized(stageLock) {
            if (!sessionActive) return@synchronized false
            airPlayTcpAcceptedOnce = true
            if (wifiJoinStageMarked) return@synchronized false
            wifiJoinStageMarked = true
            true
        }
        if (first) stage(Stage.WifiJoin, "first AirPlay TCP accepted")
    }

    fun endSession() {
        val summary = synchronized(stageLock) {
            if (!sessionActive) return
            val nowNanos = System.nanoTime()
            val text = buildSummaryLocked(nowNanos)
            sessionActive = false
            stageFirstNanos.clear()
            sessionFailureClass = null
            credentialSentBeforeTcp = false
            airPlayTcpAcceptedOnce = false
            credentialNoAuthSeen = false
            credentialStageMarked = false
            wifiJoinStageMarked = false
            text
        }
        log("stage", summary)
    }

    private fun buildSummaryLocked(nowNanos: Long): String {
        val entries = stageFirstNanos.entries.toList()
        val builder = StringBuilder("summary total=")
        builder.append(elapsedMs(nowNanos - sessionStartNanos))
        for (stage in Stage.values()) {
            builder.append(' ').append(stage.wire).append('=')
            val start = stageFirstNanos[stage.wire]
            if (start == null) {
                builder.append('-')
            } else {
                val index = entries.indexOfFirst { it.key == stage.wire }
                val nextStart = entries.getOrNull(index + 1)?.value ?: nowNanos
                builder.append(elapsedMs(nextStart - start))
            }
        }
        val failed = sessionFailureClass != null || stageFirstNanos[Stage.FirstFrame.wire] == null

        val rendered = stageFirstNanos[Stage.FirstFrame.wire] != null
        builder.append(" result=").append(if (failed) "failed" else "ok")
        builder.append(" failureClass=").append(sessionFailureClass ?: if (failed) "unknown" else "-")
        builder.append(" rendered=").append(if (rendered) "yes" else "no")

        val credentialState = when {
            airPlayTcpAcceptedOnce && credentialSentBeforeTcp -> "full"
            airPlayTcpAcceptedOnce -> "cached"
            else -> "none"
        }

        builder.append(" failureKind=").append(
            when {
                !failed -> "-"
                rendered -> "long-outage"
                credentialNoAuthSeen -> "credential-no-auth"
                credentialState == "none" -> "credential-no-join"
                else -> "slow-first-display"
            },
        )
        builder.append(" credential=").append(credentialState)

        builder.append(" session=").append(AnchorLog.sessionId())
        return builder.toString()
    }

    private fun elapsedMs(nanos: Long): Long = if (nanos <= 0L) 0L else nanos / 1_000_000L

    private fun rotateLocked() {
        try {
            writer?.close()
        } catch (_: Exception) {
        }
        val file = currentFile ?: run {
            writer = null
            return
        }
        val old = File(file.parentFile, file.nameWithoutExtension + OLD_SUFFIX)
        if (old.exists()) old.delete()
        if (!file.renameTo(old)) {

            file.delete()
        }
        fileBytes = 0L
        writer = try {
            FileWriter(file, true)
        } catch (_: Exception) {
            null
        }
    }

    fun snapshot(): List<String> = synchronized(lines) { lines.toList() }

    fun exportSnapshot(): File? {
        val directory = logDirectory ?: return null
        synchronized(fileLock) {
            return try {
                writer?.flush()
                val source = currentFile ?: return null
                if (!source.exists() || source.length() == 0L) return null
                val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
                val target = File(directory, "diplay-log-export-$stamp.txt")
                source.copyTo(target, overwrite = true)
                target
            } catch (error: Exception) {
                Log.w("LiteLog", "日志导出失败: ${error.message}")
                null
            }
        }
    }

    fun clear() = synchronized(lines) { lines.clear() }
}
