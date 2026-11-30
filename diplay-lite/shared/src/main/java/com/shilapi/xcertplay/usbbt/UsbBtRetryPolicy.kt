package com.shilapi.xcertplay.usbbt

object UsbBtRetryPolicy {

    const val MAX_ATTEMPTS = 5

    const val MIN_DELAY_MILLIS = 1_000L
    const val MAX_DELAY_MILLIS = 8_000L

    fun delayAfterFailure(attempt: Int): Long {
        if (attempt <= 0) return 0L
        val shift = minOf(attempt - 1, 3)
        return (MIN_DELAY_MILLIS shl shift).coerceAtMost(MAX_DELAY_MILLIS)
    }
}
