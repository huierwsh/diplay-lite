package com.shilapi.xcertplay.usbbt

internal class L2capReassembler {
    private val partial = HashMap<Int, ByteArray>()

    fun accept(packet: UsbBtDriver.AclPacket): ByteArray? {
        var data = packet.data
        val handle = packet.handle
        if (packet.pbFlag == 1) {
            val head = partial[handle] ?: return null
            data = head + data
        }
        if (data.size < 4) {
            partial[handle] = data
            return null
        }
        val total = ((data[0].toInt() and 0xff) or ((data[1].toInt() and 0xff) shl 8)) + 4
        if (total > 65539) {
            partial.remove(handle)
            return null
        }
        if (data.size < total) {
            partial[handle] = data
            return null
        }
        partial.remove(handle)
        return data.copyOf(total)
    }
}
