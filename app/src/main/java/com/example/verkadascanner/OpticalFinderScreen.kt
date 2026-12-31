package com.example.verkadascanner

import android.Manifest
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import androidx.camera.core.CameraSelector
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import java.util.concurrent.Executors
import kotlin.math.abs

@Composable
fun OpticalFinderScreen() {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    var brightness by remember { mutableFloatStateOf(0f) }
    var contrast by remember { mutableFloatStateOf(0f) }
    var cameraError by remember { mutableStateOf<String?>(null) }
    var selectedCameraDetails by remember { mutableStateOf("Selecting highest-resolution rear camera…") }
    val executor = remember { Executors.newSingleThreadExecutor() }

    DisposableEffect(Unit) {
        onDispose { executor.shutdown() }
    }

    val granted = ContextCompat.checkSelfPermission(
        context, Manifest.permission.CAMERA
    ) == PackageManager.PERMISSION_GRANTED

    if (!granted) {
        Text(
            "Camera permission is required to use the optical finder. Grant it from the app permissions screen, then return here.",
            modifier = Modifier.padding(16.dp)
        )
        return
    }

    Column(
        Modifier.fillMaxSize().padding(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Text("OPTICAL FINDER", style = MaterialTheme.typography.titleMedium)
        Text(
            "Experimental visible-light image analysis. This does not measure thermal energy or confirm 850 nm infrared sensitivity.",
            style = MaterialTheme.typography.bodySmall
        )
        AndroidView(
            modifier = Modifier.fillMaxWidth().height(300.dp),
            factory = { viewContext ->
                PreviewView(viewContext).also { previewView ->
                    val providerFuture = ProcessCameraProvider.getInstance(viewContext)
                    providerFuture.addListener({
                        try {
                            val provider = providerFuture.get()
                            val preview = Preview.Builder().build().also {
                                it.surfaceProvider = previewView.surfaceProvider
                            }
                            val analysis = ImageAnalysis.Builder()
                                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                                .build()
                            analysis.setAnalyzer(executor) { image ->
                                try {
                                    val plane = image.planes.firstOrNull()
                                    if (plane != null) {
                                        val buffer = plane.buffer
                                        val data = ByteArray(buffer.remaining())
                                        buffer.get(data)
                                        if (data.isNotEmpty()) {
                                            var sum = 0L
                                            var minValue = 255
                                            var maxValue = 0
                                            var index = 0
                                            while (index < data.size) {
                                                val value = data[index].toInt() and 0xFF
                                                sum += value
                                                if (value < minValue) minValue = value
                                                if (value > maxValue) maxValue = value
                                                index += 8
                                            }
                                            val samples = ((data.size + 7) / 8).coerceAtLeast(1)
                                            val mean = sum.toFloat() / samples
                                            ContextCompat.getMainExecutor(viewContext).execute {
                                                brightness = mean
                                                contrast = (maxValue - minValue).toFloat()
                                            }
                                        }
                                    }
                                } finally {
                                    image.close()
                                }
                            }
                            val cameraManager = viewContext.getSystemService(CameraManager::class.java)
                            val rearCameraSelector = CameraSelector.Builder()
                                .requireLensFacing(CameraSelector.LENS_FACING_BACK)
                                .addCameraFilter { cameraInfos ->
                                    cameraInfos.sortedByDescending { cameraInfo ->
                                        try {
                                            val cameraId = Camera2CameraInfo.from(cameraInfo).cameraId
                                            val pixelArray = cameraManager
                                                .getCameraCharacteristics(cameraId)
                                                .get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE)
                                            if (pixelArray != null) {
                                                pixelArray.width.toLong() * pixelArray.height.toLong()
                                            } else 0L
                                        } catch (_: Exception) {
                                            0L
                                        }
                                    }.take(1)
                                }
                                .build()
                            val selectedInfo = provider.availableCameraInfos
                                .filter { info ->
                                    try {
                                        Camera2CameraInfo.from(info).getCameraCharacteristic(
                                            CameraCharacteristics.LENS_FACING
                                        ) == CameraCharacteristics.LENS_FACING_BACK
                                    } catch (_: Exception) { false }
                                }
                                .maxByOrNull { info ->
                                    try {
                                        val id = Camera2CameraInfo.from(info).cameraId
                                        val size = cameraManager.getCameraCharacteristics(id)
                                            .get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE)
                                        if (size != null) size.width.toLong() * size.height.toLong() else 0L
                                    } catch (_: Exception) { 0L }
                                }
                            selectedCameraDetails = selectedInfo?.let { info ->
                                try {
                                    val id = Camera2CameraInfo.from(info).cameraId
                                    val chars = cameraManager.getCameraCharacteristics(id)
                                    val size = chars.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE)
                                    val megapixels = size?.let { (it.width.toLong() * it.height.toLong()) / 1_000_000.0 }
                                    val apertures = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES)
                                        ?.joinToString { String.format(java.util.Locale.US, "f/%.1f", it) }
                                        ?: "not reported"
                                    val focalLengths = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
                                    val sensitivity = chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
                                    val exposure = chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
                                    val stabilization = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)
                                        ?.contains(CameraCharacteristics.LENS_OPTICAL_STABILIZATION_MODE_ON) == true
                                    buildString {
                                        append("Rear camera • ")
                                        append(megapixels?.let { String.format(java.util.Locale.US, "%.1f MP", it) } ?: "resolution unavailable")
                                        append("\nAperture: ").append(apertures)
                                        append("\nFocal length: ").append(focalLengths?.joinToString { String.format(java.util.Locale.US, "%.1f mm", it) } ?: "not reported")
                                        append("\nISO range: ").append(sensitivity?.let { "${it.lower}–${it.upper}" } ?: "not reported")
                                        append("\nExposure range: ").append(exposure?.let { "${it.lower / 1_000_000}–${it.upper / 1_000_000} ms" } ?: "not reported")
                                        append("\nOptical stabilization: ").append(if (stabilization) "supported" else "not reported")
                                    }
                                } catch (_: Exception) {
                                    "Rear main-camera preference active • Android camera selection"
                                }
                            } ?: "Rear main-camera preference active • Android logical camera"
                            provider.unbindAll()
                            provider.bindToLifecycle(
                                lifecycleOwner,
                                rearCameraSelector,
                                preview,
                                analysis
                            )
                        } catch (error: Exception) {
                            cameraError = error.message ?: "Camera initialization failed"
                        }
                    }, ContextCompat.getMainExecutor(viewContext))
                }
            }
        )
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("Frame brightness: ${brightness.toInt()}/255")
                Text("Frame contrast range: ${contrast.toInt()}/255")
                Text(selectedCameraDetails, style = MaterialTheme.typography.bodySmall)
                Text(
                    cameraError ?: "Live optical statistics • no IR wavelength identification",
                    style = MaterialTheme.typography.bodySmall
                )
            }
        }
    }
}
