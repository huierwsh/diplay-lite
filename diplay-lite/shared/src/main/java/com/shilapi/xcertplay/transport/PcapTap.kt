package com.shilapi.xcertplay.transport

import java.io.File
import java.io.FileOutputStream

object PcapTap {
    const val DIR_INBOUND = 0
    const val DIR_OUTBOUND = 1

    private const val PCAP_MAGIC = 0xa1b2c3d4.toInt()
    private const val VERSION_MAJOR = 2
    private const val VERSION_MINOR = 4
    private const val SNAPSHOT_LEN = 65535
    private const val LINKTYPE_ETHERNET = 1

    private val lock = Any()
    private var dir: File? = null
    private var maxFileBytes: Int = 32 * 1024 * 1024
    private var maxFiles: Int = 3
    private var out: FileOutputStream? = null
    private var fileBytes = 0L
    private var fileIndex = 0
    private var frameCount = 0L

    fun start(targetDir: File, maxFileBytes: Int = 32 * 1024 * 1024, maxFiles: Int = 3): String {
        synchronized(lock) {
            stopLocked()
            if (!targetDir.exists()) targetDir.mkdirs()
            this.dir = targetDir
            this.maxFileBytes = maxFileBytes.coerceAtLeast(1024 * 1024)
            this.maxFiles = maxFiles.coerceAtLeast(1)
            this.fileIndex = 0
            this.frameCount = 0
            openNextFileLocked()
            return currentPathLocked()
        }
    }

    fun stop() {
        synchronized(lock) { stopLocked() }
    }

    fun isActive(): Boolean = synchronized(lock) { out != null }

    fun currentFile(): String? = synchronized(lock) { if (out != null) currentPathLocked() else null }

    fun stats(): String = synchronized(lock) {
        "frames=$frameCount files=$fileIndex active=${out != null} path=${if (out != null) currentPathLocked() else "-"}"
    }

    fun writeFrame(frame: ByteArray, direction: Int) {

        if (out == null) return
        synchronized(lock) {
            val stream = out ?: return
            try {
                val now = System.currentTimeMillis()
                val tsSec = (now / 1000L).toInt()
                val tsUsec = ((now % 1000L) * 1000L).toInt()
                val len = frame.size
                val header = ByteArray(16)
                writeU32(header, 0, tsSec)
                writeU32(header, 4, tsUsec)
                writeU32(header, 8, len)
                writeU32(header, 12, len)
                stream.write(header)
                stream.write(frame, 0, len)
                fileBytes += 16L + len
                frameCount++

                if (frameCount % 4096L == 0L) {
                    android.util.Log.i(
                        "PcapTap",
                        "capture progress dir=$direction ${stats()}",
                    )
                }
                if (fileBytes >= maxFileBytes) rollFileLocked()
            } catch (_: Exception) {

                stopLocked()
            }
        }
    }

    private fun openNextFileLocked() {
        val base = dir ?: return
        out = FileOutputStream(File(base, "ncm-${System.currentTimeMillis()}-$fileIndex.pcap")).also {
            val global = ByteArray(24)
            writeU32(global, 0, PCAP_MAGIC)
            writeU16(global, 4, VERSION_MAJOR)
            writeU16(global, 6, VERSION_MINOR)
            writeU32(global, 8, 0)
            writeU32(global, 12, 0)
            writeU32(global, 16, SNAPSHOT_LEN)
            writeU32(global, 20, LINKTYPE_ETHERNET)
            it.write(global)
        }
        fileBytes = 24L
    }

    private fun rollFileLocked() {
        runCatching { out?.close() }
        out = null
        pruneOldFilesLocked()
        fileIndex++
        openNextFileLocked()
    }

    private fun pruneOldFilesLocked() {
        val base = dir ?: return
        val files = base.listFiles { f -> f.name.startsWith("ncm-") && f.name.endsWith(".pcap") }
            ?.sortedBy { it.name }?.toMutableList() ?: return
        while (files.size >= maxFiles) {
            runCatching { files.removeAt(0).delete() }
        }
    }

    private fun stopLocked() {
        runCatching { out?.close() }
        out = null
    }

    private fun currentPathLocked(): String {
        val base = dir ?: return "-"
        return File(base, "ncm-current.pcap").parent + " (ncm-*.pcap, index=$fileIndex)"
    }

    private fun writeU32(b: ByteArray, off: Int, v: Int) {
        b[off] = v.toByte(); b[off + 1] = (v ushr 8).toByte()
        b[off + 2] = (v ushr 16).toByte(); b[off + 3] = (v ushr 24).toByte()
    }

    private fun writeU16(b: ByteArray, off: Int, v: Int) {
        b[off] = v.toByte(); b[off + 1] = (v ushr 8).toByte()
    }
}
