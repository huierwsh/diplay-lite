package com.shilapi.xcertplay.network

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicBoolean

internal class WirelessMdnsAnnouncer(
    private val onDiagnostic: (String) -> Unit,
) {

    class Params(

        val bindAddress: InetAddress,

        val instanceName: String,

        val port: Int,

        val txtRecords: Map<String, String>,
    )

    private val running = AtomicBoolean(false)
    private var thread: Thread? = null
    private var socket: DatagramSocket? = null
    @Volatile private var params: Params? = null

    private val targets = LinkedHashMap<String, InetAddress>()

    fun attach(params: Params) {
        this.params = params
    }

    fun addTarget(address: InetAddress) {
        val key = address.hostAddress ?: return
        synchronized(targets) { targets[key] = address }
    }

    fun clearTargets() {
        synchronized(targets) { targets.clear() }
    }

    fun start() {
        if (!ENABLED) {
            onDiagnostic("mdns unicast announce disabled (vc275: iOS 不依赖广播，实测见设备档案)")
            return
        }
        if (!running.compareAndSet(false, true)) return
        thread = Thread {
            try {
                val s = openSocket(params?.bindAddress)
                socket = s
                var round = 0
                while (round < ROUNDS && running.get()) {
                    val p = params
                    val snapshot = synchronized(targets) { targets.values.toList() }
                    if (p != null && snapshot.isNotEmpty()) {
                        val packet = try {
                            buildAnnounce(p)
                        } catch (error: Throwable) {
                            onDiagnostic(
                                "mdns unicast announce build-failed " +
                                    "${error.javaClass.simpleName}: ${error.message}",
                            )
                            null
                        }
                        if (packet != null) {
                            var sent = 0
                            for (target in snapshot) {
                                try {
                                    s.send(DatagramPacket(packet, packet.size, target, MDNS_PORT))
                                    sent++
                                } catch (error: Throwable) {
                                    onDiagnostic(
                                        "mdns unicast announce send-failed to=" +
                                            "${target.hostAddress} ${error.message}",
                                    )
                                }
                            }
                            if (sent > 0) {
                                onDiagnostic(
                                    "mdns unicast announce round=${round + 1} " +
                                        "sent=$sent bytes=${packet.size} " +
                                        "instance=${p.instanceName} port=${p.port}",
                                )
                            }
                        }
                    }
                    round++
                    try {
                        Thread.sleep(INTERVAL_MILLIS)
                    } catch (_: InterruptedException) {
                        return@Thread
                    }
                }
            } catch (error: Throwable) {
                onDiagnostic(
                    "mdns unicast announce loop-exit " +
                        "${error.javaClass.simpleName}: ${error.message}",
                )
            } finally {
                running.set(false)
            }
        }.also {
            it.isDaemon = true
            it.name = "mdns-unicast"
            it.start()
        }
    }

    fun stop() {
        if (!running.getAndSet(false)) return
        thread?.interrupt()
        socket?.close()
        thread = null
        socket = null
    }

    private fun buildAnnounce(p: Params): ByteArray {
        val out = java.io.ByteArrayOutputStream(1024)

        writeU16(out, 0)
        writeU16(out, 0x8400)
        writeU16(out, 0)
        writeU16(out, 8)
        writeU16(out, 0)
        writeU16(out, 0)

        val ctrlInstance = "${p.instanceName}.${CARPLAY_CTRL_TYPE}.local"
        val airplayInstance = "${p.instanceName}.${AIRPLAY_TYPE}.local"
        val hostName = "${p.instanceName}.local"
        val txtBytes = encodeTxt(p.txtRecords)
        val ipv4 = p.bindAddress.address

        writeRecord(out, "$CARPLAY_CTRL_TYPE.local", TYPE_PTR, nameBytes(ctrlInstance))
        writeRecord(out, "$AIRPLAY_TYPE.local", TYPE_PTR, nameBytes(airplayInstance))

        writeSrv(out, ctrlInstance, hostName, p.port)
        writeSrv(out, airplayInstance, hostName, p.port)

        writeRecord(out, ctrlInstance, TYPE_TXT, txtBytes)
        writeRecord(out, airplayInstance, TYPE_TXT, txtBytes)

        writeRecord(out, hostName, TYPE_A, ipv4)
        writeRecord(out, hostName, TYPE_A, ipv4)
        return out.toByteArray()
    }

    private fun writeRecord(
        out: java.io.ByteArrayOutputStream,
        name: String,
        type: Int,
        rdata: ByteArray,
        ttl: Int = 120,
    ) {
        writeName(out, name)
        writeU16(out, type)
        writeU16(out, 0x8001)
        writeU32(out, ttl)
        writeU16(out, rdata.size)
        out.write(rdata)
    }

    private fun writeSrv(
        out: java.io.ByteArrayOutputStream,
        instance: String,
        hostName: String,
        port: Int,
    ) {

        val rdata = java.io.ByteArrayOutputStream()
        writeU16(rdata, 0)
        writeU16(rdata, 0)
        writeU16(rdata, port)
        writeName(rdata, hostName)
        writeRecord(out, instance, TYPE_SRV, rdata.toByteArray())
    }

    private fun writeName(out: java.io.ByteArrayOutputStream, name: String) {
        val trimmed = name.removeSuffix(".")
        if (trimmed.isEmpty()) {
            out.write(0)
            return
        }
        for (label in trimmed.split('.')) {
            val bytes = label.toByteArray(Charsets.US_ASCII)
            out.write(bytes.size)
            out.write(bytes)
        }
        out.write(0)
    }

    private fun encodeTxt(records: Map<String, String>): ByteArray {
        val out = java.io.ByteArrayOutputStream(256)
        for ((key, value) in records) {
            val text = if (value.isEmpty()) key else "$key=$value"
            val bytes = text.toByteArray(Charsets.US_ASCII)
            out.write(bytes.size.coerceAtMost(255))
            out.write(bytes.take(255).toByteArray())
        }
        if (out.size() == 0) out.write(0)
        return out.toByteArray()
    }

    private fun nameBytes(name: String): ByteArray {
        val out = java.io.ByteArrayOutputStream(64)
        writeName(out, name)
        return out.toByteArray()
    }

    private fun openSocket(bindAddress: InetAddress?): DatagramSocket {
        if (bindAddress != null) {
            try {
                val s = DatagramSocket(null)
                s.reuseAddress = true
                s.bind(InetSocketAddress(bindAddress, MDNS_PORT))
                onDiagnostic("mdns unicast announce socket bound src=${bindAddress.hostAddress}:$MDNS_PORT")
                return s
            } catch (error: Throwable) {
                onDiagnostic(
                    "mdns unicast announce socket bind-failed src=${bindAddress.hostAddress}:$MDNS_PORT " +
                        "${error.javaClass.simpleName}: ${error.message} (fallback ephemeral; RFC6762 §6.7 接收方可能丢弃)",
                )
            }
        }
        return DatagramSocket()
    }

    private fun writeU16(out: java.io.ByteArrayOutputStream, value: Int) {
        out.write((value ushr 8) and 0xff)
        out.write(value and 0xff)
    }

    private fun writeU32(out: java.io.ByteArrayOutputStream, value: Int) {
        out.write((value ushr 24) and 0xff)
        out.write((value ushr 16) and 0xff)
        out.write((value ushr 8) and 0xff)
        out.write(value and 0xff)
    }

    companion object {

        const val ENABLED = false

        private const val CARPLAY_CTRL_TYPE = "_carplay-ctrl._tcp"
        private const val AIRPLAY_TYPE = "_airplay._tcp"
        private const val MDNS_PORT = 5353
        private const val TYPE_A = 1
        private const val TYPE_PTR = 12
        private const val TYPE_TXT = 16
        private const val TYPE_SRV = 33

        private const val INTERVAL_MILLIS = 2_000L
        private const val ROUNDS = 30
    }
}
