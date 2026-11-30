
package com.shilapi.xcertplay.transport

import android.content.Context
import android.util.Log
import java.io.File

internal object RootNcmReclaimer {
    private const val TAG = IphoneCarPlayConfiguration.TAG
    private const val DRIVER_DIR = "/sys/bus/usb/drivers/cdc_ncm"

    @Volatile
    private var appContext: Context? = null

    fun initialize(appContext: Context) {
        this.appContext = appContext.applicationContext
    }

    fun reclaim(reason: String): Boolean {
        Log.i(TAG, "root ncm reclaim attempt: $reason")
        val context = appContext
        if (context == null) {
            Log.i(TAG, "root ncm reclaim: no app context; giving up")
            return false
        }
        val script = writeReclaimScript(context)
            ?: run {
                Log.w(TAG, "root ncm reclaim: write script failed; giving up")
                return false
            }

        val output = runSu("sh ${script.absolutePath}")
        var uidOk = false
        var removeIdOk = false
        var unbound = 0
        for (line in output.lineSequence()) {
            val trimmed = line.trim()
            when {
                trimmed.startsWith("uid=") -> uidOk = trimmed == "uid=0"
                trimmed.startsWith("remove-id-ok") -> removeIdOk = true
                trimmed.startsWith("unbound=") -> unbound++
                trimmed.startsWith("unbind-fail=") ->
                    Log.w(TAG, "root ncm reclaim: ${trimmed.removePrefix("unbind-fail=")} rejected")
            }
        }
        if (!uidOk) {
            Log.w(TAG, "root ncm reclaim: script not running as root (SuperSU demotion?); output=$output")
            return false
        }
        Log.i(TAG, "root ncm reclaim: removeIdOk=$removeIdOk unbound=$unbound; caller will retry claim")
        return true
    }

    private fun writeReclaimScript(context: Context): File? = try {

        val body = """
            echo "uid=${'$'}(id -u)"
            pid=''
            for d in /sys/bus/usb/devices/*/idVendor; do
              v=${'$'}(cat ${'$'}d 2>/dev/null)
              if [ "${'$'}v" = "05ac" ]; then
                pid=${'$'}(cat ${'$'}{d%idVendor}idProduct 2>/dev/null)
                echo "pid=${'$'}pid"
              fi
            done
            if [ -n "${'$'}pid" ]; then
              echo "05ac ${'$'}pid" > $DRIVER_DIR/remove_id && echo "remove-id-ok" || echo "remove-id-fail"
            fi
            for e in ${'$'}(ls $DRIVER_DIR/); do
              case "${'$'}e" in
                *:*.*) echo "${'$'}e" > $DRIVER_DIR/unbind && echo "unbound=${'$'}e" || echo "unbind-fail=${'$'}e" ;;
              esac
            done
            echo "done"
        """.trimIndent()
        val script = File(context.filesDir, "ncm-reclaim.sh")
        script.writeText(body)
        script
    } catch (error: Exception) {
        Log.i(TAG, "root ncm reclaim: write script error: ${error.javaClass.simpleName}")
        null
    }

    private fun runSu(command: String): String = try {
        val process = Runtime.getRuntime().exec(arrayOf("su", "-c", command))
        val watchdog = Thread {
            try {
                Thread.sleep(6_000)
                process.destroy()
            } catch (_: InterruptedException) {
            }
        }
        watchdog.isDaemon = true
        watchdog.start()
        val output = process.inputStream.bufferedReader().use { it.readText() } +
            process.errorStream.bufferedReader().use { it.readText() }
        process.waitFor()
        watchdog.interrupt()
        output
    } catch (error: Exception) {
        Log.i(TAG, "root ncm reclaim: exec failed: ${error.javaClass.simpleName}")
        ""
    }
}
