package com.example.verkadascanner

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import java.util.UUID

/**
 * Manual field-audit capture for ACC-CEL-LTE-2.
 * This records observed/inventory data; it does not communicate with or configure the modem.
 */
@Composable
fun CellularBackupAssetCard(
    onAdd: (DiscoveredDevice) -> Unit,
    modifier: Modifier = Modifier
) {
    var panelReference by remember { mutableStateOf("") }
    var locationNote by remember { mutableStateOf("") }
    var observedCarrier by remember { mutableStateOf("") }
    var observedSignal by remember { mutableStateOf("") }
    var testResult by remember { mutableStateOf("Not tested") }

    Card(modifier.fillMaxWidth()) {
        Column(
            Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(7.dp)
        ) {
            Text("CELLULAR BACKUP • ACC-CEL-LTE-2", style = MaterialTheme.typography.titleSmall)
            Text(
                "BP52 USB 2.0 backup communicator • Cat 6 LTE • alarm signaling only; not a video uplink.",
                style = MaterialTheme.typography.bodySmall
            )
            Text(
                "Power: 5V USB-A • 0.15W standby / 2.5W max • multi-carrier Verkada SIM.",
                style = MaterialTheme.typography.bodySmall
            )
            OutlinedTextField(
                value = panelReference,
                onValueChange = { panelReference = it },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                label = { Text("Associated BP52 panel / asset ID") }
            )
            OutlinedTextField(
                value = locationNote,
                onValueChange = { locationNote = it },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                label = { Text("Site / room / enclosure location") }
            )
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                OutlinedTextField(
                    value = observedCarrier,
                    onValueChange = { observedCarrier = it },
                    modifier = Modifier.weight(1f),
                    singleLine = true,
                    label = { Text("Carrier (observed)") }
                )
                OutlinedTextField(
                    value = observedSignal,
                    onValueChange = { observedSignal = it },
                    modifier = Modifier.weight(1f),
                    singleLine = true,
                    label = { Text("Signal / LEDs") }
                )
            }
            OutlinedTextField(
                value = testResult,
                onValueChange = { testResult = it },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                label = { Text("Failover test result / notes") }
            )
            Button(
                onClick = {
                    val details = buildString {
                        append("BP52 USB 2.0 • Cat 6 LTE • 5V USB-A • 0.15W standby / 2.5W max")
                        if (observedCarrier.isNotBlank()) append(" • Carrier: ${observedCarrier.trim()}")
                        if (observedSignal.isNotBlank()) append(" • Signal: ${observedSignal.trim()}")
                        append(" • Failover test: ${testResult.trim().ifBlank { "Not tested" }}")
                    }
                    val note = listOf(
                        panelReference.takeIf { it.isNotBlank() }?.let { "BP52: ${it.trim()}" },
                        locationNote.takeIf { it.isNotBlank() }?.let { "Location: ${it.trim()}" }
                    ).filterNotNull().joinToString(" • ")
                    onAdd(
                        DiscoveredDevice(
                            id = "ACC-CEL-LTE-2:${UUID.randomUUID()}",
                            source = "Infrastructure • Cellular Backup",
                            label = "ACC-CEL-LTE-2 Cellular Backup Communicator",
                            detail = details,
                            sortMetric = 0.0,
                            fieldNote = note
                        )
                    )
                    panelReference = ""
                    locationNote = ""
                    observedCarrier = ""
                    observedSignal = ""
                    testResult = "Not tested"
                },
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("Add to Field Audit")
            }
        }
    }
}
