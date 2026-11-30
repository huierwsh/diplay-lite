package com.shilapi.xcertplay.usbbt

import com.shilapi.xcertplay.transport.BlockingDuplexByteStream
import java.io.IOException

internal class UsbBtRfcommStream(
    private val dlc: RfcommDlc,
    private val host: UsbBtHost,
) : BlockingDuplexByteStream {
    @Volatile
    private var closed = false

    override fun send(data: ByteArray) {
        if (closed) throw IOException("usbbt stream is closed")
        dlc.send(data)
    }

    override fun recv(maxBytes: Int, timeoutMillis: Long): ByteArray? {
        if (closed) return ByteArray(0)
        return dlc.recv(maxBytes, timeoutMillis)
    }

    override fun close() {
        if (closed) return
        closed = true
        try {
            dlc.close()
        } finally {
            host.stop()
        }
    }
}
