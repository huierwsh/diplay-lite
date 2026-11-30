package com.shilapi.diplay.lite

import android.content.Context
import android.os.Build
import android.util.Base64
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.Timer
import java.util.TimerTask
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext

object DongleLogUploader {
    private const val MAX_BYTES = 512 * 1024
    private const val TIMEOUT_MILLIS = 30_000

    private const val HEAD_EXTRA_BYTES = 64 * 1024
    private const val HEAD_CAP_BYTES = MAX_BYTES / 2

    private const val TRUNCATE_RESERVE_BYTES = 1024

    private const val ANCHOR_MARK = "ANCHOR "

    class Prepared(val file: File, val fileName: String, val lineCount: Int)

    class Result(val ok: Boolean, val remoteName: String?, val error: String?)

    private val KEYWORDS = arrayOf(
        "usbbt", "dongle", "host:", "standby", "inquiry", "pair", "hci", "外置蓝牙", "anchor",
    )

    fun prepare(context: Context): Prepared? {
        val current = LiteLog.currentFile() ?: return null
        val directory = current.parentFile ?: return null
        if (!current.isFile || current.length() == 0L) return null
        val old = File(directory, current.nameWithoutExtension + "-old.txt")

        val lines = ArrayList<String>()

        if (old.isFile) collectLines(old, lines)
        collectLines(current, lines)
        if (lines.isEmpty()) return null

        LogRedactor.redactLines(lines)

        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val deviceCode = DeviceCode.of()
        val fileName = buildFileName(context, stamp, deviceCode)
        val header = buildString {
            append("dongle 连接日志（外置 USB 蓝牙）\n\n")
            append("设备：").append(Build.MANUFACTURER).append(" ").append(Build.MODEL).append("\n")

            append("设备码：").append(deviceCode).append("\n")
            append("系统版本：Android").append(Build.VERSION.RELEASE)
                .append("（api ").append(Build.VERSION.SDK_INT).append("）\n")
            append("软件版本：").append(versionName(context)).append("\n")
            append("导出时间：").append(stamp).append("\n")
            append("日志行数：").append(lines.size).append("（仅 dongle 相关；含 -old.txt 轮转段）\n")
            append("──── dongle 日志 ────\n")
        }
        val body = lines.joinToString(separator = "\n", postfix = "\n").toByteArray(Charsets.UTF_8)
        val headerBytes = header.toByteArray(Charsets.UTF_8)
        val payload = if (headerBytes.size + body.size <= MAX_BYTES) {
            headerBytes + body
        } else {

            truncateHeadTail(headerBytes, lines)
        }
        val target = File(directory, fileName)
        return try {
            target.outputStream().use { it.write(payload) }
            Prepared(target, fileName, lines.size)
        } catch (error: Exception) {
            LiteLog.log("log", "dongle 日志本地写入失败 ${error.message.orEmpty()}")
            null
        }
    }

    private fun truncateHeadTail(headerBytes: ByteArray, lines: List<String>): ByteArray {
        val budget = MAX_BYTES - headerBytes.size - TRUNCATE_RESERVE_BYTES

        var headStart = lines.indexOfFirst { it.contains(ANCHOR_MARK, ignoreCase = true) }
        if (headStart < 0) {
            headStart = 0
        } else {

            var preRoll = 0
            while (headStart > 0 && preRoll < HEAD_EXTRA_BYTES) {
                headStart--
                preRoll += lineBytes(lines[headStart])
            }
        }

        val endOffset = lines.subList(headStart, lines.size).indexOfFirst {
            it.contains("ANCHOR link-ready", ignoreCase = true) ||
                it.contains("ANCHOR pair-done", ignoreCase = true)
        }
        var headEnd = if (endOffset >= 0) headStart + endOffset + 1 else headStart + 1
        var headBytes = 0
        for (index in headStart until headEnd) headBytes += lineBytes(lines[index])

        var extra = 0
        while (headEnd < lines.size && extra < HEAD_EXTRA_BYTES) {
            val next = lineBytes(lines[headEnd])
            if (headBytes + next > HEAD_CAP_BYTES) break
            headBytes += next
            extra += next
            headEnd++
        }

        while (headEnd > headStart + 1 && headBytes > HEAD_CAP_BYTES) {
            headEnd--
            headBytes -= lineBytes(lines[headEnd])
        }

        val tailBudget = budget - headBytes
        var tailStart = lines.size
        var tailBytes = 0
        while (tailStart > headEnd) {
            val next = lineBytes(lines[tailStart - 1])
            if (tailBytes + next > tailBudget) break
            tailBytes += next
            tailStart--
        }
        if (tailStart < headEnd) tailStart = headEnd
        val omitted = tailStart - headEnd
        val truncated = omitted > 0 && headEnd < lines.size
        val marker = if (truncated) {
            "… 已省略 $omitted 行（${lineTime(lines[headEnd])} ~ ${lineTime(lines[tailStart - 1])}；超 512KB，头尾双保留）…\n"
        } else {
            ""
        }

        if (truncated) {
            LiteLog.log(
                "log",
                "已截断：省略 $omitted 行（${lineTime(lines[headEnd])} ~ " +
                    "${lineTime(lines[tailStart - 1])}；头尾双保留）",
            )
        }
        val headText = lines.subList(headStart, headEnd).joinToString("\n")
        val tailText = if (tailStart < lines.size) {
            lines.subList(tailStart, lines.size).joinToString("\n", postfix = "\n")
        } else {
            ""
        }
        return headerBytes + (headText + "\n" + marker + tailText).toByteArray(Charsets.UTF_8)
    }

