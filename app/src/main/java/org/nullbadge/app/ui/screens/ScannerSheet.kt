package org.nullbadge.app.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.BluetoothSearching
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Link
import androidx.compose.material.icons.rounded.QrCodeScanner
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import org.nullbadge.app.ble.ScannedBadge
import org.nullbadge.app.ui.theme.NullPalette

private val STRICT_MAC_REGEX = Regex("^[0-9A-Fa-f]{2}(:[0-9A-Fa-f]{2}){5}$")

internal fun isValidMacAddress(raw: String): Boolean = STRICT_MAC_REGEX.matches(raw.trim())

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun ScannerSheet(
    isScanning: Boolean,
    devices: List<ScannedBadge>,
    initialMac: String,
    onRescan: () -> Unit,
    onConnect: (address: String, name: String) -> Unit,
    onQrScanned: (String) -> Unit,
    onEnsureCameraPermission: (onGranted: () -> Unit) -> Unit,
    onDismiss: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var manualMac by remember { mutableStateOf(initialMac) }
    var showQrCamera by remember { mutableStateOf(false) }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = NullPalette.Surface1,
        contentColor = NullPalette.PureWhite
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp)
                .padding(bottom = 28.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                    if (isScanning) {
                        LoadingIndicator(
                            modifier = Modifier.size(32.dp),
                            color = NullPalette.PureWhite
                        )
                    } else {
                        Icon(Icons.AutoMirrored.Rounded.BluetoothSearching, contentDescription = null)
                    }
                    Spacer(Modifier.width(12.dp))
                    Column {
                        Text("Pair Smart Badge", style = MaterialTheme.typography.titleLarge)
                        Text(
                            "Scan badge QR or pick nearby device",
                            style = MaterialTheme.typography.bodyMedium,
                            color = NullPalette.MutedWhite
                        )
                    }
                }
                IconButton(onClick = onRescan) {
                    Icon(Icons.Rounded.Refresh, contentDescription = "Rescan")
                }
            }

            Spacer(Modifier.height(14.dp))

            // Primary QR Scan button
            Button(
                onClick = {
                    onEnsureCameraPermission { showQrCamera = true }
                },
                colors = ButtonDefaults.buttonColors(
                    containerColor = NullPalette.PureWhite,
                    contentColor = NullPalette.PitchBlack
                ),
                modifier = Modifier.fillMaxWidth()
            ) {
                Icon(Icons.Rounded.QrCodeScanner, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text("Scan Badge QR with Camera")
            }

            Spacer(Modifier.height(10.dp))

            // Direct MAC connect fallback
            val trimmedMac = manualMac.trim()
            val validManualMac = isValidMacAddress(trimmedMac)
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedTextField(
                    value = manualMac,
                    onValueChange = { manualMac = it.uppercase() },
                    label = { Text("Direct MAC") },
                    placeholder = { Text("AA:BB:CC:DD:EE:FF") },
                    isError = trimmedMac.isNotEmpty() && !validManualMac,
                    supportingText = if (trimmedMac.isNotEmpty() && !validManualMac) {
                        { Text("Enter valid hex format AA:BB:CC:DD:EE:FF") }
                    } else {
                        null
                    },
                    singleLine = true,
                    textStyle = MaterialTheme.typography.labelMedium,
                    modifier = Modifier.weight(1f)
                )
                OutlinedButton(
                    onClick = { onConnect(trimmedMac, "Smart Badge") },
                    enabled = validManualMac
                ) {
                    Icon(Icons.Rounded.Link, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Connect")
                }
            }

            val badgeCandidates = remember(devices) { devices.filter { it.isBadgeCandidate } }
            val otherDevices = remember(devices) { devices.filterNot { it.isBadgeCandidate } }
            var showOtherDevices by remember { mutableStateOf(false) }

            Spacer(Modifier.height(16.dp))
            Text(
                "DETECTED BADGES (${badgeCandidates.size})",
                style = MaterialTheme.typography.labelSmall,
                color = NullPalette.MutedWhite
            )
            Spacer(Modifier.height(8.dp))

            LazyColumn(
                verticalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 340.dp)
            ) {
                if (badgeCandidates.isEmpty()) {
                    item {
                        Surface(
                            shape = RoundedCornerShape(20.dp),
                            color = NullPalette.Surface2,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(
                                text = if (isScanning) {
                                    "Scanning for compatible badges..."
                                } else {
                                    "No compatible badges found. Put badge in pairing mode and tap Refresh."
                                },
                                style = MaterialTheme.typography.bodyMedium,
                                color = NullPalette.MutedWhite,
                                modifier = Modifier.padding(18.dp)
                            )
                        }
                    }
                } else {
                    itemsIndexed(badgeCandidates, key = { _, d -> "badge_${d.address}" }) { index, dev ->
                        val topCorner = if (index == 0) 24.dp else 8.dp
                        val botCorner = if (index == badgeCandidates.lastIndex) 24.dp else 8.dp
                        ScannedDeviceRow(
                            device = dev,
                            topCorner = topCorner,
                            botCorner = botCorner,
                            onClick = { onConnect(dev.address, dev.name) }
                        )
                    }
                }

                if (otherDevices.isNotEmpty()) {
                    item {
                        TextButton(
                            onClick = { showOtherDevices = !showOtherDevices },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(
                                text = if (showOtherDevices) {
                                    "Hide other Bluetooth devices (${otherDevices.size})"
                                } else {
                                    "Show other Bluetooth devices (${otherDevices.size})"
                                },
                                style = MaterialTheme.typography.labelMedium,
                                color = NullPalette.MutedWhite
                            )
                            Spacer(Modifier.width(6.dp))
                            Icon(
                                imageVector = if (showOtherDevices) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                                contentDescription = null,
                                tint = NullPalette.MutedWhite,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                    }
                    if (showOtherDevices) {
                        itemsIndexed(otherDevices, key = { _, d -> "other_${d.address}" }) { index, dev ->
                            val topCorner = if (index == 0) 20.dp else 8.dp
                            val botCorner = if (index == otherDevices.lastIndex) 20.dp else 8.dp
                            ScannedDeviceRow(
                                device = dev,
                                topCorner = topCorner,
                                botCorner = botCorner,
                                onClick = { onConnect(dev.address, dev.name) }
                            )
                        }
                    }
                }
            }
        }
    }

    if (showQrCamera) {
        QrScannerDialog(
            onQrDecoded = { payload ->
                showQrCamera = false
                onQrScanned(payload)
            },
            onDismiss = { showQrCamera = false }
        )
    }
}

