package com.shilapi.xcertplay.usbbt

internal object RfcommFrames {
    const val TYPE_SABM = 0x2f
    const val TYPE_UA = 0x63
    const val TYPE_DM = 0x0f
    const val TYPE_DISC = 0x43
    const val TYPE_UIH = 0xef

    class Frame(
        val dlci: Int,
        val type: Int,
        val credits: Int?,
        val cr: Boolean,
        val pf: Boolean,
        val info: ByteArray,
    )

    class Mcc(val type: Int, val command: Boolean, val value: ByteArray)

    class Pn(
        val dlci: Int,
        val convergence: Int,
        val priority: Int,
        val frameSize: Int,
        val credits: Int,
    )

    private val CRC_TABLE = IntArray(256).also { table ->
        for (i in 0 until 256) {
            var v = i
            repeat(8) {
                val odd = v and 1
                v = v ushr 1
                if (odd != 0) v = v xor 224
            }
            table[i] = v
        }
    }

    fun fcs(len: Int, data: ByteArray): Int {
        var crc = 0xff
        for (i in 0 until len) {
            crc = CRC_TABLE[crc xor (data[i].toInt() and 0xff)]
        }
        return 0xff - crc
    }

    fun build(dlci: Int, type: Int, credits: Int?, cr: Boolean, pf: Boolean, info: ByteArray): ByteArray {
        require(dlci in 0 until 64) { "DLCI" }
        require(info.size <= 32767) { "RFCOMM information field too long" }
        if (credits != null && (type != TYPE_UIH || credits !in 0..255)) {
            throw IllegalArgumentException("credits only on UIH")
        }
        val head = ArrayList<Byte>(3)
        head.add(((dlci shl 2) or (if (cr) 2 else 0) or 1).toByte())
        head.add((((if (pf || credits != null) 16 else 0) or type).toByte()))
        if (info.size <= 127) {
            head.add(((info.size shl 1) or 1).toByte())
        } else {
            head.add(((info.size and 127) shl 1).toByte())
            head.add((info.size ushr 7).toByte())
        }
        val header = head.toByteArray()
        val fcs = fcs(if (type != TYPE_UIH) header.size else 2, header)
        return header + (credits?.toByte()?.let { byteArrayOf(it) } ?: ByteArray(0)) + info + byteArrayOf(fcs.toByte())
    }

    fun mcc(type: Int, command: Boolean, value: ByteArray): ByteArray {
        require(value.size <= 127) { "MCC value too long" }
        return byteArrayOf(
            ((type shl 2) or (if (command) 2 else 0) or 1).toByte(),
            ((value.size shl 1) or 1).toByte(),
        ) + value
    }
}
