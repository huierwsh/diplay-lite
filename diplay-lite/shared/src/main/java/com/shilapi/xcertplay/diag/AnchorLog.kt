package com.shilapi.xcertplay.diag

import java.util.concurrent.atomic.AtomicInteger

object AnchorLog {

    private const val DEDUPE_WINDOW_MS = 1_500L

    private const val LINK_READY_REUSE_MS = 120_000L

    private val sessionShortId: String = (System.currentTimeMillis() % 1_000_000L).toString()

    private val generation = AtomicInteger(0)

    fun sessionId(): String = sessionShortId

    private var pendingLinkReadyGen = 0
    private var pendingLinkReadyAtMs = 0L

    private var connectWaitingForLink = false
    private var connectBeginAtMs = 0L

    @Synchronized
    fun beginConnect(): String? {
        val now = System.currentTimeMillis()
        if (connectBeginAtMs != 0L && now - connectBeginAtMs < DEDUPE_WINDOW_MS) return null
        connectBeginAtMs = now
        val pendingGen = pendingLinkReadyGen
        val adoptPending = pendingGen > 0 && now - pendingLinkReadyAtMs <= LINK_READY_REUSE_MS
        if (adoptPending) {
            generation.set(pendingGen)
        } else if (generation.get() == 0) {
            generation.set(1)
        } else {
            generation.incrementAndGet()
        }
        pendingLinkReadyGen = 0
        pendingLinkReadyAtMs = 0

        connectWaitingForLink = !adoptPending
        return line("connect-begin")
    }

    @Synchronized
    fun linkReady(): String {
        val now = System.currentTimeMillis()
        if (connectWaitingForLink && connectBeginAtMs != 0L &&
            now - connectBeginAtMs <= LINK_READY_REUSE_MS
        ) {
            connectWaitingForLink = false
            pendingLinkReadyGen = 0
            pendingLinkReadyAtMs = 0
            return line("link-ready")
        }
        if (generation.get() == 0) generation.set(1) else generation.incrementAndGet()
        pendingLinkReadyGen = generation.get()
        pendingLinkReadyAtMs = now
        return line("link-ready")
    }

    @Synchronized
    fun firstFrame(): String = line("first-frame")

    @Synchronized
    fun onSessionEnded() {
        connectWaitingForLink = false
        connectBeginAtMs = 0L
    }

    @Synchronized
    fun mark(name: String): String = line(name)

    private fun line(name: String): String {
        if (generation.get() == 0) generation.set(1)
        return "ANCHOR $name session=$sessionShortId gen=${generation.get()}"
    }
}
