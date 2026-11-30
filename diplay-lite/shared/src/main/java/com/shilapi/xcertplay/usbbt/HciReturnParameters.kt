package com.shilapi.xcertplay.usbbt

internal object HciReturnParameters {
    const val EVENT_COMMAND_COMPLETE: Int = 0x0e

    data class CommandComplete(val opcode: Int, val status: Int, val returnParams: ByteArray)

    fun parseCommandComplete(packet: ByteArray): CommandComplete? {
        if (packet.size < 3 || (packet[0].toInt() and 0xff) != EVENT_COMMAND_COMPLETE) return null
        val paramLen = packet[1].toInt() and 0xff
        if (packet.size < 2 + paramLen || paramLen < 4) return null

        val opcode = (packet[3].toInt() and 0xff) or ((packet[4].toInt() and 0xff) shl 8)
        val status = packet[5].toInt() and 0xff
        val returnParams = packet.copyOfRange(6, 2 + paramLen)
        return CommandComplete(opcode, status, returnParams)
    }

    fun bdAddrOfReadBdAddr(returnParams: ByteArray): String? {
        if (returnParams.size < 7) return null
        if (returnParams[0].toInt() != 0) return null
        val bytes = returnParams
        return (5 downTo 0).joinToString(":") { i -> "%02x".format(bytes[1 + i].toInt() and 0xff) }
    }
}
