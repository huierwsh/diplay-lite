package com.shilapi.xcertplay.usbbt

internal interface L2capChannelHandler {
    fun onClosed(channel: L2capLayer.Channel)

    fun onData(channel: L2capLayer.Channel, data: ByteArray)
}
