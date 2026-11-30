package com.shilapi.xcertplay.media

object MediaAudioBuffer {

    const val DEFAULT_MILLIS = 300
    val presets = listOf(DEFAULT_MILLIS, 500, 1000)

    private const val MEDIA_MIN_CAPACITY_MILLIS = 1500

    private const val HEADROOM_MILLIS = 200
    private const val MIN_TRACK_BUFFER_BYTES = 16 * 1024
    private const val MIN_START_BUFFER_BYTES = 4 * 1024

    private const val NON_MEDIA_START_MILLIS = 200

    fun sanitize(millis: Int): Int = millis.coerceIn(10, 4000)

    data class Plan(val trackBufferBytes: Int, val startBytes: Int)

    fun plan(audioType: String, sampleRate: Int, channels: Int, minBufferBytes: Int, mediaMillis: Int): Plan {
        val bytesPerSecond = sampleRate.toLong() * channels.coerceIn(1, 2) * 2
        val lowLatency = Plan(
            trackBufferBytes = maxOf(minBufferBytes * 4, MIN_TRACK_BUFFER_BYTES),
            startBytes = maxOf(minBufferBytes, MIN_START_BUFFER_BYTES),
        )
        if (audioType != "media") {

            val nonMediaStart = (bytesPerSecond * NON_MEDIA_START_MILLIS / 1000).toInt()
            val nonMediaCapacity = (bytesPerSecond * (NON_MEDIA_START_MILLIS + HEADROOM_MILLIS) / 1000).toInt()
            return Plan(
                trackBufferBytes = maxOf(nonMediaCapacity, lowLatency.trackBufferBytes),
                startBytes = maxOf(nonMediaStart, lowLatency.startBytes),
            )
        }
        val start = (bytesPerSecond * sanitize(mediaMillis) / 1000).toInt()

        val capacity = maxOf(
            (bytesPerSecond * (sanitize(mediaMillis) + HEADROOM_MILLIS) / 1000).toInt(),
            (bytesPerSecond * MEDIA_MIN_CAPACITY_MILLIS / 1000).toInt(),
        )
        return Plan(
            trackBufferBytes = maxOf(capacity, lowLatency.trackBufferBytes),
            startBytes = maxOf(start, lowLatency.startBytes),
        )
    }

    fun startBytesFor(plannedStartBytes: Int, actualCapacityBytes: Int, writeChunkBytes: Int): Int {
        if (actualCapacityBytes <= 0) return plannedStartBytes
        return minOf(plannedStartBytes, actualCapacityBytes - writeChunkBytes).coerceAtLeast(writeChunkBytes)
    }
}
