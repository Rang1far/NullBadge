package org.nullbadge.app.ui.screens

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.BluetoothSearching
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.BatteryAlert
import androidx.compose.material.icons.rounded.BatteryChargingFull
import androidx.compose.material.icons.rounded.BatteryFull
import androidx.compose.material.icons.rounded.Bluetooth
import androidx.compose.material.icons.rounded.BluetoothConnected
import androidx.compose.material.icons.rounded.BrokenImage
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Collections
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.Image
import androidx.compose.material.icons.rounded.LinkOff
import androidx.compose.material.icons.rounded.Movie
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.SdStorage
import androidx.compose.material.icons.rounded.TextFields
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ContainedLoadingIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FloatingToolbarDefaults
import androidx.compose.material3.HorizontalFloatingToolbar
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SplitButtonDefaults
import androidx.compose.material3.SplitButtonLayout
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.nullbadge.app.ble.ConnectionPhase
import org.nullbadge.app.ble.UnsupportedBadgeInfo
import org.nullbadge.app.ble.UploadProgress
import org.nullbadge.app.ble.formatBadgeDiagnostics
import org.nullbadge.app.data.RememberedBadge
import org.nullbadge.app.data.SavedClip
import org.nullbadge.app.media.AviSizeEstimator
import org.nullbadge.app.media.EncodeConfig
import org.nullbadge.app.media.QualityTier
import org.nullbadge.app.protocol.BadgeFile
import org.nullbadge.app.protocol.BadgeHardwareInfo
import org.nullbadge.app.ui.CreatorSheetMode
import org.nullbadge.app.ui.NullBadgeViewModel
import org.nullbadge.app.ui.resolveConfigForHardware
import org.nullbadge.app.ui.theme.NullPalette

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun NullBadgeApp(
    viewModel: NullBadgeViewModel,
    onPickVideo: () -> Unit,
    onPickImageOrGif: () -> Unit,
    onPickSlideshow: () -> Unit,
    onEnsureBlePermissions: (onGranted: () -> Unit) -> Unit,
    onEnsureCameraPermission: (onGranted: () -> Unit) -> Unit
) {
    val phase by viewModel.phase.collectAsState()
    val isScanning by viewModel.isScanning.collectAsState()
    val scannedDevices by viewModel.scannedDevices.collectAsState()
    val uploadProgress by viewModel.uploadProgress.collectAsState()
    val rememberedBadge by viewModel.rememberedBadge.collectAsState()
    val savedClips by viewModel.savedClips.collectAsState()
    val selectedTab by viewModel.selectedTab.collectAsState()
    val showScanner by viewModel.showScanner.collectAsState()
    val showSettings by viewModel.showSettings.collectAsState()
    val defaultConfig by viewModel.defaultEncodeConfig.collectAsState()
    val creatorMode by viewModel.creatorMode.collectAsState()
    val encodeFraction by viewModel.encodeFraction.collectAsState()
    val bannerMessage by viewModel.bannerMessage.collectAsState()
    val pendingFreeSpaceClip by viewModel.pendingFreeSpaceClip.collectAsState()

    val snackbarHostState = remember { SnackbarHostState() }
    val appContext = LocalContext.current
    var showCreateMenu by remember { mutableStateOf(false) }
    var pendingDeleteBadgeFile by remember { mutableStateOf<BadgeFile?>(null) }
    var pendingRenameClip by remember { mutableStateOf<SavedClip?>(null) }
    var overBudgetClip by remember { mutableStateOf<SavedClip?>(null) }

    LaunchedEffect(bannerMessage) {
        val msg = bannerMessage ?: return@LaunchedEffect
        snackbarHostState.showSnackbar(msg)
        viewModel.clearBanner()
    }

    val isConnected = phase is ConnectionPhase.Connected
    val connectedPhase = phase as? ConnectionPhase.Connected
    val activeConfig = resolveConfigForHardware(defaultConfig, connectedPhase?.hardwareInfo)
    val freeMemKb = connectedPhase?.hardwareInfo?.freeMemKb
    val badgeFiles = connectedPhase?.bagFiles.orEmpty()
    val bottomInset = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()

    Scaffold(
        containerColor = NullPalette.PitchBlack,
        contentColor = NullPalette.PureWhite,
        snackbarHost = {
            SnackbarHost(
                hostState = snackbarHostState,
                modifier = Modifier.padding(bottom = 86.dp)
            )
        }
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(top = innerPadding.calculateTopPadding())
        ) {
            LazyColumn(
                modifier = Modifier
                    .fillMaxSize()
                    .statusBarsPadding(),
                contentPadding = PaddingValues(
                    start = 16.dp,
                    end = 16.dp,
                    top = 12.dp,
                    bottom = 112.dp + bottomInset
                ),
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                item {
                    NullHeader(
                        phase = phase,
                        onStatusTap = {
                            if (phase is ConnectionPhase.Connected) {
                                viewModel.refreshBadge()
                            } else {
                                onEnsureBlePermissions { viewModel.openScanner() }
                            }
                        }
                    )
                }

                item {
                    BadgeHeroCard(
                        phase = phase,
                        remembered = rememberedBadge,
                        onQuickConnect = {
                            onEnsureBlePermissions { viewModel.quickConnect() }
                        },
                        onRetryDevice = { addr, name ->
                            onEnsureBlePermissions { viewModel.connectTo(addr, name) }
                        },
                        onScan = {
                            onEnsureBlePermissions { viewModel.openScanner() }
                        },
                        onForget = viewModel::forgetBadge,
                        onDisconnect = viewModel::disconnect,
                        onOpenStorageTab = { viewModel.selectTab(1) },
                        onCopyDiagnostics = { info ->
                            val cm = appContext.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                            cm.setPrimaryClip(ClipData.newPlainText("Badge Diagnostics", formatBadgeDiagnostics(info)))
                            viewModel.notifyBanner("Device info copied")
                        }
                    )
                }

                uploadProgress?.let { progress ->
                    item {
                        UploadProgressCard(
                            progress = progress,
                            onCancel = viewModel::cancelUpload
                        )
                    }
                }

                if (selectedTab == 0) {
                    item {
                        QuickCreateStrip(
                            onVideo = onPickVideo,
                            onImageGif = onPickImageOrGif,
                            onSlideshow = onPickSlideshow,
                            onText = viewModel::openTextCreator
                        )
                    }

                    item {
                        EncodePresetPill(
                            config = activeConfig,
                            onClick = viewModel::openSettings
                        )
                    }

                    item {
                        Text(
                            text = "LOCAL LIBRARY (${savedClips.size})",
                            style = MaterialTheme.typography.labelSmall,
                            color = NullPalette.MutedWhite
                        )
                    }

                    if (savedClips.isEmpty()) {
                        item {
                            EmptyStudioCard(onCreateText = viewModel::openTextCreator)
                        }
                    } else {
                        itemsIndexed(
                            items = savedClips,
                            key = { _, clip -> clip.id }
                        ) { idx, clip ->
                            SavedClipCard(
                                clip = clip,
                                index = idx,
                                total = savedClips.size,
                                freeMemKb = freeMemKb,
                                canUpload = isConnected && uploadProgress == null,
                                onUpload = {
                                    val needKb = AviSizeEstimator.roundUpToFlashClusterKb(clip.sizeBytes)
                                    if (freeMemKb != null && needKb > freeMemKb) {
                                        overBudgetClip = clip
                                    } else {
                                        viewModel.uploadClip(clip)
                                    }
                                },
                                onRename = { pendingRenameClip = clip },
                                onDelete = { viewModel.deleteLocalClip(clip) }
                            )
                        }
                    }
                } else {
                    item {
                        val connected = phase as? ConnectionPhase.Connected
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                text = "BADGE MEMORY (${connected?.bagFiles?.size ?: 0})",
                                style = MaterialTheme.typography.labelSmall,
                                color = NullPalette.MutedWhite
                            )
                            if (connected != null) {
                                Surface(
                                    shape = CircleShape,
                                    color = NullPalette.Surface2,
                                    onClick = viewModel::refreshBadge
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(5.dp)
                                    ) {
                                        Icon(Icons.Rounded.Refresh, contentDescription = null, modifier = Modifier.size(14.dp))
                                        Text("Refresh", style = MaterialTheme.typography.labelSmall)
                                    }
                                }
                            }
                        }
                    }

                    val connected = phase as? ConnectionPhase.Connected
                    if (connected == null) {
                        item {
                            EmptyStateCard(
                                title = "Badge offline",
                                subtitle = "Put your badge in pairing mode and connect to inspect stored files, check free memory, and delete clips."
                            )
                        }
                    } else if (connected.bagFiles.isEmpty()) {
                        item {
                            EmptyStateCard(
                                title = "Badge memory is empty",
                                subtitle = "Upload any saved clip from Studio to immediately store and loop it on the badge screen."
                            )
                        }
                    } else {
                        item {
                            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                connected.bagFiles.forEachIndexed { idx, file ->
                                    BadgeFileRow(
                                        file = file,
                                        index = idx,
                                        total = connected.bagFiles.size,
                                        onDelete = { pendingDeleteBadgeFile = file }
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // Anchored M3 Expressive HorizontalFloatingToolbar with integrated White FAB
            Box(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 16.dp + bottomInset)
            ) {
                HorizontalFloatingToolbar(
                    expanded = true,
                    colors = FloatingToolbarDefaults.standardFloatingToolbarColors(
                        toolbarContainerColor = NullPalette.Surface2,
                        toolbarContentColor = NullPalette.PureWhite
                    ),
                    floatingActionButton = {
                        Box {
                            FloatingToolbarDefaults.VibrantFloatingActionButton(
                                onClick = { showCreateMenu = true },
                                containerColor = NullPalette.PureWhite,
                                contentColor = NullPalette.PitchBlack
                            ) {
                                Icon(Icons.Rounded.Add, contentDescription = "Create clip")
                            }
                            DropdownMenu(
                                expanded = showCreateMenu,
                                onDismissRequest = { showCreateMenu = false },
                                shape = RoundedCornerShape(22.dp),
                                containerColor = NullPalette.Surface3
                            ) {
                                DropdownMenuItem(
                                    text = { Text("Video loop") },
                                    leadingIcon = { Icon(Icons.Rounded.Movie, contentDescription = null) },
                                    onClick = {
                                        showCreateMenu = false
                                        onPickVideo()
                                    }
                                )
                                DropdownMenuItem(
                                    text = { Text("Image or GIF") },
                                    leadingIcon = { Icon(Icons.Rounded.Image, contentDescription = null) },
                                    onClick = {
                                        showCreateMenu = false
                                        onPickImageOrGif()
                                    }
                                )
                                DropdownMenuItem(
                                    text = { Text("Photo slideshow") },
                                    leadingIcon = { Icon(Icons.Rounded.Collections, contentDescription = null) },
                                    onClick = {
                                        showCreateMenu = false
                                        onPickSlideshow()
                                    }
                                )
                                DropdownMenuItem(
                                    text = { Text("Marquee text") },
                                    leadingIcon = { Icon(Icons.Rounded.TextFields, contentDescription = null) },
                                    onClick = {
                                        showCreateMenu = false
                                        viewModel.openTextCreator()
                                    }
                                )
                            }
                        }
                    }
                ) {
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        ToolbarNavItem(
                            selected = selectedTab == 0,
                            icon = Icons.Rounded.FolderOpen,
                            label = "Studio",
                            onClick = { viewModel.selectTab(0) }
                        )
                        ToolbarNavItem(
                            selected = selectedTab == 1,
                            icon = Icons.Rounded.SdStorage,
                            label = "Storage",
                            onClick = { viewModel.selectTab(1) }
                        )
                    }
                }
            }
        }
    }

    if (showScanner) {
        ScannerSheet(
            isScanning = isScanning,
            devices = scannedDevices,
            initialMac = rememberedBadge?.address.orEmpty(),
            onRescan = {
                onEnsureBlePermissions { viewModel.startScan() }
            },
            onConnect = { addr, name ->
                onEnsureBlePermissions { viewModel.connectTo(addr, name) }
            },
            onQrScanned = { raw ->
                onEnsureBlePermissions { viewModel.connectFromQr(raw) }
            },
            onEnsureCameraPermission = onEnsureCameraPermission,
            onDismiss = viewModel::closeScanner
        )
    }

    if (showSettings) {
        SettingsSheet(
            currentConfig = defaultConfig,
            rememberedBadge = rememberedBadge,
            onSaveConfig = viewModel::updateEncodeDefaults,
            onForgetBadge = viewModel::forgetBadge,
            onDismiss = viewModel::closeSettings
        )
    }

    val knownClipSizesKb = remember(savedClips) {
        savedClips.associate { it.remoteName to AviSizeEstimator.roundUpToFlashClusterKb(it.sizeBytes) }
    }

    when (val cMode = creatorMode) {
        is CreatorSheetMode.VideoOrImage,
        is CreatorSheetMode.Slideshow -> {
            MediaCreatorSheet(
                mode = cMode,
                initialConfig = activeConfig,
                encodeFraction = encodeFraction,
                badgeConnected = isConnected,
                freeMemKb = freeMemKb,
                badgeFiles = badgeFiles,
                knownClipSizesKb = knownClipSizesKb,
                onEncode = { name, cfg, startMs, endMs, slideSec, slideFramings, uploadNow ->
                    viewModel.encodeMediaAndSave(cMode, name, cfg, startMs, endMs, slideSec, slideFramings, uploadNow)
                },
                onDeleteBadgeFiles = viewModel::deleteBadgeFilesForFreeSpace,
                onDismiss = viewModel::closeCreator
            )
        }
        CreatorSheetMode.ScrollingText -> {
            TextCreatorSheet(
                initialConfig = activeConfig,
                encodeFraction = encodeFraction,
                badgeConnected = isConnected,
                freeMemKb = freeMemKb,
                badgeFiles = badgeFiles,
                knownClipSizesKb = knownClipSizesKb,
                onEncodeText = { text, name, sz, spd, style, staticMode, cfg, beamNow ->
                    viewModel.encodeTextAndSave(text, name, sz, spd, style, staticMode, cfg, beamNow)
                },
                onDeleteBadgeFiles = viewModel::deleteBadgeFilesForFreeSpace,
                onDismiss = viewModel::closeCreator
            )
        }
        CreatorSheetMode.Closed -> Unit
    }

    pendingDeleteBadgeFile?.let { target ->
        AlertDialog(
            onDismissRequest = { pendingDeleteBadgeFile = null },
            containerColor = NullPalette.Surface2,
            titleContentColor = NullPalette.PureWhite,
            textContentColor = NullPalette.MutedWhite,
            title = { Text("Delete from badge?") },
            text = {
                Text("Remove '${target.name}' (slot #${target.fileNum}, cluster ${target.cluster}) from badge memory? This frees its flash storage blocks.")
            },
            confirmButton = {
                Button(
                    colors = ButtonDefaults.buttonColors(
                        containerColor = NullPalette.Destructive,
                        contentColor = NullPalette.PitchBlack
                    ),
                    onClick = {
                        viewModel.deleteBadgeFile(target)
                        pendingDeleteBadgeFile = null
                    }
                ) {
                    Text("Delete")
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingDeleteBadgeFile = null }) { Text("Cancel") }
            }
        )
    }

    pendingRenameClip?.let { target ->
        var draftName by remember(target.id) { mutableStateOf(target.remoteName) }
        AlertDialog(
            onDismissRequest = { pendingRenameClip = null },
            containerColor = NullPalette.Surface2,
            titleContentColor = NullPalette.PureWhite,
            title = { Text("Rename Badge File") },
            text = {
                OutlinedTextField(
                    value = draftName,
                    onValueChange = { draftName = it },
                    label = { Text("Remote .avi filename") },
                    singleLine = true,
                    textStyle = MaterialTheme.typography.labelMedium
                )
            },
            confirmButton = {
                Button(onClick = {
                    viewModel.renameLocalClip(target, draftName)
                    pendingRenameClip = null
                }) {
                    Text("Save")
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingRenameClip = null }) { Text("Cancel") }
            }
        )
    }

    val activeFreeSpaceClip = overBudgetClip ?: pendingFreeSpaceClip
    activeFreeSpaceClip?.let { clip ->
        val needKb = AviSizeEstimator.roundUpToFlashClusterKb(clip.sizeBytes)
        FreeBadgeSpaceDialog(
            neededKb = needKb,
            freeMemKb = freeMemKb ?: 0,
            badgeFiles = badgeFiles,
            knownClipSizesKb = knownClipSizesKb,
            onDeleteFiles = viewModel::deleteBadgeFilesForFreeSpace,
            onProceedToUpload = {
                val target = clip
                overBudgetClip = null
                viewModel.dismissPendingFreeSpace()
                viewModel.uploadClip(target)
            },
            onDismiss = {
                overBudgetClip = null
                viewModel.dismissPendingFreeSpace()
            }
        )
    }
}

