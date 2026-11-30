package com.shilapi.xcertplay.usbbt

internal object HciCommands {

    const val CREATE_CONNECTION: Int = 0x0405
    const val CREATE_CONNECTION_CANCEL: Int = 0x0408
    const val INQUIRY: Int = 0x0401
    const val INQUIRY_CANCEL: Int = 0x0402
    const val DISCONNECT: Int = 0x0406
    const val ACCEPT_CONNECTION_REQUEST: Int = 0x0409
    const val REJECT_CONNECTION_REQUEST: Int = 0x040a
    const val LINK_KEY_REQUEST_REPLY: Int = 0x040b
    const val LINK_KEY_REQUEST_NEGATIVE_REPLY: Int = 0x040c
    const val PIN_CODE_REQUEST_NEGATIVE_REPLY: Int = 0x040e
    const val AUTHENTICATION_REQUESTED: Int = 0x0411
    const val SET_CONNECTION_ENCRYPTION: Int = 0x0413
    const val REMOTE_NAME_REQUEST: Int = 0x0419
    const val IO_CAPABILITY_REQUEST_REPLY: Int = 0x042b
    const val USER_CONFIRMATION_REQUEST_REPLY: Int = 0x042c
    const val USER_CONFIRMATION_REQUEST_NEGATIVE_REPLY: Int = 0x042d
    const val USER_PASSKEY_REQUEST_NEGATIVE_REPLY: Int = 0x042f
    const val WRITE_DEFAULT_LINK_POLICY_SETTINGS: Int = 0x080f
    const val SET_EVENT_MASK: Int = 0x0c01
    const val RESET: Int = 0x0c03
    const val WRITE_LOCAL_NAME: Int = 0x0c13
    const val WRITE_SCAN_ENABLE: Int = 0x0c1a
    const val WRITE_CLASS_OF_DEVICE: Int = 0x0c24
    const val WRITE_INQUIRY_SCAN_TYPE: Int = 0x0c43
    const val WRITE_INQUIRY_MODE: Int = 0x0c45
    const val WRITE_PAGE_SCAN_TYPE: Int = 0x0c47
    const val WRITE_EXTENDED_INQUIRY_RESPONSE: Int = 0x0c52
    const val WRITE_SIMPLE_PAIRING_MODE: Int = 0x0c56
    const val READ_INQUIRY_RESPONSE_TX_POWER: Int = 0x0c58
    const val READ_LOCAL_VERSION_INFORMATION: Int = 0x1001
    const val READ_LOCAL_SUPPORTED_FEATURES: Int = 0x1003
    const val READ_BUFFER_SIZE: Int = 0x1005
    const val READ_BD_ADDR: Int = 0x1009

    const val DOWNLOAD_REALTEK_FIRMWARE: Int = 0xfc20
    const val DOWNLOAD_BROADCOM_MINIDRIVER: Int = 0xfc2e

    fun opcode(ogf: Int, ocf: Int): Int = (ogf shl 10) or ocf

    fun command(opcode: Int, params: ByteArray = ByteArray(0)): ByteArray {
        require(opcode in 0 until 0x10000) { "opcode out of range: $opcode" }
        require(params.size <= 255) { "HCI command parameters are at most 255 bytes" }
        val packet = ByteArray(3 + params.size)
        packet[0] = (opcode and 0xff).toByte()
        packet[1] = (opcode ushr 8).toByte()
        packet[2] = params.size.toByte()
        params.copyInto(packet, 3)
        return packet
    }

    fun le16(value: Int): ByteArray =
        byteArrayOf((value and 0xff).toByte(), ((value ushr 8) and 0xff).toByte())

    fun utf8Prefix(limit: Int, text: String): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        var i = 0
        while (i < text.length) {
            val codePoint = text.codePointAt(i)
            val bytes = String(Character.toChars(codePoint)).toByteArray(Charsets.UTF_8)
            if (out.size() + bytes.size > limit) break
            out.write(bytes)
            i += Character.charCount(codePoint)
        }
        return out.toByteArray()
    }
}
