package com.shilapi.xcertplay.usbbt

import android.util.Log
import java.io.ByteArrayOutputStream
import java.util.UUID

internal class SdpRfcommChannelQuery(
    private val uuid: UUID,
    private val onResult: (Int?) -> Unit,
) : L2capService {
    private var transactionId = 1
    private var done = false
    private var variant = 0
    private val accumulated = ByteArrayOutputStream()

    override fun open(channel: L2capLayer.Channel): L2capChannelHandler {
        val req = buildRequest(variant, transactionId, uuid, ByteArray(0))

        Log.i(UsbBtSession.TAG, "sdp: query sent uuid=$uuid variant=$variant tid=$transactionId req=${req.toHex()}")
        channel.write(req)
        return object : L2capChannelHandler {
            override fun onClosed(channel: L2capLayer.Channel) {
                finish(channel, null)
            }

            override fun onData(channel: L2capLayer.Channel, data: ByteArray) {
                if (done) return

                Log.i(UsbBtSession.TAG, "sdp: rsp ${data.size}B pdu=0x%02x raw=%s".format(data.firstOrNull()?.toInt()?.and(0xff) ?: -1, data.toHex()))

                if (data.size >= 7 && (data[0].toInt() and 0xff) == PDU_ERROR_RESPONSE) {
                    val code = ((data[5].toInt() and 0xff) shl 8) or (data[6].toInt() and 0xff)
                    Log.w(UsbBtSession.TAG, "sdp: ErrorResponse code=0x%04x variant=$variant".format(code))
                    if (variant + 1 < VARIANT_COUNT) {
                        variant++
                        transactionId++
                        val next = buildRequest(variant, transactionId, uuid, ByteArray(0))
                        Log.i(UsbBtSession.TAG, "sdp: 换用变体 $variant req=${next.toHex()}")
                        channel.write(next)
                        return
                    }
                    finish(channel, null)
                    return
                }
                val parsed = parseServiceAttributeResponse(data)
                if (parsed == null) {
                    Log.w(UsbBtSession.TAG, "sdp response malformed")
                    finish(channel, null)
                    return
                }
                val (attributeBytes, continuation) = parsed
                accumulated.write(attributeBytes)
                if (continuation.isNotEmpty() && transactionId < 16) {
                    transactionId++
                    channel.write(buildRequest(variant, transactionId, uuid, continuation))
                    return
                }
                val serverChannel = try {
                    extractRfcommChannel(accumulated.toByteArray(), uuid)
                } catch (e: Throwable) {
                    Log.w(UsbBtSession.TAG, "sdp decode failed: $e")
                    null
                }
                finish(channel, serverChannel)
            }
        }
    }

    private fun finish(channel: L2capLayer.Channel, result: Int?) {
        if (done) return
        done = true
        Log.i(UsbBtSession.TAG, "sdp: result rfcommChannel=${result ?: "null"}")
        try {
            channel.close()
        } catch (_: Throwable) {
        }
        onResult(result)
    }

    companion object {
        private const val PDU_SERVICE_ATTRIBUTE_REQUEST = 6
        private const val PDU_SERVICE_ATTRIBUTE_RESPONSE = 7
        private const val PDU_ERROR_RESPONSE = 1

        private const val VARIANT_COUNT = 4

        private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }

        private fun buildRequest(variant: Int, tid: Int, uuid: UUID, continuation: ByteArray): ByteArray {
            val params = ByteArrayOutputStream()
            params.write(DataElement.Sequence(DataElement.Uuid(uuid, 16)).encode())
            when (variant) {
                0 -> {
                    params.write(0xff)
                    params.write(0xff)
                    params.write(DataElement.Sequence(DataElement.UInt(4, 0x10004L)).encode())
                }
                1 -> {
                    params.write(0xff)
                    params.write(0xff)
                    params.write(
                        DataElement.Sequence(
                            listOf(DataElement.UInt(2, 0x0001L), DataElement.UInt(2, 0x0004L)),
                        ).encode(),
                    )
                }
                2 -> {
                    params.write(0x09)
                    params.write(0xff)
                    params.write(0xff)
                    params.write(
                        DataElement.Sequence(
                            listOf(DataElement.UInt(2, 0x0001L), DataElement.UInt(2, 0x0004L)),
                        ).encode(),
                    )
                }
                else -> {
                    params.write(0xff)
                    params.write(0xff)
                    params.write(DataElement.Sequence(DataElement.UInt(2, 0x0004L)).encode())
                }
            }
            params.write(continuation.size)
            params.write(continuation)
            val body = params.toByteArray()
            return byteArrayOf(
                PDU_SERVICE_ATTRIBUTE_REQUEST.toByte(),
                (tid ushr 8).toByte(),
                tid.toByte(),
                (body.size ushr 8).toByte(),
                body.size.toByte(),
            ) + body
        }

        fun searchAttributeRequest(tid: Int, uuid: UUID, continuation: ByteArray): ByteArray =
            buildRequest(0, tid, uuid, continuation)

        private fun parseServiceAttributeResponse(data: ByteArray): Pair<ByteArray, ByteArray>? {
            if (data.size < 5 || (data[0].toInt() and 0xff) != PDU_SERVICE_ATTRIBUTE_RESPONSE) return null
            val pduLen = ((data[3].toInt() and 0xff) shl 8) or (data[4].toInt() and 0xff)
            if (data.size < pduLen + 5 || pduLen < 3) return null
            val attrLen = ((data[5].toInt() and 0xff) shl 8) or (data[6].toInt() and 0xff)
            val attrEnd = attrLen + 7
            val contEnd = attrLen + 8
            if (contEnd > pduLen + 5) return null
            val attrBytes = data.copyOfRange(7, attrEnd)
            val contLen = data[attrEnd].toInt() and 0xff
            if (contLen > 16 || contLen + contEnd > pduLen + 5) return null
            val continuation = data.copyOfRange(contEnd, contLen + contEnd)
            return attrBytes to continuation
        }

        fun extractRfcommChannel(bytes: ByteArray, uuid: UUID): Int? {
            val (root, _) = DataElement.decode(bytes, 0)
            val records = (root as? DataElement.Sequence)?.items ?: return null
            for (record in records) {
                val fields = (record as? DataElement.Sequence)?.items ?: continue
                var i = 0
                while (i + 1 < fields.size) {
                    val attrId = fields[i] as? DataElement.UInt
                    val value = fields[i + 1]
                    if (attrId != null && attrId.value.toInt() == 4) {
                        val layers = (value as? DataElement.Sequence)?.items ?: continue
                        for (layer in layers) {
                            val items = (layer as? DataElement.Sequence)?.items ?: continue
                            val first = items.firstOrNull() as? DataElement.Uuid ?: continue

                            if (first.uuid == DataElement.UUID_RFCOMM) {
                                val channelElement = items.getOrNull(1) as? DataElement.UInt
                                if (channelElement != null) return channelElement.value.toInt()
                            }
                        }
                    }
                    i += 2
                }
            }
            return null
        }
    }
}
