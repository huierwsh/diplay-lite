package com.shilapi.xcertplay.transport

import com.shilapi.xcertplay.CarPlayFailureClass
import com.shilapi.xcertplay.ClassifiedFailure
import java.io.IOException

sealed class IphoneUsbException(
    message: String,
    cause: Throwable? = null,
    override val failureClass: CarPlayFailureClass = CarPlayFailureClass.Unknown,
) : IOException(message, cause), ClassifiedFailure {
    class PermissionDenied(
        message: String,
        cause: Throwable? = null,
        failureClass: CarPlayFailureClass = CarPlayFailureClass.Unknown,
    ) : IphoneUsbException(message, cause, failureClass)

    class DeviceUnavailable(
        message: String,
        cause: Throwable? = null,
        failureClass: CarPlayFailureClass = CarPlayFailureClass.Unknown,
    ) : IphoneUsbException(message, cause, failureClass)

    class TimedOut(
        message: String,
        cause: Throwable? = null,
        failureClass: CarPlayFailureClass = CarPlayFailureClass.Unknown,
    ) : IphoneUsbException(message, cause, failureClass)

    class Protocol(
        message: String,
        failureClass: CarPlayFailureClass = CarPlayFailureClass.Unknown,
    ) : IphoneUsbException(message, failureClass = failureClass)
}
