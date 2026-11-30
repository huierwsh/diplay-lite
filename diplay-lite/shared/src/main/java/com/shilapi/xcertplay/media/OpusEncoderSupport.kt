package com.shilapi.xcertplay.media

import android.util.Log

internal object OpusEncoderSupport {
    private const val TAG = "xcertplay-usb"

    fun createEncoder(bitrate: Int, diagnostics: ((String) -> Unit)? = null): OpusFrameEncoder? {

        val native = runCatching { NativeOpusEncoder.create(bitrate) }.getOrNull()
        if (native != null) return native
        diagnostics?.invoke("Opus encoder: libopus unavailable, falling back to platform MediaCodec")

        val platform = runCatching { OpusEncoder(bitrate) }.getOrNull()
        if (platform != null && platform.available) return platform
        runCatching { platform?.close() }
        Log.w(TAG, "no Opus uplink encoder available (libopus + MediaCodec both failed)")
        return null
    }
}