@Composable
private fun NullHeader(
    phase: ConnectionPhase,
    onStatusTap: () -> Unit
) {
    val isConnected = phase is ConnectionPhase.Connected
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Column {
            Text("NULLBADGE", style = MaterialTheme.typography.displaySmall)
            Text(
                text = "OPEN BADGE CONTROLLER • RCSP",
                style = MaterialTheme.typography.labelSmall,
                color = NullPalette.MutedWhite
            )
        }
        Surface(
            shape = CircleShape,
            color = if (isConnected) NullPalette.PureWhite else NullPalette.Surface2,
            border = BorderStroke(1.dp, NullPalette.Hairline),
            onClick = onStatusTap
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Icon(
                    imageVector = if (isConnected) Icons.Rounded.BluetoothConnected else Icons.Rounded.Bluetooth,
                    contentDescription = null,
                    tint = if (isConnected) NullPalette.PitchBlack else NullPalette.PureWhite,
                    modifier = Modifier.size(16.dp)
                )
                Text(
                    text = if (isConnected) "LIVE" else "SCAN",
                    style = MaterialTheme.typography.labelSmall,
                    color = if (isConnected) NullPalette.PitchBlack else NullPalette.PureWhite
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun BadgeHeroCard(
    phase: ConnectionPhase,
    remembered: RememberedBadge?,
    onQuickConnect: () -> Unit,
    onRetryDevice: (address: String, name: String) -> Unit,
    onScan: () -> Unit,
    onForget: () -> Unit,
    onDisconnect: () -> Unit,
    onOpenStorageTab: () -> Unit,
    onCopyDiagnostics: (UnsupportedBadgeInfo) -> Unit
) {
    var menuExpanded by remember { mutableStateOf(false) }

    Surface(
        shape = RoundedCornerShape(30.dp),
        color = NullPalette.Surface2,
        border = BorderStroke(
            width = 1.dp,
            color = if (phase is ConnectionPhase.Connected) NullPalette.PureWhite.copy(alpha = 0.55f) else NullPalette.Hairline
        ),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            when (phase) {
                is ConnectionPhase.Connected -> {
                    val sdkChip = when {
                        phase.targetInfo.sdkName?.contains("ac697", ignoreCase = true) == true -> "AC697"
                        else -> phase.targetInfo.sdkName ?: "RCSP"
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Text(
                                    text = phase.name,
                                    style = MaterialTheme.typography.headlineMedium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                phase.batteryPercent?.let { pct ->
                                    BatteryPill(percent = pct, isCharging = phase.isCharging)
                                }
                            }
                            Text(
                                text = "${phase.address} • $sdkChip",
                                style = MaterialTheme.typography.labelMedium,
                                color = NullPalette.MutedWhite,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        Surface(
                            shape = CircleShape,
                            color = NullPalette.Surface3,
                            onClick = onDisconnect
                        ) {
                            Icon(
                                Icons.Rounded.LinkOff,
                                contentDescription = "Disconnect",
                                modifier = Modifier.padding(9.dp).size(18.dp)
                            )
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        val hw = phase.hardwareInfo
                        MetricPill(
                            label = if (hw != null) "${hw.freeMemKb} KB FREE" else "MEMORY READY",
                            inverted = true,
                            onClick = onOpenStorageTab
                        )
                        MetricPill(
                            label = if (hw != null) "${hw.pictureWidth}×${hw.pictureHeight} MJPG" else "368×368 MJPG",
                            inverted = false
                        )
                        MetricPill(
                            label = "${phase.bagFiles.size} STORED",
                            inverted = false,
                            onClick = onOpenStorageTab
                        )
                    }
                }

                is ConnectionPhase.Connecting -> {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        ContainedLoadingIndicator(
                            modifier = Modifier.size(44.dp),
                            containerColor = NullPalette.PureWhite,
                            indicatorColor = NullPalette.PitchBlack
                        )
                        Spacer(Modifier.width(14.dp))
                        Column {
                            Text("Connecting ${phase.name}", style = MaterialTheme.typography.titleLarge)
                            Text(phase.stage, style = MaterialTheme.typography.bodyMedium, color = NullPalette.MutedWhite)
                            Text(phase.address, style = MaterialTheme.typography.labelSmall, color = NullPalette.MutedWhite)
                        }
                    }
                }

                is ConnectionPhase.Unsupported -> {
                    val info = phase.info
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Column {
                            Text("Unsupported Device", style = MaterialTheme.typography.titleLarge)
                            Text(
                                text = "${info.deviceName} • ${info.address}",
                                style = MaterialTheme.typography.labelMedium,
                                color = NullPalette.MutedWhite
                            )
                        }
                        Surface(
                            shape = RoundedCornerShape(14.dp),
                            color = NullPalette.Surface1,
                            border = BorderStroke(1.dp, NullPalette.Destructive.copy(alpha = 0.55f)),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(
                                modifier = Modifier.padding(12.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                Text(
                                    text = info.reason,
                                    style = MaterialTheme.typography.titleSmall,
                                    color = NullPalette.Destructive
                                )
                                Text(
                                    text = info.detail,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = NullPalette.MutedWhite
                                )
                                val extra = buildString {
                                    info.sdkName?.takeIf { it.isNotBlank() }?.let { append("SDK: $it • ") }
                                    append("${info.discoveredServices.size} GATT service(s)")
                                }
                                Text(
                                    text = extra,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = NullPalette.MutedWhite.copy(alpha = 0.8f)
                                )
                            }
                        }
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Button(
                                    onClick = { onRetryDevice(info.address, info.deviceName) },
                                    colors = ButtonDefaults.buttonColors(
                                        containerColor = NullPalette.PureWhite,
                                        contentColor = NullPalette.PitchBlack
                                    )
                                ) {
                                    Icon(Icons.Rounded.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text("Try Again")
                                }
                                TextButton(onClick = onScan) {
                                    Text("Scan Another")
                                }
                            }
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                TextButton(onClick = { onCopyDiagnostics(info) }) {
                                    Icon(Icons.Rounded.ContentCopy, contentDescription = null, modifier = Modifier.size(15.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text("Copy Device Info")
                                }
                                if (remembered != null) {
                                    TextButton(onClick = onForget) {
                                        Text("Forget", color = NullPalette.Destructive)
                                    }
                                }
                            }
                        }
                    }
                }

                is ConnectionPhase.Disconnected,
                is ConnectionPhase.Error -> {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = remembered?.name ?: "No Badge Paired",
                                style = MaterialTheme.typography.titleLarge
                            )
                            Text(
                                text = remembered?.address ?: "Tap Scan or Camera QR to pair badge",
                                style = MaterialTheme.typography.labelMedium,
                                color = NullPalette.MutedWhite
                            )
                        }
                        if (remembered != null) {
                            Surface(
                                shape = CircleShape,
                                color = NullPalette.Surface3,
                                onClick = onScan
                            ) {
                                Icon(
                                    Icons.AutoMirrored.Rounded.BluetoothSearching,
                                    contentDescription = "Scan",
                                    modifier = Modifier.padding(9.dp).size(18.dp)
                                )
                            }
                        }
                    }

                    if (phase is ConnectionPhase.Error) {
                        Surface(
                            shape = RoundedCornerShape(14.dp),
                            color = NullPalette.Surface1,
                            border = BorderStroke(1.dp, NullPalette.Destructive.copy(alpha = 0.5f)),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(
                                text = phase.message,
                                style = MaterialTheme.typography.bodyMedium,
                                color = NullPalette.Destructive,
                                modifier = Modifier.padding(12.dp)
                            )
                        }
                    } else {
                        Text(
                            text = if (remembered != null) {
                                "Put your badge in pairing mode, then tap Quick Connect or Scan."
                            } else {
                                "Put your badge in pairing mode, then tap Pair Badge to scan nearby devices."
                            },
                            style = MaterialTheme.typography.bodyMedium,
                            color = NullPalette.MutedWhite
                        )
                    }

                    val errPhase = phase as? ConnectionPhase.Error
                    val retryAddr = errPhase?.address ?: remembered?.address
                    val retryName = errPhase?.name ?: remembered?.name ?: "Smart Badge"

                    Box {
                        SplitButtonLayout(
                            leadingButton = {
                                SplitButtonDefaults.LeadingButton(
                                    onClick = {
                                        if (errPhase != null && retryAddr != null) {
                                            onRetryDevice(retryAddr, retryName)
                                        } else {
                                            onQuickConnect()
                                        }
                                    },
                                    colors = ButtonDefaults.buttonColors(
                                        containerColor = NullPalette.PureWhite,
                                        contentColor = NullPalette.PitchBlack
                                    )
                                ) {
                                    Icon(
                                        imageVector = if (errPhase != null && retryAddr != null) {
                                            Icons.Rounded.Refresh
                                        } else {
                                            Icons.AutoMirrored.Rounded.BluetoothSearching
                                        },
                                        contentDescription = null,
                                        modifier = Modifier.size(18.dp)
                                    )
                                    Spacer(Modifier.width(8.dp))
                                    Text(
                                        when {
                                            errPhase != null && retryAddr != null -> "Try Again"
                                            remembered != null -> "Quick Connect"
                                            else -> "Pair Badge"
                                        }
                                    )
                                }
                            },
                            trailingButton = {
                                SplitButtonDefaults.TrailingButton(
                                    checked = menuExpanded,
                                    onCheckedChange = { menuExpanded = it },
                                    colors = ButtonDefaults.buttonColors(
                                        containerColor = NullPalette.Surface4,
                                        contentColor = NullPalette.PureWhite
                                    )
                                ) {
                                    Icon(Icons.Rounded.ExpandMore, contentDescription = "More options")
                                }
                            }
                        )
                        DropdownMenu(
                            expanded = menuExpanded,
                            onDismissRequest = { menuExpanded = false },
                            shape = RoundedCornerShape(20.dp),
                            containerColor = NullPalette.Surface3
                        ) {
                            DropdownMenuItem(
                                text = { Text("Scan Nearby / Camera QR") },
                                onClick = {
                                    menuExpanded = false
                                    onScan()
                                }
                            )
                            if (remembered != null) {
                                DropdownMenuItem(
                                    text = { Text("Forget ${remembered.address}") },
                                    onClick = {
                                        menuExpanded = false
                                        onForget()
                                    }
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun EncodePresetPill(
    config: EncodeConfig,
    onClick: () -> Unit
) {
    val qLabel = if (config.quality == QualityTier.MEDIUM) "Med" else config.quality.label
    val audioLabel = if (config.includeSilentAudio) "Audio ON" else "Audio OFF"
    val fitLabel = if (config.fitMode.name == "CROP") "Crop" else "Fit"

    Surface(
        shape = RoundedCornerShape(18.dp),
        color = NullPalette.Surface1,
        border = BorderStroke(1.dp, NullPalette.Hairline),
        onClick = onClick,
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.weight(1f)
            ) {
                Icon(
                    imageVector = Icons.Rounded.Tune,
                    contentDescription = null,
                    tint = NullPalette.MutedWhite,
                    modifier = Modifier.size(16.dp)
                )
                Text(
                    text = "${config.fps} fps • $qLabel • $audioLabel • $fitLabel",
                    style = MaterialTheme.typography.labelMedium,
                    color = NullPalette.PureWhite,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Text(
                text = "Edit",
                style = MaterialTheme.typography.labelSmall,
                color = NullPalette.MutedWhite
            )
        }
    }
}

@Composable
private fun BatteryPill(percent: Int, isCharging: Boolean) {
    val isLow = percent <= 15 && !isCharging
    val tint = if (isLow) NullPalette.Destructive else NullPalette.PureWhite
    val icon = when {
        isCharging -> Icons.Rounded.BatteryChargingFull
        isLow -> Icons.Rounded.BatteryAlert
        else -> Icons.Rounded.BatteryFull
    }
    Surface(
        shape = CircleShape,
        color = NullPalette.Surface3,
        border = BorderStroke(1.dp, if (isLow) NullPalette.Destructive.copy(alpha = 0.55f) else NullPalette.Hairline)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(3.dp)
        ) {
            Icon(
                imageVector = icon,
                contentDescription = if (isCharging) "Battery charging" else "Battery level",
                tint = tint,
                modifier = Modifier.size(13.dp)
            )
            Text(
                text = "$percent%",
                style = MaterialTheme.typography.labelSmall,
                color = tint
            )
        }
    }
}

@Composable
private fun MetricPill(
    label: String,
    inverted: Boolean,
    onClick: (() -> Unit)? = null
) {
    Surface(
        shape = RoundedCornerShape(50),
        color = if (inverted) NullPalette.PureWhite else NullPalette.Surface3,
        modifier = if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = if (inverted) NullPalette.PitchBlack else NullPalette.PureWhite,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
        )
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun UploadProgressCard(
    progress: UploadProgress,
    onCancel: () -> Unit
) {
    Surface(
        shape = RoundedCornerShape(24.dp),
        color = NullPalette.Surface3,
        border = BorderStroke(1.dp, NullPalette.PureWhite.copy(alpha = 0.4f)),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "Uploading ${progress.remoteName}",
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                Spacer(Modifier.width(8.dp))
                Text("${(progress.fraction * 100).toInt()}%", style = MaterialTheme.typography.labelMedium)
            }
            LinearWavyProgressIndicator(
                progress = { progress.fraction },
                modifier = Modifier.fillMaxWidth(),
                color = NullPalette.PureWhite,
                trackColor = NullPalette.Surface1,
                stopSize = 0.dp
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = progress.stage,
                    style = MaterialTheme.typography.labelSmall,
                    color = NullPalette.MutedWhite,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                if (progress.isCancellable || progress.isCanceling) {
                    Spacer(Modifier.width(10.dp))
                    Surface(
                        shape = CircleShape,
                        color = NullPalette.Surface2,
                        border = BorderStroke(
                            1.dp,
                            NullPalette.Destructive.copy(alpha = if (progress.isCancellable) 0.55f else 0.25f)
                        ),
                        onClick = { if (progress.isCancellable) onCancel() }
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Close,
                                contentDescription = "Cancel upload",
                                tint = if (progress.isCancellable) NullPalette.Destructive else NullPalette.MutedWhite,
                                modifier = Modifier.size(14.dp)
                            )
                            Text(
                                text = if (progress.isCanceling) "Canceling..." else "Cancel",
                                style = MaterialTheme.typography.labelSmall,
                                color = if (progress.isCancellable) NullPalette.Destructive else NullPalette.MutedWhite
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun QuickCreateStrip(
    onVideo: () -> Unit,
    onImageGif: () -> Unit,
    onSlideshow: () -> Unit,
    onText: () -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        CreateActionTile(
            icon = Icons.Rounded.Movie,
            label = "Video",
            onClick = onVideo,
            modifier = Modifier.weight(1f)
        )
        CreateActionTile(
            icon = Icons.Rounded.Image,
            label = "GIF / Img",
            onClick = onImageGif,
            modifier = Modifier.weight(1f)
        )
        CreateActionTile(
            icon = Icons.Rounded.Collections,
            label = "Slides",
            onClick = onSlideshow,
            modifier = Modifier.weight(1f)
        )
        CreateActionTile(
            icon = Icons.Rounded.TextFields,
            label = "Marquee",
            onClick = onText,
            modifier = Modifier.weight(1f)
        )
    }
}

@Composable
private fun CreateActionTile(
    icon: ImageVector,
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        shape = RoundedCornerShape(22.dp),
        color = NullPalette.Surface2,
        border = BorderStroke(1.dp, NullPalette.Hairline),
        onClick = onClick,
        modifier = modifier
    ) {
        Column(
            modifier = Modifier.padding(vertical = 12.dp, horizontal = 6.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Surface(
                shape = CircleShape,
                color = NullPalette.PureWhite,
                modifier = Modifier.size(34.dp)
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = icon,
                        contentDescription = label,
                        tint = NullPalette.PitchBlack,
                        modifier = Modifier.size(18.dp)
                    )
                }
            }
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = NullPalette.PureWhite,
                maxLines = 1
            )
        }
    }
}

@Composable
private fun SavedClipCard(
    clip: SavedClip,
    index: Int,
    total: Int,
    freeMemKb: Int?,
    canUpload: Boolean,
    onUpload: () -> Unit,
    onRename: () -> Unit,
    onDelete: () -> Unit
) {
    val top = if (index == 0) 24.dp else 8.dp
    val bottom = if (index == total - 1) 24.dp else 8.dp
    val thumbBitmap by produceState<Bitmap?>(initialValue = null, key1 = clip.thumbPath) {
        value = withContext(Dispatchers.IO) {
            BitmapFactory.decodeFile(clip.thumbPath)
        }
    }
    val needKb = AviSizeEstimator.roundUpToFlashClusterKb(clip.sizeBytes)
    val overBudget = freeMemKb != null && needKb > freeMemKb

    Surface(
        shape = RoundedCornerShape(topStart = top, topEnd = top, bottomStart = bottom, bottomEnd = bottom),
        color = NullPalette.Surface2,
        border = BorderStroke(1.dp, NullPalette.Hairline),
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier.padding(14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Surface(
                shape = CircleShape,
                color = NullPalette.PitchBlack,
                border = BorderStroke(1.dp, NullPalette.Surface4),
                modifier = Modifier.size(58.dp)
            ) {
                val thumb = thumbBitmap
                if (thumb != null) {
                    Image(
                        bitmap = thumb.asImageBitmap(),
                        contentDescription = clip.title,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier
                            .fillMaxSize()
                            .clip(CircleShape)
                    )
                } else {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(Icons.Rounded.BrokenImage, contentDescription = null, tint = NullPalette.MutedWhite)
                    }
                }
            }

            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(
                    text = clip.remoteName,
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = "${clip.sizeKb} KB • ${clip.fps}fps • ${clip.frameCount}f • ${clip.sourceType}",
                    style = MaterialTheme.typography.labelSmall,
                    color = NullPalette.MutedWhite,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (overBudget) {
                    Text(
                        text = "Too big (~$needKb KB needed, $freeMemKb KB free)",
                        style = MaterialTheme.typography.labelSmall,
                        color = NullPalette.Destructive,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                    IconButton(onClick = onRename, modifier = Modifier.size(30.dp)) {
                        Icon(Icons.Rounded.Edit, contentDescription = "Rename", modifier = Modifier.size(16.dp), tint = NullPalette.MutedWhite)
                    }
                    IconButton(onClick = onDelete, modifier = Modifier.size(30.dp)) {
                        Icon(Icons.Rounded.DeleteOutline, contentDescription = "Delete", modifier = Modifier.size(16.dp), tint = NullPalette.MutedWhite)
                    }
                }
            }

            Button(
                onClick = onUpload,
                enabled = canUpload,
                shape = CircleShape,
                colors = ButtonDefaults.buttonColors(
                    containerColor = if (overBudget) NullPalette.Destructive else NullPalette.PureWhite,
                    contentColor = NullPalette.PitchBlack,
                    disabledContainerColor = NullPalette.Surface4,
                    disabledContentColor = NullPalette.MutedWhite
                )
            ) {
                Icon(
                    imageVector = if (overBudget) Icons.Rounded.DeleteOutline else Icons.AutoMirrored.Rounded.Send,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp)
                )
                Spacer(Modifier.width(6.dp))
                Text(if (overBudget) "Free Space" else "Upload")
            }
        }
    }
}

@Composable
private fun BadgeFileRow(
    file: BadgeFile,
    index: Int,
    total: Int,
    onDelete: () -> Unit
) {
    val top = if (index == 0) 24.dp else 6.dp
    val bottom = if (index == total - 1) 24.dp else 6.dp
    Surface(
        shape = RoundedCornerShape(topStart = top, topEnd = top, bottomStart = bottom, bottomEnd = bottom),
        color = NullPalette.Surface2,
        border = BorderStroke(1.dp, NullPalette.Hairline),
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = file.name,
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = "#${file.fileNum} • cluster ${file.cluster}",
                    style = MaterialTheme.typography.labelSmall,
                    color = NullPalette.MutedWhite
                )
            }
            Spacer(Modifier.width(10.dp))
            Surface(
                shape = CircleShape,
                color = NullPalette.Surface3,
                border = BorderStroke(1.dp, NullPalette.Destructive.copy(alpha = 0.45f)),
                onClick = onDelete,
                modifier = Modifier.size(42.dp)
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = Icons.Rounded.DeleteOutline,
                        contentDescription = "Delete from badge",
                        tint = NullPalette.Destructive,
                        modifier = Modifier.size(19.dp)
                    )
                }
            }
        }
    }
}

@Composable
private fun ToolbarNavItem(
    selected: Boolean,
    icon: ImageVector,
    label: String,
    onClick: () -> Unit
) {
    Surface(
        shape = CircleShape,
        color = if (selected) NullPalette.Surface4 else NullPalette.Surface2,
        onClick = onClick
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Icon(
                imageVector = icon,
                contentDescription = label,
                tint = if (selected) NullPalette.PureWhite else NullPalette.MutedWhite,
                modifier = Modifier.size(18.dp)
            )
            Text(
                text = label,
                style = MaterialTheme.typography.labelLarge,
                color = if (selected) NullPalette.PureWhite else NullPalette.MutedWhite
            )
        }
    }
}

@Composable
private fun EmptyStudioCard(onCreateText: () -> Unit) {
    Surface(
        shape = RoundedCornerShape(26.dp),
        color = NullPalette.Surface1,
        border = BorderStroke(1.dp, NullPalette.Hairline),
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier.padding(20.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            Canvas(modifier = Modifier.size(54.dp)) {
                drawCircle(
                    color = NullPalette.Surface4,
                    style = Stroke(width = 3.dp.toPx())
                )
                drawCircle(
                    color = NullPalette.PureWhite.copy(alpha = 0.12f),
                    radius = size.minDimension * 0.28f
                )
            }
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Text("No local clips yet", style = MaterialTheme.typography.titleMedium)
                Text(
                    "Convert any Video, GIF, Slideshow, or Marquee text into a badge-ready AVI loop.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = NullPalette.MutedWhite
                )
                TextButton(
                    onClick = onCreateText,
                    contentPadding = PaddingValues(0.dp)
                ) {
                    Text("Try Marquee text ->", style = MaterialTheme.typography.labelLarge)
                }
            }
        }
    }
}

@Composable
private fun EmptyStateCard(title: String, subtitle: String) {
    Surface(
        shape = RoundedCornerShape(26.dp),
        color = NullPalette.Surface1,
        border = BorderStroke(1.dp, NullPalette.Hairline),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(22.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            Text(subtitle, style = MaterialTheme.typography.bodyMedium, color = NullPalette.MutedWhite)
        }
    }
}
