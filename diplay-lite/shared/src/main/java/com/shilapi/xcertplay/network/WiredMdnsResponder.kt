package com.shilapi.xcertplay.network

import android.os.Build
import com.shilapi.xcertplay.airplay.AirPlayConfig
import com.shilapi.xcertplay.airplay.AirPlayIdentity
import java.net.DatagramPacket
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.util.concurrent.atomic.AtomicBoolean

class WiredMdnsResponder(
    private val bindAddress: InetAddress,
    private val airPlayConfig: AirPlayConfig,
    private val identity: AirPlayIdentity,
    private val onDiagnostic: (String) -> Unit = {},

    private val strictBind: Boolean = false,
    private val kernelInterfaceName: String? = null,
) {
    private val running = AtomicBoolean(false)
    private var socket: MulticastSocket? = null
    private var thread: Thread? = null
    @Volatile var lastFailure: String? = null
        private set
    @Volatile private var scopeId = 0
    @Volatile private var currentTxt: Map<String, String>? = null
    private var inlineSeen = 0
    private var replySeen = 0
    private var unmatchedSeen = 0

    @Volatile
    var inlineFrameSender: ((ByteArray) -> Unit)? = null
    private var hostMacCache: ByteArray? = null

    fun setHostMac(mac: ByteArray) {
        hostMacCache = mac.copyOf()
    }

    private var lastQueryMac: ByteArray? = null

    private var lastQueryPort = SOCKET_PORT

    fun acceptIcmpv6Frame(frame: ByteArray, icmpOff: Int, icmpType: Int) {
        val sender = inlineFrameSender ?: return
        val srcIp = frame.copyOfRange(14 + 8, 14 + 24)
        val srcMac = frame.copyOfRange(6, 12)
        val hostMac = hostMacCache ?: return

        val llSrc = byteArrayOf(0xfe.toByte(), 0x80.toByte(), 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 2)
        when (icmpType) {
            133 -> {
                val mcastMac = byteArrayOf(0x33, 0x33, 0, 0, 0, 1)
                val allNodes = byteArrayOf(0xff.toByte(), 2, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1)
                sendIcmpv6(sender, hostMac, srcMac, llSrc, srcIp, buildRa())
                sendIcmpv6(sender, hostMac, mcastMac, llSrc, allNodes, buildRa())
                onDiagnostic("wired icmpv6 RA replied to RS")
            }
            135 -> {
                if (icmpOff + 24 <= frame.size) {
                    val target = frame.copyOfRange(icmpOff + 4, icmpOff + 20)
                    val na = ByteArray(24)
                    na[0] = 136.toByte(); na[1] = 0
                    na[4] = 0x20
                    target.copyInto(na, 8)
                    na[20] = 2; na[21] = 1
                    hostMac.copyInto(na, 22)
                    sendIcmpv6(sender, hostMac, srcMac, llSrc, srcIp, na)
                    onDiagnostic("wired icmpv6 NA replied")
                }
            }
        }
    }

    private fun buildRa(): ByteArray {

        val ra = ByteArray(16 + 32)
        ra[0] = 134.toByte(); ra[1] = 0
        ra[4] = 64
        ra[6] = 0; ra[7] = 0

        val p = 16
        ra[p] = 3; ra[p + 1] = 4
        ra[p + 2] = 64
        ra[p + 3] = 0xC0.toByte()

        for ((idx, v) in listOf(p + 4 to 86400, p + 8 to 14400)) {
            ra[idx] = ((v ushr 24) and 0xff).toByte(); ra[idx + 1] = ((v ushr 16) and 0xff).toByte()
            ra[idx + 2] = ((v ushr 8) and 0xff).toByte(); ra[idx + 3] = (v and 0xff).toByte()
        }
        bindAddress.address.copyInto(ra, p + 16)
        return ra
    }

    private fun sendIcmpv6(
        sender: (ByteArray) -> Unit,
        srcMac: ByteArray,
        dstMac: ByteArray,
        srcIp: ByteArray,
        dstIp: ByteArray,
        icmpPayload: ByteArray,
    ) {
        try {
            val icmpLen = icmpPayload.size
            val frame = ByteArray(14 + 40 + icmpLen)
            dstMac.copyInto(frame, 0); srcMac.copyInto(frame, 6)
            frame[12] = 0x86.toByte(); frame[13] = 0xdd.toByte()
            frame[14] = 0x60
            frame[18] = ((icmpLen ushr 8) and 0xff).toByte(); frame[19] = (icmpLen and 0xff).toByte()
            frame[20] = 58
            frame[21] = 255.toByte()
            srcIp.copyInto(frame, 22); dstIp.copyInto(frame, 38)
            icmpPayload.copyInto(frame, 54)

            var sum = 0L
            fun feed(b: ByteArray, off: Int, len: Int) {
                var i = off
                while (i + 1 < off + len) {
                    sum += ((b[i].toInt() and 0xff) shl 8) or (b[i + 1].toInt() and 0xff); i += 2
                }
                if (i < off + len) sum += (b[i].toInt() and 0xff) shl 8
            }
            feed(srcIp, 0, 16); feed(dstIp, 0, 16)
            sum += icmpLen + 58
            feed(frame, 54, icmpLen)
            while (sum ushr 16 != 0L) sum = (sum and 0xffff) + (sum ushr 16)
            val cks = (sum.toInt() and 0xffff).inv() and 0xffff
            frame[56] = (cks ushr 8).toByte(); frame[57] = cks.toByte()
            sender(frame)
        } catch (_: Throwable) {
        }
    }

    fun sendPeriodicRa() {
        val sender = inlineFrameSender ?: return
        val hostMac = hostMacCache ?: return
        val llSrc = byteArrayOf(0xfe.toByte(), 0x80.toByte(), 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 2)
        sendIcmpv6(sender, hostMac, byteArrayOf(0x33, 0x33, 0, 0, 0, 1),
            llSrc, byteArrayOf(0xff.toByte(), 2, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1), buildRa())
    }

    fun acceptFrame(frame: ByteArray) {

        try {
            if (frame.size < 62 || frame[12] != 0x86.toByte() || frame[13] != 0xdd.toByte()) return
            if (frame[14 + 6] == 58.toByte()) {
                acceptIcmpv6Frame(frame, 14 + 40, frame[54].toInt() and 0xff)
                return
            }
        } catch (_: Throwable) {
        }
        val txt = currentTxt ?: return
        try {
            if (frame.size < 62 || frame[12] != 0x86.toByte() || frame[13] != 0xdd.toByte()) return

            if (frame[14 + 6] != 17.toByte()) return
            val src = frame.copyOfRange(14 + 8, 14 + 24)
            val udpOff = 14 + 40
            if (frame.size < udpOff + 8) return
            val dstPort = ((frame[udpOff + 2].toInt() and 0xff) shl 8) or (frame[udpOff + 3].toInt() and 0xff)
            if (dstPort != SOCKET_PORT) return

            val udpLen = ((frame[udpOff + 4].toInt() and 0xff) shl 8) or (frame[udpOff + 5].toInt() and 0xff)
            val payloadLen = udpLen - 8
            if (payloadLen < 12) return
            if (frame.size < udpOff + 8 + payloadLen) return
            val payload = frame.copyOfRange(udpOff + 8, udpOff + 8 + payloadLen)
            val srcAddr = java.net.Inet6Address.getByAddress(null, src, scopeId)

            lastQueryMac = frame.copyOfRange(6, 12)
            lastQueryPort = (frame[udpOff].toInt() and 0xff shl 8) or (frame[udpOff + 1].toInt() and 0xff)
            val packet = java.net.DatagramPacket(payload, payload.size, srcAddr, lastQueryPort)
            inlineSeen++
            if (inlineSeen <= 6 || inlineSeen % 16 == 0) {
                onDiagnostic("wired mdns inline query #$inlineSeen len=$payloadLen")
            }

            inlineWorker.execute { answer(packet, txt) }
        } catch (error: Throwable) {
            onDiagnostic("wired mdns inline answer error: ${error.javaClass.simpleName}: ${error.message}")
        }
    }

    private val inlineWorker = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "wired-mdns-inline").apply { isDaemon = true }
    }

    private val hostName = "diplay-wired"
    private val airplayInstance = airPlayConfig.deviceName.replace(".", "_")
    private val raopInstance = airPlayConfig.deviceId.replace(":", "") + "@" +
        airPlayConfig.deviceName.replace(".", "_")
    private val servicePort = airPlayConfig.port

    fun start(): Boolean {
        check(running.compareAndSet(false, true)) { "wired mdns responder already started" }
        return try {
            val netIf = if (strictBind && kernelInterfaceName != null) {
                NetworkInterface.getByName(kernelInterfaceName)
                    ?: throw IllegalStateException("kernel interface $kernelInterfaceName not found")
            } else {
                findInterface()
            } ?: throw IllegalStateException("no iface for $bindAddress")

            scopeId = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.KITKAT) netIf.index else 0

            val sock = MulticastSocket(null as java.net.SocketAddress?)
            sock.reuseAddress = true
            var bound = false
            val bindCandidates = if (strictBind) {

                listOf(bindAddress)
            } else {
                listOf(

                    bindAddress,
                    InetAddress.getByName("0.0.0.0"),
                )
            }
            for (candidate in bindCandidates) {
                if (candidate == null) continue
                try {
                    sock.bind(InetSocketAddress(candidate, SOCKET_PORT))
                    bound = true
                    onDiagnostic("wired mdns bound to $candidate:$SOCKET_PORT")
                    break
                } catch (bindError: Exception) {
                    onDiagnostic("wired mdns bind $candidate failed: " +
                        "${bindError.javaClass.simpleName}: ${bindError.message}")
                }
            }
            if (!bound) throw IllegalStateException("all mdns bind candidates failed (EINVAL)")
            sock.networkInterface = netIf
            sock.timeToLive = 255
            val group = InetSocketAddress(InetAddress.getByName(MDNS_GROUP_V6), SOCKET_PORT)
            sock.joinGroup(group, netIf)
            socket = sock
            val txt = CarPlayBonjourProtocol.airPlayTxtRecords(airPlayConfig, identity)
            currentTxt = txt
            val worker = Thread({
                announce(sock, txt)
                receiveLoop(sock, txt)
            }, "wired-mdns")
            worker.isDaemon = true
            worker.start()
            thread = worker

            onDiagnostic(
                "wired mdns responder joined ${MDNS_GROUP_V6}%$scopeId if=${netIf.name} " +
                    "mdnsPort=$SOCKET_PORT airPlayPort=$servicePort",
            )
            true
        } catch (error: Exception) {
            val message = "wired mdns responder start failed: " +
                "${error.javaClass.simpleName}: ${error.message}"
            lastFailure = message
            onDiagnostic(message)
            runCatching { socket?.close() }
            socket = null
            running.set(false)
            false
        }
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        inlineWorker.shutdownNow()
        runCatching { socket?.close() }
        socket = null
        currentTxt = null
        thread?.interrupt()
        thread = null
    }

    private fun findInterface(): NetworkInterface? {
        val all = NetworkInterface.getNetworkInterfaces() ?: return null
        while (all.hasMoreElements()) {
            val nif = all.nextElement()
            val addrs = nif.interfaceAddresses
            for (a in addrs) {
                if (a.address is Inet6Address && a.address == bindAddress) return nif
            }
        }
        return null
    }

    private fun receiveLoop(sock: MulticastSocket, txt: Map<String, String>) {
        val buf = ByteArray(9000)
        while (running.get()) {
            val packet = DatagramPacket(buf, buf.size)
            try {
                sock.receive(packet)
            } catch (error: Exception) {
                if (running.get()) continue else break
            }
            try {
                answer(packet, txt)
            } catch (error: Throwable) {
                onDiagnostic("wired mdns answer error: ${error.javaClass.simpleName}")
            }
        }
    }

    private fun answer(packet: DatagramPacket, txt: Map<String, String>) {
        val data = packet.data
        if (packet.length < 12 || data[2].toInt() and 0x80 != 0) return
        val qd = readU16(data, 4)
        var off = 12
        var matchedService: String? = null
        val echoed = ArrayList<Pair<List<String>, Int>>()
        for (i in 0 until qd) {
            if (off >= packet.length) return
            val (labels, next) = readName(data, off) ?: return
            off = next
            if (off + 4 > packet.length) return
            val qtype = readU16(data, off)
            off += 4
            echoed.add(labels to qtype)
            val name = labels.joinToString(".").lowercase()

            if (name.endsWith("_airplay._tcp.local")) {
                if (matchedService == null) matchedService = "airplay"
            } else if (name.endsWith("_raop._tcp.local")) {
                if (matchedService == null) matchedService = "raop"
            } else if (name == "_services._dns-sd._udp.local") {
                if (matchedService == null) matchedService = "enum"
            } else if (name == "$hostName.local" || name.startsWith("$airplayInstance._airplay") ||
                name.startsWith("$raopInstance._raop")
            ) {
                if (matchedService == null) matchedService = "host"
            }
        }
        val service = matchedService ?: run {

            if (unmatchedSeen++ < 8 || unmatchedSeen % 24 == 0) {
                onDiagnostic(
                    "wired mdns query unmatched #$unmatchedSeen qnames=" +
                        echoed.joinToString(",") { (labels, _) -> labels.joinToString(".") },
                )
            }
            return
        }

        val answerBuf = java.io.ByteArrayOutputStream(512)
        var answers = 0
        when (service) {
            "airplay" -> {
                answers += writeServiceRecords(
                    answerBuf, "_airplay._tcp", airplayInstance, txt, listOf(12, 33, 16),
                )
            }
            "enum" -> {

                answers += writeServiceEnumRecords(answerBuf)
            }
            "raop" -> {
                answers += writeServiceRecords(
                    answerBuf, "_raop._tcp", raopInstance, txt, listOf(12, 33, 16),
                )
            }
            "host" -> {
                answers += writeAaaa(answerBuf, "$hostName.local")
            }
        }
        val out = java.io.ByteArrayOutputStream(512)
        writeU16(out, 0)
        writeU16(out, 0x8400)
        writeU16(out, echoed.size)
        writeU16(out, answers)
        writeU16(out, 0)
        writeU16(out, 0)
        for ((labels, qtype) in echoed) {
            writeName(out, labels)
            writeU16(out, qtype)
            writeU16(out, 1)
        }
        out.write(answerBuf.toByteArray())
        val payload = out.toByteArray()
        val src = packet.address
        val target = if (src is Inet6Address && scopeId > 0) {
            java.net.Inet6Address.getByAddress(null, src.address, scopeId)
        } else {
            src
        }
        val reply = DatagramPacket(payload, payload.size, target, packet.port)
        try {
            socket?.send(reply)

            if (replySeen++ < 4 || replySeen % 24 == 0) {
                onDiagnostic("wired mdns replied #$replySeen ${payload.size}B svc=$service")
            }
        } catch (error: Exception) {

            if (sendInlineFrame(payload, packet.address)) {
                if (replySeen++ < 4 || replySeen % 24 == 0) {
                    onDiagnostic("wired mdns inline replied #$replySeen ${payload.size}B svc=$service")
                }
            } else {
                onDiagnostic("wired mdns reply send failed: ${error.javaClass.simpleName}")
            }
        }
    }

    private fun sendInlineFrame(dnsPayload: ByteArray, dstIp: InetAddress): Boolean {
        val sender = inlineFrameSender ?: return false
        val dstMac = lastQueryMac ?: return false
        val srcMac = hostMacCache ?: return false
        val srcIp = bindAddress.address
        val dst = dstIp.address
        if (srcIp.size != 16 || dst.size != 16) return false
        val udpLen = 8 + dnsPayload.size
        val frame = ByteArray(14 + 40 + udpLen)

        dstMac.copyInto(frame, 0)
        srcMac.copyInto(frame, 6)
        frame[12] = 0x86.toByte(); frame[13] = 0xdd.toByte()

        val vtf = (6 shl 28)
        frame[14] = (vtf ushr 24).toByte(); frame[15] = (vtf ushr 16).toByte()
        frame[16] = (vtf ushr 8).toByte(); frame[17] = vtf.toByte()
        frame[18] = ((udpLen ushr 8) and 0xff).toByte(); frame[19] = (udpLen and 0xff).toByte()
        frame[20] = 17
        frame[21] = 64
        srcIp.copyInto(frame, 22)
        dst.copyInto(frame, 38)

        val udpOff = 54
        frame[udpOff] = (SOCKET_PORT ushr 8).toByte(); frame[udpOff + 1] = SOCKET_PORT.toByte()
        frame[udpOff + 2] = (lastQueryPort ushr 8).toByte(); frame[udpOff + 3] = lastQueryPort.toByte()
        frame[udpOff + 4] = (udpLen ushr 8).toByte(); frame[udpOff + 5] = (udpLen and 0xff).toByte()
        dnsPayload.copyInto(frame, udpOff + 8)

        var sum = 0L
        fun feed(b: ByteArray, off: Int, len: Int) {
            var i = off
            while (i + 1 < off + len) {
                sum += ((b[i].toInt() and 0xff) shl 8) or (b[i + 1].toInt() and 0xff)
                i += 2
            }
            if (i < off + len) {

                sum += (b[i].toInt() and 0xff) shl 8
            }
        }
        feed(srcIp, 0, 16); feed(dst, 0, 16)
        sum += udpLen + 17
        feed(frame, udpOff, udpLen)
        while (sum ushr 16 != 0L) sum = (sum and 0xffff) + (sum ushr 16)
        val checksum = (sum.toInt() and 0xffff).inv() and 0xffff
        frame[udpOff + 6] = (checksum ushr 8).toByte(); frame[udpOff + 7] = checksum.toByte()
        return try {
            sender(frame)
            true
        } catch (_: Throwable) {
            false
        }
    }

    private fun writeServiceRecords(
        out: java.io.ByteArrayOutputStream,
        serviceType: String,
        instance: String,
        txt: Map<String, String>,
        requested: List<Int>,
    ): Int {
        var count = 0
        val svcName = "$serviceType.local"
        val instName = "$instance.$svcName"
        if (requested.contains(12)) {
            writeRecordName(out, svcName)
            writeU16(out, 12)
            writeU16(out, 1)
            writeU32(out, TTL_120)
            val body = java.io.ByteArrayOutputStream()
            writeName(body, instName.split("."))
            writeLenPrefixed(out, body.toByteArray())
            count++
        }
        if (requested.contains(33)) {
            writeRecordName(out, instName)
            writeU16(out, 33)
            writeU16(out, 1)
            writeU32(out, TTL_4500)
            val body = java.io.ByteArrayOutputStream()
            writeU16(body, 0)
            writeU16(body, 0)
            writeU16(body, servicePort)
            writeName(body, listOf(hostName, "local"))
            writeLenPrefixed(out, body.toByteArray())
            count++
        }
        if (requested.contains(16)) {
            writeRecordName(out, instName)
            writeU16(out, 16)
            writeU16(out, 1)
            writeU32(out, TTL_4500)
            writeLenPrefixed(out, encodeTxt(txt))
            count++
        }
        return count
    }

    private fun writeAaaa(out: java.io.ByteArrayOutputStream, name: String): Int {
        writeRecordName(out, name)
        writeU16(out, 28)
        writeU16(out, 1)
        writeU32(out, TTL_120)
        val addr = bindAddress.address
        writeLenPrefixed(out, addr)
        return 1
    }

    private fun writeCompanionRecords(out: java.io.ByteArrayOutputStream): Int {
        var count = 0
        val svc = "_companion-link._tcp"

        val macHex = deviceIdMac.replace(":", "")
        val inst = "${airPlayConfig.deviceName}-${macHex.takeLast(6)}"
        val instName = "$inst.$svc.local"

        writeRecordName(out, "$svc.local")
        writeU16(out, 12); writeU16(out, 1); writeU32(out, TTL_120)
        val ptrBuf = java.io.ByteArrayOutputStream(80)
        writeName(ptrBuf, instName.split("."))
        writeLenPrefixed(out, ptrBuf.toByteArray()); count++

        writeRecordName(out, instName)
        writeU16(out, 33); writeU16(out, 1); writeU32(out, TTL_120)
        val srv = java.io.ByteArrayOutputStream(64)
        writeU16(srv, 0); writeU16(srv, 0); writeU16(srv, servicePort)
        writeName(srv, listOf(hostName, "local"))
        writeLenPrefixed(out, srv.toByteArray()); count++

        writeRecordName(out, instName)
        writeU16(out, 16); writeU16(out, 1); writeU32(out, TTL_4500)
        writeLenPrefixed(
            out, encodeTxt(
                mapOf(
                    "rv" to "2",
                    "rpMac" to deviceIdMac,
                    "rpFl" to "64",
                    "rpHk" to "0",
                ),
            ),
        ); count++
        return count
    }

    private fun writeServiceEnumRecords(out: java.io.ByteArrayOutputStream): Int {
        var count = 0
        for (svc in listOf("_airplay._tcp", "_raop._tcp", "_companion-link._tcp")) {
            writeRecordName(out, "_services._dns-sd._udp.local")
            writeU16(out, 12); writeU16(out, 1); writeU32(out, TTL_120)
            val ptrBuf = java.io.ByteArrayOutputStream(60)
            writeName(ptrBuf, "$svc.local".split("."))
            writeLenPrefixed(out, ptrBuf.toByteArray())
            count++
        }
        return count
    }

    private val deviceIdMac: String
        get() = airPlayConfig.deviceId

    private fun announce(sock: MulticastSocket, txt: Map<String, String>) {
        val group = InetAddress.getByName(MDNS_GROUP_V6)
        repeat(3) {
            if (!running.get()) return
            sendPeriodicRa()
            val answerBuf = java.io.ByteArrayOutputStream(768)
            val answers = writeServiceRecords(
                answerBuf, "_airplay._tcp", airplayInstance, txt, listOf(12, 33, 16),
            ) + writeServiceRecords(
                answerBuf, "_raop._tcp", raopInstance, txt, listOf(12, 33, 16),
            ) + writeAaaa(answerBuf, "$hostName.local")
            val out = java.io.ByteArrayOutputStream(768)
            writeU16(out, 0)
            writeU16(out, 0x8400)
            writeU16(out, 0)
            writeU16(out, answers)
            writeU16(out, 0)
            writeU16(out, 0)
            out.write(answerBuf.toByteArray())
            val payload = out.toByteArray()
            try {
                sock.send(DatagramPacket(payload, payload.size, group, SOCKET_PORT))
            } catch (_: Exception) {
            }
            try {
                Thread.sleep(1000)
            } catch (_: InterruptedException) {
                return
            }
        }
    }

    private fun encodeTxt(txt: Map<String, String>): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        for ((key, value) in txt) {
            val entry = "$key=$value".toByteArray(Charsets.UTF_8)
            if (entry.size > 255) continue
            out.write(entry.size)
            out.write(entry)
        }
        if (out.size() == 0) out.write(0)
        return out.toByteArray()
    }

    private fun writeRecordName(out: java.io.ByteArrayOutputStream, name: String) {
        writeName(out, name.trim('.').split("."))
    }

    private fun writeName(out: java.io.ByteArrayOutputStream, labels: List<String>) {
        for (label in labels) {
            val bytes = label.toByteArray(Charsets.UTF_8)
            out.write(bytes.size)
            out.write(bytes)
        }
        out.write(0)
    }

    private fun writeLenPrefixed(out: java.io.ByteArrayOutputStream, data: ByteArray) {
        writeU16(out, data.size)
        out.write(data)
    }

    private fun writeU16(out: java.io.ByteArrayOutputStream, v: Int) {
        out.write(v shr 8 and 0xff)
        out.write(v and 0xff)
    }

    private fun writeU32(out: java.io.ByteArrayOutputStream, v: Int) {
        out.write(v shr 24 and 0xff)
        out.write(v shr 16 and 0xff)
        out.write(v shr 8 and 0xff)
        out.write(v and 0xff)
    }

    private fun readU16(data: ByteArray, off: Int): Int =
        data[off].toInt() and 0xff shl 8 or (data[off + 1].toInt() and 0xff)

    private fun readName(data: ByteArray, start: Int): Pair<List<String>, Int>? {
        val labels = ArrayList<String>()
        var off = start
        var jumped = false
        var next = -1
        var hops = 0
        while (hops++ < 64) {
            if (off >= data.size) return null
            val len = data[off].toInt() and 0xff
            if (len == 0) {
                off += 1
                if (!jumped) next = off
                break
            }
            if (len and 0xc0 == 0xc0) {
                if (off + 1 >= data.size) return null
                val ptr = (len and 0x3f shl 8) or (data[off + 1].toInt() and 0xff)
                if (!jumped) next = off + 2
                off = ptr
                jumped = true
                continue
            }
            if (off + 1 + len > data.size) return null
            labels.add(String(data, off + 1, len, Charsets.UTF_8))
            off += 1 + len
        }
        if (next < 0) return null
        return labels to next
    }

    private companion object {
        const val SOCKET_PORT = 5353
        const val MDNS_GROUP_V6 = "ff02::fb"
        const val TTL_120 = 120
        const val TTL_4500 = 4500
    }
}
