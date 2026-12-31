package com.example.verkadascanner

import android.Manifest
import android.content.pm.PackageManager
import androidx.camera.core.CameraSelector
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
                            provider.unbindAll()
                            provider.bindToLifecycle(
                                lifecycleOwner,
                                CameraSelector.DEFAULT_BACK_CAMERA,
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
                Text(
                    cameraError ?: "Live optical statistics • no IR wavelength identification",
                    style = MaterialTheme.typography.bodySmall
                )
            }
        }
    }
}
