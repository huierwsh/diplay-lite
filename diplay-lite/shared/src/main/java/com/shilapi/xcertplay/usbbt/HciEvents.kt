package com.shilapi.xcertplay.usbbt

internal sealed class HciEvent {

    abstract val code: Int

    data class ConnectionComplete(
        val status: Int,
        val handle: Int,
        val addr: BdAddr,
        val linkType: Int,
        val encryptionEnabled: Boolean,
    ) : HciEvent() {
        override val code get() = 0x03
    }

    data class ConnectionRequest(
        val addr: BdAddr,
        val classOfDevice: Int,
        val linkType: Int,
    ) : HciEvent() {
        override val code get() = 0x04
    }

    data class DisconnectionComplete(
        val status: Int,
        val handle: Int,
        val reason: Int,
    ) : HciEvent() {
        override val code get() = 0x05
    }

    data class AuthenticationComplete(
        val status: Int,
        val handle: Int,
    ) : HciEvent() {
        override val code get() = 0x06
    }

    data class RemoteNameRequestComplete(
        val status: Int,
        val addr: BdAddr,
        val name: String,
    ) : HciEvent() {
        override val code get() = 0x07
    }

    data class EncryptionChange(
        val status: Int,
        val handle: Int,
        val enabled: Boolean,
    ) : HciEvent() {
        override val code get() = 0x08
    }

    data class CommandComplete(
        val opcode: Int,
        val numPackets: Int,
        val returnParams: ByteArray,
    ) : HciEvent() {
        override val code get() = 0x0e
    }

    data class CommandStatus(
        val status: Int,
        val numPackets: Int,
        val opcode: Int,
    ) : HciEvent() {
        override val code get() = 0x0f
    }

    data class HardwareError(val errorCode: Int) : HciEvent() {
        override val code get() = 0x10
    }

    data class PinCodeRequest(val addr: BdAddr) : HciEvent() {
        override val code get() = 0x16
    }

    data class LinkKeyRequest(val addr: BdAddr) : HciEvent() {
        override val code get() = 0x17
    }

    data class LinkKeyNotification(
        val addr: BdAddr,
        val key: ByteArray,
        val keyType: Int,
    ) : HciEvent() {
        override val code get() = 0x18
    }

    data class IoCapabilityRequest(val addr: BdAddr) : HciEvent() {
        override val code get() = 0x31
    }

    data class IoCapabilityResponse(
        val addr: BdAddr,
        val ioCapability: Int,
        val oobDataPresent: Boolean,
        val authRequirements: Int,
    ) : HciEvent() {
        override val code get() = 0x32
    }

    data class UserConfirmationRequest(
        val addr: BdAddr,
        val passkey: Int,
    ) : HciEvent() {
        override val code get() = 0x33
    }

    data class UserPasskeyRequest(val addr: BdAddr) : HciEvent() {
        override val code get() = 0x34
    }

    data class UserPasskeyNotification(
        val addr: BdAddr,
        val passkey: Int,
    ) : HciEvent() {
        override val code get() = 0x39
    }

    data class SimplePairingComplete(
        val status: Int,
        val addr: BdAddr,
    ) : HciEvent() {
        override val code get() = 0x36
    }

    data class InquiryComplete(val status: Int) : HciEvent() {
        override val code get() = 0x01
    }

    class InquiryDevice(
        val addr: BdAddr,
        val classOfDevice: Int,
        val rssi: Int?,
        val eir: ByteArray?,
    )

    data class InquiryResult(
        val eventCode: Int,
        val devices: List<InquiryDevice>,
    ) : HciEvent() {
        override val code get() = eventCode
    }

    data class NumberOfCompletedPackets(val params: ByteArray) : HciEvent() {
        override val code get() = 0x13
    }

    data class Other(
        override val code: Int,
        val params: ByteArray,
    ) : HciEvent()
}

internal object HciEvents {

