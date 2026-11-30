package com.shilapi.xcertplay.transport

import android.hardware.usb.UsbDeviceConnection
import java.io.File
import java.io.IOException
import java.net.Inet6Address
import java.net.NetworkInterface
import java.util.Locale

enum class KernelNcmFailure(val reason: String, val failureClass: String) {

    NATIVE_LIBRARY_MISMATCH(
        "usb host native library missing or symbol mismatch (build problem)",
        "build",
    ),

    KERNEL_DRIVER_MISSING(
        "kernel has no usable cdc_ncm driver (machine limitation)",
        "machine",
    ),

    INTERFACE_NOT_UP("kernel NCM interface did not come up", "machine"),

    NO_IPV6("kernel NCM interface has no link-local IPv6 address", "machine"),

    PERMISSION("cannot read kernel network state", "runtime"),

    INVALID_INTERFACE("kernel NCM interface state is invalid", "machine"),

    TIMEOUT("timed out waiting for the kernel NCM interface", "machine"),
}

class KernelNcmException(
    val failure: KernelNcmFailure,
    val detail: String,
) : IOException("${failure.reason}: $detail") {

    val reasonText: String get() = "${failure.reason}: $detail"
}

data class KernelNcmInterface(
    val name: String,

    val address: Inet6Address,

    val mac: String,
) {

    val addressWithoutScope: String = formatIpv6Literal(address.address)

    val addressWithScope: String get() = "$addressWithoutScope%$name"

    val macBytes: ByteArray =
        mac.split(':').map { it.toInt(16).toByte() }.toByteArray()
}

object KernelNcmProbe {
    private const val POLL_MILLIS = 250L
    private const val DEFAULT_TIMEOUT_MILLIS = 20_000L
    private const val CDC_NCM_DRIVER = "cdc_ncm"
    private val MAC_PATTERN = Regex("[0-9a-f]{2}(:[0-9a-f]{2}){5}")

    fun restoreAndAwait(
        connection: UsbDeviceConnection,
        controlInterfaceId: Int,
        timeoutMillis: Long = DEFAULT_TIMEOUT_MILLIS,
        onDiagnostic: (String) -> Unit = {},
        isCancelled: () -> Boolean = { false },
    ): KernelNcmInterface {
        val driverDir = File("/sys/bus/usb/drivers/$CDC_NCM_DRIVER")
        if (!driverDir.exists()) {
            throw KernelNcmException(
                KernelNcmFailure.KERNEL_DRIVER_MISSING,
                "${driverDir.path} is not present (this kernel has no $CDC_NCM_DRIVER)",
            )
        }
        val fd = runCatching { connection.fileDescriptor }.getOrDefault(-1)
        if (fd < 0) {
            throw KernelNcmException(KernelNcmFailure.PERMISSION, "usb connection file descriptor unavailable")
        }
        if (!LegacyUsbHostNative.available) {
            throw KernelNcmException(
                KernelNcmFailure.NATIVE_LIBRARY_MISMATCH,
                "libusb_host_compat.so could not be loaded",
            )
        }
        onDiagnostic("wired kernel-ncm probe restore driver ctrl-iface=$controlInterfaceId")

        val errno = try {
            LegacyUsbHostNative.restoreKernelDriver(fd, controlInterfaceId)
        } catch (error: UnsatisfiedLinkError) {
            throw KernelNcmException(
                KernelNcmFailure.NATIVE_LIBRARY_MISMATCH,
                "restoreKernelDriver symbol missing: ${error.message ?: "-"}",
            )
        } catch (error: Throwable) {
            throw KernelNcmException(
                KernelNcmFailure.NATIVE_LIBRARY_MISMATCH,
                "restoreKernelDriver call failed: ${error.javaClass.simpleName}: ${error.message ?: "-"}",
            )
        }
        when (errno) {
            0 -> Unit

            16 -> onDiagnostic("wired kernel-ncm probe driver already bound ctrl-iface=$controlInterfaceId")
            else -> throw KernelNcmException(
                KernelNcmFailure.KERNEL_DRIVER_MISSING,
                "restoreKernelDriver ctrl-iface=$controlInterfaceId errno=$errno (kernel refused USBDEVFS_CONNECT)",
            )
        }

        val deadline = System.nanoTime() + timeoutMillis * 1_000_000L
        var sawAppleInterface = false
        var notUpInterface: String? = null
        var noIpv6Interface: String? = null

        var lastProbeState = ""
        fun reportProbeState(state: String) {
            if (state != lastProbeState) {
                lastProbeState = state
                onDiagnostic("wired kernel-ncm probe seen $state")
            }
        }
        while (true) {
            if (isCancelled()) {
                throw KernelNcmException(KernelNcmFailure.TIMEOUT, "session closed while probing")
            }
            val names = listNetInterfaceNames()
            for (name in names) {
                if (isCancelled()) {
                    throw KernelNcmException(KernelNcmFailure.TIMEOUT, "session closed while probing")
                }
                val driver = driverNameOf(name)
                if (driver != null && driver != CDC_NCM_DRIVER) {

                    if (isAppleUsbInterface(name)) {
                        throw KernelNcmException(
                            KernelNcmFailure.KERNEL_DRIVER_MISSING,
                            "iface=$name driver=$driver (expected $CDC_NCM_DRIVER)",
                        )
                    }
                    continue
                }
                if (driver == null) continue
                if (!isAppleUsbInterface(name)) continue
                sawAppleInterface = true
                val nif = runCatching { NetworkInterface.getByName(name) }.getOrNull()
                if (nif == null || !nif.isUp) {
                    notUpInterface = name
                    reportProbeState("iface=$name down (state=DOWN)")
                    continue
                }
                notUpInterface = null
                val mac = readMac(name)
                val address = findLinkLocal(name) ?: run {
                    noIpv6Interface = name
                    reportProbeState("iface=$name up no-ipv6-ll mac=$mac")
                    null
                }
                if (address != null) {
                    val ll = address.hostAddress?.substringBefore('%') ?: "unknown"
                    reportProbeState("iface=$name up ipv6=$ll mac=$mac")
                    return KernelNcmInterface(name, address, mac)
                }
            }
            if (System.nanoTime() >= deadline) {
                throw when {
                    noIpv6Interface != null -> {

                        onDiagnostic(
                            "wired kernel-ncm probe end reason-class=NO_IPV6 " +
                                "seenApple=$sawAppleInterface notUp=$notUpInterface noIpv6=$noIpv6Interface lastState=$lastProbeState",
                        )
                        KernelNcmException(
                            KernelNcmFailure.NO_IPV6,
                            "iface=$noIpv6Interface has no usable link-local address in /proc/net/if_inet6",
                        )
                    }
                    notUpInterface != null -> {
                        onDiagnostic(
                            "wired kernel-ncm probe end reason-class=INTERFACE_NOT_UP " +
                                "seenApple=$sawAppleInterface notUp=$notUpInterface noIpv6=$noIpv6Interface lastState=$lastProbeState",
                        )
                        KernelNcmException(
                            KernelNcmFailure.INTERFACE_NOT_UP,
                            "iface=$notUpInterface is not up",
                        )
                    }
                    sawAppleInterface -> {
                        onDiagnostic(
                            "wired kernel-ncm probe end reason-class=NO_IPV6 " +
                                "seenApple=true notUp=$notUpInterface noIpv6=$noIpv6Interface lastState=$lastProbeState",
                        )
                        KernelNcmException(
                            KernelNcmFailure.NO_IPV6,
                            "Apple NCM interface appeared but no link-local address was published",
                        )
                    }
                    else -> {
                        onDiagnostic(
                            "wired kernel-ncm probe end reason-class=TIMEOUT " +
                                "seenApple=false lastState=$lastProbeState",
                        )
                        KernelNcmException(
                            KernelNcmFailure.TIMEOUT,
                            "no $CDC_NCM_DRIVER network interface appeared within ${timeoutMillis}ms",
                        )
                    }
                }
            }
            Thread.sleep(POLL_MILLIS)
        }
    }

