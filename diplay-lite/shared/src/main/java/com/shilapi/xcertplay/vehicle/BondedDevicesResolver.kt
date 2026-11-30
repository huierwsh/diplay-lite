package com.shilapi.xcertplay.vehicle

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.util.Log
import com.shilapi.xcertplay.transport.IphoneCarPlayConfiguration

object BondedDevicesResolver {
    private const val TAG = IphoneCarPlayConfiguration.TAG

    data class Entry(val address: String, val name: String?, val source: String)

    fun resolve(adapter: BluetoothAdapter?, log: (String) -> Unit = {}): List<Entry> {
        val merged = LinkedHashMap<String, Entry>()

        val adapterEntries = runCatching {
            adapter?.bondedDevices.orEmpty().map {
                Entry(it.address.uppercase(), it.name, "adapter")
            }
        }.getOrElse {
            log("bonded resolve: adapter source blocked (${it.javaClass.simpleName})")
            emptyList()
        }
        adapterEntries.forEach { merged[it.address] = it }
        log("bonded resolve: adapter=${adapterEntries.size} devices")

        if (adapterEntries.isEmpty()) {
            val rootEntries = resolveViaRootConfig(log)

            rootEntries.forEach { if (!merged.containsKey(it.address)) merged[it.address] = it }
            log("bonded resolve: root-config=${rootEntries.size} devices (merged=${merged.size})")
        }
        return merged.values.toList()
    }

    fun resolveDevices(adapter: BluetoothAdapter?, log: (String) -> Unit = {}): List<BluetoothDevice> {
        val devices = LinkedHashSet<BluetoothDevice>()
        adapter?.bondedDevices?.let { devices.addAll(it) }
        if (devices.isEmpty()) {
            resolve(adapter, log).forEach { entry ->
                runCatching { adapter?.getRemoteDevice(entry.address) }
                    .getOrNull()
                    ?.let { devices.add(it) }
                    ?: log("bonded resolve: getRemoteDevice failed for ${entry.address}")
            }
        }
        return devices.toList()
    }

    private fun resolveViaRootConfig(log: (String) -> Unit): List<Entry> {
        val entries = mutableListOf<Entry>()
        for (path in listOf("/data/misc/bluedroid/bt_config.conf", "/data/misc/bluedroid/bt_config.bak")) {
            val output = readRootFile(path, log)
            if (output.isNullOrBlank()) continue
            val parsed = parseBluedroidConfig(output, path)
            log("bonded resolve: $path parsed=${parsed.size} devices")
            if (parsed.isNotEmpty()) {
                entries.addAll(parsed)
                break
            }
        }
        return entries
    }

    private fun readRootFile(path: String, log: (String) -> Unit): String? {
        var process: Process? = null
        return try {
            process = ProcessBuilder("su", "-c", "cat '$path'").start()

            var result: String? = null
            val capture = Thread({
                result = try {
                    process.inputStream.bufferedReader().readText()
                } catch (_: Exception) {
                    null
                }
            }, "bonded-resolve-su").apply { start() }
            var exit: Int? = null
            var waited = 0L
            while (exit == null && waited < SU_TIMEOUT_MILLIS) {
                Thread.sleep(100)
                waited += 100
                exit = try {
                    process.exitValue()
                } catch (_: IllegalThreadStateException) {
                    null
                }
            }
            if (exit == null) {
                process.destroy()
                log("bonded resolve: su cat timed out (${SU_TIMEOUT_MILLIS}ms)")
                return null
            }
            capture.join(500)
            result
        } catch (error: Exception) {
            log("bonded resolve: su cat failed (${error.javaClass.simpleName}: ${error.message})")
            null
        } finally {
            runCatching { process?.destroy() }
        }
    }

    private fun parseBluedroidConfig(text: String, source: String): List<Entry> {
        val entries = mutableListOf<Entry>()
        var currentAddress: String? = null
        var currentName: String? = null
        val macRegex = Regex("^\\[([0-9A-Fa-f]{2}(?::[0-9A-Fa-f]{2}){5})]\\s*$")
        val nameRegex = Regex("^Name\\s*=\\s*(.+?)\\s*$")
        for (raw in text.lineSequence()) {
            val line = raw.trim()
            val macMatch = macRegex.find(line)
            if (macMatch != null) {
                currentAddress?.let { entries.add(Entry(it.uppercase(), currentName, source)) }
                currentAddress = macMatch.groupValues[1]
                currentName = null
                continue
            }
            if (line == "[Local]" || line == "[AdapterOptions]") {
                currentAddress?.let { entries.add(Entry(it.uppercase(), currentName, source)) }
                currentAddress = null
                currentName = null
                continue
            }
            val nameMatch = nameRegex.find(line)
            if (nameMatch != null && currentAddress != null && currentName.isNullOrBlank()) {
                currentName = nameMatch.groupValues[1]
            }
        }
        currentAddress?.let { entries.add(Entry(it.uppercase(), currentName, source)) }
        return entries.filter { !it.address.equals("00:00:00:00:00:00", true) }
    }

    private const val SU_TIMEOUT_MILLIS = 5_000L
}