    fun parse(packet: ByteArray): HciEvent? {
        if (packet.size < 2) return null
        val code = packet[0].toInt() and 0xff
        val paramLen = packet[1].toInt() and 0xff
        if (packet.size < 2 + paramLen) return null
        val p = packet.copyOfRange(2, 2 + paramLen)
        return when (code) {
            0x01 -> if (p.isNotEmpty()) HciEvent.InquiryComplete(p[0].toInt() and 0xff) else null

            0x02 -> parseInquiryResult(p, eventCode = 0x02, recordLen = 14, codAt = 9, rssiAt = -1, eirAt = -1)

            0x22 -> parseInquiryResult(p, eventCode = 0x22, recordLen = 14, codAt = 8, rssiAt = 13, eirAt = -1)

            0x2F -> parseInquiryResult(p, eventCode = 0x2f, recordLen = 254, codAt = 8, rssiAt = 13, eirAt = 14)
            0x03 ->
                if (p.size >= 11) {
                    HciEvent.ConnectionComplete(
                        p[0].toInt() and 0xff,
                        le16(p, 1) and 0xfff,
                        BdAddr.of(p, 3),
                        p[9].toInt() and 0xff,
                        (p[10].toInt() and 0xff) != 0,
                    )
                } else {
                    null
                }
            0x04 ->
                if (p.size >= 10) {
                    HciEvent.ConnectionRequest(
                        BdAddr.of(p, 0),
                        le16(p, 6) or ((p[8].toInt() and 0xff) shl 16),
                        p[9].toInt() and 0xff,
                    )
                } else {
                    null
                }
            0x05 ->
                if (p.size >= 4) {
                    HciEvent.DisconnectionComplete(
                        p[0].toInt() and 0xff,
                        le16(p, 1) and 0xfff,
                        p[3].toInt() and 0xff,
                    )
                } else {
                    null
                }
            0x06 ->
                if (p.size >= 3) {
                    HciEvent.AuthenticationComplete(p[0].toInt() and 0xff, le16(p, 1) and 0xfff)
                } else {
                    null
                }
            0x07 ->
                if (p.size >= 7) {
                    var end = 7
                    while (end < p.size && p[end].toInt() != 0) end++
                    HciEvent.RemoteNameRequestComplete(
                        p[0].toInt() and 0xff,
                        BdAddr.of(p, 1),
                        String(p, 7, end - 7, Charsets.UTF_8),
                    )
                } else {
                    null
                }
            0x08 ->
                if (p.size >= 4) {
                    HciEvent.EncryptionChange(
                        p[0].toInt() and 0xff,
                        le16(p, 1) and 0xfff,
                        (p[3].toInt() and 0xff) != 0,
                    )
                } else {
                    null
                }
            0x0e ->
                if (p.size >= 3) {
                    HciEvent.CommandComplete(
                        le16(p, 1),
                        p[0].toInt() and 0xff,
                        p.copyOfRange(3, p.size),
                    )
                } else {
                    null
                }
            0x0f ->
                if (p.size >= 4) {
                    HciEvent.CommandStatus(
                        p[0].toInt() and 0xff,
                        p[1].toInt() and 0xff,
                        le16(p, 2),
                    )
                } else {
                    null
                }
            0x10 -> if (p.isNotEmpty()) HciEvent.HardwareError(p[0].toInt() and 0xff) else null
            0x13 -> HciEvent.NumberOfCompletedPackets(p)
            0x16 -> if (p.size >= 6) HciEvent.PinCodeRequest(BdAddr.of(p, 0)) else null
            0x17 -> if (p.size >= 6) HciEvent.LinkKeyRequest(BdAddr.of(p, 0)) else null
            0x18 ->
                if (p.size >= 23) {
                    HciEvent.LinkKeyNotification(
                        BdAddr.of(p, 0),
                        p.copyOfRange(6, 22),
                        p[22].toInt() and 0xff,
                    )
                } else {
                    null
                }
            0x31 -> if (p.size >= 6) HciEvent.IoCapabilityRequest(BdAddr.of(p, 0)) else null
            0x32 ->
                if (p.size >= 9) {
                    HciEvent.IoCapabilityResponse(
                        BdAddr.of(p, 0),
                        p[6].toInt() and 0xff,
                        (p[7].toInt() and 0xff) != 0,
                        p[8].toInt() and 0xff,
                    )
                } else {
                    null
                }
            0x33 ->
                if (p.size >= 10) {
                    HciEvent.UserConfirmationRequest(
                        BdAddr.of(p, 0),
                        le16(p, 6) or (le16(p, 8) shl 16),
                    )
                } else {
                    null
                }
            0x34 -> if (p.size >= 6) HciEvent.UserPasskeyRequest(BdAddr.of(p, 0)) else null
            0x36 ->
                if (p.size >= 7) {
                    HciEvent.SimplePairingComplete(p[0].toInt() and 0xff, BdAddr.of(p, 1))
                } else {
                    null
                }
            0x39 ->
                if (p.size >= 10) {
                    HciEvent.UserPasskeyNotification(
                        BdAddr.of(p, 0),
                        le16(p, 6) or (le16(p, 8) shl 16),
                    )
                } else {
                    null
                }
            else -> HciEvent.Other(code, p)
        }
    }

    private fun le16(b: ByteArray, off: Int): Int =
        (b[off].toInt() and 0xff) or ((b[off + 1].toInt() and 0xff) shl 8)

    private fun parseInquiryResult(
        p: ByteArray,
        eventCode: Int,
        recordLen: Int,
        codAt: Int,
        rssiAt: Int,
        eirAt: Int,
    ): HciEvent.InquiryResult? {
        if (p.isEmpty()) return null
        val num = p[0].toInt() and 0xff
        if (num == 0) return HciEvent.InquiryResult(eventCode, emptyList())
        if (p.size < 1 + num * recordLen) return null
        val devices = ArrayList<HciEvent.InquiryDevice>(num)
        for (i in 0 until num) {
            val off = 1 + i * recordLen
            val cod = (p[off + codAt].toInt() and 0xff) or
                ((p[off + codAt + 1].toInt() and 0xff) shl 8) or
                ((p[off + codAt + 2].toInt() and 0xff) shl 16)
            devices.add(
                HciEvent.InquiryDevice(
                    addr = BdAddr.of(p, off),
                    classOfDevice = cod,
                    rssi = if (rssiAt >= 0) p[off + rssiAt].toInt() else null,
                    eir = if (eirAt >= 0) p.copyOfRange(off + eirAt, off + eirAt + 240) else null,
                ),
            )
        }
        return HciEvent.InquiryResult(eventCode, devices)
    }
}
