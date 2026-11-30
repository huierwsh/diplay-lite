package com.shilapi.xcertplay.media

import android.util.Log
import java.io.Closeable

internal class NativeOpusDecoder private constructor(
    private var handle: Long,
    private val sampleRate: Int,
    private val channels: Int,
) : Closeable {
    @Volatile private var closed = false

    val available: Boolean get() = !closed && handle != 0L

    fun decode(packet: ByteArray, maxSamples: Int = sampleRate / 50): ByteArray? {
        if (closed || handle == 0L || packet.isEmpty()) return null
        return try {
            nativeDecode(handle, packet, maxSamples, channels)
        } catch (error: Throwable) {
            Log.w(TAG, "libopus decode failed", error)
            null
        }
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
        const val SAMPLE_RATE = 48_000
        const val CHANNELS = 1

        const val FRAME_SAMPLES_20MS = SAMPLE_RATE / 50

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
            val handle = nativeCreate(SAMPLE_RATE, CHANNELS)
            if (handle != 0L) {
                nativeDestroy(handle)
                true
            } else {
                false
            }
        } catch (error: Throwable) {
            Log.w(TAG, "libopus decoder unavailable", error)
            false
        }

        fun create(sampleRate: Int = SAMPLE_RATE, channels: Int = CHANNELS): NativeOpusDecoder? {
            if (!nativeAvailable) return null
            return try {
                val handle = nativeCreate(sampleRate, channels)
                if (handle == 0L) {
                    Log.w(TAG, "libopus decoder create failed rate=$sampleRate channels=$channels")
                    null
                } else {
                    NativeOpusDecoder(handle, sampleRate, channels).also {
                        Log.i(TAG, "libopus decoder started rate=$sampleRate channels=$channels")
                    }
                }
            } catch (error: Throwable) {
                Log.w(TAG, "libopus decoder create error", error)
                null
            }
        }

        @JvmStatic
        private external fun nativeCreate(sampleRate: Int, channels: Int): Long

        @JvmStatic
        private external fun nativeDecode(
            handle: Long,
            packet: ByteArray,
            maxSamples: Int,
            channels: Int,
        ): ByteArray?

        @JvmStatic
        private external fun nativeDestroy(handle: Long)
    }
}