    private fun listNetInterfaceNames(): List<String> {
        val root = File("/sys/class/net")
        return runCatching { root.list()?.toList() }.getOrNull()
            ?: throw KernelNcmException(
                KernelNcmFailure.PERMISSION,
                "cannot list ${root.path}",
            )
    }

    private fun driverNameOf(name: String): String? =
        runCatching { File("/sys/class/net/$name/device/driver").canonicalFile.name }.getOrNull()

    private fun isAppleUsbInterface(name: String): Boolean {
        val uevent = runCatching { File("/sys/class/net/$name/device/uevent").readText() }.getOrNull()

        return uevent == null || uevent.contains("PRODUCT=5ac/", ignoreCase = true)
    }

    private fun readMac(name: String): String {
        val file = File("/sys/class/net/$name/address")
        val mac = runCatching { file.readText().trim().lowercase(Locale.US) }.getOrElse {
            throw KernelNcmException(
                KernelNcmFailure.PERMISSION,
                "cannot read ${file.path}: ${it.javaClass.simpleName}",
            )
        }
        if (!MAC_PATTERN.matches(mac)) {
            throw KernelNcmException(KernelNcmFailure.INVALID_INTERFACE, "iface=$name has invalid MAC '$mac'")
        }
        return mac
    }

    private fun findLinkLocal(name: String): Inet6Address? {
        val file = File("/proc/net/if_inet6")
        val lines = runCatching { file.readLines() }.getOrElse {
            throw KernelNcmException(
                KernelNcmFailure.PERMISSION,
                "cannot read ${file.path}: ${it.javaClass.simpleName}",
            )
        }
        for (line in lines) {
            val fields = line.trim().split(Regex("\\s+"))
            if (fields.size < 6 || fields[5] != name) continue

            if (fields[3].toIntOrNull(16) != 0x20) continue

            val flags = fields[4].toIntOrNull(16) ?: continue
            if (flags and 72 != 0) continue
            val bytes = parseHexAddress(fields[0]) ?: continue
            val nif = runCatching { NetworkInterface.getByName(name) }.getOrNull() ?: return null

            val scopeId = runCatching { File("/sys/class/net/$name/ifindex").readText().trim().toInt() }.getOrNull()
                ?: runCatching { NetworkInterface::class.java.getMethod("getIndex").invoke(nif) as Int }.getOrNull()
            return if (scopeId != null && scopeId > 0) {
                Inet6Address.getByAddress(null, bytes, scopeId)
            } else {
                Inet6Address.getByAddress(null, bytes, nif)
            }
        }
        return null
    }

    private fun parseHexAddress(text: String): ByteArray? {
        val compact = text.trim()
        if (compact.length != 32) return null
        return try {
            ByteArray(16) { index -> compact.substring(index * 2, index * 2 + 2).toInt(16).toByte() }
        } catch (_: NumberFormatException) {
            null
        }
    }
}

private fun formatIpv6Literal(bytes: ByteArray): String {
    val builder = StringBuilder(39)
    for (index in 0 until 16 step 2) {
        if (index > 0) builder.append(':')
        builder.append(String.format(Locale.US, "%02x%02x", bytes[index], bytes[index + 1]))
    }
    return builder.toString()
}