@Composable
private fun ScannedDeviceRow(
    device: ScannedBadge,
    topCorner: androidx.compose.ui.unit.Dp,
    botCorner: androidx.compose.ui.unit.Dp,
    onClick: () -> Unit
) {
    val isCandidate = device.isBadgeCandidate
    Surface(
        shape = RoundedCornerShape(
            topStart = topCorner,
            topEnd = topCorner,
            bottomStart = botCorner,
            bottomEnd = botCorner
        ),
        color = if (isCandidate) NullPalette.Surface3 else NullPalette.Surface2,
        border = if (isCandidate) BorderStroke(1.dp, NullPalette.PureWhite.copy(alpha = 0.45f)) else null,
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = device.name,
                    style = MaterialTheme.typography.titleMedium,
                    color = NullPalette.PureWhite
                )
                Text(
                    text = device.address,
                    style = MaterialTheme.typography.labelMedium,
                    color = NullPalette.MutedWhite
                )
            }
            Surface(
                shape = RoundedCornerShape(50),
                color = if (isCandidate) NullPalette.PureWhite else NullPalette.Surface4
            ) {
                Text(
                    text = if (isCandidate) "BADGE • ${device.rssi} dBm" else "${device.rssi} dBm",
                    style = MaterialTheme.typography.labelSmall,
                    color = if (isCandidate) NullPalette.PitchBlack else NullPalette.PureWhite,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                )
            }
        }
    }
}
