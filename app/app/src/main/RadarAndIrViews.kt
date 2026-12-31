package com.example.verkadascanner

import android.content.Context
import android.media.AudioManager
import android.media.ToneGenerator
import android.net.ConnectivityManager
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
import java.security.SecureRandom
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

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
            val trustAll = arrayOf<TrustManager>(object : X509TrustManager {
                override fun checkClientTrusted(c: Array<X509Certificate>, a: String) {}
                override fun checkServerTrusted(c: Array<X509Certificate>, a: String) {}
                override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
            })
            val sslCtx = SSLContext.getInstance("TLS").apply { init(null, trustAll, SecureRandom()) }
            Socket().use { raw ->
                raw.connect(InetSocketAddress(ip, 4100), 350)
                (sslCtx.socketFactory.createSocket(raw, ip, 4100, true) as SSLSocket).use { ssl ->
                    ssl.soTimeout = 500
                    ssl.startHandshake()
                    val cert = ssl.session.peerCertificates.firstOrNull() as? X509Certificate
                    val subject = cert?.subjectX500Principal?.name.orEmpty()
                    val sans = cert?.subjectAlternativeNames?.mapNotNull { it.getOrNull(1)?.toString() }?.joinToString(", ").orEmpty()
                    val combined = "$subject $sans"
                    if (combined.contains("verkada", ignoreCase = true)) sans.ifBlank { subject.ifBlank { "verkada-camera" } } else null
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
        val linkProps = cm.getLinkProperties(cm.activeNetwork ?: return null) ?: return null
        val v4Link = linkProps.linkAddresses.firstOrNull { it.address is Inet4Address } ?: return null
        val ipBytes = v4Link.address.address
        val effectivePrefix = v4Link.prefixLength.coerceIn(22, 30)

        val ipInt = ((ipBytes[0].toInt() and 0xFF) shl 24) or ((ipBytes[1].toInt() and 0xFF) shl 16) or
                ((ipBytes[2].toInt() and 0xFF) shl 8) or (ipBytes[3].toInt() and 0xFF)
        val mask = -1 shl (32 - effectivePrefix)
        val net = ipInt and mask
        val bcast = net or mask.inv()

        val hosts = mutableListOf<String>()
        for (addr in (net + 1) until bcast) {
            if (addr != ipInt) hosts.add("${(addr ushr 24) and 0xFF}.${(addr ushr 16) and 0xFF}.${(addr ushr 8) and 0xFF}.${addr and 0xFF}")
        }
        val cidr = "${(net ushr 24) and 0xFF}.${(net ushr 16) and 0xFF}.${(net ushr 8) and 0xFF}.${net and 0xFF}/$effectivePrefix"
        return cidr to hosts
    }

    suspend fun sweepHosts(
        hosts: List<String>,
        onProgress: (Int, Int) -> Unit,
        onCameraFound: (VerkadaCameraDetector.CameraScanResult) -> Unit
    ) = coroutineScope {
        val semaphore = Semaphore(48)
        var completed = 0
        val total = hosts.size
        hosts.map { ip ->
            async(Dispatchers.IO) {
                semaphore.withPermit {
                    VerkadaCameraDetector.probeCameraOnIp(ip)?.let { found ->
                        withContext(Dispatchers.Main) { onCameraFound(found) }
                    }
                    completed++
                    if (completed % 16 == 0 || completed == total) {
                        withContext(Dispatchers.Main) { onProgress(completed, total) }
                    }
                }
            }
        }.awaitAll()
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
