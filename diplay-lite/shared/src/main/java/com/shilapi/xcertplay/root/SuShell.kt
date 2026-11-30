package com.shilapi.xcertplay.root

import android.os.SystemClock

object SuShell {

    const val POLL_INTERVAL_MS = 30L

    private const val MAX_CAPTURE_CHARS = 8_000

    class Result(
        val argv: List<String>,
        val exitCode: Int,
        val stdout: String,
        val stderr: String,
        val elapsedMs: Long,

        val launchError: String? = null,

        val waitError: String? = null,

        val timedOut: Boolean = false,
    ) {
        val launched: Boolean get() = launchError == null

        val finished: Boolean get() = launched && waitError == null && !timedOut

        val ok: Boolean get() = finished && exitCode == 0

        val isRoot: Boolean
            get() = finished && (
                stdout.contains("uid=0") ||
                    stdout.lineSequence().any { it.trim() == "0" }
                )

        fun summary(): String = buildString {
            append('`').append(argv.joinToString(" ")).append("` ")
            when {
                launchError != null -> append("启动失败 ").append(launchError)
                waitError != null -> append("调用异常 ").append(waitError)
                timedOut -> append("等待超时 ").append(elapsedMs).append("ms")
                else -> append("exit=").append(exitCode).append(' ').append(elapsedMs).append("ms")
            }
            append(" out={").append(stdout.trim().replace('\n', ' ').take(120)).append('}')
            if (stderr.isNotBlank()) {
                append(" err={").append(stderr.trim().replace('\n', ' ').take(120)).append('}')
            }
        }
    }

    fun run(argv: List<String>, timeoutMs: Long, mergeError: Boolean = false): Result {
        val started = SystemClock.elapsedRealtime()
        val proc: Process = try {
            ProcessBuilder(argv).apply {
                if (mergeError) redirectErrorStream(true)
            }.start()
        } catch (error: Throwable) {
            return Result(
                argv = argv,
                exitCode = -1,
                stdout = "",
                stderr = "",
                elapsedMs = SystemClock.elapsedRealtime() - started,
                launchError = describe(error),
            )
        }

        val out = StringBuilder()
        val err = StringBuilder()
        val outThread = Thread({
            runCatching {
                proc.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { if (out.length < MAX_CAPTURE_CHARS) out.append(it).append('\n') }
                }
            }
        }, "sushell-out").apply { isDaemon = true; start() }

        val errThread = if (mergeError) {
            null
        } else {
            Thread({
                runCatching {
                    proc.errorStream.bufferedReader().useLines { lines ->
                        lines.forEach { if (err.length < MAX_CAPTURE_CHARS) err.append(it).append('\n') }
                    }
                }
            }, "sushell-err").apply { isDaemon = true; start() }
        }

        var timedOut = true
        var waitError: String? = null
        var waited = 0L
        val limit = maxOf(timeoutMs, POLL_INTERVAL_MS)
        while (waited < limit) {
            try {
                Thread.sleep(POLL_INTERVAL_MS)
            } catch (_: InterruptedException) {
                waitError = "轮询被中断"
                break
            }
            waited += POLL_INTERVAL_MS
            try {
                proc.exitValue()
                timedOut = false
                break
            } catch (_: IllegalThreadStateException) {

            } catch (error: Throwable) {

                waitError = describe(error)
                break
            }
        }
        if (timedOut) runCatching { proc.destroy() }
        runCatching { outThread.join(500L) }
        errThread?.let { runCatching { it.join(500L) } }

        val exit = if (timedOut) -1 else runCatching { proc.exitValue() }.getOrDefault(-1)
        val stderrText = buildString {
            append(err)
            if (timedOut) append("\n(等待超时 ${timeoutMs}ms：su 进程未退出，已 destroy)")
            if (waitError != null) append("\n(调用异常 $waitError)")
        }.trim()

        return Result(
            argv = argv,
            exitCode = exit,
            stdout = out.toString(),
            stderr = stderrText,
            elapsedMs = SystemClock.elapsedRealtime() - started,
            launchError = null,
            waitError = waitError,
            timedOut = timedOut,
        )
    }

    fun su(
        command: String,
        timeoutMs: Long,
        mergeError: Boolean = true,
        binary: String = "su",
    ): Result = run(listOf(binary, "-c", command), timeoutMs, mergeError)

    private fun describe(error: Throwable): String =
        "${error.javaClass.simpleName}: ${error.message}"
}
