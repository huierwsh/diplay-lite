package com.shilapi.xcertplay.usbbt

internal class UsbBtIap2Link {
    private val gate = Object()

    private var current: RfcommDlc? = null

    private var waiting: RfcommDlc? = null

    fun isOpen(): Boolean = synchronized(gate) { current?.isOpen() == true }

    fun offer(dlc: RfcommDlc) {
        synchronized(gate) {
            val existing = current
            if (existing != null && existing.isOpen()) {
                dlc.close()
                return
            }
            waiting = dlc
            current = dlc
            gate.notifyAll()
        }
    }

    fun take(timeoutMillis: Long): RfcommDlc? {
        synchronized(gate) {
            val deadline = System.currentTimeMillis() + timeoutMillis
            while (true) {
                val candidate = waiting
                if (candidate != null && candidate.isOpen()) {
                    waiting = null
                    return candidate
                }
                val remain = deadline - System.currentTimeMillis()
                if (remain <= 0) {
                    return null
                }
                gate.wait(remain)
            }
        }
    }

    fun reset() {
        synchronized(gate) {
            waiting = null
            current?.close()
            current = null
            gate.notifyAll()
        }
    }
}
