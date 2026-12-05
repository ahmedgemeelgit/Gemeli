package com.gemeli.app.data.drivers

import com.gemeli.app.domain.router.ConnectedDevice
import java.util.Base64

/**
 * Shared resilience utilities for native router drivers:
 * trace logging, MAC deduplication, and JVM-safe Base64 encoding.
 */
internal object DriverNetHelper {

    private const val MAX_TRACE_ENTRIES = 40

    fun trace(tag: String, debugLog: MutableList<String>, entry: String) {
        if (debugLog.size >= MAX_TRACE_ENTRIES) {
            debugLog.removeAt(0)
        }
        debugLog.add(entry)
        runCatching { android.util.Log.i(tag, entry) }
    }

    fun deduplicateDevices(devices: List<ConnectedDevice>): List<ConnectedDevice> {
        val deduped = linkedMapOf<String, ConnectedDevice>()
        for ((idx, dev) in devices.withIndex()) {
            val cleanMac = dev.macAddress.trim()
            val key = if (cleanMac.isNotBlank() && cleanMac != "—") {
                cleanMac.lowercase()
            } else {
                "nomac_$idx"
            }
            val existing = deduped[key]
            if (existing == null) {
                deduped[key] = dev
            } else {
                val betterIp = if (existing.ipAddress == "—" && dev.ipAddress != "—") dev.ipAddress else existing.ipAddress
                val betterName = if (
                    (existing.name == "جهاز متصل" || existing.name.startsWith("جهاز ")) &&
                    dev.name.isNotBlank() && dev.name != "جهاز متصل"
                ) {
                    dev.name
                } else {
                    existing.name
                }
                deduped[key] = existing.copy(ipAddress = betterIp, name = betterName)
            }
        }
        return deduped.values.toList()
    }

    fun base64Encode(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)
}
