package com.shilapi.xcertplay.usbbt

import android.util.Log
import java.io.ByteArrayOutputStream
import java.util.UUID

internal class SdpServer(
    private val rfcommChannel: Int,
    serviceName: String = "Wireless iAPv2",
    private val log: (String) -> Unit = {},
) : L2capService {

    private val attributes: List<Pair<Int, DataElement>> = listOf(
        0x0000 to DataElement.UInt(4, HANDLE.toLong()),
        0x0001 to DataElement.Sequence(
            DataElement.Uuid(UsbBtIdentity.IAP2_ACCESSORY_UUID, 16),
        ),

        0x0004 to DataElement.Sequence(
            DataElement.Sequence(
                DataElement.uuidOfShort(UUID_L2CAP, 2),
                DataElement.UInt(2, PSM_RFCOMM.toLong()),
            ),
            DataElement.Sequence(
                DataElement.uuidOfShort(UUID_RFCOMM, 2),
                DataElement.UInt(1, rfcommChannel.toLong()),
            ),
        ),
        0x0005 to DataElement.Sequence(DataElement.uuidOfShort(UUID_PUBLIC_BROWSE_ROOT, 2)),
        0x0009 to DataElement.Sequence(
            DataElement.Sequence(
                DataElement.uuidOfShort(UUID_SERIAL_PORT, 2),
                DataElement.UInt(2, 0x0100L),
            ),
        ),
        0x0100 to DataElement.Text(serviceName.toByteArray(Charsets.UTF_8)),
    )

    private val serviceUuids: Set<UUID> = attributes
        .filter { it.first != 0x0000 && it.first != 0x0100 }
        .flatMap { DataElement.uuidsOf(it.second) }
        .toSet()

    override fun open(channel: L2capLayer.Channel): L2capChannelHandler {
        log("sdp: server channel open（应答 iPhone 的 SDP 查询，rfcomm=$rfcommChannel）")
        return object : L2capChannelHandler {
            override fun onClosed(channel: L2capLayer.Channel) {
                log("sdp: server channel closed")
            }

            override fun onData(channel: L2capLayer.Channel, data: ByteArray) {
                if (data.size < 5) return
                val pduId = data[0].toInt() and 0xff
                val tid = be16(data, 1)
                val paramLen = be16(data, 3)
                if (data.size < 5 + paramLen) {
                    log("sdp: server 忽略不完整 PDU（len=${data.size}，期望 ${5 + paramLen}）")
                    return
                }
                val params = data.copyOfRange(5, 5 + paramLen)
                log("sdp: server pdu=0x%02x tid=%d len=%d req=%s".format(pduId, tid, paramLen, data.toHex()))
                when (pduId) {
                    PDU_SERVICE_SEARCH_REQUEST -> onServiceSearch(channel, tid, params)
                    PDU_SERVICE_ATTRIBUTE_REQUEST -> onServiceAttribute(channel, tid, params)
                    PDU_SERVICE_SEARCH_ATTRIBUTE_REQUEST -> onServiceSearchAttribute(channel, tid, params)

                    else -> errorResponse(channel, tid, 0x0003)
                }
            }
        }
    }

    private fun onServiceSearch(channel: L2capLayer.Channel, tid: Int, params: ByteArray) {
        val decoded = runCatching { DataElement.decode(params, 0) }.getOrElse {
            errorResponse(channel, tid, 0x0003)
            return
        }
        val (pattern, next) = decoded
        val maxCount = if (params.size >= next + 2) be16(params, next) else 0xffff
        val matched = if (matches(pattern)) listOf(HANDLE) else emptyList()
        val total = matched.size
        val current = if (maxCount in 1 until total) maxCount else total
        val out = ByteArrayOutputStream()
        writeBe16(out, total)
        writeBe16(out, current)
        matched.take(current).forEach { writeBe32(out, it) }
        out.write(0)
        send(channel, tid, PDU_SERVICE_SEARCH_RESPONSE, out.toByteArray())
    }

    private fun onServiceAttribute(channel: L2capLayer.Channel, tid: Int, params: ByteArray) {
        if (params.size < 6) {
            errorResponse(channel, tid, 0x0003)
            return
        }
        val handle = be32(params, 0)
        val ids = runCatching { DataElement.decode(params, 6) }.getOrElse {
            errorResponse(channel, tid, 0x0003)
            return
        }
        if (handle != HANDLE) {
            errorResponse(channel, tid, 0x0002)
            return
        }
        val list = attributeList(parseRanges(ids.first))
        val out = ByteArrayOutputStream()
        writeBe16(out, list.size)
        out.write(list)
        out.write(0)
        send(channel, tid, PDU_SERVICE_ATTRIBUTE_RESPONSE, out.toByteArray())
    }

    private fun onServiceSearchAttribute(channel: L2capLayer.Channel, tid: Int, params: ByteArray) {
        val pattern = runCatching { DataElement.decode(params, 0) }.getOrElse {
            errorResponse(channel, tid, 0x0003)
            return
        }
        val (patternElement, afterPattern) = pattern
        val idsOffset = afterPattern + 2
        if (params.size <= idsOffset) {
            errorResponse(channel, tid, 0x0003)
            return
        }
        val ids = runCatching { DataElement.decode(params, idsOffset) }.getOrElse {
            errorResponse(channel, tid, 0x0003)
            return
        }
        if (!matches(patternElement)) {

            val empty = ByteArrayOutputStream()
            writeBe16(empty, 0)
            empty.write(0)
            send(channel, tid, PDU_SERVICE_SEARCH_ATTRIBUTE_RESPONSE, empty.toByteArray())
            return
        }
        val list = attributeList(parseRanges(ids.first))
        val out = ByteArrayOutputStream()
        writeBe16(out, list.size)
        out.write(list)
        out.write(0)
        send(channel, tid, PDU_SERVICE_SEARCH_ATTRIBUTE_RESPONSE, out.toByteArray())
    }

    private fun matches(pattern: DataElement): Boolean {
        val wanted = DataElement.uuidsOf(pattern)
        return wanted.any { it in serviceUuids }
    }

    private fun parseRanges(element: DataElement): List<IntRange> {
        val items = when (element) {
            is DataElement.Sequence -> element.items
            else -> listOf(element)
        }
        return items.mapNotNull { item ->
            if (item !is DataElement.UInt) return@mapNotNull null
            when (item.bytes) {
                2 -> {
                    val id = item.value.toInt()
                    id..id
                }
                else -> {
                    val start = ((item.value ushr 16) and 0xffff).toInt()
                    val end = (item.value and 0xffff).toInt()
                    start..end
                }
            }
        }
    }

    private fun attributeList(ranges: List<IntRange>): ByteArray {
        val items = ArrayList<DataElement>()
        for ((id, value) in attributes) {
            if (ranges.isEmpty() || ranges.any { id in it }) {
                items.add(DataElement.UInt(2, id.toLong()))
                items.add(value)
            }
        }
        return DataElement.Sequence(items).encode()
    }

    private fun errorResponse(channel: L2capLayer.Channel, tid: Int, code: Int) {
        val params = be16(code)
        log("sdp: server ErrorResponse tid=$tid code=0x%04x".format(code))
        send(channel, tid, PDU_ERROR_RESPONSE, params)
    }

    private fun send(channel: L2capLayer.Channel, tid: Int, pduId: Int, params: ByteArray) {
        val body = byteArrayOf(pduId.toByte()) + be16(tid) + be16(params.size) + params
        log("sdp: server rsp pdu=0x%02x tid=%d size=${body.size} rsp=${body.toHex()}")
        try {
            channel.write(body)
        } catch (t: Throwable) {
            log("sdp: server 回包失败 ${t.message}")
        }
    }

    companion object {
        private const val PDU_ERROR_RESPONSE = 1
        private const val PDU_SERVICE_SEARCH_REQUEST = 2
        private const val PDU_SERVICE_SEARCH_RESPONSE = 3
        private const val PDU_SERVICE_ATTRIBUTE_REQUEST = 4
        private const val PDU_SERVICE_ATTRIBUTE_RESPONSE = 5
        private const val PDU_SERVICE_SEARCH_ATTRIBUTE_REQUEST = 6
        private const val PDU_SERVICE_SEARCH_ATTRIBUTE_RESPONSE = 7

        private const val HANDLE = 0x00010000

        private const val PSM_RFCOMM = 3

        private const val UUID_L2CAP = 0x0100L
        private const val UUID_RFCOMM = 0x0003L
        private const val UUID_PUBLIC_BROWSE_ROOT = 0x1002L
        private const val UUID_SERIAL_PORT = 0x1101L

        private fun be16(bytes: ByteArray, offset: Int): Int {
            if (offset + 2 > bytes.size) return 0
            return ((bytes[offset].toInt() and 0xff) shl 8) or (bytes[offset + 1].toInt() and 0xff)
        }

        private fun be32(bytes: ByteArray, offset: Int): Int {
            if (offset + 4 > bytes.size) return 0
            var v = 0
            for (i in 0 until 4) v = (v shl 8) or (bytes[offset + i].toInt() and 0xff)
            return v
        }

        private fun be16(value: Int): ByteArray =
            byteArrayOf((value ushr 8).toByte(), value.toByte())

        private fun writeBe16(out: ByteArrayOutputStream, value: Int) {
            out.write((value ushr 8) and 0xff)
            out.write(value and 0xff)
        }

        private fun writeBe32(out: ByteArrayOutputStream, value: Int) {
            out.write((value ushr 24) and 0xff)
            out.write((value ushr 16) and 0xff)
            out.write((value ushr 8) and 0xff)
            out.write(value and 0xff)
        }

        private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }
    }
}
