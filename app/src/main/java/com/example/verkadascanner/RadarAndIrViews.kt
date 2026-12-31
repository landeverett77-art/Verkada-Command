package com.example.verkadascanner

import android.content.Context
import android.media.AudioManager
import android.media.ToneGenerator
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.Socket
import java.security.cert.X509Certificate
import javax.net.ssl.SSLSocket

object VerkadaCameraDetector {
    private val CAMERA_MODEL_REGEX = Regex("""\b(CD|CF|CM|CB|CH|CP)\d{2}[A-Z0-9-]*\b""", RegexOption.IGNORE_CASE)

    data class CameraScanResult(val ip: String, val modelOrCertCn: String, val rtspEnabled: Boolean)

    fun isVerkadaCameraBle(mac: String, advertisedName: String?): Boolean {
        val name = advertisedName?.trim().orEmpty()
        if (!mac.startsWith("E0:A7:00", ignoreCase = true) && !name.contains("verkada", ignoreCase = true)) {
            return false
        }
        return CAMERA_MODEL_REGEX.containsMatchIn(name)
    }

    fun probeCameraOnIp(ip: String): CameraScanResult? {
        val certSubject = inspectPort4100Cert(ip) ?: return null
        val rtspOpen = isPortOpen(ip, 8554) || isPortOpen(ip, 7447)
        val matchedModel = CAMERA_MODEL_REGEX.find(certSubject)?.value?.uppercase()
            ?: "Verkada Camera ($certSubject)"
        return CameraScanResult(ip = ip, modelOrCertCn = matchedModel, rtspEnabled = rtspOpen)
    }

    private fun inspectPort4100Cert(ip: String): String? {
        return try {
            // Use the platform trust store. Never accept arbitrary peer certificates.
            Socket().use { raw ->
                raw.connect(InetSocketAddress(ip, 4100), 900)
                ((javax.net.ssl.SSLSocketFactory.getDefault() as javax.net.ssl.SSLSocketFactory)
                    .createSocket(raw, ip, 4100, true) as SSLSocket).use { ssl ->
                    ssl.soTimeout = 1200
                    ssl.startHandshake()
                    val cert = ssl.session.peerCertificates.firstOrNull() as? X509Certificate
                    val subject = cert?.subjectX500Principal?.name.orEmpty()
                    val sans = cert?.subjectAlternativeNames
                        ?.mapNotNull { it.getOrNull(1)?.toString() }
                        ?.joinToString(", ").orEmpty()
                    val combined = "$subject $sans"
                    if (combined.contains("verkada", ignoreCase = true)) {
                        sans.ifBlank { subject.ifBlank { "Unidentified TLS endpoint" } }
                    } else null
                }
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun isPortOpen(ip: String, port: Int): Boolean {
        return try {
            Socket().use { it.connect(InetSocketAddress(ip, port), 200) }
            true
        } catch (_: Exception) {
            false
        }
    }
}

object SubnetSweepEngine {
    fun getActiveSubnetHosts(context: Context): Pair<String, List<String>>? {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val network = cm.activeNetwork ?: return null
        val capabilities = cm.getNetworkCapabilities(network) ?: return null
        if (!capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return null
        val linkProps = cm.getLinkProperties(network) ?: return null
        val link = linkProps.linkAddresses.firstOrNull { it.address is Inet4Address } ?: return null
        val bytes = link.address.address
        val prefix = link.prefixLength.takeIf { it in 22..30 } ?: return null

        val ip = bytes.fold(0L) { acc, byte -> (acc shl 8) or (byte.toInt() and 0xFF).toLong() }
        val mask = (0xFFFF_FFFFL shl (32 - prefix)) and 0xFFFF_FFFFL
        val networkAddress = ip and mask
        val broadcast = networkAddress or (mask xor 0xFFFF_FFFFL)

        fun format(value: Long) = listOf(
            (value ushr 24) and 255L,
            (value ushr 16) and 255L,
            (value ushr 8) and 255L,
            value and 255L
        ).joinToString(".")

        val hosts = ArrayList<String>()
        var address = networkAddress + 1
        while (address < broadcast) {
            if (address != ip) hosts += format(address)
            address++
        }
        return "${format(networkAddress)}/$prefix" to hosts
    }

    suspend fun sweepHosts(
        hosts: List<String>,
        onProgress: (Int, Int) -> Unit,
        onCameraFound: (VerkadaCameraDetector.CameraScanResult) -> Unit
    ) = coroutineScope {
        val total = hosts.size
        if (total == 0) {
            withContext(Dispatchers.Main) { onProgress(0, 0) }
            return@coroutineScope
        }

        val queue = kotlinx.coroutines.channels.Channel<String>(capacity = hosts.size)
        hosts.forEach { queue.send(it) }
        queue.close()
        val completed = java.util.concurrent.atomic.AtomicInteger(0)
        val workerCount = minOf(32, hosts.size)

        List(workerCount) {
            launch(Dispatchers.IO) {
                for (ip in queue) {
                    ensureActive()
                    val found = VerkadaCameraDetector.probeCameraOnIp(ip)
                    if (found != null) withContext(Dispatchers.Main.immediate) {
                        onCameraFound(found)
                    }
                    val done = completed.incrementAndGet()
                    if (done % 8 == 0 || done == total) {
                        withContext(Dispatchers.Main.immediate) { onProgress(done, total) }
                    }
                }
            }
        }.joinAll()
    }
}

class KalmanRssiFilter(private val r: Double = 0.065, private val q: Double = 1.4) {
    private var estimate: Double? = null
    private var cov = 1.0
    fun filter(rssi: Double): Double {
        val prev = estimate ?: rssi.also { estimate = it }
        val predCov = cov + r
        val gain = predCov / (predCov + q)
        val curr = prev + gain * (rssi - prev)
        cov = (1.0 - gain) * predCov
        estimate = curr
        return curr
    }
}

class ProximityGeigerFeedback(context: Context) {
    private val toneGen = ToneGenerator(AudioManager.STREAM_NOTIFICATION, 85)
    private val vibrator: Vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        (context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager).defaultVibrator
    } else {
        @Suppress("DEPRECATION")
        context.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
    }
    private var lastPulseMs = 0L

    fun onSignalDetected(rssi: Int) {
        val ratio = (rssi.coerceIn(-90, -40) + 90) / 50.0
        val intervalMs = (1200 - (ratio * 1050)).toLong()
        val now = System.currentTimeMillis()
        if (now - lastPulseMs >= intervalMs) {
            lastPulseMs = now
            toneGen.startTone(ToneGenerator.TONE_PROP_BEEP, 35)
            val amp = (ratio * 255).toInt().coerceIn(40, 255)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                vibrator.vibrate(VibrationEffect.createOneShot(35L, amp))
            } else {
                @Suppress("DEPRECATION")
                vibrator.vibrate(35L)
            }
        }
    }

    fun release() = toneGen.release()
}
