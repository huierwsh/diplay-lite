package com.shilapi.xcertplay.network

import android.os.Build
import android.util.Log
import com.shilapi.xcertplay.airplay.AirPlayConfig
import com.shilapi.xcertplay.airplay.AirPlayIdentity
import com.shilapi.xcertplay.airplay.AirPlayMediaHandler
import com.shilapi.xcertplay.airplay.AirPlaySession
import com.shilapi.xcertplay.airplay.AirPlaySessionListener
import com.shilapi.xcertplay.airplay.PairingStore
import com.shilapi.xcertplay.diag.boundedTrace
import com.shilapi.xcertplay.mfi.MfiAuthenticator
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class AirPlayTcpServer {

    sealed class AttachResult {

        data class Started(val port: Int) : AttachResult() { override fun toString() = "Started(port=$port)" }
        object AlreadyStarted : AttachResult() { override fun toString() = "AlreadyStarted" }
        data class Failed(val message: String) : AttachResult()
    }

    private data class AirPlayAttachment(
        val address: InetAddress,
        val config: AirPlayConfig,
        val identity: AirPlayIdentity,
        val pairings: PairingStore,
        val mfi: MfiAuthenticator?,
        val listener: AirPlaySessionListener,
        val media: AirPlayMediaHandler,

        val handshakeIdleTimeoutMillis: Int,
    )

    private val active = AtomicBoolean(false)
    private val sessionsLock = Any()
    private val sessions = mutableSetOf<AirPlaySession>()
    @Volatile private var attachment: AirPlayAttachment? = null
    private var serverSocket: ServerSocket? = null
    private var attachGeneration = 0
    private val acceptedConnections = AtomicInteger(0)

    fun acceptedConnectionCount(): Int = acceptedConnections.get()

    @Synchronized
    fun attach(
        bindAddress: InetAddress,
        config: AirPlayConfig,
        identity: AirPlayIdentity,
        pairings: PairingStore,
        mfi: MfiAuthenticator?,
        listener: AirPlaySessionListener,
        media: AirPlayMediaHandler,

        handshakeIdleTimeoutMillis: Int = 0,
    ): AttachResult {
        if (active.get()) {
            Log.i(TAG, "replacing stale wireless attachment")
            releaseLocked()
        }
        active.set(true)
        return try {
            val boundPort = startAirPlayServer(
                AirPlayAttachment(
                    bindAddress,
                    config,
                    identity,
                    pairings,
                    mfi,
                    listener,
                    media,
                    handshakeIdleTimeoutMillis,
                ),
            )
            AttachResult.Started(boundPort)
        } catch (error: Exception) {
            releaseLocked()
            AttachResult.Failed(error.message ?: error.javaClass.simpleName)
        }
    }

    @Synchronized
    fun detach() {
        releaseLocked()
    }

    fun isAttached(): Boolean = active.get() && attachment != null

    private fun startAirPlayServer(
        replacement: AirPlayAttachment,
    ): Int {
        var lastError: IOException? = null

        fun bindOnce(port: Int): ServerSocket? {
            val server = ServerSocket()

            server.reuseAddress = true
            return try {
                server.bind(InetSocketAddress(replacement.address, port))
                server
            } catch (error: IOException) {
                runCatching { server.close() }
                lastError = error
                Log.w(TAG, "airplay bind $port failed: ${error.message}")

                runCatching { releaseLocked() }
                null
            }
        }

        fun startAcceptLoop(server: ServerSocket, port: Int): Int {

            attachment = replacement.copy(config = replacement.config.copy(port = port))
            serverSocket = server

            active.set(true)
            val generation = ++attachGeneration
            Thread(
                { acceptLoop(generation, server) },
                "airplay-accept",
            ).apply {
                isDaemon = true
                start()
            }
            return port
        }

        val preferred = replacement.config.port
        for (attempt in 1..BIND_ATTEMPTS) {
            val server = bindOnce(preferred)
            if (server != null) {
                if (attempt > 1) Log.i(TAG, "airplay bind $preferred recovered on attempt $attempt")
                return startAcceptLoop(server, preferred)
            }
            if (attempt < BIND_ATTEMPTS) {
                try {
                    Thread.sleep(BIND_RETRY_MILLIS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                }
            }
        }

        val occupied = occupiedListenPorts()
        Log.w(
            TAG,
            "airplay port $preferred occupied; LISTEN ports on host: " +
                occupied.sorted().joinToString(",").ifEmpty { "(unreadable)" },
        )
        for (candidate in (preferred + 1)..(preferred + PORT_FALLBACK_RANGE)) {
            if (candidate in occupied) continue
            val server = bindOnce(candidate)
            if (server != null) {
                Log.i(TAG, "airplay fallback bound to $candidate (preferred $preferred occupied)")
                return startAcceptLoop(server, candidate)
            }
        }

        runCatching {
            val server = ServerSocket()
            server.reuseAddress = true
            server.bind(InetSocketAddress(replacement.address, 0))
            val port = server.localPort
            Log.w(TAG, "airplay ephemeral fallback bound to $port (all candidates occupied)")
            return startAcceptLoop(server, port)
        }.getOrElse { error ->
            lastError = IOException(lastError?.message ?: error.message, error)
        }

        active.set(false)
        throw IOException(
            "AirPlay 监听端口 $preferred 绑定失败（重试${BIND_ATTEMPTS}次+回退" +
                "${preferred + 1}..${preferred + PORT_FALLBACK_RANGE}+随机端口均失败）：" +
                "${lastError?.message}；占用诊断 ${tcpPortOwners(preferred)}",
            lastError,
        )
    }

    private fun occupiedListenPorts(): Set<Int> = buildSet {
        for (table in listOf("/proc/net/tcp", "/proc/net/tcp6")) {
            val lines = runCatching { File(table).readLines() }.getOrNull() ?: continue
            for (line in lines.drop(1)) {
                val parts = line.trim().split(Regex("\\s+"))
                if (parts.size > 3 && parts[3] == "0A") {
                    val portHex = parts[1].substringAfterLast(':')
                    val port = portHex.toIntOrNull(16)
                    if (port != null && port > 0) add(port)
                }
            }
        }
    }

    private fun tcpPortOwners(port: Int): String = runCatching {
        val wanted = String.format("%04X", port)
        val found = StringBuilder()
        for (table in listOf("/proc/net/tcp", "/proc/net/tcp6")) {
            val lines = runCatching { File(table).readLines() }.getOrNull() ?: continue
            for (line in lines.drop(1)) {
                val parts = line.trim().split(Regex("\\s+"))
                if (parts.size > 9 && parts[1].endsWith(":$wanted")) {
                    val inode = parts[9]
                    found.append("[")
                    if (table.endsWith("6")) found.append("IPv6 ")
                    found.append(parts[1]).append(" state=").append(parts[3]).append(" inode=").append(inode)
                    socketOwner(inode)?.let { found.append(' ').append(it) }
                    found.append("]")
                }
            }
        }
        if (found.isEmpty()) "(无占用记录)" else found.toString()
    }.getOrElse { "诊断不可用" }

    private fun socketOwner(inode: String): String? {
        val target = "socket:[$inode]"
        val pids = File("/proc").listFiles { file -> file.name.all { it in '0'..'9' } } ?: return null
        for (pidDir in pids) {
            val fds = runCatching { File(pidDir, "fd").listFiles() }.getOrNull() ?: continue
            for (fd in fds) {
                if (readLink(fd) != target) continue
                val name = runCatching {
                    File(pidDir, "cmdline").readBytes().toString(Charsets.UTF_8).substringBefore('\u0000').trim()
                }.getOrNull()?.ifEmpty { null }
                    ?: runCatching { File(pidDir, "comm").readText().trim() }.getOrNull()?.ifEmpty { null }
                    ?: "(进程名不可读)"
                val self = if (pidDir.name.toIntOrNull() == android.os.Process.myPid()) "（本应用进程）" else ""
                return "pid=${pidDir.name} name=$name$self"
            }
        }
        return null
    }

    private fun readLink(file: File): String? = try {
        if (Build.VERSION.SDK_INT >= 21) {
            android.system.Os.readlink(file.absolutePath)
        } else {
            val os = Class.forName("libcore.io.Libcore").getField("os").get(null)
            os?.javaClass?.methods?.firstOrNull { it.name == "readlink" }
                ?.invoke(os, file.absolutePath) as? String
        }
    } catch (_: Throwable) {
        null
    }

    private fun acceptLoop(
        generation: Int,
        server: ServerSocket,
    ) {
        try {
            while (active.get()) {
                val socket: Socket = server.accept()
                acceptedConnections.incrementAndGet()
                Log.i(TAG, "airplay connection accepted from ${socket.remoteSocketAddress}")
                socket.tcpNoDelay = true
                socket.keepAlive = true
                socket.setSoLinger(true, 0)
                val accepted = synchronized(this) {
                    if (!active.get()) {
                        socket.close()
                        return
                    }
                    val current = attachment
                    if (current == null) {
                        socket.close()
                        return
                    }
                    Pair(
                        AirPlaySession(
                            socket = socket,
                            config = current.config,
                            identity = current.identity,
                            pairings = current.pairings,
                            mfi = current.mfi,
                            listener = object : AirPlaySessionListener by current.listener {
                                override fun onSessionEnded(session: AirPlaySession) {
                                    removeSession(session)
                                    current.listener.onSessionEnded(session)
                                }
                            },
                            media = current.media,
                            handshakeIdleTimeoutMillis = current.handshakeIdleTimeoutMillis,
                        ).also(::addSession),
                        current.listener,
                    )
                }

                runCatching { accepted.second.onControlConnectionAccepted(accepted.first) }
                accepted.first.start()
            }
        } catch (error: IOException) {
            if (active.get()) {
                attachment?.listener?.let { onTransportError(generation, it, error) }
            }
        }
    }

    private fun addSession(session: AirPlaySession) {
        synchronized(sessionsLock) { sessions.add(session) }
    }

    private fun removeSession(session: AirPlaySession?) {
        if (session == null) return
        synchronized(sessionsLock) { sessions.remove(session) }
    }

    private fun closeSessionsLocked() {
        synchronized(sessionsLock) {
            sessions.toList().forEach { session ->
                try {
                    session.close()
                } catch (error: Exception) {
                    Log.w(TAG, "AirPlay session replacement failed", error)
                }
            }
            sessions.clear()
        }
    }

    private fun onTransportError(
        generation: Int,
        listener: AirPlaySessionListener,
        error: Throwable,
    ) {
        val message = error.message ?: error.javaClass.simpleName
        Log.e(TAG, "CarPlay transport stopped: $message | ${error.boundedTrace()}")
        Thread(
            {
                synchronized(this) {
                    if (generation != attachGeneration) return@Thread
                    releaseLocked()
                }
                listener.onTransportError(message)
            },
            "airplay-teardown",
        ).apply {
            isDaemon = true
            start()
        }
    }

    private fun releaseLocked() {
        attachGeneration += 1
        active.set(false)
        attachment = null
        serverSocket?.close()
        serverSocket = null
        closeSessionsLocked()
    }

    companion object {
        private const val TAG = "xcertplay-airplay"
        private const val BIND_ATTEMPTS = 3
        private const val BIND_RETRY_MILLIS = 500L

        private const val PORT_FALLBACK_RANGE = 10
    }
}
