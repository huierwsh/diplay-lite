package com.shilapi.xcertplay.usbbt

import android.util.Log
import java.io.ByteArrayOutputStream

internal class L2capLayer(
    private val services: Map<Int, L2capService>,
    private val send: (handle: Int, payload: ByteArray) -> Unit,
    private val observer: Observer,
) {

    interface Observer {

        fun onPeerService(handle: Int, addr: BdAddr?, psm: Int, supported: Boolean)
    }

    private val channels = HashMap<Pair<Int, Int>, Channel>()
    private val outgoing = HashMap<Pair<Int, Int>, Outgoing>()
    private var nextCid = 64
    private var nextIdentifier = 1

    private fun key(handle: Int, cid: Int): Pair<Int, Int> = handle to cid

    inner class Channel internal constructor(
        val handle: Int,
        val psm: Int,
        val localCid: Int,
        val remoteCid: Int,
    ) {
        var remoteMtu = 672
        var localConfigured = false
        var remoteConfigured = false

        var configRetries = 0
        var service: L2capService? = null
        var handler: L2capChannelHandler? = null

        fun close() {
            sendSignal(
                handle,
                HciCommands.le16(remoteCid) + HciCommands.le16(localCid),
                SIGNAL_DISCONNECT_REQUEST,
            )
        }

        fun write(payload: ByteArray) {
            if (payload.size > remoteMtu) {
                throw IllegalArgumentException("SDU larger than the peer's MTU")
            }
            send(
                handle,
                HciCommands.le16(payload.size) + HciCommands.le16(remoteCid) + payload,
            )
        }
    }

    private inner class Outgoing internal constructor(
        val handle: Int,
        val psm: Int,
        val service: L2capService?,
        val onFailed: (Int) -> Unit,
    )

    private fun allocateCid(handle: Int): Int? {
        for (i in 0 until 65471) {
            nextCid = if (nextCid >= 65535) 64 else nextCid + 1
            val k = key(handle, nextCid)
            if (!channels.containsKey(k) && !outgoing.containsKey(k)) return nextCid
        }
        return null
    }

    fun onLinkDisconnected(handle: Int) {
        val dead = channels.values.filter { it.handle == handle }
        channels.keys.removeAll { it.first == handle }
        outgoing.keys.removeAll { it.first == handle }
        dead.forEach { it.handler?.onClosed(it) }
    }

    fun connect(handle: Int, psm: Int, service: L2capService?, onFailed: (Int) -> Unit) {
        val cid = allocateCid(handle)
        if (cid == null) {
            onFailed(4)
            return
        }
        outgoing[key(handle, cid)] = Outgoing(handle, psm, service, onFailed)

        Log.i(UsbBtSession.TAG, "l2cap: connect req handle=0x%03x psm=0x%02x cid=%d".format(handle, psm, cid))
        sendSignal(handle, HciCommands.le16(psm) + HciCommands.le16(cid), SIGNAL_CONNECTION_REQUEST)
    }

    private fun maybeOpened(channel: Channel) {
        if (channel.localConfigured && channel.remoteConfigured && channel.handler == null) {
            val service = channel.service ?: services[channel.psm]
            val handler = service?.open(channel)
            channel.handler = handler
            if (handler == null) {
                Log.i(UsbBtSession.TAG, "l2cap channel psm=0x%02x refused".format(channel.psm))
                channel.close()
            }
        }
    }

    fun onFrame(handle: Int, frame: ByteArray) {
        if (frame.size < 4) return
        val payloadLen = le16(frame, 0)
        val destCid = le16(frame, 2)
        val total = payloadLen + 4
        if (frame.size < total) return
        val payload = frame.copyOfRange(4, total)
        if (destCid != SIGNAL_CID) {

            channels[key(handle, destCid)]?.let { channel ->
                channel.handler?.onData(channel, payload)
            }
            return
        }

        var off = 0
        while (off + 4 <= payload.size) {
            val code = payload[off].toInt() and 0xff
            val id = payload[off + 1].toInt() and 0xff
            val sigLen = le16(payload, off + 2)
            val sigEnd = off + 4 + sigLen
            if (sigEnd > payload.size) {
                reject(handle, id)
                return
            }
            val data = payload.copyOfRange(off + 4, sigEnd)
            onSignal(handle, code, id, data)
            off = sigEnd
        }
    }

    private fun onSignal(handle: Int, code: Int, id: Int, data: ByteArray) {
        when (code) {
            SIGNAL_CONNECTION_REQUEST -> {
                if (data.size < 4) {
                    reject(handle, id)
                    return
                }
                val psm = le16(data, 0)
                val scid = le16(data, 2)
                val service = services[psm]
                observer.onPeerService(handle, null, psm, service != null)
                if (service == null) {

                    reply(handle, SIGNAL_CONNECTION_RESPONSE, HciCommands.le16(0) + HciCommands.le16(scid) + HciCommands.le16(2) + HciCommands.le16(0), id)
                } else if (scid < 64 || channels.values.any { it.handle == handle && it.remoteCid == scid }) {

                    reply(handle, SIGNAL_CONNECTION_RESPONSE, HciCommands.le16(0) + HciCommands.le16(scid) + HciCommands.le16(6) + HciCommands.le16(0), id)
                } else {
                    val cid = allocateCid(handle)
                    if (cid == null) {

                        reply(handle, SIGNAL_CONNECTION_RESPONSE, HciCommands.le16(0) + HciCommands.le16(scid) + HciCommands.le16(4) + HciCommands.le16(0), id)
                    } else {
                        channels[key(handle, cid)] = Channel(handle, psm, cid, scid)
                        reply(handle, SIGNAL_CONNECTION_RESPONSE, HciCommands.le16(cid) + HciCommands.le16(scid) + HciCommands.le16(0) + HciCommands.le16(0), id)

                        sendSignal(handle, HciCommands.le16(scid) + HciCommands.le16(0), SIGNAL_CONFIG_REQUEST)
                    }
                }
            }
            SIGNAL_CONNECTION_RESPONSE -> {
                if (data.size < 8) return
                val destCid = le16(data, 0)
                val scid = le16(data, 2)
                val result = le16(data, 4)
                val k = key(handle, scid)
                val pending = outgoing[k] ?: return

                Log.i(UsbBtSession.TAG, "l2cap: connect rsp psm=0x%02x result=%d".format(pending.psm, result))
                when (result) {
                    0 -> {
                        outgoing.remove(k)
                        val channel = Channel(handle, pending.psm, scid, destCid)
                        channel.service = pending.service
                        channels[k] = channel

                        sendSignal(handle, HciCommands.le16(destCid) + HciCommands.le16(0) + MTU_OPTION_672, SIGNAL_CONFIG_REQUEST)
                    }
                    1 -> Unit
                    else -> {
                        outgoing.remove(k)
                        pending.onFailed(result)
                    }
                }
            }
            SIGNAL_CONFIG_REQUEST -> {
                if (data.size < 4) {
                    reject(handle, id)
                    return
                }
                val destCid = le16(data, 0)
                val flags = le16(data, 2)
                val options = data.copyOfRange(4, data.size)
                val channel = channels[key(handle, destCid)]
                if (channel == null) {

                    reply(handle, SIGNAL_COMMAND_REJECT, HciCommands.le16(2) + HciCommands.le16(destCid) + HciCommands.le16(0), id)
                    return
                }
                val echoed = ByteArrayOutputStream()
                var unknownHint = false
                var off = 0
                while (off + 2 <= options.size) {
                    val type = options[off].toInt()
                    val len = options[off + 1].toInt() and 0xff
                    if (off + 2 + len > options.size) break
                    when (type.toInt() and 0x7f) {
                        1 -> if (len >= 2) {
                            channel.remoteMtu = maxOf(48, le16(options, off + 2))
                        }
                        4 -> if (len >= 1 && options[off + 2].toInt() != 0) {
                            unknownHint = true
                        }
                        else -> if (type and 0x80 == 0) {
                            echoed.write(options, off, len + 2)
                        }
                    }
                    off += len + 2
                }
                when {
                    echoed.size() > 0 -> {

                        reply(
                            handle, SIGNAL_CONFIG_RESPONSE,
                            HciCommands.le16(channel.remoteCid) + HciCommands.le16(0) + HciCommands.le16(3) + echoed.toByteArray(),
                            id,
                        )
                    }
                    unknownHint -> {

                        reply(
                            handle, SIGNAL_CONFIG_RESPONSE,
                            HciCommands.le16(channel.remoteCid) + HciCommands.le16(0) + HciCommands.le16(1) +
                                byteArrayOf(4, 9) + ByteArray(9),
                            id,
                        )
                    }
                    else -> {
                        val continuation = flags and 1
                        reply(
                            handle, SIGNAL_CONFIG_RESPONSE,
                            HciCommands.le16(channel.remoteCid) + HciCommands.le16(continuation) + HciCommands.le16(0),
                            id,
                        )
                        if (continuation == 0) {
                            channel.remoteConfigured = true
                            maybeOpened(channel)
                        }
                    }
                }
            }
            SIGNAL_CONFIG_RESPONSE -> {
                if (data.size < 8) return

                val destCid = le16(data, 0)
                var result = le16(data, 6)
                var optionsOff = 8

                if (result > 5 && data.size >= 6) {
                    val alt = le16(data, 4)
                    if (alt <= 5) {
                        Log.i(UsbBtSession.TAG, "l2cap: config rsp 无 Flags 布局，按 @4 重解 result=$alt")
                        result = alt
                        optionsOff = 6
                    }
                }
                channels[key(handle, destCid)]?.let { channel ->

                    Log.i(UsbBtSession.TAG, "l2cap: config rsp cid=%d result=%d raw=%s".format(destCid, result, data.toHex()))
                    when {
                        result == 0 -> {
                            channel.localConfigured = true
                            maybeOpened(channel)
                        }
                        (result == 1 || result == 3) && channel.configRetries < 2 -> {

                            channel.configRetries++
                            val hints = if (data.size > optionsOff) data.copyOfRange(optionsOff, data.size) else MTU_OPTION_672
                            Log.i(UsbBtSession.TAG, "l2cap: config rsp result=$result，采纳 hint 重发（第 ${channel.configRetries} 次）")
                            sendSignal(handle, HciCommands.le16(channel.remoteCid) + HciCommands.le16(0) + hints, SIGNAL_CONFIG_REQUEST)
                        }
                        else -> channel.close()
                    }
                }
            }
            SIGNAL_DISCONNECT_REQUEST -> {
                if (data.size < 4) {
                    reject(handle, id)
                    return
                }
                val destCid = le16(data, 0)
                val sourceCid = le16(data, 2)
                val channel = channels[key(handle, destCid)]
                if (channel == null || channel.remoteCid != sourceCid) {

                    reply(handle, SIGNAL_COMMAND_REJECT, HciCommands.le16(2) + HciCommands.le16(destCid) + HciCommands.le16(sourceCid), id)
                } else {
                    reply(handle, SIGNAL_DISCONNECT_RESPONSE, HciCommands.le16(destCid) + HciCommands.le16(sourceCid), id)
                    channels.remove(key(handle, destCid))?.handler?.let { it.onClosed(channel) }
                }
            }
            SIGNAL_DISCONNECT_RESPONSE -> {
                if (data.size < 4) return

                val destCid = le16(data, 0)
                channels.remove(key(handle, destCid))?.let { removed ->
                    removed.handler?.onClosed(removed)
                }
            }
            SIGNAL_ECHO_REQUEST -> reply(handle, SIGNAL_ECHO_RESPONSE, data, id)
            SIGNAL_INFORMATION_REQUEST -> {
                if (data.size < 2) {
                    reject(handle, id)
                    return
                }
                val type = le16(data, 0)
                val body = when (type) {
                    1 -> HciCommands.le16(type) + HciCommands.le16(0) + HciCommands.le16(672)
                    2 -> HciCommands.le16(type) + HciCommands.le16(0) + le32(128)
                    3 -> HciCommands.le16(type) + HciCommands.le16(0) + le32(2) + le32(0)
                    else -> HciCommands.le16(type) + HciCommands.le16(1)
                }
                reply(handle, SIGNAL_INFORMATION_RESPONSE, body, id)
            }
            SIGNAL_ECHO_RESPONSE, SIGNAL_INFORMATION_RESPONSE -> Unit
            else -> reject(handle, id)
        }
    }

    private fun reply(handle: Int, code: Int, payload: ByteArray, id: Int) {
        val signal = byteArrayOf(code.toByte(), id.toByte()) + HciCommands.le16(payload.size) + payload
        send(handle, HciCommands.le16(signal.size) + HciCommands.le16(SIGNAL_CID) + signal)
    }

    private fun sendSignal(handle: Int, payload: ByteArray, code: Int) {
        val id = nextIdentifier
        nextIdentifier = if (id >= 255) 1 else id + 1
        val signal = byteArrayOf(code.toByte(), id.toByte()) + HciCommands.le16(payload.size) + payload
        send(handle, HciCommands.le16(signal.size) + HciCommands.le16(SIGNAL_CID) + signal)
    }

    private fun reject(handle: Int, id: Int) {
        reply(handle, SIGNAL_COMMAND_REJECT, HciCommands.le16(0), id)
    }

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }

    private fun le16(b: ByteArray, off: Int): Int =
        (b[off].toInt() and 0xff) or ((b[off + 1].toInt() and 0xff) shl 8)

    private fun le32(v: Int): ByteArray =
        byteArrayOf(
            (v and 0xff).toByte(),
            ((v ushr 8) and 0xff).toByte(),
            ((v ushr 16) and 0xff).toByte(),
            ((v ushr 24) and 0xff).toByte(),
        )

    companion object {
        private const val SIGNAL_CID = 1
        private const val SIGNAL_COMMAND_REJECT = 1
        private const val SIGNAL_CONNECTION_REQUEST = 2
        private const val SIGNAL_CONNECTION_RESPONSE = 3
        private const val SIGNAL_CONFIG_REQUEST = 4
        private const val SIGNAL_CONFIG_RESPONSE = 5
        private const val SIGNAL_DISCONNECT_REQUEST = 6
        private const val SIGNAL_DISCONNECT_RESPONSE = 7
        private const val SIGNAL_ECHO_REQUEST = 8
        private const val SIGNAL_ECHO_RESPONSE = 9
        private const val SIGNAL_INFORMATION_REQUEST = 10
        private const val SIGNAL_INFORMATION_RESPONSE = 11

        private val MTU_OPTION_672 = byteArrayOf(1, 2, 0xA0.toByte(), 0x02)
    }
}
