package com.shilapi.xcertplay.media

import java.io.File

internal class ProcessLoadSampler {
    private var lastTicks = -1L
    private var lastNs = 0L

    fun sample(nowNs: Long = System.nanoTime()): String? {
        val ticks = readCpuTicks() ?: return null
        val cores = Runtime.getRuntime().availableProcessors()
        val threads = readThreadCount()
        if (lastTicks < 0L) {
            lastTicks = ticks
            lastNs = nowNs
            return "cpu=?/of${cores}cpu threads=$threads"
        }
        val elapsedNs = nowNs - lastNs
        val deltaTicks = ticks - lastTicks
        lastTicks = ticks
        lastNs = nowNs
        val percent = if (elapsedNs > 0L && deltaTicks >= 0L) {
            deltaTicks * 1_000_000_000L / elapsedNs
        } else {
            -1L
        }
        return "cpu=${if (percent < 0L) "?" else percent.toString()}%of${cores}cpu threads=$threads"
    }

    private fun readCpuTicks(): Long? = try {
        val stat = File("/proc/self/stat").readText()
        val commEnd = stat.lastIndexOf(')')
        if (commEnd < 0) {
            null
        } else {
            val fields = stat.substring(commEnd + 2).split(' ')
            val utime = fields.getOrNull(11)?.toLongOrNull()
            val stime = fields.getOrNull(12)?.toLongOrNull()
            if (utime == null || stime == null) null else utime + stime
        }
    } catch (_: Exception) {
        null
    }

    private fun readThreadCount(): Int = try {
        File("/proc/self/task").list()?.size ?: -1
    } catch (_: Exception) {
        -1
    }
}