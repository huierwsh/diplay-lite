package com.shilapi.xcertplay.usbbt

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.UUID

internal class UsbBtIdentity(
    val name: String,
    val classOfDevice: Int,
    val iap2RfcommChannel: Int,
    val ioCapability: Int,
) {
    companion object {
        val IAP2_ACCESSORY_UUID: UUID = UUID.fromString("00000000-deca-fade-deca-deafdecacaff")
        val IAP2_IPHONE_UUID: UUID = UUID.fromString("00000000-deca-fade-deca-deafdecacafe")
        val CARPLAY_UUID: UUID = UUID.fromString("ec884348-cd41-40a2-9727-575d50bf1fd3")

        private val EVENT_CODES_ENABLED = listOf(
            1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12,
            16, 18, 20, 21, 22, 23, 24, 26, 27, 28,
            34, 35, 47, 48, 49, 50, 51, 52, 53, 54, 56, 59, 61,
        )

        fun eventMask(): ByteArray {
            val mask = ByteArray(8)
            for (code in EVENT_CODES_ENABLED) {
                val bit = code - 1
                mask[bit / 8] = (mask[bit / 8].toInt() or (1 shl (bit % 8))).toByte()
            }
            return mask
        }

        fun uuidBigEndian(uuid: UUID): ByteArray =
            ByteBuffer.allocate(16).putLong(uuid.mostSignificantBits).putLong(uuid.leastSignificantBits).array()
    }

    private fun eirField(out: ByteArrayOutputStream, type: Int, data: ByteArray) {
        out.write(data.size + 1)
        out.write(type)
        out.write(data)
    }

    fun extendedInquiryResponse(txPower: Int?): ByteArray {
        val body = ByteArrayOutputStream()
        val accessory = uuidBigEndian(IAP2_ACCESSORY_UUID)
        eirField(body, 6, accessory + accessory.reversedArray())
        eirField(body, 7, uuidBigEndian(CARPLAY_UUID).reversedArray())
        if (txPower != null) {
            eirField(body, 10, byteArrayOf(txPower.toByte()))
        }
        val names = ByteArrayOutputStream()
        val room = 238 - body.size()
        val bytes = name.toByteArray(Charsets.UTF_8)
        if (bytes.size <= room) {
            eirField(names, 9, bytes)
        } else {
            eirField(names, 8, HciCommands.utf8Prefix(room, name))
        }
        names.write(body.toByteArray())
        return names.toByteArray()
    }
}
