package com.shilapi.diplay.lite

import android.os.Build

object Fe6Device {

    private val cached: Boolean by lazy { detect() }

    fun isFe6(): Boolean = cached

    fun describe(): String = fingerprint()

    private fun detect(): Boolean {
        val fp = fingerprint()
        return fp.contains("fe-6") ||
            fp.contains("fe6") ||
            fp.contains("xea406m") ||
            (fp.contains("ecarx") && fp.contains("mt"))
    }

    private fun fingerprint(): String {
        val parts = mutableListOf(
            Build.MODEL.orEmpty(),
            Build.DEVICE.orEmpty(),
            Build.BOARD.orEmpty(),
            Build.HARDWARE.orEmpty(),
            Build.PRODUCT.orEmpty(),
            Build.MANUFACTURER.orEmpty(),
            Build.BRAND.orEmpty(),
            prop("ro.product.model"),
            prop("ro.product.device"),
            prop("ro.build.product"),
            prop("ro.board.platform"),
        )
        return parts.filter { it.isNotEmpty() }.joinToString(" ").lowercase()
    }

    private fun prop(key: String): String = try {
        val clazz = Class.forName("android.os.SystemProperties")
        val get = clazz.getMethod("get", String::class.java)
        (get.invoke(null, key) as? String).orEmpty()
    } catch (_: Throwable) {
        ""
    }
}
