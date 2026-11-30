package com.shilapi.xcertplay.usbbt

object UsbBtResetCounter {
    @Volatile
    var portResets: Int = 0
        private set

    fun note(source: String): Int = synchronized(this) {
        portResets += 1
        portResets
    }
}
