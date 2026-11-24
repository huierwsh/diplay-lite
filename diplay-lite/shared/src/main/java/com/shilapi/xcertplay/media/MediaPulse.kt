package com.shilapi.xcertplay.media

import android.os.SystemClock

/**
 * vc330L4：CarPlay 媒体流（`type=102` / `audioType=media`）收包心跳。
 *
 * 只做一件事：记下「最近一次媒体音频包到达」的时刻，让 app 层判断「手机是不是在放音乐」。
 *
 * 为什么需要它：车机在 A2DP 里是**接收端**，Android 4.2 框架没有 A2DP sink 角色，
 * `PLAYING_STATE_CHANGED` 永远不会发（2026-11-23 日志实证：音乐连放 16 分钟、该广播 0 条），
 * 所以「音乐有无」只能从 CarPlay 会话内部这条流上取信号——包在流就在放。
 */
object MediaPulse {

    @Volatile
    private var lastNanos = 0L

    @Volatile
    private var seen = false

    /** vc332L4：媒体流被 TEARDOWN（`onAudioStopped`）的显式「停」信号（毫秒时刻，0=无）。 */
    @Volatile
    private var closedAtMs = 0L

    /** 媒体流收到一个包（由 AndroidMediaSink 在 audioType=media 的 RTP 入队时调用）。 */
    fun onMediaPacket() {
        lastNanos = SystemClock.elapsedRealtimeNanos()
        seen = true
        closedAtMs = 0L
    }

    /**
     * vc332L4：媒体流被 TEARDOWN —— 这是 iPhone 亲口说的「这段没了」，比等静默超时快得多。
     * 只做「加速判停」，不直接下结论：app 层仍会留一小段缓冲并复核是否又开始了。
     */
    fun onStreamClosed() {
        if (seen) closedAtMs = SystemClock.elapsedRealtime()
    }

    /** 距离媒体流被 TEARDOWN 过了多少毫秒；没有该信号返回 [Long.MAX_VALUE]。 */
    fun closedMs(): Long {
        val at = closedAtMs
        return if (at == 0L) Long.MAX_VALUE else SystemClock.elapsedRealtime() - at
    }

    /** 距上一次媒体包过了多少毫秒；从未收到过返回 [Long.MAX_VALUE]。 */
    fun silenceMs(): Long {
        if (!seen) return Long.MAX_VALUE
        return (SystemClock.elapsedRealtimeNanos() - lastNanos) / 1_000_000L
    }

    /** 会话结束时清零点位，避免上一会话的陈旧时刻把下一次连接判成「一直在放」。 */
    fun reset() {
        lastNanos = 0L
        seen = false
        closedAtMs = 0L
    }
}
