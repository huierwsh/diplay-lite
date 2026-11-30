package com.shilapi.xcertplay.media

import android.util.Log

internal class VideoStats(
    private val label: String = "",
    private val nanoTime: () -> Long = System::nanoTime,
) {
    private var windowStartNs = nanoTime()
    private var lastArrivalNs = 0L
    private var received = 0
    private var rendered = 0
    private var recoveries = 0

    private var backlogs = 0
    private var inputStalled = 0
    private var flushes = 0

    private var superseded = 0
    private var dueGated = 0

    private var pendingDepthPeak = 0
    private var maxHoldMs = 0L

    private var decodeSamples = 0
    private var decodeSumNs = 0L
    private var maxDecodeNs = 0L

    private val decodeNanos = LongArray(DECODE_SAMPLE_CAP)
    private var decodeNanosCount = 0
    private var bytes = 0L
    private var maxArrivalGapNs = 0L
    private var touchSamples = 0
    private var touchLatencySumNs = 0L
    private var maxTouchLatencyNs = 0L

    private val processLoad = ProcessLoadSampler()

    @Synchronized fun onReceived(size: Int) {
        val now = nanoTime()
        val gap = now - lastArrivalNs
        if (lastArrivalNs != 0L && gap < IDLE_GAP_NS) maxArrivalGapNs = maxOf(maxArrivalGapNs, gap)
        lastArrivalNs = now

        val touchLatency = if (label.isEmpty()) TouchLatencyProbe.onFrame(now) else -1L
        if (touchLatency >= 0) {
            touchSamples++
            touchLatencySumNs += touchLatency
            maxTouchLatencyNs = maxOf(maxTouchLatencyNs, touchLatency)
        }
        received++
        bytes += size
    }

    @Synchronized fun onRendered() { rendered++ }

    @Synchronized fun onRecovery() { recoveries++ }

    @Synchronized fun onBacklog() { backlogs++ }

    @Synchronized fun onSuperseded() { superseded++ }

    @Synchronized fun onDueGated() { dueGated++ }

    @Synchronized fun onPendingDepth(depth: Int) {
        if (depth > pendingDepthPeak) pendingDepthPeak = depth
    }

    @Synchronized fun onHold(holdNs: Long) {
        val holdMs = holdNs / 1_000_000L
        if (holdMs > maxHoldMs) maxHoldMs = holdMs
    }

    @Synchronized fun onDecodeLatency(durationNs: Long) {
        if (durationNs <= 0L) return
        decodeSamples++
        decodeSumNs += durationNs
        if (durationNs > maxDecodeNs) maxDecodeNs = durationNs
        if (decodeNanosCount < DECODE_SAMPLE_CAP) decodeNanos[decodeNanosCount++] = durationNs
    }

    @Synchronized fun onInputStalled() { inputStalled++ }

    @Synchronized fun onFlush() { flushes++ }

    @Synchronized fun lastArrivalNanos(): Long = lastArrivalNs

    @Synchronized fun logIfDue(): String? {
        val now = nanoTime()
        val elapsedNs = now - windowStartNs
        if (elapsedNs < WINDOW_NS) return null
        val seconds = elapsedNs / 1e9
        if (received == 0 && touchSamples == 0) { windowStartNs = now; return null }
        val touchAvgMs = if (touchSamples == 0) -1 else touchLatencySumNs / touchSamples / 1_000_000
        val rx = received / seconds
        val shown = rendered / seconds
        val maxGapMs = (maxArrivalGapNs / 1_000_000).toInt()
        val decodeAvgMs = if (decodeSamples == 0) -1L else decodeSumNs / decodeSamples / 1_000_000
        val decodeSorted = if (decodeNanosCount > 0) {
            decodeNanos.copyOf(decodeNanosCount).apply { sort() }
        } else null
        val decodeP50Ms = decodeSorted?.let { it[(it.size - 1) * 50 / 100] / 1_000_000L } ?: -1L
        val decodeP90Ms = decodeSorted?.let { it[(it.size - 1) * 90 / 100] / 1_000_000L } ?: -1L
        BandwidthMonitor.setVideoMetrics(rx.toFloat(), shown.toFloat(), maxGapMs, recoveries)

        val runtime = Runtime.getRuntime()
        val heapUsedMb = (runtime.totalMemory() - runtime.freeMemory()) / (1024 * 1024)
        val heapMaxMb = runtime.maxMemory() / (1024 * 1024)

        val phases = if (label.isEmpty()) TouchLatencyProbe.readAndResetPhases() else null
        val sentN = phases?.sentSamples ?: 0
        val slowN = phases?.slowCount ?: 0
        val qWaitMs = (phases?.queueWaitMaxNs ?: 0L) / 1_000_000
        val lockWaitMs = (phases?.lockWaitMaxNs ?: 0L) / 1_000_000
        val postLockMs = (phases?.postLockMaxNs ?: 0L) / 1_000_000
        val sockWriteMs = (phases?.socketWriteMaxNs ?: 0L) / 1_000_000
        val line = ("video stats$label rx=%.1ffps shown=%.1ffps maxGap=%dms kbps=%d recoveries=%d " +
            "backlog=%d stalled=%d flush=%d superseded=%d dueGated=%d " +
            "pendingDepthPeak=%d maxHoldMs=%d decodeAvg=%dms decodeMax=%dms decodeP50=%dms decodeP90=%dms " +
            "heap=%d/%dMB touch2frame avg=%dms max=%dms n=%d touchSendMax=%dms").format(
            rx, shown, maxGapMs,
            (bytes * 8 / 1000 / seconds).toLong(), recoveries,
            backlogs, inputStalled, flushes, superseded, dueGated,
            pendingDepthPeak, maxHoldMs, decodeAvgMs, maxDecodeNs / 1_000_000,
            decodeP50Ms, decodeP90Ms,
            heapUsedMb, heapMaxMb,
            touchAvgMs, maxTouchLatencyNs / 1_000_000, touchSamples, TouchLatencyProbe.maxSendNs / 1_000_000,
        ) + " " + (processLoad.sample(now) ?: "cpu=? threads=?") +
            " touchSentN=$sentN touchSlowN=$slowN touchQWaitMax=${qWaitMs}ms " +
            "touchLockWaitMax=${lockWaitMs}ms touchPostLockMax=${postLockMs}ms " +
            "touchSockWriteMax=${sockWriteMs}ms"
        TouchLatencyProbe.maxSendNs = 0
        Log.i(TAG, line)
        windowStartNs = now
        received = 0; rendered = 0; recoveries = 0; backlogs = 0; inputStalled = 0; flushes = 0
        superseded = 0; dueGated = 0
        pendingDepthPeak = 0; maxHoldMs = 0
        decodeSamples = 0; decodeSumNs = 0; maxDecodeNs = 0; decodeNanosCount = 0
        bytes = 0; maxArrivalGapNs = 0
        touchSamples = 0; touchLatencySumNs = 0; maxTouchLatencyNs = 0
        return line
    }

    private companion object {
        const val TAG = "DiPlay-VideoStats"
        const val WINDOW_NS = 5_000_000_000L
        const val IDLE_GAP_NS = 2_000_000_000L
        const val DECODE_SAMPLE_CAP = 512
    }
}
