package com.shilapi.xcertplay.transport

import android.annotation.TargetApi
import android.hardware.usb.UsbConfiguration
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.os.Build
import java.io.File

object NcmFunctionDiscovery {
    const val CONTROL_CLASS = 0x02
    const val CONTROL_SUBCLASS = 0x0d
    const val DATA_CLASS = 0x0a
    const val APPLE_ETHERNET_CLASS = 0xff
    const val APPLE_ETHERNET_SUBCLASS = 0xfd
    const val APPLE_ETHERNET_PROTOCOL = 0x01
    const val DATA_ALTERNATE_SETTING = 1

    data class NcmFunction(
        val control: UsbInterface,
        val data: UsbInterface,
        val statusIn: UsbEndpoint?,
        val bulkIn: UsbEndpoint,
        val bulkOut: UsbEndpoint,

        val kernelAligned: Boolean = false,
    )

    fun find(configuration: UsbConfiguration): NcmFunction? {
        return findCdcNcmCandidates(configuration).firstOrNull()
    }

    fun findLegacy(device: UsbDevice): NcmFunction? {
        val interfaces = (0 until device.interfaceCount).map(device::getInterface)
        val control = interfaces.firstOrNull {
            it.interfaceClass == CONTROL_CLASS && it.interfaceSubclass == CONTROL_SUBCLASS
        } ?: interfaces.firstOrNull {
            it.interfaceClass == APPLE_ETHERNET_CLASS &&
                it.interfaceSubclass == APPLE_ETHERNET_SUBCLASS &&
                it.interfaceProtocol == APPLE_ETHERNET_PROTOCOL
        } ?: return null
        val data = interfaces
            .filter { it.interfaceClass == DATA_CLASS && bulkEndpoints(it) != null }
            .minByOrNull { if (alternateSetting(it) == DATA_ALTERNATE_SETTING) 0 else 1 }
            ?: return null
        val endpoints = bulkEndpoints(data) ?: return null
        val statusIn = (0 until control.endpointCount)
            .map(control::getEndpoint)
            .singleOrNull {
                it.direction == UsbConstants.USB_DIR_IN &&
                    it.type == UsbConstants.USB_ENDPOINT_XFER_INT
            }
        return NcmFunction(control, data, statusIn, endpoints.first, endpoints.second)
    }

