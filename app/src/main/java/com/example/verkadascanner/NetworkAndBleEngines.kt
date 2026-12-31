package com.example.verkadascanner

import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class DiscoveredDevice(
    val id: String,
    val source: String,
    val label: String,
    val detail: String,
    val sortMetric: Double,
    val rawRssi: Int? = null,
    val lastSeenMs: Long = System.currentTimeMillis(),
    val fieldNote: String = ""
)

object FieldAuditStore {
    private const val PREFS_NAME = "verkada_field_audit_prefs"
    private const val KEY_DEVICES = "saved_devices_json"

    /** Accepts only bounded IPv4 /22 through /30 ranges; never silently narrows a CIDR. */
    fun parseCidrToHosts(cidrInput: String): Pair<String, List<String>>? {
        val parts = cidrInput.trim().split("/")
        if (parts.size != 2) return null
        val octets = parts[0].split(".").map { it.toIntOrNull() ?: return null }
        if (octets.size != 4 || octets.any { it !in 0..255 }) return null
        val prefix = parts[1].toIntOrNull()?.takeIf { it in 22..30 } ?: return null

        val ip = octets.fold(0L) { acc, octet -> (acc shl 8) or octet.toLong() }
        val mask = (0xFFFF_FFFFL shl (32 - prefix)) and 0xFFFF_FFFFL
        val network = ip and mask
        val broadcast = network or (mask xor 0xFFFF_FFFFL)
        val hostCount = broadcast - network - 1L
        if (hostCount !in 2L..1022L) return null

        fun ipv4(value: Long): String = listOf(
            (value ushr 24) and 255L,
            (value ushr 16) and 255L,
            (value ushr 8) and 255L,
            value and 255L
        ).joinToString(".")

        val hosts = ArrayList<String>(hostCount.toInt())
        var address = network + 1L
        while (address < broadcast) {
            hosts += ipv4(address)
            address++
        }
        return "${ipv4(network)}/$prefix" to hosts
    }

    fun saveDevices(context: Context, devices: Collection<DiscoveredDevice>) {
        val array = JSONArray()
        devices.forEach { device ->
            array.put(JSONObject().apply {
                put("id", device.id)
                put("source", device.source)
                put("label", device.label)
                put("detail", device.detail)
                put("sortMetric", device.sortMetric.takeIf { it.isFinite() } ?: 0.0)
                put("rawRssi", device.rawRssi ?: JSONObject.NULL)
                put("lastSeenMs", device.lastSeenMs)
                put("fieldNote", device.fieldNote)
            })
        }
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_DEVICES, array.toString())
            .apply()
    }

    /** A damaged row is skipped without losing the other cached observations. */
    fun loadDevices(context: Context): List<DiscoveredDevice> {
        val raw = context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_DEVICES, null) ?: return emptyList()

        val array = try { JSONArray(raw) } catch (_: Exception) { return emptyList() }
        return buildList {
            for (index in 0 until array.length()) {
                val item = try { array.optJSONObject(index) ?: continue } catch (_: Exception) { continue }
                try {
                    val id = item.getString("id")
                    val source = item.getString("source")
                    val metric = item.optDouble("sortMetric", 0.0)
                    if (!metric.isFinite()) continue
                    add(
                        DiscoveredDevice(
                            id = id,
                            source = source,
                            label = item.optString("label", "Unknown observation"),
                            detail = item.optString("detail", ""),
                            sortMetric = metric,
                            rawRssi = if (item.isNull("rawRssi")) null else item.optInt("rawRssi"),
                            lastSeenMs = item.optLong("lastSeenMs", System.currentTimeMillis()),
                            fieldNote = item.optString("fieldNote", "")
                        )
                    )
                } catch (_: Exception) {
                    // Ignore only this malformed entry.
                }
            }
        }
    }

    fun clearAll(context: Context) {
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .remove(KEY_DEVICES)
            .apply()
    }
}

object ScanReportExporter {
    private fun csv(value: String): String = "\"" + value.replace("\"", "\"\"")
        .replace("\r", " ").replace("\n", " ") + "\""

    fun exportToDownloadsCsv(context: Context, devices: List<DiscoveredDevice>): String? {
        val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val fileName = "verkada_radar_sweep_$timestamp.csv"
        val csvText = buildString {
            appendLine("id,source,label,detail,estimated_meters,rssi_dbm,last_seen_utc,field_note")
            devices.sortedBy { it.id }.forEach { device ->
                val estimatedMeters = if (device.source == "BLE Proximity" && device.sortMetric.isFinite()) {
                    String.format(Locale.US, "%.2f", device.sortMetric)
                } else ""
                val lastSeen = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US)
                    .format(Date(device.lastSeenMs))
                appendLine(
                    listOf(
                        csv(device.id),
                        csv(device.source),
                        csv(device.label),
                        csv(device.detail),
                        estimatedMeters,
                        device.rawRssi?.toString() ?: "",
                        csv(lastSeen),
                        csv(device.fieldNote)
                    ).joinToString(",")
                )
            }
        }

        return try {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                put(MediaStore.Downloads.MIME_TYPE, "text/csv")
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val resolver = context.contentResolver
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return null
            try {
                resolver.openOutputStream(uri, "w")?.use {
                    it.write(csvText.toByteArray(Charsets.UTF_8))
                } ?: throw IllegalStateException("Unable to open CSV output")
                val ready = ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }
                resolver.update(uri, ready, null, null)
                "Downloads/$fileName"
            } catch (error: Exception) {
                resolver.delete(uri, null, null)
                throw error
            }
        } catch (_: Exception) {
            null
        }
    }
}
