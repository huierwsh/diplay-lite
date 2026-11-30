package com.shilapi.xcertplay.network

import android.content.Context
import android.net.wifi.WifiManager
import java.net.Inet4Address
import java.net.NetworkInterface

object CarHotspotStatus {
    private const val WIFI_AP_STATE_ENABLED = 13

    fun isEnabled(context: Context): Boolean? {
        val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return null
        return runCatching {
            WifiManager::class.java.getMethod("getWifiApState").invoke(wifi) as Int == WIFI_AP_STATE_ENABLED
        }.recoverCatching {
            WifiManager::class.java.getMethod("isWifiApEnabled").invoke(wifi) as Boolean
        }.getOrNull()
    }

    fun rawState(context: Context): Int? {
        val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return null
        return runCatching {
            WifiManager::class.java.getMethod("getWifiApState").invoke(wifi) as Int
        }.getOrNull()
    }

    fun rawStateLabel(state: Int?): String = when (state) {
        10 -> "disabling"
        11 -> "disabled"
        12 -> "enabling"
        13 -> "enabled"
        null -> "unknown"
        else -> "unmapped"
    }

    fun hasDedicatedApInterface(): Boolean = runCatching {
        NetworkInterface.getNetworkInterfaces().asSequence()
            .filter { it.isUp }
            .any { iface ->
                val name = iface.name.lowercase()
                val apNamed = name.startsWith("ap") || name.startsWith("swlan") ||
                    name.startsWith("softap") || name.startsWith("swla")
                apNamed && iface.inetAddresses.asSequence().any { addr ->
                    addr is Inet4Address && !addr.isLoopbackAddress
                }
            }
    }.getOrDefault(false)
}
