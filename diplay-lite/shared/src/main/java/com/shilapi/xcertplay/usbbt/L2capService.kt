package com.shilapi.xcertplay.usbbt

internal interface L2capService {

    fun open(channel: L2capLayer.Channel): L2capChannelHandler?
}
