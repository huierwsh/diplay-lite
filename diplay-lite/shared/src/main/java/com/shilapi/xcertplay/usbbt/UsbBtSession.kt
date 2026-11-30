package com.shilapi.xcertplay.usbbt

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.os.Build
import android.util.Log

internal object UsbBtSession {
    const val TAG = "DiPlayUsbBt"
    const val PERMISSION_ACTION = "com.shilapi.xcertplay.usbbt.USB_PERMISSION"

    fun manager(context: Context): UsbManager? =
        context.applicationContext.getSystemService(Context.USB_SERVICE) as? UsbManager

    fun findDongle(manager: UsbManager): UsbDevice? =
        manager.deviceList.values.firstOrNull { hciInterface(it) != null }

    fun hciInterface(device: UsbDevice): UsbInterface? {
        for (i in 0 until device.interfaceCount) {
            val iface = device.getInterface(i)
            if (iface.interfaceClass == 0xe0 && iface.interfaceSubclass == 1 && iface.interfaceProtocol == 1 &&
                interruptInEndpoint(iface) != null
            ) {
                return iface
            }
        }
        val wholeDevice =
            device.deviceClass == 0xe0 && device.deviceSubclass == 1 && device.deviceProtocol == 1
        if (wholeDevice && device.interfaceCount > 0 && interruptInEndpoint(device.getInterface(0)) != null) {
            return device.getInterface(0)
        }
        return null
    }

    private fun interruptInEndpoint(iface: UsbInterface): UsbEndpoint? {
        for (i in 0 until iface.endpointCount) {
            val ep = iface.getEndpoint(i)
            if (ep.type == UsbConstants.USB_ENDPOINT_XFER_INT && ep.direction == UsbConstants.USB_DIR_IN) {
                return ep
            }
        }
        return null
    }

    fun deviceLabel(device: UsbDevice): String {
        val base = "%04x:%04x".format(device.vendorId, device.productId)
        if (Build.VERSION.SDK_INT >= 21) {
            val name = device.productName
            if (!name.isNullOrBlank()) return "$base ($name)"
        }
        return base
    }

    fun hasPermission(context: Context, device: UsbDevice): Boolean =
        try {
            manager(context)?.hasPermission(device) == true
        } catch (_: Throwable) {
            false
        }

    fun awaitPermission(context: Context, device: UsbDevice, timeoutMillis: Long): Boolean {
        val app = context.applicationContext
        val usb = manager(app) ?: return false
        val latch = java.util.concurrent.CountDownLatch(1)
        var granted = false
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, intent: Intent) {
                granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                Log.i(TAG, "usb permission granted=$granted device=${deviceLabel(device)}")
                try {
                    app.unregisterReceiver(this)
                } catch (_: Throwable) {
                }
                latch.countDown()
            }
        }
        val filter = IntentFilter(PERMISSION_ACTION)
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                app.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                app.registerReceiver(receiver, filter)
            }
        } catch (e: Throwable) {
            Log.w(TAG, "permission receiver register failed: ${e.javaClass.simpleName}")
        }

        val flags = PendingIntent.FLAG_UPDATE_CURRENT or
            (
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    PendingIntent.FLAG_MUTABLE
                } else {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0
                }
            )
        val pi = PendingIntent.getBroadcast(
            app,
            0,
            Intent(PERMISSION_ACTION).setPackage(app.packageName),
            flags,
        )
        usb.requestPermission(device, pi)
        Log.i(TAG, "usb permission requested for ${deviceLabel(device)} (await ${timeoutMillis}ms)")
        val done = try {
            latch.await(timeoutMillis, java.util.concurrent.TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            false
        }
        if (!done) {
            Log.w(TAG, "usb permission wait timeout (${timeoutMillis}ms) — ROM 未弹窗或用户未响应")
            try {
                app.unregisterReceiver(receiver)
            } catch (_: Throwable) {
            }
            return false
        }

        val ok = granted && hasPermission(app, device)
        Log.i(TAG, "usb permission final ok=$ok (granted=$granted, hasPermission=${hasPermission(app, device)})")
        return ok
    }
}
