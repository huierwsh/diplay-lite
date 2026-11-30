package com.shilapi.xcertplay.network

import android.util.Log
import com.shilapi.xcertplay.airplay.AirPlayConfig
import com.shilapi.xcertplay.airplay.AirPlayIdentity
import java.io.Closeable
import java.net.InetAddress
import java.util.concurrent.atomic.AtomicBoolean
import javax.jmdns.JmDNS
import javax.jmdns.ServiceInfo

class WiredBonjourAdvertiser(
    private val bindAddress: InetAddress,
    private val config: AirPlayConfig,
    private val identity: AirPlayIdentity,
    private val onDiagnostic: (String) -> Unit = {},
) : Closeable {
    private val started = AtomicBoolean(false)
    @Volatile
    private var dns: JmDNS? = null

    fun start() {
        check(started.compareAndSet(false, true)) { "wired bonjour already started" }
        Thread({
            try {
                val mdns = JmDNS.create(bindAddress, "carplay-wired-${config.deviceId.replace(":", "")}")
                dns = mdns
                val txt = CarPlayBonjourProtocol.airPlayTxtRecords(config, identity)
                mdns.registerService(
                    ServiceInfo.create(
                        "_airplay._tcp.local.", config.deviceName, config.port, 0, 0, txt,
                    ),
                )
                val raopName = "${config.deviceId.replace(":", "")}@${config.deviceName}"
                mdns.registerService(
                    ServiceInfo.create(
                        "_raop._tcp.local.", raopName, config.port, 0, 0, txt,
                    ),
                )
                onDiagnostic("wired bonjour registered on $bindAddress port=${config.port} (airplay+raop)")
            } catch (error: Exception) {

                Log.w(TAG, "wired bonjour start failed", error)
                onDiagnostic(
                    "wired bonjour start failed (non-fatal): ${error.javaClass.simpleName}: ${error.message}",
                )
                runCatching { dns?.close() }
                dns = null
            }
        }, "wired-bonjour").apply {
            isDaemon = true
            start()
        }
    }

    override fun close() {
        val mdns = dns ?: return
        dns = null

        Thread({
            runCatching { mdns.unregisterAllServices() }
            runCatching { mdns.close() }
        }, "wired-bonjour-stop").apply {
            isDaemon = true
            start()
        }
    }

    private companion object {
        const val TAG = "xcertplay-usb"
    }
}
