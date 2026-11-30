package com.shilapi.xcertplay.orchestration

object ManualHotspotValidation {

    fun securityFor(passphrase: String): ManualHotspotSecurity =
        if (passphrase.isEmpty()) ManualHotspotSecurity.OPEN else ManualHotspotSecurity.WPA2

    fun validate(ssid: String, passphrase: String): String? = when {
        ssid.isBlank() -> "Enter the car hotspot name"
        ssid.encodeToByteArray().size > 32 -> "The hotspot name must be at most 32 bytes"
        '\u0000' in ssid || '\u0000' in passphrase -> "The name or password contains an invalid character"
        passphrase.isNotEmpty() && passphrase.length !in 8..63 -> "The hotspot password must be 8–63 characters"
        else -> null
    }
}
