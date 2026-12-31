package com.example.verkadascanner

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*
import kotlin.math.pow

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                Surface(modifier = Modifier.fillMaxSize()) {
                    VerkadaFieldScannerApp()
                }
            }
        }
    }
}

@SuppressLint("MissingPermission")
@Composable
fun VerkadaFieldScannerApp() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var activeTab by remember { mutableIntStateOf(0) }
    val results = remember { mutableStateMapOf<String, DiscoveredDevice>() }
    var selectedTargetId by remember { mutableStateOf<String?>(null) }
    var noteInput by remember { mutableStateOf("") }
    var customCidrInput by remember { mutableStateOf("") }
    var isScanning by remember { mutableStateOf(false) }
    var geigerEnabled by remember { mutableStateOf(true) }
    var statusText by remember { mutableStateOf("Standby • Ready for walkthrough sweep") }
    var sweepProgress by remember { mutableFloatStateOf(0f) }

    val geiger = remember { ProximityGeigerFeedback(context) }
    val kalmanFilters = remember { mutableMapOf<String, KalmanRssiFilter>() }
    var sweepLoopJob by remember { mutableStateOf<Job?>(null) }

    DisposableEffect(isScanning) {
        val window = (context as? Activity)?.window
        if (isScanning) window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        onDispose { window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
    }

    DisposableEffect(Unit) { onDispose { geiger.release() } }

    val permissions = remember {
        buildList {
            add(Manifest.permission.ACCESS_FINE_LOCATION)
            add(Manifest.permission.CAMERA)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                add(Manifest.permission.BLUETOOTH_SCAN)
                add(Manifest.permission.BLUETOOTH_CONNECT)
            }
        }.toTypedArray()
    }
    val permLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { }

    LaunchedEffect(Unit) {
        FieldAuditStore.loadDevices(context).forEach { results[it.id] = it }
        permLauncher.launch(permissions)
    }

    val bleCallback = remember {
        object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val mac = result.device.address ?: return
                val name = result.scanRecord?.deviceName ?: ""
                if (!VerkadaCameraDetector.isVerkadaCameraBle(mac, name)) return

                val smoothRssi = kalmanFilters.getOrPut(mac) { KalmanRssiFilter() }.filter(result.rssi.toDouble())
                val meters = 10.0.pow((-59.0 - smoothRssi) / (10.0 * 2.8))
                val existingNote = results[mac]?.fieldNote.orEmpty()

                results[mac] = DiscoveredDevice(
                    id = mac,
                    source = "BLE Proximity",
                    label = name.ifBlank { "Verkada Camera" },
                    detail = "MAC: $mac | RSSI: ${result.rssi} dBm (~${"%.1f".format(meters)} m)",
                    sortMetric = meters,
                    rawRssi = result.rssi,
                    lastSeenMs = System.currentTimeMillis(),
                    fieldNote = existingNote
                )
                FieldAuditStore.saveDevices(context, results.values)

                if (geigerEnabled && (selectedTargetId == null || selectedTargetId == mac)) {
                    geiger.onSignalDetected(result.rssi)
                }
            }
        }
    }

    fun startWalkthroughSweep() {
        isScanning = true
        val btManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
        btManager?.adapter?.bluetoothLeScanner?.startScan(null, settings, bleCallback)

        sweepLoopJob?.cancel()
        sweepLoopJob = scope.launch {
            var passCount = 0
            while (isActive) {
                passCount++
                val now = System.currentTimeMillis()
                results.filter { it.value.source == "BLE Proximity" && (now - it.value.lastSeenMs) > 12_000L }
                    .keys.toList().forEach { results.remove(it) }

                val subnetInfo = if (customCidrInput.isNotBlank()) {
                    FieldAuditStore.parseCidrToHosts(customCidrInput)
                } else {
                    SubnetSweepEngine.getActiveSubnetHosts(context)
                }

                if (subnetInfo != null) {
                    val (cidr, hosts) = subnetInfo
                    statusText = "Sweep #$passCount • Probing $cidr (${hosts.size} hosts)..."
                    SubnetSweepEngine.sweepHosts(
                        hosts = hosts,
                        onProgress = { done, total -> sweepProgress = done.toFloat() / total.coerceAtLeast(1) },
                        onCameraFound = { cam ->
                            val existingNote = results[cam.ip]?.fieldNote.orEmpty()
                            results[cam.ip] = DiscoveredDevice(
                                id = cam.ip,
                                source = "Wi-Fi LAN (Port 4100)",
                                label = cam.modelOrCertCn,
                                detail = "IP: ${cam.ip} | RTSP: ${if (cam.rtspEnabled) "OPEN" else "Closed"}",
                                sortMetric = 0.5,
                                lastSeenMs = System.currentTimeMillis(),
                                fieldNote = existingNote
                            )
                            FieldAuditStore.saveDevices(context, results.values)
                        }
                    )
                    statusText = "Sweep #$passCount done ($cidr) • BLE active • Next pass in 15s"
                } else {
                    statusText = "Invalid CIDR or no Wi-Fi • BLE proximity radar active"
                }
                delay(15_000L)
            }
        }
    }

    fun stopWalkthroughSweep() {
        sweepLoopJob?.cancel()
        val btManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        btManager?.adapter?.bluetoothLeScanner?.stopScan(bleCallback)
        isScanning = false
        sweepProgress = 0f
        statusText = "Sweep paused • ${results.size} camera(s) logged"
    }

    Scaffold(
        topBar = {
            TabRow(selectedTabIndex = activeTab) {
                Tab(selected = activeTab == 0, onClick = { activeTab = 0 }, text = { Text("Sweep Radar") })
                Tab(selected = activeTab == 1, onClick = { activeTab = 1 }, text = { Text("850nm IR Lens") })
            }
        }
    ) { padding ->
        if (activeTab == 1) {
            Box(modifier = Modifier.padding(padding).fillMaxSize()) { IrCameraFinderScreen() }
        } else {
            Column(modifier = Modifier.padding(padding).fillMaxSize().padding(10.dp)) {
                Text(statusText, style = MaterialTheme.typography.bodySmall, color = Color(0xFF94A3B8))
                if (isScanning && sweepProgress > 0f && sweepProgress < 1f) {
                    LinearProgressIndicator(progress = { sweepProgress }, modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp))
                }

                Spacer(modifier = Modifier.height(6.dp))

                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
                    OutlinedTextField(
                        value = customCidrInput,
                        onValueChange = { customCidrInput = it },
                        placeholder = { Text("Auto Wi-Fi Subnet (or e.g. 10.20.30.0/24)") },
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                    OutlinedButton(
                        onClick = {
                            results.clear()
                            selectedTargetId = null
                            FieldAuditStore.clearAll(context)
                            Toast.makeText(context, "Cleared", Toast.LENGTH_SHORT).show()
                        },
                        enabled = results.isNotEmpty()
                    ) { Text("Clear") }
                }

                Spacer(modifier = Modifier.height(6.dp))

                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
                    Button(
                        onClick = { if (isScanning) stopWalkthroughSweep() else startWalkthroughSweep() },
                        modifier = Modifier.weight(1.4f)
                    ) { Text(if (isScanning) "Stop Sweep" else "Start Sweep") }

                    OutlinedButton(
                        onClick = { geigerEnabled = !geigerEnabled },
                        modifier = Modifier.weight(1f)
                    ) { Text(if (geigerEnabled) "Geiger: ON" else "Geiger: OFF") }

                    OutlinedButton(
                        onClick = {
                            val saved = ScanReportExporter.exportToDownloadsCsv(context, results.values.toList())
                            Toast.makeText(context, if (saved != null) "Saved: $saved" else "Export failed", Toast.LENGTH_SHORT).show()
                        },
                        enabled = results.isNotEmpty()
                    ) { Text("CSV") }
                }

                Spacer(modifier = Modifier.height(8.dp))

                InteractiveVerkadaRadar(
                    devices = results.values.toList(),
                    selectedTargetId = selectedTargetId,
                    onSelectTarget = { target ->
                        selectedTargetId = target?.id
                        noteInput = target?.fieldNote.orEmpty()
                    }
                )

                selectedTargetId?.let { id ->
                    results[id]?.let { target ->
                        Card(
                            colors = CardDefaults.cardColors(containerColor = Color(0xFF0F2942)),
                            modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)
                        ) {
                            Column(modifier = Modifier.padding(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text("LOCKED: ${target.label} (${target.id})", color = Color(0xFF38BDF8), fontWeight = FontWeight.Bold)
                                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    OutlinedTextField(
                                        value = noteInput,
                                        onValueChange = { noteInput = it },
                                        placeholder = { Text("Room / ceiling location note...") },
                                        singleLine = true,
                                        modifier = Modifier.weight(1f)
                                    )
                                    Button(onClick = {
                                        results[id] = target.copy(fieldNote = noteInput.trim())
                                        FieldAuditStore.saveDevices(context, results.values)
                                        Toast.makeText(context, "Saved", Toast.LENGTH_SHORT).show()
                                    }) { Text("Tag") }
                                }
                            }
                        }
                    }
                }

                LazyColumn(verticalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.weight(1f)) {
                    items(results.values.sortedBy { it.sortMetric }, key = { it.id }) { dev ->
                        Card(modifier = Modifier.fillMaxWidth()) {
                            Column(modifier = Modifier.padding(10.dp)) {
                                Text("${dev.label} • ${dev.source}", fontWeight = FontWeight.SemiBold)
                                Text(dev.detail, style = MaterialTheme.typography.bodySmall, color = Color.LightGray)
                                if (dev.fieldNote.isNotBlank()) {
                                    Text("Note: ${dev.fieldNote}", style = MaterialTheme.typography.labelSmall, color = Color(0xFF38BDF8))
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
