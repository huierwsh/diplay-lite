package com.shilapi.diplay.lite

import android.app.Activity
import android.bluetooth.BluetoothAdapter
import android.content.Context
import android.content.Intent
import android.net.wifi.WifiManager
import android.provider.Settings
import android.widget.EditText
import android.widget.Toast
import com.shilapi.xcertplay.vehicle.BondedDevicesResolver

object SystemSettingsJumps {

    fun openWifiSettings(activity: Activity) {

        HotspotRecovery.onWlanJump(activity)

        val hotspotOn = try {
            val wifi = activity.applicationContext
                .getSystemService(Context.WIFI_SERVICE) as? WifiManager
            wifi != null && BootReceiver().wifiApState(wifi) == 13
        } catch (error: Throwable) {
            false
        }
        if (hotspotOn) {
            Toast.makeText(
                activity,
                "进入系统 WLAN 设置可能中断当前车机热点",
                Toast.LENGTH_LONG,
            ).show()
            LiteLog.log("ui", "Wi-Fi设置：提示可能中断热点（AP state=13）")
        }
        val attempts = listOf(
            "WLAN 设置页" to Intent(Settings.ACTION_WIFI_SETTINGS),
            "无线和网络设置" to Intent(Settings.ACTION_WIRELESS_SETTINGS),
        )
        for ((label, intent) in attempts) {
            try {
                activity.startActivity(intent)
                LiteLog.log("ui", "Wi-Fi设置：已打开$label")
                return
            } catch (error: Exception) {
                LiteLog.log("ui", "Wi-Fi设置：$label 不可用（${error.javaClass.simpleName}）")
            }
        }
        toast(activity, "本机无法打开 Wi-Fi 设置，请手动连接")
    }

    fun openBluetoothSettings(activity: Activity) {
        if (!LiteConfig.usbBtDongleOf(activity)) {
            startBluetoothSettings(activity)
            return
        }
        AppDialog.Builder(activity)
            .setTitle("打开系统蓝牙页？")
            .setMessage(
                "当前使用外置蓝牙。系统蓝牙页对应的是车机内置蓝牙（杰理模块），" +
                    "与外置 dongle 无关；本机框架蓝牙栈未编入内核，该页面不会产生蓝牙配对动作。",
            )
            .setNegativeButton("取消", null)
            .setPositiveButton("仍要打开") { _, _ -> startBluetoothSettings(activity) }
            .show()
    }

    private fun startBluetoothSettings(activity: Activity) {
        try {
            activity.startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
            LiteLog.log("ui", "蓝牙设置：已打开系统蓝牙页")
            return
        } catch (error: Exception) {
            LiteLog.log("ui", "蓝牙设置：直达失败（${error.javaClass.simpleName}）")
        }
        try {
            activity.startActivity(Intent(Settings.ACTION_SETTINGS))
        } catch (_: Exception) {
            toast(activity, "本机无法打开系统设置，请手动配对")
        }
    }

    fun showHotspotInfo(activity: Activity) {
        val config = LiteConfig.load(activity)
        val ssid = config.ssid.ifBlank { "（未设置，详见设置页）" }
        val password = config.password.ifBlank { "（未设置，详见设置页）" }
        LiteLog.log("ui", "热点信息：已弹出凭据提示（网络名与密码不落日志）")
        AppDialog.Builder(activity)
            .setTitle("检查 iPhone 是否连上车机热点")
            .setMessage(
                "热点名：$ssid\n密码：$password\n\n" +
                    "请在 iPhone 的「设置 → 无线局域网」里确认已经把该热点连上；" +
                    "连上后画面会自动恢复，不需要重开本应用。\n\n" +
                    "不要为了排查去改本机的系统 WLAN 设置——部分车机会在进入该页面时关掉热点。",
            )
            .setPositiveButton("知道了", null)
            .show()
    }

    fun openHotspotSettings(activity: Activity) {
        val attempts = listOf(
            "热点/网络共享页" to Intent().setClassName("com.android.settings", "com.android.settings.TetherSettings"),
            "热点/网络共享页（隐式）" to Intent("android.settings.TETHER_SETTINGS"),
            "无线和网络设置" to Intent(Settings.ACTION_WIRELESS_SETTINGS),
        )
        for ((label, intent) in attempts) {
            try {
                activity.startActivity(intent)
                LiteLog.log("ui", "热点设置：已打开$label")
                return
            } catch (error: Exception) {
                LiteLog.log("ui", "热点设置：$label 不可用（${error.javaClass.simpleName}）")
            }
        }
        toast(activity, "本机没有可直达的热点设置，请在系统设置里手动开启")
    }

    fun showIphonePickerDialog(activity: Activity, onPicked: (address: String, name: String) -> Unit) {
        val adapter: BluetoothAdapter? = try {
            BluetoothAdapter.getDefaultAdapter()
        } catch (_: Throwable) {
            null
        }
        if (adapter == null) {
            toast(activity, "本机没有蓝牙适配器，请手动输入地址")
            return
        }

        val entries = BondedDevicesResolver.resolve(adapter) { LiteLog.log("ui", it) }
        if (entries.isEmpty()) {
            LiteLog.log("ui", "蓝牙选择：无已配对设备（含 root 兜底）")
            toast(activity, "没有已配对的蓝牙设备，请先在系统设置里与 iPhone 配对")
        }
        val labels = ArrayList<String>(entries.size + 2)
        entries.forEach { labels.add("${it.name ?: "未知设备"}\n${it.address}") }
        labels.add("手动输入地址…")
        labels.add("清除选择（恢复自动）")
        AppDialog.Builder(activity)
            .setTitle("选择 iPhone 蓝牙设备")
            .setItems(labels.toTypedArray()) { _, which ->
                when {
                    which < entries.size -> onPicked(entries[which].address, entries[which].name ?: "")
                    which == entries.size -> promptManualBluetoothAddress(activity, onPicked)
                    else -> onPicked("", "")
                }
            }
            .show()
    }

    private fun promptManualBluetoothAddress(activity: Activity, onPicked: (address: String, name: String) -> Unit) {
        val current = LiteConfig.load(activity).bluetoothAddress
        val input = EditText(activity).apply {
            setSingleLine()
            hint = "AA:BB:CC:DD:EE:FF"
            setText(current)
        }
        AppDialog.Builder(activity)
            .setTitle("手动输入蓝牙地址")
            .setView(input)
            .setNegativeButton("取消", null)
            .setPositiveButton("确定") { _, _ ->
                onPicked(input.text.toString().trim().uppercase(), "")
            }
            .show()
    }

    private fun toast(activity: Activity, message: String) {
        Toast.makeText(activity, message, Toast.LENGTH_SHORT).show()
    }
}
