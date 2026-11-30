package com.shilapi.xcertplay.usbbt

import java.util.Locale

class BdAddr(val value: Long) {
    init {
        require(value in 0 until 0xFFFFFFFFFFFFL) { "BD_ADDR out of range" }
    }

    fun key(): String = String.format(Locale.US, "%012X", value)

    fun redacted(): String {
        val v = value xor (value ushr 24)
        val mixed = (v xor (v ushr 32)).toInt() and 0xffff
        return String.format(Locale.US, "bdaddr#%04x", mixed)
    }

    fun toLittleEndian(): ByteArray = ByteArray(6) { i -> ((value ushr (i * 8)) and 0xff).toByte() }

    override fun toString(): String =
        (5 downTo 0).joinToString(":") { i -> "%02x".format((value ushr (i * 8)) and 0xff) }

    override fun equals(other: Any?): Boolean = other is BdAddr && other.value == value

    override fun hashCode(): Int {
        val v = value
        return (v xor (v ushr 32)).toInt()
    }

    companion object {

        fun parseColon(text: String): BdAddr? {
            val parts = text.trim().split(":")
            if (parts.size != 6) return null
            var v = 0L
            for (part in parts) {
                if (part.length != 2) return null
                val n = part.toLongOrNull(16) ?: return null
                v = (v shl 8) or n
            }
            return BdAddr(v)
        }

        fun of(params: ByteArray, offset: Int): BdAddr {
            require(params.size >= offset + 6) { "BD_ADDR needs 6 bytes" }
            var v = 0L
            for (i in 5 downTo 0) {
                v = (v shl 8) or (params[offset + i].toLong() and 0xff)
            }
            return BdAddr(v)
        }
    }
}
