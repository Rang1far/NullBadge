package org.nullbadge.app.ui.screens

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.launch
import org.nullbadge.app.ble.ConnectionPhase
import org.nullbadge.app.protocol.BadgeFile
import org.nullbadge.app.ui.theme.NullPalette

@Composable
fun FreeBadgeSpaceDialog(
    neededKb: Int,
    freeMemKb: Int,
    badgeFiles: List<BadgeFile>,
    knownClipSizesKb: Map<String, Int> = emptyMap(),
    onDeleteFiles: suspend (List<BadgeFile>) -> Result<ConnectionPhase.Connected>,
    onProceedToUpload: () -> Unit,
    onDismiss: () -> Unit
) {
    val scope = rememberCoroutineScope()
    var selectedClusters by remember(badgeFiles) { mutableStateOf(setOf<Int>()) }
    var isDeleting by remember { mutableStateOf(false) }
    var statusNotice by remember { mutableStateOf<String?>(null) }

    val selectedFiles = remember(selectedClusters, badgeFiles) {
        badgeFiles.filter { it.cluster in selectedClusters }
    }
    val hasEnoughNow = freeMemKb >= neededKb

    Dialog(
        onDismissRequest = { if (!isDeleting) onDismiss() },
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            shape = RoundedCornerShape(30.dp),
            color = NullPalette.Surface1,
            border = BorderStroke(1.dp, NullPalette.Hairline),
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 18.dp)
        ) {
            Column(
                modifier = Modifier.padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        text = "Free Badge Memory",
                        style = MaterialTheme.typography.titleLarge,
                        color = NullPalette.PureWhite
                    )
                    Text(
                        text = "Clip needs ~$neededKb KB • Badge has $freeMemKb KB free.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = NullPalette.MutedWhite
                    )
                    if (!hasEnoughNow && badgeFiles.isNotEmpty()) {
                        Text(
                            text = "Need ~${neededKb - freeMemKb} KB more — select files to delete:",
                            style = MaterialTheme.typography.labelMedium,
                            color = NullPalette.Destructive
                        )
                    }
                }

                statusNotice?.let { msg ->
                    Surface(
                        shape = RoundedCornerShape(16.dp),
                        color = Color(0xFF2B1214),
                        border = BorderStroke(1.dp, NullPalette.Destructive.copy(alpha = 0.7f)),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = msg,
                            style = MaterialTheme.typography.labelMedium,
                            color = NullPalette.Destructive,
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)
                        )
                    }
                }

                if (isDeleting) {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        LinearProgressIndicator(
                            modifier = Modifier.fillMaxWidth(),
                            color = NullPalette.Destructive,
                            trackColor = NullPalette.Surface3
                        )
                        Text(
                            text = "Removing files & checking badge memory...",
                            style = MaterialTheme.typography.labelSmall,
                            color = NullPalette.MutedWhite
                        )
                    }
                }

                if (badgeFiles.isEmpty()) {
                    Surface(
                        shape = RoundedCornerShape(20.dp),
                        color = NullPalette.Surface2,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = if (hasEnoughNow) {
                                "Badge has enough free memory now ($freeMemKb KB free). Ready to upload."
                            } else {
                                "No stored files left to remove ($freeMemKb KB free vs ~$neededKb KB needed). Cancel and lower FPS/quality or trim shorter."
                            },
                            style = MaterialTheme.typography.bodyMedium,
                            color = if (hasEnoughNow) NullPalette.PureWhite else NullPalette.Destructive,
                            modifier = Modifier.padding(16.dp)
                        )
                    }
                } else {
                    LazyColumn(
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 300.dp)
                    ) {
                        itemsIndexed(badgeFiles, key = { _, f -> "${f.cluster}_${f.name}" }) { idx, file ->
                            val isSelected = file.cluster in selectedClusters
                            val top = if (idx == 0) 22.dp else 6.dp
                            val bottom = if (idx == badgeFiles.lastIndex) 22.dp else 6.dp
                            val rowBg by animateColorAsState(
                                targetValue = if (isSelected) Color(0xFF2B1214) else NullPalette.Surface2,
                                label = "freeSpaceRowBg"
                            )
                            val rowBorder by animateColorAsState(
                                targetValue = if (isSelected) NullPalette.Destructive.copy(alpha = 0.72f) else NullPalette.Hairline,
                                label = "freeSpaceRowBorder"
                            )

                            fun toggleSelection() {
                                if (isDeleting) return
                                statusNotice = null
                                selectedClusters = if (isSelected) {
                                    selectedClusters - file.cluster
                                } else {
                                    selectedClusters + file.cluster
                                }
                            }

                            val estSize = knownClipSizesKb[file.name]
                            val meta = if (estSize != null) {
                                "~$estSize KB • #${file.fileNum} • cluster ${file.cluster}"
                            } else {
                                "#${file.fileNum} • cluster ${file.cluster}"
                            }

                            Surface(
                                shape = RoundedCornerShape(
                                    topStart = top,
                                    topEnd = top,
                                    bottomStart = bottom,
                                    bottomEnd = bottom
                                ),
                                color = rowBg,
                                border = BorderStroke(1.dp, rowBorder),
                                onClick = ::toggleSelection,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    Column(
                                        modifier = Modifier.weight(1f),
                                        verticalArrangement = Arrangement.spacedBy(2.dp)
                                    ) {
                                        Text(
                                            text = file.name,
                                            style = MaterialTheme.typography.titleMedium,
                                            color = NullPalette.PureWhite,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        Text(
                                            text = meta,
                                            style = MaterialTheme.typography.labelSmall,
                                            color = if (isSelected) NullPalette.Destructive else NullPalette.MutedWhite
                                        )
                                    }
                                    Spacer(Modifier.width(10.dp))
                                    Surface(
                                        shape = CircleShape,
                                        color = if (isSelected) NullPalette.Destructive else NullPalette.Surface3,
                                        border = BorderStroke(
                                            1.dp,
                                            if (isSelected) NullPalette.Destructive else NullPalette.Destructive.copy(alpha = 0.45f)
                                        ),
                                        onClick = ::toggleSelection,
                                        modifier = Modifier.size(40.dp)
                                    ) {
                                        Box(contentAlignment = Alignment.Center) {
                                            Icon(
                                                imageVector = if (isSelected) Icons.Rounded.Close else Icons.Rounded.DeleteOutline,
                                                contentDescription = if (isSelected) "Deselect" else "Select for deletion",
                                                tint = if (isSelected) NullPalette.PitchBlack else NullPalette.Destructive,
                                                modifier = Modifier.size(19.dp)
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    OutlinedButton(
                        onClick = onDismiss,
                        enabled = !isDeleting,
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("Cancel")
                    }
                    Button(
                        onClick = {
                            if (hasEnoughNow) {
                                onProceedToUpload()
                                return@Button
                            }
                            if (selectedFiles.isEmpty() || isDeleting) return@Button
                            scope.launch {
                                isDeleting = true
                                statusNotice = null
                                onDeleteFiles(selectedFiles).onSuccess { updated ->
                                    val newFreeKb = updated.hardwareInfo?.freeMemKb
                                    selectedClusters = emptySet()
                                    isDeleting = false
                                    if (newFreeKb == null) {
                                        statusNotice = "Deleted files, but could not read free space from badge. Tap Refresh or try again."
                                    } else if (newFreeKb >= neededKb) {
                                        onProceedToUpload()
                                    } else {
                                        val left = updated.bagFiles
                                        statusNotice = if (left.isEmpty()) {
                                            "Still not enough memory ($newFreeKb KB free, need ~$neededKb KB). Cancel and lower FPS/quality or trim shorter."
                                        } else {
                                            "Still need ~${neededKb - newFreeKb} KB more ($newFreeKb KB free vs ~$neededKb KB needed). Remove more files or Cancel."
                                        }
                                    }
                                }.onFailure { err ->
                                    isDeleting = false
                                    statusNotice = "Delete failed: ${err.message}"
                                }
                            }
                        },
                        enabled = !isDeleting && (hasEnoughNow || selectedFiles.isNotEmpty()),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = if (hasEnoughNow) NullPalette.PureWhite else NullPalette.Destructive,
                            contentColor = NullPalette.PitchBlack,
                            disabledContainerColor = NullPalette.Surface4,
                            disabledContentColor = NullPalette.MutedWhite
                        ),
                        modifier = Modifier.weight(1f)
                    ) {
                        Text(
                            text = when {
                                hasEnoughNow -> "Upload Now"
                                selectedFiles.isNotEmpty() -> "Delete (${selectedFiles.size}) & Upload"
                                badgeFiles.isEmpty() -> "Not Enough Space"
                                else -> "Delete & Upload"
                            },
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
        }
    }
}
