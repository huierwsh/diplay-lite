package com.shilapi.xcertplay.usbbt

object UsbBinderGate {

    const val SLOW_CALL_MILLIS = 3_000L

    @Volatile
    var suspect: Boolean = false
        private set

    @Volatile
    var reason: String = ""
        private set

    fun noteCall(source: String, elapsedMillis: Long): Boolean {
        if (suspect) return false
        if (elapsedMillis < SLOW_CALL_MILLIS) return false
        synchronized(this) {
            if (suspect) return false
            suspect = true
            reason = "$source ${elapsedMillis}ms"
            return true
        }
    }

    fun describe(): String =
        if (suspect) "D 态疑似（$reason），已禁止后续 open" else "USB binder 调用正常"
}
