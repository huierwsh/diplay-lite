package com.shilapi.xcertplay.media

import java.io.InputStream

interface RootMicSource {

    fun isAvailable(): Boolean

    fun open(): RootMicStream?

    fun release()
}

class RootMicStream(
    val input: InputStream,
    val rate: Int,
    val channels: Int,

    val node: String,
    private val closer: () -> Unit,
) {
    fun close() {
        runCatching { input.close() }
        runCatching { closer() }
    }
}
