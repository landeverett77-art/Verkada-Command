package com.example.verkadascanner

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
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
                Surface(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)) { VerkadaFieldScannerApp() }
            }
        }
    }
}

@SuppressLint("MissingPermission")
@Composable
fun VerkadaFieldScannerApp() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val mainHandler = remember { Handler(Looper.getMainLooper()) }

    val results = remember { mutableStateMapOf<String, DiscoveredDevice>() }
    var selectedTargetId by remember { mutableStateOf<String?>(null) }
    var activeTab by remember { mutableIntStateOf(0) }
    var noteInput by remember { mutableStateOf("") }
    var editingObservationId by remember { mutableStateOf<String?>(null) }
    var editingObservationNote by remember { mutableStateOf("") }
    var pendingDeleteId by remember { mutableStateOf<String?>(null) }
    var customCidrInput by remember { mutableStateOf("") }
    var isScanning by remember { mutableStateOf(false) }
    var geigerEnabled by remember { mutableStateOf(true) }
    var statusText by remember { mutableStateOf("STANDBY • Ready for authorized walkthrough") }
    var sweepProgress by remember { mutableFloatStateOf(0f) }
    var sweepLoopJob by remember { mutableStateOf<Job?>(null) }

    val latestCidr by rememberUpdatedState(customCidrInput)
    val latestSelectedId by rememberUpdatedState(selectedTargetId)
    val latestGeigerEnabled by rememberUpdatedState(geigerEnabled)
    val geiger = remember { ProximityGeigerFeedback(context) }
    val kalmanFilters = remember { mutableMapOf<String, KalmanRssiFilter>() }
    val scanner = remember {
        (context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager)
            .adapter?.bluetoothLeScanner
    }

    DisposableEffect(isScanning) {
        val window = (context as? Activity)?.window
        if (isScanning) window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        onDispose { window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
    }

    val permissions = remember {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }
    }

    fun hasScanPermissions(): Boolean = permissions.all {
        context.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED
    }

    val bleCallback = remember {
        object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                mainHandler.post {
                    val mac = result.device.address ?: return@post
                    val name = result.scanRecord?.deviceName.orEmpty()
                    if (!VerkadaCameraDetector.isVerkadaCameraBle(mac, name)) return@post

                    val smoothRssi = kalmanFilters.getOrPut(mac) { KalmanRssiFilter() }
                        .filter(result.rssi.toDouble())
                    val meters = 10.0.pow((-59.0 - smoothRssi) / (10.0 * 2.8))
                        .coerceIn(0.5, 30.0)
                    val previous = results[mac]
                    results[mac] = DiscoveredDevice(
                        id = mac,
                        source = "BLE Proximity",
                        label = name.ifBlank { "Verkada Camera candidate" },
                        detail = "BLE • RSSI ${result.rssi} dBm • approx. ${"%.1f".format(meters)} m",
                        sortMetric = meters,
                        rawRssi = result.rssi,
                        lastSeenMs = System.currentTimeMillis(),
                        fieldNote = previous?.fieldNote.orEmpty()
                    )
                    FieldAuditStore.saveDevices(context, results.values)
                    if (latestGeigerEnabled &&
                        (latestSelectedId == null || latestSelectedId == mac)
                    ) geiger.onSignalDetected(result.rssi)
                }
            }

            override fun onScanFailed(errorCode: Int) {
                mainHandler.post { statusText = "BLE scan failed • code $errorCode" }
            }
        }
    }

    fun stopWalkthroughSweep() {
        sweepLoopJob?.cancel()
        sweepLoopJob = null
        try { scanner?.stopScan(bleCallback) } catch (_: SecurityException) { }
        isScanning = false
        sweepProgress = 0f
        statusText = "PAUSED • ${results.size} observations saved"
    }

    fun beginWalkthroughSweep() {
        if (isScanning) return
        if (scanner == null) {
            statusText = "Bluetooth LE scanner unavailable"
            return
        }
        try {
            scanner.startScan(
                null,
                ScanSettings.Builder()
                    .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                    .build(),
                bleCallback
            )
        } catch (_: SecurityException) {
            statusText = "Bluetooth permission required"
            return
        }

        isScanning = true
        sweepLoopJob?.cancel()
        sweepLoopJob = scope.launch {
            var pass = 0
            while (isActive) {
                pass++
                val now = System.currentTimeMillis()
                results.values
                    .filter { it.source == "BLE Proximity" && now - it.lastSeenMs > 10_000L }
                    .map { it.id }
                    .forEach { results.remove(it) }

                val subnet = if (latestCidr.isNotBlank()) {
                    FieldAuditStore.parseCidrToHosts(latestCidr)
                } else {
                    SubnetSweepEngine.getActiveSubnetHosts(context)
                }

                if (subnet == null) {
                    statusText = "BLE RADAR ACTIVE • No valid Wi-Fi subnet; enter an authorized CIDR"
                    sweepProgress = 0f
                } else {
                    val (cidr, hosts) = subnet
                    statusText = "SWEEP #$pass • $cidr • ${hosts.size} hosts"
                    sweepProgress = 0f
                    try {
                        SubnetSweepEngine.sweepHosts(
                            hosts = hosts,
                            onProgress = { done, total ->
                                sweepProgress = done.toFloat() / total.coerceAtLeast(1)
                            },
                            onCameraFound = { camera ->
                                val old = results[camera.ip]
                                results[camera.ip] = DiscoveredDevice(
                                    id = camera.ip,
                                    source = "Wi-Fi LAN",
                                    label = camera.modelOrCertCn,
                                    detail = "IP ${camera.ip} • RTSP ${if (camera.rtspEnabled) "reachable" else "not detected"}",
                                    sortMetric = 0.0,
                                    lastSeenMs = System.currentTimeMillis(),
                                    fieldNote = old?.fieldNote.orEmpty()
                                )
                                FieldAuditStore.saveDevices(context, results.values)
                            }
                        )
                        statusText = "SWEEP #$pass COMPLETE • BLE remains active • next pass in 5s"
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        statusText = "Sweep error: ${error.message ?: "unknown"}"
                    }
                }
                delay(5_000L)
            }
        }
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        if (grants.values.all { it }) beginWalkthroughSweep()
        else statusText = "Bluetooth permission denied • Radar sweep not started"
    }
    val cameraPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (!granted) statusText = "Camera permission denied • Optical finder unavailable"
    }

    LaunchedEffect(Unit) {
        FieldAuditStore.loadDevices(context).forEach { results[it.id] = it }
    }

    DisposableEffect(Unit) {
        onDispose {
            sweepLoopJob?.cancel()
            try { scanner?.stopScan(bleCallback) } catch (_: SecurityException) { }
            geiger.release()
        }
    }

    Scaffold(
        topBar = {
            Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp)) {
                Text("VERKADA RADAR SWEEP", style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold, color = Color(0xFF42E8FF))
                Text("WIRELESS CAMERA FIELD SURVEY", style = MaterialTheme.typography.labelSmall,
                    color = Color(0xFF7DAFCB))
            }
        }
    ) { padding ->
        Column(
            modifier = Modifier.padding(padding).fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 12.dp),
            verticalArrangement = Arrangement.spacedBy(7.dp)
        ) {
            Text(statusText, style = MaterialTheme.typography.bodySmall, color = Color(0xFF94CBE8))
            if (isScanning) LinearProgressIndicator(
                progress = { sweepProgress }, modifier = Modifier.fillMaxWidth()
            )

            TabRow(selectedTabIndex = activeTab) {
                Tab(selected = activeTab == 0, onClick = { activeTab = 0 }, text = { Text("Radar Sweep") })
                Tab(selected = activeTab == 1, onClick = {
                    activeTab = 1
                    if (context.checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
                        cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
                    }
                }, text = { Text("Optical Finder") })
            }

            if (activeTab == 0) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                OutlinedTextField(
                    value = customCidrInput,
                    onValueChange = { customCidrInput = it },
                    placeholder = { Text("Auto Wi-Fi subnet or authorized CIDR") },
                    singleLine = true,
                    modifier = Modifier.weight(1f)
                )
                OutlinedButton(
                    onClick = {
                        stopWalkthroughSweep()
                        results.clear()
                        selectedTargetId = null
                        noteInput = ""
                        kalmanFilters.clear()
                        FieldAuditStore.clearAll(context)
                        statusText = "AUDIT CLEARED • Ready"
                    },
                    enabled = results.isNotEmpty()
                ) { Text("Clear") }
            }

            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Button(
                    onClick = {
                        if (isScanning) stopWalkthroughSweep()
                        else if (hasScanPermissions()) beginWalkthroughSweep()
                        else permissionLauncher.launch(permissions)
                    },
                    modifier = Modifier.weight(1.3f)
                ) { Text(if (isScanning) "Stop Sweep" else "Start Sweep") }
                OutlinedButton(
                    onClick = { geigerEnabled = !geigerEnabled },
                    modifier = Modifier.weight(1f)
                ) { Text(if (geigerEnabled) "Geiger ON" else "Geiger OFF") }
                OutlinedButton(
                    onClick = {
                        val saved = ScanReportExporter.exportToDownloadsCsv(context, results.values.toList())
                        Toast.makeText(context, saved ?: "Export failed", Toast.LENGTH_SHORT).show()
                    },
                    enabled = results.isNotEmpty()
                ) { Text("CSV") }
            }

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
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            Modifier.padding(8.dp),
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(target.label, color = Color(0xFF42E8FF),
                                    fontWeight = FontWeight.Bold)
                                Text(target.id, style = MaterialTheme.typography.labelSmall)
                                OutlinedTextField(
                                    value = noteInput,
                                    onValueChange = { noteInput = it },
                                    placeholder = { Text("Room / location note") },
                                    singleLine = true,
                                    modifier = Modifier.fillMaxWidth()
                                )
                            }
                            Button(onClick = {
                                results[id] = target.copy(fieldNote = noteInput.trim())
                                FieldAuditStore.saveDevices(context, results.values)
                            }) { Text("Save") }
                        }
                    }
                }
            }

            CellularBackupAssetCard(
                onAdd = { asset ->
                    val panelKey = asset.fieldNote
                        .lineSequence()
                        .firstOrNull { it.startsWith("BP52: ") }
                        ?.removePrefix("BP52: ")
                        ?.trim()
                        ?.lowercase()
                    val duplicate = panelKey?.takeIf { it.isNotBlank() }?.let { key ->
                        results.values.any { existing ->
                            existing.source == "Infrastructure • Cellular Backup" &&
                                existing.fieldNote.lineSequence().any { line ->
                                    line.startsWith("BP52: ") &&
                                        line.removePrefix("BP52: ").trim().lowercase() == key
                                }
                        }
                    } == true
                    if (duplicate) {
                        statusText = "DUPLICATE • A cellular backup record already exists for this BP52 ID"
                    } else {
                        results[asset.id] = asset
                        FieldAuditStore.saveDevices(context, results.values)
                        statusText = "ASSET ADDED • ACC-CEL-LTE-2 saved to field audit"
                    }
                }
            )

            Text("OBSERVATIONS • ${results.size}", style = MaterialTheme.typography.labelLarge,
                color = Color(0xFF42E8FF))
            Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                results.values.sortedWith(
                    compareBy<DiscoveredDevice> { if (it.source == "BLE Proximity") 0 else 1 }
                        .thenBy { it.sortMetric }
                ).forEach { device ->
                    Card(Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(9.dp)) {
                            Text("${device.label} • ${device.source}",
                                fontWeight = FontWeight.SemiBold)
                            Text(device.detail, style = MaterialTheme.typography.bodySmall,
                                color = Color.LightGray)
                            if (device.fieldNote.isNotBlank()) Text(
                                "Note: ${device.fieldNote}",
                                style = MaterialTheme.typography.labelSmall,
                                color = Color(0xFF42E8FF)
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                TextButton(onClick = {
                                    editingObservationId = device.id
                                    editingObservationNote = device.fieldNote
                                }) { Text("Edit note") }
                                TextButton(onClick = { pendingDeleteId = device.id }) {
                                    Text("Delete", color = MaterialTheme.colorScheme.error)
                                }
                            }
                        }
                    }
                }
            }
            editingObservationId?.let { id ->
                AlertDialog(
                    onDismissRequest = { editingObservationId = null },
                    title = { Text("Edit observation note") },
                    text = {
                        OutlinedTextField(
                            value = editingObservationNote,
                            onValueChange = { editingObservationNote = it },
                            label = { Text("Field note") },
                            modifier = Modifier.fillMaxWidth()
                        )
                    },
                    confirmButton = {
                        TextButton(onClick = {
                            results[id]?.let { current ->
                                results[id] = current.copy(fieldNote = editingObservationNote.trim())
                                FieldAuditStore.saveDevices(context, results.values)
                                statusText = "OBSERVATION UPDATED"
                            }
                            editingObservationId = null
                        }) { Text("Save") }
                    },
                    dismissButton = {
                        TextButton(onClick = { editingObservationId = null }) { Text("Cancel") }
                    }
                )
            }
            pendingDeleteId?.let { id ->
                AlertDialog(
                    onDismissRequest = { pendingDeleteId = null },
                    title = { Text("Delete observation?") },
                    text = { Text("This removes the selected observation from this device's field audit. This cannot be undone.") },
                    confirmButton = {
                        TextButton(onClick = {
                            results.remove(id)
                            FieldAuditStore.saveDevices(context, results.values)
                            if (selectedTargetId == id) selectedTargetId = null
                            statusText = "OBSERVATION DELETED"
                            pendingDeleteId = null
                        }) { Text("Delete", color = MaterialTheme.colorScheme.error) }
                    },
                    dismissButton = {
                        TextButton(onClick = { pendingDeleteId = null }) { Text("Cancel") }
                    }
                )
            }
            } else {
                OpticalFinderScreen()
            }
        }
    }
}
