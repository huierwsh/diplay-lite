package com.shilapi.xcertplay.transport

internal object LegacyUsbHostNative {
    val available: Boolean by lazy {
        runCatching { System.loadLibrary("usb_host_compat") }.isSuccess
    }

    external fun forceClaim(fileDescriptor: Int, interfaceId: Int): Int

    external fun setInterface(fileDescriptor: Int, interfaceId: Int, alternateSetting: Int): Int

    external fun setConfiguration(fileDescriptor: Int, configurationId: Int): Int

    external fun submitUrbProbe(fileDescriptor: Int, endpointAddress: Int): Int

    external fun portReset(fileDescriptor: Int): Int

    external fun releaseInterface(fileDescriptor: Int, interfaceNumber: Int): Int

    external fun restoreKernelDriver(fileDescriptor: Int, interfaceNumber: Int): Int

    external fun controlTransferErrno(
        fileDescriptor: Int,
        requestType: Int,
        request: Int,
        value: Int,
        index: Int,
        data: ByteArray,
        length: Int,
        timeoutMs: Int,
    ): Int
}
