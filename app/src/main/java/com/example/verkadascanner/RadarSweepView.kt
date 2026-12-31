package com.example.verkadascanner

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

private val RadarBackground = Color(0xFF031329)
private val RadarGrid = Color(0xFF174A70)
private val RadarCyan = Color(0xFF42E8FF)
private val RadarBlue = Color(0xFF168BFF)

@Composable
fun InteractiveVerkadaRadar(
    devices: List<DiscoveredDevice>,
    selectedTargetId: String?,
    onSelectTarget: (DiscoveredDevice?) -> Unit,
    modifier: Modifier = Modifier
) {
    val transition = rememberInfiniteTransition(label = "radar-sweep")
    val sweepDegrees by transition.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 4200, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "sweep-angle"
    )

    Box(
        modifier = modifier
            .fillMaxWidth()
            .aspectRatio(1.08f)
            .padding(horizontal = 4.dp)
    ) {
        Canvas(
            Modifier
                .fillMaxWidth()
                .aspectRatio(1f)
                .pointerInput(devices, selectedTargetId) {
                    detectTapGestures { tap ->
                        val cx = size.width / 2f
                        val cy = size.height / 2f
                        val radius = min(cx, cy) * 0.78f
                        val nearest = devices
                            .filter { it.source == "BLE Proximity" }
                            .map { device ->
                                val angle = stableAngle(device.id)
                                val distance = normalizedRange(device)
                                val point = Offset(
                                    cx + cos(angle) * radius * distance,
                                    cy + sin(angle) * radius * distance
                                )
                                device to (point - tap).getDistance()
                            }
                            .minByOrNull { it.second }
                        onSelectTarget(nearest?.takeIf { it.second < size.width * 0.075f }?.first)
                    }
                }
        ) {
            val cx = this.size.width / 2f
            val cy = this.size.height / 2f
            val r = min(cx, cy) * 0.82f
            val center = Offset(cx, cy)

            drawRect(RadarBackground)
            drawCircle(Color(0xFF061D38), r, center)
            for (ring in 1..4) {
                drawCircle(
                    color = RadarGrid.copy(alpha = 0.85f - ring * 0.08f),
                    radius = r * ring / 4f,
                    center = center,
                    style = Stroke(width = if (ring == 4) 3.dp.toPx() else 1.dp.toPx())
                )
            }
            for (degree in 0 until 360 step 15) {
                val a = Math.toRadians(degree.toDouble())
                val inner = if (degree % 45 == 0) r * 0.04f else r * 0.12f
                drawLine(
                    RadarGrid.copy(alpha = if (degree % 45 == 0) 0.9f else 0.42f),
                    Offset(cx + cos(a).toFloat() * inner, cy + sin(a).toFloat() * inner),
                    Offset(cx + cos(a).toFloat() * r, cy + sin(a).toFloat() * r),
                    strokeWidth = if (degree % 45 == 0) 1.5.dp.toPx() else 0.7.dp.toPx()
                )
            }

            // Animated beam: visual sweep only, not a measured bearing.
            val angle = Math.toRadians(sweepDegrees.toDouble())
            val beamEnd = Offset(
                cx + cos(angle).toFloat() * r,
                cy + sin(angle).toFloat() * r
            )
            val beam = Path().apply {
                moveTo(cx, cy)
                lineTo(beamEnd.x, beamEnd.y)
                arcTo(
                    rect = androidx.compose.ui.geometry.Rect(cx-r, cy-r, cx+r, cy+r),
                    startAngleDegrees = sweepDegrees,
                    sweepAngleDegrees = -28f,
                    forceMoveTo = false
                )
                close()
            }
            drawPath(
                beam,
                Brush.sweepGradient(
                    0f to Color.Transparent,
                    0.82f to RadarBlue.copy(alpha = 0.02f),
                    0.94f to RadarCyan.copy(alpha = 0.26f),
                    1f to Color.Transparent,
                    center = center
                )
            )
            drawLine(
                RadarCyan.copy(alpha = 0.95f),
                center,
                beamEnd,
                strokeWidth = 2.dp.toPx(),
                cap = StrokeCap.Round
            )
            drawCircle(RadarCyan, radius = 5.dp.toPx(), center = center)

            devices.filter { it.source == "BLE Proximity" }.forEach { device ->
                val a = stableAngle(device.id)
                val d = normalizedRange(device)
                val point = Offset(cx + cos(a) * r * d, cy + sin(a) * r * d)
                val selected = device.id == selectedTargetId
                drawCircle(
                    color = RadarCyan.copy(alpha = if (selected) 0.24f else 0.12f),
                    radius = if (selected) 17.dp.toPx() else 11.dp.toPx(),
                    center = point
                )
                drawCircle(
                    color = if (selected) Color.White else RadarCyan,
                    radius = if (selected) 5.5.dp.toPx() else 4.dp.toPx(),
                    center = point
                )
            }
        }
    }
}

private fun stableAngle(id: String): Float {
    val normalized = (id.hashCode() and 0x7fffffff) % 360
    return Math.toRadians(normalized.toDouble()).toFloat()
}

private fun normalizedRange(device: DiscoveredDevice): Float {
    // RSSI-derived proximity is approximate; it is not a calibrated distance.
    val meters = device.sortMetric.toFloat().coerceIn(0.5f, 15f)
    return (meters / 15f).coerceIn(0.12f, 1f)
}
