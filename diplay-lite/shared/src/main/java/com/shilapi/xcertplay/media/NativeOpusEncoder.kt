package com.shilapi.xcertplay.media

import android.util.Log
import java.io.Closeable

internal class NativeOpusEncoder private constructor(private var handle: Long) :
    OpusFrameEncoder,
    Closeable {
    @Volatile private var closed = false

    override val available: Boolean get() = !closed && handle != 0L

    override fun encode(pcm: ByteArray): List<ByteArray> {
        if (closed || handle == 0L || pcm.isEmpty()) return emptyList()
        val packet = nativeEncode(handle, pcm, pcm.size / 2) ?: return emptyList()
        return listOf(packet)
    }

    override fun close() {
        if (closed) return
        closed = true
        val current = handle
        handle = 0L
        if (current != 0L) nativeDestroy(current)
    }

    companion object {
        private const val TAG = "xcertplay-usb"
        private const val SAMPLE_RATE = 48_000
        private const val CHANNELS = 1
        private const val APPLICATION_VOIP = 2048
        private const val PROBE_BITRATE = 48_000

        @Volatile private var probed = false
        private var probeResult = false

        val nativeAvailable: Boolean
            get() {
                if (!probed) {
                    synchronized(this) {
                        if (!probed) {
                            probeResult = probe()
                            probed = true
                        }
                    }
                }
                return probeResult
            }

        private fun probe(): Boolean = try {
            System.loadLibrary("xcertplay_opus")
            val handle = nativeCreate(SAMPLE_RATE, CHANNELS, APPLICATION_VOIP, PROBE_BITRATE)
            if (handle != 0L) {
                nativeDestroy(handle)
                true
            } else {
                false
            }
        } catch (error: Throwable) {
            Log.w(TAG, "libopus encoder unavailable", error)
            false
        }

        fun create(bitrate: Int): NativeOpusEncoder? {
            if (!nativeAvailable) return null
            return try {
                val handle = nativeCreate(SAMPLE_RATE, CHANNELS, APPLICATION_VOIP, bitrate)
                if (handle == 0L) {
                    Log.w(TAG, "libopus encoder create failed bitrate=$bitrate")
                    null
                } else {
                    NativeOpusEncoder(handle).also {
                        Log.i(TAG, "libopus encoder started bitrate=$bitrate")
                    }
                }
            } catch (error: Throwable) {
                Log.w(TAG, "libopus encoder create error", error)
                null
            }
        }

        @JvmStatic
        private external fun nativeCreate(
            sampleRate: Int,
            channels: Int,
            application: Int,
            bitrate: Int,
        ): Long

        @JvmStatic
        private external fun nativeEncode(handle: Long, pcm: ByteArray, frameSamples: Int): ByteArray?

        @JvmStatic
        private external fun nativeDestroy(handle: Long)
    }
}