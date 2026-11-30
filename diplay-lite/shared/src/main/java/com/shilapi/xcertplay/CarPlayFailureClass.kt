package com.shilapi.xcertplay

import java.io.IOException

enum class CarPlayFailureClass(val wire: String) {
    BtNoResponse("bt-no-response"),
    ClaimBusy("claim-busy"),
    CredTimeout("cred-timeout"),
    TunnelTimeout("tunnel-timeout"),
    KeyframeStall("keyframe-stall"),
    Iap2Timeout("iap2-timeout"),
    Unknown("unknown"),
}

interface ClassifiedFailure {
    val failureClass: CarPlayFailureClass
}

class CarPlayClassifiedException(
    message: String,
    override val failureClass: CarPlayFailureClass,
    cause: Throwable? = null,
) : IOException(message, cause), ClassifiedFailure

fun Throwable.carPlayFailureClass(
    default: CarPlayFailureClass = CarPlayFailureClass.Unknown,
): CarPlayFailureClass {
    var current: Throwable? = this
    repeat(8) {
        val error = current ?: return default
        if (error is ClassifiedFailure && error.failureClass != CarPlayFailureClass.Unknown) {
            return error.failureClass
        }
        current = error.cause
    }
    return default
}