    private fun lineBytes(line: String): Int = line.toByteArray(Charsets.UTF_8).size + 1

    private fun lineTime(line: String): String =
        TIME_PREFIX.find(line)?.groupValues?.get(1) ?: "-"

    private val TIME_PREFIX = Regex("^(\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2})")

    fun upload(prepared: Prepared): Result {
        val token = BuildConfig.GITEE_LOG_TOKEN
        if (token.isEmpty()) return Result(false, null, "GITEE_LOG_TOKEN 未配置")
        val encoded = try {
            Base64.encodeToString(prepared.file.readBytes(), Base64.NO_WRAP)
        } catch (error: Exception) {
            return Result(false, null, "读取本地文件失败：${error.message.orEmpty()}")
        }
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val deadline = System.currentTimeMillis() + TIMEOUT_MILLIS
        var attemptName = prepared.fileName
        var lastError = "未知错误"
        for (attempt in 0..1) {

            val remaining = deadline - System.currentTimeMillis()
            if (remaining <= 0) return Result(false, null, timeoutText())
            val timedOut = AtomicBoolean(false)
            val outcome = try {
                postGiteeContents(token, attemptName, stamp, encoded, remaining, timedOut)
            } catch (error: Exception) {
                if (timedOut.get()) return Result(false, null, timeoutText())
                val detail = UploadFailure.scrub(error.message.orEmpty(), token)
                return Result(false, null, "网络不通：$detail")
            }
            if (timedOut.get()) return Result(false, null, timeoutText())
            val (code, body) = outcome
            if (code in 200..299) {
                val path = runCatching {
                    JSONObject(body).optJSONObject("content")?.optString("path").orEmpty()
                }.getOrDefault("")
                val remote = path.ifEmpty { attemptName }
                LiteLog.log("log", "dongle 日志上传成功：$remote")
                return Result(true, remote, null)
            }
            val sanitized = UploadFailure.describe(code, body, token)
            lastError = sanitized
            LiteLog.log("log", "dongle 日志上传失败：$lastError")
            if ((code == 409 || body.contains("already exists", ignoreCase = true)) && attempt == 0) {
                attemptName = prepared.fileName.removeSuffix(".txt") + "-1.txt"
                continue
            }
            break
        }
        return Result(false, null, lastError)
    }

    private fun timeoutText(): String = "上传超时（${TIMEOUT_MILLIS / 1000}s）"

    private fun collectLines(file: File, out: ArrayList<String>) {
        try {
            file.bufferedReader().useLines { seq ->
                seq.forEach { line ->
                    val lower = line.lowercase(Locale.US)
                    for (keyword in KEYWORDS) {
                        if (lower.contains(keyword)) {
                            out.add(line)
                            break
                        }
                    }
                }
            }
        } catch (_: Exception) {
        }
    }

    private fun versionName(context: Context): String = try {
        context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "unknown"
    } catch (_: Exception) {
        "unknown"
    }

    private fun buildFileName(context: Context, stamp: String, deviceCode: String): String {
        val version = versionName(context)
            .removeSuffix("-debug")
            .replace("-vc", "_vc")
        val safeModel = Build.MODEL.trim().replace(Regex("[^0-9A-Za-z._-]"), "-")
        return "dongle-$stamp-$deviceCode-Android${Build.VERSION.RELEASE}-api${Build.VERSION.SDK_INT}" +
            "-v$version-$safeModel.txt".replace(Regex("[\\s]+"), "")
    }

    private fun postGiteeContents(
        token: String,
        name: String,
        stamp: String,
        encoded: String,
        timeoutMs: Long,
        timedOut: AtomicBoolean,
    ): Pair<Int, String> {
        val url = URL(
            "https://gitee.com/api/v5/repos/wangliunian/display--log-collection/contents/" +
                URLEncoder.encode(name, "UTF-8") +
                "?access_token=" + URLEncoder.encode(token, "UTF-8"),
        )
        val body = JSONObject()
            .put("content", encoded)
            .put("branch", "master")
            .put("message", "DiPlay Lite dongle 连接日志 $stamp")
            .toString()
        val connection = url.openConnection() as HttpURLConnection
        val perCallTimeout = if (timeoutMs > Int.MAX_VALUE) Int.MAX_VALUE else timeoutMs.toInt()
        val watchdog = Timer(true)
        try {
            watchdog.schedule(object : TimerTask() {
                override fun run() {
                    timedOut.set(true)
                    runCatching { connection.disconnect() }
                }
            }, timeoutMs)
            connection.requestMethod = "POST"
            connection.connectTimeout = perCallTimeout
            connection.readTimeout = perCallTimeout
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/json;charset=UTF-8")
            enableTls12ForPreLollipop(connection)
            connection.outputStream.use { out -> out.write(body.toByteArray(Charsets.UTF_8)) }
            val code = connection.responseCode
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            val text = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
            return code to text
        } finally {
            watchdog.cancel()
            connection.disconnect()
        }
    }

    private fun enableTls12ForPreLollipop(connection: HttpURLConnection) {
        if (Build.VERSION.SDK_INT > 20 || connection !is HttpsURLConnection) return
        try {
            val context = SSLContext.getInstance("TLSv1.2")
            context.init(null, null, null)
            connection.sslSocketFactory = context.socketFactory
        } catch (_: Exception) {
        }
    }
}