    fun find(device: UsbDevice, configuration: UsbConfiguration?, avoidControlId: Int? = null): NcmFunction? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP && configuration != null) {
            val candidates = findCdcNcmCandidates(configuration)
            when {
                candidates.isEmpty() -> null
                candidates.size == 1 -> candidates[0]
                else -> {
                    val bound = boundControlIds(device, configuration.id)
                    candidates.sortedWith(
                        compareBy(
                            { if (bound?.contains(it.control.id) == true) 0 else 1 },
                            { if (it.control.id == avoidControlId) 1 else 0 },
                        ),
                    ).first()
                }
            }
        } else {

            findLegacy(device)
        }

    fun findKernelAligned(device: UsbDevice, rawDescriptors: ByteArray?): NcmFunction? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) return null
        if (rawDescriptors == null || rawDescriptors.size < 18 + 9) return null
        return try {
            val root = File("/sys/bus/usb/devices")
            val vendor = "%04x".format(device.vendorId)
            val product = "%04x".format(device.productId)
            val dirs = root.listFiles() ?: return null
            val devDir = dirs.firstOrNull { dir ->
                !dir.name.contains(":") &&
                    runCatching {
                        File(dir, "idVendor").readText().trim().equals(vendor, ignoreCase = true) &&
                            File(dir, "idProduct").readText().trim().equals(product, ignoreCase = true)
                    }.getOrDefault(false)
            } ?: return null
            val kernelConfig = File(devDir, "bConfigurationValue").readText().trim().toIntOrNull()
                ?: return null

            val raw = rawDescriptors
            var off = 18
            var cfgVal = -1
            var curIface = -1
            var ctrlId = -1
            var statusAddr = -1
            var dataId = -1
            var inAddr = -1
            var outAddr = -1
            var ctrlIdHit = -1
            var statusAddrHit = -1
            var dataIdHit = -1
            var inAddrHit = -1
            var outAddrHit = -1
            while (off + 2 <= raw.size) {
                val len = raw[off].toInt() and 0xff
                if (len < 2 || off + len > raw.size) break
                when (raw[off + 1].toInt() and 0xff) {
                    0x02 -> if (len >= 9) {
                        if (cfgVal == kernelConfig && ctrlId >= 0 && dataId >= 0 && inAddr >= 0) {
                            ctrlIdHit = ctrlId; statusAddrHit = statusAddr
                            dataIdHit = dataId; inAddrHit = inAddr; outAddrHit = outAddr
                        }
                        cfgVal = raw[off + 5].toInt() and 0xff
                        curIface = -1; ctrlId = -1; statusAddr = -1
                        dataId = -1; inAddr = -1; outAddr = -1
                    }
                    0x04 -> if (len >= 9) {
                        curIface = raw[off + 2].toInt() and 0xff
                        val cls = raw[off + 5].toInt() and 0xff
                        val sub = raw[off + 6].toInt() and 0xff
                        if (cfgVal == kernelConfig) {
                            if (cls == CONTROL_CLASS && sub == CONTROL_SUBCLASS && ctrlId < 0) ctrlId = curIface
                            if (cls == DATA_CLASS && dataId < 0) dataId = curIface
                        }
                    }
                    0x05 -> if (len >= 7 && cfgVal == kernelConfig) {
                        val addr = raw[off + 2].toInt() and 0xff
                        val epType = raw[off + 3].toInt() and 0x03
                        when {
                            epType == 2 && (addr and 0x80) != 0 && curIface == dataId && inAddr < 0 -> inAddr = addr
                            epType == 2 && (addr and 0x80) == 0 && curIface == dataId && outAddr < 0 -> outAddr = addr
                            epType == 3 && (addr and 0x80) != 0 && curIface == ctrlId && statusAddr < 0 -> statusAddr = addr
                        }
                    }
                }
                off += len
            }
            if (cfgVal == kernelConfig && ctrlId >= 0 && dataId >= 0 && inAddr >= 0) {
                ctrlIdHit = ctrlId; statusAddrHit = statusAddr
                dataIdHit = dataId; inAddrHit = inAddr; outAddrHit = outAddr
            }
            if (ctrlIdHit < 0 || dataIdHit < 0 || inAddrHit < 0) return null
            val allIfs = (0 until device.interfaceCount).map(device::getInterface)
            val control = allIfs.firstOrNull { it.id == ctrlIdHit } ?: return null
            val data = allIfs.firstOrNull { it.id == dataIdHit } ?: return null
            var bulkIn: UsbEndpoint? = null
            var bulkOut: UsbEndpoint? = null
            var statusIn: UsbEndpoint? = null
            for (iface in allIfs) {
                for (i in 0 until iface.endpointCount) {
                    val ep = iface.getEndpoint(i)
                    if (ep.address == inAddrHit &&
                        ep.direction == UsbConstants.USB_DIR_IN &&
                        ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK
                    ) bulkIn = ep
                    if (outAddrHit >= 0 &&
                        ep.address == outAddrHit &&
                        ep.direction == UsbConstants.USB_DIR_OUT &&
                        ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK
                    ) bulkOut = ep
                    if (statusAddrHit > 0 &&
                        ep.address == statusAddrHit &&
                        ep.direction == UsbConstants.USB_DIR_IN &&
                        ep.type == UsbConstants.USB_ENDPOINT_XFER_INT
                    ) statusIn = ep
                }
            }
            bulkIn ?: return null
            bulkOut ?: return null
            NcmFunction(control, data, statusIn, bulkIn, bulkOut, kernelAligned = true)
        } catch (_: Throwable) {
            null
        }
    }

    private fun alternateSetting(usbInterface: UsbInterface): Int =
        if (Build.VERSION.SDK_INT >= 24) usbInterface.alternateSetting else -1

    private fun findCdcNcm(configuration: UsbConfiguration): NcmFunction? {
        return findCdcNcmCandidates(configuration).firstOrNull()
    }

    private fun findCdcNcmCandidates(configuration: UsbConfiguration): List<NcmFunction> {
        val entries = interfaces(configuration)
        val consumedData = HashSet<Int>()
        val candidates = mutableListOf<NcmFunction>()
        for ((index, control) in entries.withIndex()) {
            if (control.interfaceClass != CONTROL_CLASS || control.interfaceSubclass != CONTROL_SUBCLASS) continue
            val dataEntry = entries.withIndex().firstOrNull { (i, iface) ->
                i > index && i !in consumedData &&
                    iface.interfaceClass == DATA_CLASS && bulkEndpoints(iface) != null
            } ?: continue
            consumedData.add(dataEntry.index)
            val endpoints = bulkEndpoints(dataEntry.value) ?: continue
            val statusIn = (0 until control.endpointCount)
                .map(control::getEndpoint)
                .singleOrNull {
                    it.direction == UsbConstants.USB_DIR_IN &&
                        it.type == UsbConstants.USB_ENDPOINT_XFER_INT
                }
            candidates.add(NcmFunction(control, dataEntry.value, statusIn, endpoints.first, endpoints.second))
        }
        return candidates
    }

    private fun boundControlIds(device: UsbDevice, configId: Int): Set<Int>? {
        return try {
            val root = File("/sys/bus/usb/devices")
            val vendor = "%04x".format(device.vendorId)
            val product = "%04x".format(device.productId)
            val dirs = root.listFiles() ?: return null
            val deviceNames = dirs.filter { dir ->
                !dir.name.contains(":") &&
                    runCatching {
                        File(dir, "idVendor").readText().trim().equals(vendor, ignoreCase = true) &&
                            File(dir, "idProduct").readText().trim().equals(product, ignoreCase = true)
                    }.getOrDefault(false)
            }.map { it.name }.toSet()
            if (deviceNames.isEmpty()) return null
            val bound = HashSet<Int>()
            val pattern = Regex("^(.+):(\\d+)\\.(\\d+)$")
            for (dir in dirs) {
                val match = pattern.find(dir.name) ?: continue
                if (match.groupValues[1] !in deviceNames) continue
                if (match.groupValues[2].toIntOrNull() != configId) continue
                val interfaceId = match.groupValues[3].toIntOrNull() ?: continue
                if (File(dir, "driver").exists()) bound.add(interfaceId)
            }
            bound
        } catch (error: Throwable) {
            null
        }
    }

    @TargetApi(21)
    private fun interfaces(configuration: UsbConfiguration): List<UsbInterface> =
        (0 until configuration.interfaceCount).map(configuration::getInterface)

    private fun bulkEndpoints(usbInterface: UsbInterface): Pair<UsbEndpoint, UsbEndpoint>? {
        val endpoints = (0 until usbInterface.endpointCount).map(usbInterface::getEndpoint)
        val input = endpoints.singleOrNull {
            it.direction == UsbConstants.USB_DIR_IN && it.type == UsbConstants.USB_ENDPOINT_XFER_BULK
        }
        val output = endpoints.singleOrNull {
            it.direction == UsbConstants.USB_DIR_OUT && it.type == UsbConstants.USB_ENDPOINT_XFER_BULK
        }
        return if (input != null && output != null) input to output else null
    }
}
