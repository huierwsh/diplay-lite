package com.shilapi.diplay.lite

import android.app.Application
import android.os.Environment
import android.util.Log
import com.shilapi.xcertplay.diag.CarPlayStageLog
import com.shilapi.xcertplay.diag.boundedTrace
import com.shilapi.xcertplay.network.NetworkFamilyGuard
import java.io.File

class LiteApp : Application() {

    override fun onCreate() {
        super.onCreate()
        val directory = logDirectory()

        val previousVerdict = LiteLog.classifyPreviousSession(directory)
        LiteLog.attachFileLog(directory)

        CarPlayStageLog.install { stage, detail -> LiteLog.stage(stage, detail) }

        CarPlayStageLog.installFailure { stage, failureClass, detail ->
            LiteLog.failure(stage, failureClass, detail)
        }

        CarPlayStageLog.installCredential(
            credential = { beforeTcp -> LiteLog.credentialIssued(beforeTcp) },
            tcpAccepted = { LiteLog.airPlayTcpAccepted() },

            noAuth = { LiteLog.credentialNoAuth() },
        )
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->

            try {
                LiteLog.log(
                    "crash",
                    "线程 $thread 未捕获异常：${throwable.boundedTrace(maxFrames = 12)}",
                )
            } catch (_: Throwable) {
            }

            LiteLog.flushNow()
            previous?.uncaughtException(thread, throwable)
        }

        DeviceCode.initialize(this)
        LiteLog.log("app", "DiPlay Lite 进程启动 versionName=${packageManager.getPackageInfo(packageName, 0).versionName}")

        LiteLog.log("app", "设备码 ${DeviceCode.describe()}")

        LiteLog.log("app", "网络族自检 ${NetworkFamilyGuard.selfCheckAtStartup().describe()}")

        LiteLog.log("app", "上会话判决：${LiteLog.verdictLabel(previousVerdict)}（$previousVerdict）")
    }

    private fun logDirectory(): File {
        val external = Environment.getExternalStorageDirectory()
        if (Environment.getExternalStorageState() == Environment.MEDIA_MOUNTED) {
            val dir = File(external, "DiPlayLite")
            if (dir.mkdirs() || dir.isDirectory) return dir
        }
        val fallback = getExternalFilesDir(null) ?: File(filesDir, "logs")

        Log.w(
            "LiteApp",
            "外部存储不可用 state=${Environment.getExternalStorageState()}，" +
                "日志降级到 ${fallback.absolutePath}",
        )
        return fallback
    }
}
