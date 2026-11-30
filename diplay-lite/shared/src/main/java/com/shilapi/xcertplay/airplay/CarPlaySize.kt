package com.shilapi.xcertplay.airplay

enum class CarPlaySize(val label: String, val widthMillimeters: Int) {
    LARGE("大", 250),
    MEDIUM("中", 300),
    SMALL("小", 350);

    companion object {
        val DEFAULT = MEDIUM

        fun fromWidthMillimeters(millimeters: Int): CarPlaySize =
            values().minBy { kotlin.math.abs(it.widthMillimeters - millimeters) }
    }
}
