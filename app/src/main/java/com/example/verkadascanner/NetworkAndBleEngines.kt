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

    fun parseCidrToHosts(cidrInput: String): Pair<String, List<String>>? {
        val parts = cidrInput.trim().split("/")
        if (parts.size != 2) return null
        val bytes = parts[0].split(".").map { it.toIntOrNull() ?: return null }
        if (bytes.size != 4 || bytes.any { it !in 0..255 }) return null

        val prefix = parts[1].toIntOrNull()?.coerceIn(22, 30) ?: return null
        val ipInt = (bytes[0] shl 24) or (bytes[1] shl 16) or (bytes[2] shl 8) or bytes[3]
        val mask = -1 shl (32 - prefix)
        val net = ipInt and mask
        val bcast = net or mask.inv()

        val hosts = ArrayList<String>((bcast - net).coerceAtLeast(0))
        for (addr in (net + 1) until bcast) {
            hosts.add("${(addr ushr 24) and 0xFF}.${(addr ushr 16) and 0xFF}.${(addr ushr 8) and 0xFF}.${addr and 0xFF}")
        }
        val normCidr = "${(net ushr 24) and 0xFF}.${(net ushr 16) and 0xFF}.${(net ushr 8) and 0xFF}.${net and 0xFF}/$prefix"
        return normCidr to hosts
    }

    fun saveDevices(context: Context, devices: Collection<DiscoveredDevice>) {
        val arr = JSONArray()
        devices.forEach { d ->
            arr.put(JSONObject().apply {
                put("id", d.id)
                put("source", d.source)
                put("label", d.label)
                put("detail", d.detail)
                put("sortMetric", d.sortMetric)
                put("lastSeenMs", d.lastSeenMs)
                put("fieldNote", d.fieldNote)
            })
        }
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putString(KEY_DEVICES, arr.toString()).apply()
    }

    fun loadDevices(context: Context): List<DiscoveredDevice> {
        val raw = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_DEVICES, null) ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            (0 until arr.length()).map { i ->
                val o = arr.getJSONObject(i)
                DiscoveredDevice(
                    id = o.getString("id"),
                    source = o.getString("source"),
                    label = o.getString("label"),
                    detail = o.getString("detail"),
                    sortMetric = o.getDouble("sortMetric"),
                    lastSeenMs = o.optLong("lastSeenMs", System.currentTimeMillis()),
                    fieldNote = o.optString("fieldNote", "")
                )
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun clearAll(context: Context) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit().remove(KEY_DEVICES).apply()
    }
}

object ScanReportExporter {
    fun exportToDownloadsCsv(context: Context, devices: List<DiscoveredDevice>): String? {
        val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val fileName = "verkada_camera_scan_$timestamp.csv"
        val csv = buildString {
            appendLine("id,source,label,detail,estimated_meters,field_note")
            devices.forEach { d ->
                appendLine("\"${d.id}\",\"${d.source}\",\"${d.label}\",\"${d.detail}\",${"%.2f".format(d.sortMetric)},\"${d.fieldNote}\"")
            }
        }
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                    put(MediaStore.Downloads.MIME_TYPE, "text/csv")
                    put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                }
                val uri = context.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return null
                context.contentResolver.openOutputStream(uri)?.use { it.write(csv.toByteArray(Charsets.UTF_8)) }
                "Downloads/$fileName"
            } else null
        } catch (_: Exception) {
            null
        }
    }
}
