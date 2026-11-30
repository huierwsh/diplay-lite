package com.shilapi.diplay.lite

import android.content.Context
import android.os.Build
import java.util.Locale
import java.util.UUID

object DeviceCode {
    const val UNKNOWN = "unknown"

    private const val ROM_FINGERPRINT_MAX = 20

    private val ROM_UNSAFE = Regex("[^a-z0-9-]")

    private val ROM_DASH_RUN = Regex("-{2,}")

    private const val PREFS_NAME = "diplay_device"
    private const val KEY_INSTANCE_ID = "install_instance_id"

    private val INSTANCE_ID_PATTERN = Regex("[0-9a-f]{8}")

    private val INSTANCE_LOCK = Any()

    @Volatile
    private var appContext: Context? = null

    @Volatile
    var initialized: Boolean = false
        private set

    @Volatile
    private var cachedInstanceId: String? = null

    @Volatile
    private var ephemeralInstanceId: String? = null

    @Volatile
    private var warnedNotInitialized = false

    fun initialize(context: Context) {
        appContext = context.applicationContext
        initialized = true
    }

    fun of(): String = romFingerprint() + "-" + instanceId()

    fun describe(): String = of()

    private fun instanceId(): String {
        cachedInstanceId?.let { return it }
        synchronized(INSTANCE_LOCK) {
            cachedInstanceId?.let { return it }
            val context = appContext
            if (context == null) {
                val ephemeral = ephemeralInstanceId ?: newInstanceId().also { ephemeralInstanceId = it }
                if (!warnedNotInitialized) {
                    warnedNotInitialized = true
                    LiteLog.log("app", "DeviceCode warn: not initialized, ephemeral instance id")
                }
                return ephemeral
            }
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val saved = prefs.getString(KEY_INSTANCE_ID, null)
            val instance = if (saved != null && INSTANCE_ID_PATTERN.matches(saved)) {
                saved
            } else {
                newInstanceId().also { prefs.edit().putString(KEY_INSTANCE_ID, it).apply() }
            }
            cachedInstanceId = instance
            return instance
        }
    }

    private fun newInstanceId(): String = UUID.randomUUID().toString().replace("-", "").take(8)

    private fun romFingerprint(): String {
        val display = runCatching { Build.DISPLAY }.getOrNull().orEmpty()
        val incremental = runCatching { Build.VERSION.INCREMENTAL }.getOrNull().orEmpty()
        val raw = if (isUsableRomValue(display)) display else incremental
        val normalized = raw.lowercase(Locale.US)
            .replace(ROM_UNSAFE, "")
            .replace(ROM_DASH_RUN, "-")
            .trim('-')
        return normalized.take(ROM_FINGERPRINT_MAX).trimEnd('-').ifEmpty { UNKNOWN }
    }

    private fun isUsableRomValue(value: String): Boolean =
        value.isNotBlank() && value.trim().lowercase(Locale.US) != UNKNOWN
}
