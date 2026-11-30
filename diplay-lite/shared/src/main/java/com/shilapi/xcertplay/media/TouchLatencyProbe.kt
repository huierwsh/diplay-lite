package com.shilapi.xcertplay.media

internal data class TouchPhaseSnapshot(
    val queueWaitMaxNs: Long,
    val lockWaitMaxNs: Long,
    val postLockMaxNs: Long,
    val socketWriteMaxNs: Long,
    val sentSamples: Int,
    val slowCount: Int,
)

internal object TouchLatencyProbe {

    internal const val SLOW_SEND_THRESHOLD_NS = 50_000_000L

    @Volatile private var pendingTouchNs = 0L
    @Volatile var maxSendNs = 0L

    private val phaseLock = Any()
    private var maxQueueWaitNs = 0L
    private var maxLockWaitNs = 0L
    private var maxPostLockNs = 0L
    private var maxSocketWriteNs = 0L
    private var sentSamples = 0
    private var slowCount = 0

    fun onTouchSent(sentAtNs: Long, sendDurationNs: Long) {
        if (pendingTouchNs == 0L) pendingTouchNs = sentAtNs
        if (sendDurationNs > maxSendNs) maxSendNs = sendDurationNs
    }

    fun onSendPhases(
        queueWaitNs: Long,
        lockWaitNs: Long,
        postLockNs: Long,
        socketWriteNs: Long,
        totalNs: Long,
    ) {
        synchronized(phaseLock) {
            sentSamples++
            if (totalNs >= SLOW_SEND_THRESHOLD_NS) slowCount++
            if (queueWaitNs > maxQueueWaitNs) maxQueueWaitNs = queueWaitNs
            if (lockWaitNs > maxLockWaitNs) maxLockWaitNs = lockWaitNs
            if (postLockNs > maxPostLockNs) maxPostLockNs = postLockNs
            if (socketWriteNs > maxSocketWriteNs) maxSocketWriteNs = socketWriteNs
        }
    }

    fun readAndResetPhases(): TouchPhaseSnapshot = synchronized(phaseLock) {
        val snapshot = TouchPhaseSnapshot(
            queueWaitMaxNs = maxQueueWaitNs,
            lockWaitMaxNs = maxLockWaitNs,
            postLockMaxNs = maxPostLockNs,
            socketWriteMaxNs = maxSocketWriteNs,
            sentSamples = sentSamples,
            slowCount = slowCount,
        )
        maxQueueWaitNs = 0L
        maxLockWaitNs = 0L
        maxPostLockNs = 0L
        maxSocketWriteNs = 0L
        sentSamples = 0
        slowCount = 0
        snapshot
    }

    fun onFrame(nowNs: Long): Long {
        val touch = pendingTouchNs
        if (touch == 0L) return -1
        pendingTouchNs = 0L
        return nowNs - touch
    }
}
