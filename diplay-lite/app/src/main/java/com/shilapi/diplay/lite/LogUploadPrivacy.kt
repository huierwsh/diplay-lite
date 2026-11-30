package com.shilapi.diplay.lite

import java.util.Locale

internal const val UPLOAD_REDACTION_ENABLED = true

internal object LogRedactor {

    private val NAME_FIELD = Regex(
        "(?i)((?:\\s|^)name=)([^\\r\\n]+?)" +
            "(?=\\s+(?:deviceId|model|address|localBt|btMac|sole|wifiMac|bssid|ssid|rssi|ip)=" +
            "|\\s*$)",
    )
    private val DEVICE_ID_FIELD = Regex("(?i)(deviceId=)([^\\s,;&\"']+)")

    private val DEVICE_CODE_MARK = Regex(
        "(?m)(设备码[：:]?\\s*)" +

            "((?:[0-9A-Fa-f]{2}-){5}[0-9A-Fa-f]{2}(?:-[A-Za-z0-9-]+)?" +

            "|(?:[0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}" +

            "|[a-z0-9]+(?:-[a-z0-9]+)+)" +

            "(?=\\s*(?:（[^）]*）)?\\s*$)",
    )
    private const val GUARD_OPEN = "\u0001dc"
    private const val GUARD_CLOSE = "\u0001"
    private val SSID_FIELD = Regex("(?i)(ssid=)([^\\s,;&\"']+)")

    private val SSID_QUOTED = Regex("(?i)(ssid=)([\"'])([^\"'\\r\\n]{0,64})([\"'])")
    private val NAME_QUOTED = Regex("(?i)((?:\\s|^)name=)([\"'])([^\"'\\r\\n]{0,64})([\"'])")

    private val QUOTED_FIELD_FULLWIDTH = Regex(
        "(?i)((?:\\s|^)(?:ssid|name)=)([“‘])([^“‘”’\\r\\n]{0,64})([”’])",
    )

    private val IPV4 = Regex("\\b(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})\\b")
    private val PASSPHRASE_FIELD = Regex("(?i)(passphrase=)([^\\s,;&\"']+)")

    private val BT_FIELD = Regex(
        "(?i)((?:address|localBt|btMac|sole|btaddr)=)" +
            "((?:[0-9A-Fa-f]{2}[:-]){5}[0-9A-Fa-f]{2}|[0-9A-Fa-f]{12})",
    )
    private val MAC_GENERIC = Regex("(?:[0-9A-Fa-f]{2}[:-]){5}[0-9A-Fa-f]{2}")

    fun redact(text: String): String {

        if (!UPLOAD_REDACTION_ENABLED) return text

        val deviceCodes = ArrayList<String>()
        var out = DEVICE_CODE_MARK.replace(text) { match ->
            deviceCodes.add(match.groupValues[2])
            match.groupValues[1] + GUARD_OPEN + (deviceCodes.size - 1) + GUARD_CLOSE
        }
        out = replaceValues(BT_FIELD, out) { it }
        out = replaceValues(DEVICE_ID_FIELD, out) { value ->
            if (value.contains("#")) value else "dev#" + tag(value)
        }

        out = replaceQuoted(SSID_QUOTED, out) { value ->
            if (value.contains("***")) value else prefix(value, 3) + "***"
        }
        out = replaceQuoted(NAME_QUOTED, out) { value ->
            if (value.contains("***")) value else prefix(value, 2) + "***#" + tag(value)
        }

        out = QUOTED_FIELD_FULLWIDTH.replace(out) { match ->
            val head = match.groupValues[1]
            val value = match.groupValues[3]
            val masked = if (head.contains("ssid=", ignoreCase = true)) {
                if (value.contains("***")) value else prefix(value, 3) + "***"
            } else {
                if (value.contains("***")) value else prefix(value, 2) + "***#" + tag(value)
            }
            head + match.groupValues[2] + masked + match.groupValues[4]
        }
        out = replaceValues(SSID_FIELD, out) { value ->
            if (value.contains("***")) value else prefix(value, 3) + "***"
        }
        out = replaceValues(PASSPHRASE_FIELD, out) { "<redacted>" }
        out = replaceValues(NAME_FIELD, out) { value ->
            if (value.contains("***")) value else prefix(value, 2) + "***#" + tag(value)
        }
        out = MAC_GENERIC.replace(out) { match ->
            val mac = match.value
            val sep = if (mac.contains(":")) ":" else "-"
            val parts = mac.split(if (sep == ":") ":" else "-")
            if (parts.size != 6) mac else {
                parts.take(3).joinToString(sep) + sep + "**" + sep + "**" + sep + "**#" +
                    tag(mac.replace("-", ":").lowercase(Locale.US))
            }
        }

        out = IPV4.replace(out) { match ->
            val parts = (1..4).map { match.groupValues[it].toIntOrNull() ?: -1 }
            if (parts.any { it < 0 || it > 255 }) {
                match.value
            } else {
                match.groupValues[1] + "." + match.groupValues[2] + ".*.*"
            }
        }

        for (index in deviceCodes.indices) {
            out = out.replace(GUARD_OPEN + index + GUARD_CLOSE, deviceCodes[index])
        }
        return out
    }

    fun redactLines(lines: MutableList<String>) {
        if (!UPLOAD_REDACTION_ENABLED) return
        for (index in lines.indices) lines[index] = redact(lines[index])
    }

    private fun replaceValues(
        regex: Regex,
        text: String,
        transform: (String) -> String,
    ): String = regex.replace(text) { match ->
        val head = match.groupValues[1]
        val value = match.groupValues[2]
        head + transform(value)
    }

    private fun replaceQuoted(
        regex: Regex,
        text: String,
        transform: (String) -> String,
    ): String = regex.replace(text) { match ->
        match.groupValues[1] + match.groupValues[2] + transform(match.groupValues[3]) +
            match.groupValues[4]
    }

    private fun prefix(value: String, keep: Int): String =
        if (value.length <= keep) value else value.substring(0, keep)

    fun tag(value: String): String {
        var hash = 2166136261u.toInt()
        for (ch in value.lowercase(Locale.US)) {
            hash = hash xor ch.code
            hash *= 16777619
        }
        return String.format(Locale.US, "%04x", hash and 0xFFFF)
    }
}

internal object UploadFailure {

    fun describe(code: Int, body: String, token: String): String {
        val reason = when (code) {
            400 -> "请求格式被拒绝"
            401 -> "令牌无效或已吊销，需更换 GITEE_LOG_TOKEN"
            403 -> "令牌无权访问该仓，或授权仓与代码目标仓不一致（需单仓 + projects）"
            404 -> "仓库或路径不存在（检查仓名与分支 master）"
            409 -> "同名文件已存在（已尝试 -1 重试）"
            413 -> "上传件超过仓库单文件限制"
            422 -> "参数不合法（检查文件名与分支）"
            429 -> "请求过于频繁，稍后重试"
            in 500..599 -> "Gitee 服务端错误，稍后重试"
            else -> "上传被拒绝"
        }
        val summary = scrub(body, token)
        return if (summary.isEmpty()) {
            "HTTP $code：$reason"
        } else {
            "HTTP $code：$reason｜$summary"
        }
    }

    fun scrub(text: String, token: String): String {
        var out = text
        if (token.isNotEmpty()) out = out.replace(token, "***")
        out = out.replace(Regex("access_token=[^&\\s\"']*"), "access_token=***")
        out = out.replace(Regex("[\\r\\n]+"), " ").trim()
        return if (out.length > 160) out.take(160) + "…" else out
    }
}
