package org.nullbadge.app.ui.screens

import android.graphics.Bitmap
import android.graphics.Paint as AndroidPaint
import android.graphics.Typeface as AndroidTypeface
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.VolumeOff
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.Crop
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.nullbadge.app.ble.ConnectionPhase
import org.nullbadge.app.data.RememberedBadge
import org.nullbadge.app.media.AviSizeEstimator
import org.nullbadge.app.media.EncodeConfig
import org.nullbadge.app.media.FitMode
import org.nullbadge.app.media.MediaConverter
import org.nullbadge.app.media.QualityTier
import org.nullbadge.app.media.RenderedPreview
import org.nullbadge.app.media.SizeEstimate
import org.nullbadge.app.media.SlideFraming
import org.nullbadge.app.media.TextStyleMode
import org.nullbadge.app.media.VideoPreviewData
import org.nullbadge.app.media.computeSlideshowCadence
import org.nullbadge.app.protocol.BadgeFile
import org.nullbadge.app.ui.CreatorSheetMode
import org.nullbadge.app.ui.theme.NullPalette
import kotlin.math.min

/**
 * Evenly spaced, dead-centered Material 3 Expressive segmented selector without shifting labels.
 */
@Composable
fun <T> ExpressiveSegmentedSelector(
    options: List<T>,
    selected: T,
    labelFor: (T) -> String,
    onSelect: (T) -> Unit,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        options.forEachIndexed { idx, item ->
            val isSelected = item == selected
            val startCorner by animateDpAsState(
                targetValue = when {
                    isSelected -> 22.dp
                    idx == 0 -> 22.dp
                    else -> 8.dp
                },
                label = "segStart"
            )
            val endCorner by animateDpAsState(
                targetValue = when {
                    isSelected -> 22.dp
                    idx == options.lastIndex -> 22.dp
                    else -> 8.dp
                },
                label = "segEnd"
            )
            val bg by animateColorAsState(
                targetValue = if (isSelected) NullPalette.PureWhite else NullPalette.Surface3,
                label = "segBg"
            )
            val fg by animateColorAsState(
                targetValue = if (isSelected) NullPalette.PitchBlack else NullPalette.PureWhite,
                label = "segFg"
            )

            Surface(
                shape = RoundedCornerShape(
                    topStart = startCorner,
                    bottomStart = startCorner,
                    topEnd = endCorner,
                    bottomEnd = endCorner
                ),
                color = bg,
                onClick = { onSelect(item) },
                modifier = Modifier
                    .weight(1f)
                    .height(42.dp)
            ) {
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier.padding(horizontal = 6.dp)
                ) {
                    Text(
                        text = labelFor(item),
                        style = MaterialTheme.typography.labelLarge,
                        color = fg,
                        textAlign = TextAlign.Center,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsSheet(
    currentConfig: EncodeConfig,
    rememberedBadge: RememberedBadge?,
    onSaveConfig: (EncodeConfig) -> Unit,
    onForgetBadge: () -> Unit,
    onDismiss: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var fps by remember(currentConfig) { mutableIntStateOf(currentConfig.fps) }
    var quality by remember(currentConfig) { mutableStateOf(currentConfig.quality) }
    var fitMode by remember(currentConfig) { mutableStateOf(currentConfig.fitMode) }
    var includeAudio by remember(currentConfig) { mutableStateOf(currentConfig.includeSilentAudio) }
    var boostContrast by remember(currentConfig) { mutableStateOf(currentConfig.boostContrast) }

    val fpsOptions = listOf(8, 12, 16, 24)

    fun pushUpdate(
        newFps: Int = fps,
        newQuality: QualityTier = quality,
        newFit: FitMode = fitMode,
        newAudio: Boolean = includeAudio,
        newContrast: Boolean = boostContrast
    ) {
        onSaveConfig(
            currentConfig.copy(
                fps = newFps,
                quality = newQuality,
                fitMode = newFit,
                includeSilentAudio = newAudio,
                boostContrast = newContrast
            )
        )
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = NullPalette.Surface1,
        contentColor = NullPalette.PureWhite
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp)
                .padding(bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text("Encode Settings", style = MaterialTheme.typography.titleLarge)
                Text(
                    "Default parameters for new AVI clips (saved automatically)",
                    style = MaterialTheme.typography.bodyMedium,
                    color = NullPalette.MutedWhite
                )
            }

            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("VIDEO FRAME RATE", style = MaterialTheme.typography.labelSmall, color = NullPalette.MutedWhite)
                ExpressiveSegmentedSelector(
                    options = fpsOptions,
                    selected = fps,
                    labelFor = { "$it fps" },
                    onSelect = {
                        fps = it
                        pushUpdate(newFps = it)
                    }
                )
            }

            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("VIDEO QUALITY", style = MaterialTheme.typography.labelSmall, color = NullPalette.MutedWhite)
                ExpressiveSegmentedSelector(
                    options = QualityTier.entries,
                    selected = quality,
                    labelFor = { if (it == QualityTier.MEDIUM) "Med" else it.label },
                    onSelect = {
                        quality = it
                        pushUpdate(newQuality = it)
                    }
                )
            }

            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("DEFAULT FRAMING", style = MaterialTheme.typography.labelSmall, color = NullPalette.MutedWhite)
                ExpressiveSegmentedSelector(
                    options = FitMode.entries,
                    selected = fitMode,
                    labelFor = { if (it == FitMode.CROP) "Crop (Fill)" else "Fit (Pad)" },
                    onSelect = {
                        fitMode = it
                        pushUpdate(newFit = it)
                    }
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("Audio Track (16 kHz PCM)", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "Keep video audio in AVI for supported players (silence for images)",
                        style = MaterialTheme.typography.bodyMedium,
                        color = NullPalette.MutedWhite
                    )
                }
                Switch(
                    checked = includeAudio,
                    onCheckedChange = {
                        includeAudio = it
                        pushUpdate(newAudio = it)
                    }
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("OLED Contrast Boost", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "Punchy blacks & crisp edges on the round screen",
                        style = MaterialTheme.typography.bodyMedium,
                        color = NullPalette.MutedWhite
                    )
                }
                Switch(
                    checked = boostContrast,
                    onCheckedChange = {
                        boostContrast = it
                        pushUpdate(newContrast = it)
                    }
                )
            }

            if (rememberedBadge != null) {
                Surface(
                    shape = CircleShape,
                    color = NullPalette.Surface2,
                    border = BorderStroke(1.dp, NullPalette.Hairline),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Remembered ${rememberedBadge.name}", style = MaterialTheme.typography.labelLarge)
                            Text(rememberedBadge.address, style = MaterialTheme.typography.labelSmall, color = NullPalette.MutedWhite)
                        }
                        TextButton(onClick = onForgetBadge) {
                            Text("Forget", color = NullPalette.Destructive)
                        }
                    }
                }
            }

            Button(
                onClick = onDismiss,
                colors = ButtonDefaults.buttonColors(
                    containerColor = NullPalette.PureWhite,
                    contentColor = NullPalette.PitchBlack
                ),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("Done")
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun MediaCreatorSheet(
    mode: CreatorSheetMode,
    initialConfig: EncodeConfig,
    encodeFraction: Float?,
    badgeConnected: Boolean,
    freeMemKb: Int?,
    badgeFiles: List<BadgeFile>,
    knownClipSizesKb: Map<String, Int> = emptyMap(),
    onEncode: (
        remoteName: String,
        config: EncodeConfig,
        startMs: Long,
        endMs: Long?,
        secondsPerSlide: Float,
        slideFramings: List<SlideFraming>,
        uploadNow: Boolean
    ) -> Unit,
    onDeleteBadgeFiles: suspend (List<BadgeFile>) -> Result<ConnectionPhase.Connected>,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var remoteName by remember {
        mutableStateOf(
            when (mode) {
                is CreatorSheetMode.Slideshow -> "slides_${System.currentTimeMillis() % 10000}.avi"
                is CreatorSheetMode.VideoOrImage -> if (mode.isVideo) {
                    "loop_${System.currentTimeMillis() % 10000}.avi"
                } else {
                    "badge_${System.currentTimeMillis() % 10000}.avi"
                }
                else -> "clip.avi"
            }
        )
    }
    var fps by remember { mutableIntStateOf(initialConfig.fps) }
    var quality by remember { mutableStateOf(initialConfig.quality) }
    var fitMode by remember { mutableStateOf(initialConfig.fitMode) }
    var includeAudio by remember { mutableStateOf(initialConfig.includeSilentAudio) }
    var boostContrast by remember { mutableStateOf(initialConfig.boostContrast) }
    var maxDurationSec by remember { mutableFloatStateOf(15f) }
    var secondsPerSlide by remember { mutableFloatStateOf(2.0f) }

    // Pan & Zoom state (shared 1:1 with ViewportMath in MediaConverter)
    var zoom by remember { mutableFloatStateOf(1.0f) }
    var panX by remember { mutableFloatStateOf(0f) }
    var panY by remember { mutableFloatStateOf(0f) }

    // Video trim state & preview
    var videoPreview by remember { mutableStateOf<VideoPreviewData?>(null) }
    var trimStartMs by remember { mutableLongStateOf(0L) }
    var trimEndMs by remember { mutableLongStateOf(5000L) }
    var stillBitmap by remember { mutableStateOf<Bitmap?>(null) }
    var isAnimatedGif by remember(mode) { mutableStateOf(false) }
    val slideBitmaps = remember(mode) { mutableStateListOf<Bitmap>() }
    val slideFramings = remember(mode) {
        mutableStateListOf<SlideFraming>().apply {
            if (mode is CreatorSheetMode.Slideshow) {
                repeat(mode.uris.size) { add(SlideFraming(initialConfig.fitMode)) }
            }
        }
    }
    var selectedSlideIndex by remember(mode) { mutableIntStateOf(0) }
    var sizeEstimate by remember { mutableStateOf<SizeEstimate?>(null) }
    var renderedPreview by remember { mutableStateOf<RenderedPreview?>(null) }
    var previewRenderFraction by remember { mutableStateOf<Float?>(null) }
    var showFreeSpaceModal by remember { mutableStateOf(false) }
    var showFramingStudio by remember { mutableStateOf(false) }

    fun clearRenderedPreview() {
        renderedPreview?.frames?.forEach { if (!it.isRecycled) it.recycle() }
        renderedPreview = null
    }

    LaunchedEffect(mode) {
        if (mode is CreatorSheetMode.VideoOrImage && mode.isVideo) {
            val data = MediaConverter.loadVideoMetadataAndThumbnails(context, mode.uris.first(), 8)
            videoPreview = data
            trimStartMs = 0L
            trimEndMs = min(data.durationMs, 15_000L)
        } else if (mode is CreatorSheetMode.VideoOrImage) {
            isAnimatedGif = MediaConverter.isGifUri(context, mode.uris.first())
            stillBitmap = MediaConverter.loadStillPreview(context, mode.uris.first())
        } else if (mode is CreatorSheetMode.Slideshow && mode.uris.isNotEmpty()) {
            slideBitmaps.clear()
            mode.uris.forEach { uri ->
                MediaConverter.loadStillPreview(context, uri)?.let { slideBitmaps += it }
            }
            if (slideFramings.size != slideBitmaps.size) {
                slideFramings.clear()
                repeat(slideBitmaps.size) { slideFramings += SlideFraming(fitMode) }
            }
            selectedSlideIndex = 0
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            clearRenderedPreview()
            videoPreview?.thumbnails?.forEach { if (!it.isRecycled) it.recycle() }
            stillBitmap?.let { if (!it.isRecycled) it.recycle() }
            slideBitmaps.forEach { if (!it.isRecycled) it.recycle() }
        }
    }

    val fpsOptions = listOf(8, 12, 16, 24)
    val isBusy = encodeFraction != null || previewRenderFraction != null
    val isVideoMode = mode is CreatorSheetMode.VideoOrImage && mode.isVideo
    val isSlideshowMode = mode is CreatorSheetMode.Slideshow
    val isGifMode = mode is CreatorSheetMode.VideoOrImage && !isVideoMode && isAnimatedGif
    val isStaticPicture = mode is CreatorSheetMode.VideoOrImage && !isVideoMode && !isAnimatedGif
    val activeSlideFraming = if (isSlideshowMode) {
        slideFramings.getOrElse(selectedSlideIndex) { SlideFraming(fitMode, zoom, panX, panY) }
    } else {
        SlideFraming(fitMode, zoom, panX, panY)
    }
    val slideFramingSnapshot = slideFramings.toList()

    val finalConfig = initialConfig.copy(
        fps = fps,
        quality = quality,
        fitMode = fitMode,
        boostContrast = boostContrast,
        includeSilentAudio = includeAudio,
        maxDurationMs = (maxDurationSec * 1000).toInt(),
        zoom = zoom,
        panX = panX,
        panY = panY
    )

    // Any parameter tweak returns cleanly from Rendered Preview back to live editor
    LaunchedEffect(finalConfig, trimStartMs, trimEndMs, secondsPerSlide, slideFramingSnapshot) {
        if (renderedPreview != null) {
            clearRenderedPreview()
        }
    }

    ModalBottomSheet(
        onDismissRequest = { if (!isBusy) onDismiss() },
        sheetState = sheetState,
        containerColor = NullPalette.Surface1,
        contentColor = NullPalette.PureWhite
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp)
                .padding(bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Text(
                text = when (mode) {
                    is CreatorSheetMode.Slideshow -> "Slideshow (${mode.uris.size} images)"
                    is CreatorSheetMode.VideoOrImage -> when {
                        mode.isVideo -> "Encode Video"
                        isGifMode -> "GIF to ${initialConfig.width}×${initialConfig.height}"
                        else -> "Picture to ${initialConfig.width}×${initialConfig.height}"
                    }
                    else -> "Create Clip"
                },
                style = MaterialTheme.typography.titleLarge
            )

            // Clean Circle Badge Preview + Action buttons below to launch Crop & Framing Sub-Studio
            Column(
                modifier = Modifier.fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                if (renderedPreview != null) {
                    RenderedPreviewPlayer(
                        preview = renderedPreview!!,
                        onBackToEdit = { clearRenderedPreview() }
                    )
                } else if (isVideoMode) {
                    val uri = (mode as CreatorSheetMode.VideoOrImage).uris.first()
                    VideoViewportSurface(
                        uri = uri,
                        previewData = videoPreview,
                        fitMode = fitMode,
                        zoom = zoom,
                        panX = panX,
                        panY = panY,
                        startMs = trimStartMs,
                        endMs = trimEndMs,
                        externalPause = showFramingStudio,
                        interactive = false,
                        circleOnly = true,
                        showPlayButton = true,
                        modifier = Modifier.size(188.dp)
                    )
                } else {
                    val previewBitmap = if (isSlideshowMode) {
                        slideBitmaps.getOrNull(selectedSlideIndex)
                    } else {
                        stillBitmap
                    }
                    if (previewBitmap != null && !previewBitmap.isRecycled) {
                        StillViewportSurface(
                            bitmap = previewBitmap,
                            fitMode = activeSlideFraming.fitMode,
                            zoom = activeSlideFraming.zoom,
                            panX = activeSlideFraming.panX,
                            panY = activeSlideFraming.panY,
                            interactive = false,
                            circleOnly = true,
                            modifier = Modifier.size(188.dp)
                        )
                    }
                }

                if (renderedPreview == null) {
                    if (isSlideshowMode && slideBitmaps.size > 1) {
                        SlideThumbStrip(
                            bitmaps = slideBitmaps,
                            framings = slideFramings,
                            selectedIndex = selectedSlideIndex,
                            onSelectSlide = { selectedSlideIndex = it }
                        )
                    }
                    val fitShort = if (activeSlideFraming.fitMode == FitMode.CROP) "Crop" else "Fit"
                    val summaryText = when {
                        isVideoMode -> {
                            val trimSec = ((trimEndMs - trimStartMs) / 1000f).coerceAtLeast(0.5f)
                            "$fitShort • %.1f× • %.1fs clip".format(activeSlideFraming.zoom, trimSec)
                        }
                        isSlideshowMode && slideBitmaps.isNotEmpty() -> {
                            "Slide ${selectedSlideIndex + 1}/${slideBitmaps.size} • $fitShort • %.1f×".format(activeSlideFraming.zoom)
                        }
                        else -> "$fitShort • %.1f×".format(activeSlideFraming.zoom)
                    }
                    Text(
                        text = summaryText,
                        style = MaterialTheme.typography.labelSmall,
                        color = NullPalette.MutedWhite
                    )

                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Surface(
                            shape = CircleShape,
                            color = NullPalette.Surface3,
                            border = BorderStroke(1.dp, NullPalette.PureWhite.copy(alpha = 0.45f)),
                            onClick = {
                                if (!isBusy) showFramingStudio = true
                            }
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Icon(Icons.Rounded.Crop, contentDescription = null, modifier = Modifier.size(15.dp))
                                Text(
                                    text = when {
                                        isVideoMode -> "Edit Framing & Trim"
                                        isSlideshowMode -> "Crop Slides"
                                        else -> "Edit Framing"
                                    },
                                    style = MaterialTheme.typography.labelMedium,
                                    color = NullPalette.PureWhite
                                )
                            }
                        }

                        Surface(
                            shape = CircleShape,
                            color = NullPalette.Surface2,
                            border = BorderStroke(1.dp, NullPalette.Hairline),
                            onClick = {
                                if (isBusy) return@Surface
                                scope.launch {
                                    previewRenderFraction = 0.05f
                                    runCatching {
                                        val encoded = when (mode) {
                                            is CreatorSheetMode.VideoOrImage -> {
                                                if (mode.isVideo) {
                                                    MediaConverter.convertVideo(
                                                        context, mode.uris.first(), finalConfig, trimStartMs, trimEndMs
                                                    ) { previewRenderFraction = it * 0.9f }
                                                } else {
                                                    MediaConverter.convertImageOrGif(
                                                        context, mode.uris.first(), finalConfig
                                                    ) { previewRenderFraction = it * 0.9f }
                                                }
                                            }
                                            is CreatorSheetMode.Slideshow -> {
                                                MediaConverter.convertSlideshow(
                                                    context,
                                                    mode.uris,
                                                    secondsPerSlide,
                                                    finalConfig,
                                                    slideFramingSnapshot
                                                ) { previewRenderFraction = it * 0.9f }
                                            }
                                            else -> error("Unsupported mode")
                                        }
                                        val preview = MediaConverter.renderExactPreview(encoded, quality)
                                        sizeEstimate = SizeEstimate(
                                            estimatedBytes = preview.aviSizeBytes,
                                            estimatedKb = preview.aviSizeKb,
                                            estimatedFlashClusterKb = preview.flashClusterKb,
                                            frameCount = preview.frames.size,
                                            isSampled = true
                                        )
                                        preview
                                    }.onSuccess { prev ->
                                        renderedPreview = prev
                                        previewRenderFraction = null
                                    }.onFailure {
                                        previewRenderFraction = null
                                    }
                                }
                            }
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(5.dp)
                            ) {
                                Icon(Icons.Rounded.Visibility, contentDescription = null, modifier = Modifier.size(15.dp))
                                Text(
                                    text = if (previewRenderFraction != null) {
                                        "${(previewRenderFraction!! * 100).toInt()}%..."
                                    } else {
                                        "Render Preview"
                                    },
                                    style = MaterialTheme.typography.labelMedium,
                                    color = NullPalette.PureWhite
                                )
                            }
                        }
                    }
                }
            }

            OutlinedTextField(
                value = remoteName,
                onValueChange = { remoteName = it },
                label = { Text("Badge Filename (.avi)") },
                supportingText = { Text("Stored verbatim on badge memory") },
                singleLine = true,
                textStyle = MaterialTheme.typography.labelMedium,
                modifier = Modifier.fillMaxWidth()
            )

            if (isVideoMode || isGifMode) {
                Text("FRAME RATE (FPS)", style = MaterialTheme.typography.labelSmall, color = NullPalette.MutedWhite)
                ExpressiveSegmentedSelector(
                    options = fpsOptions,
                    selected = fps,
                    labelFor = { "$it fps" },
                    onSelect = { fps = it }
                )
            }

            Text("JPEG QUALITY (SMALLER = LESS MEMORY)", style = MaterialTheme.typography.labelSmall, color = NullPalette.MutedWhite)
            ExpressiveSegmentedSelector(
                options = QualityTier.entries,
                selected = quality,
                labelFor = { if (it == QualityTier.MEDIUM) "Med" else it.label },
                onSelect = { quality = it }
            )
            if (isStaticPicture) {
                Text(
                    text = "Encoded at 1 fps (2-frame loop • video-only, no audio)",
                    style = MaterialTheme.typography.labelSmall,
                    color = NullPalette.MutedWhite
                )
            }

            if (mode is CreatorSheetMode.Slideshow) {
                val cadence = computeSlideshowCadence(secondsPerSlide, mode.uris.size)
                Column {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("SECONDS PER SLIDE", style = MaterialTheme.typography.labelSmall, color = NullPalette.MutedWhite)
                        Text("%.1fs".format(secondsPerSlide), style = MaterialTheme.typography.labelMedium)
                    }
                    Slider(
                        value = secondsPerSlide,
                        onValueChange = { secondsPerSlide = it },
                        valueRange = 0.5f..5.0f,
                        steps = 8
                    )
                    Text(
                        text = "Encoded at ${cadence.fps} fps (${cadence.framesPerSlide} frame${if (cadence.framesPerSlide == 1) "" else "s"}/slide • video-only, no audio)",
                        style = MaterialTheme.typography.labelSmall,
                        color = NullPalette.MutedWhite
                    )
                }
            } else if (isGifMode) {
                Column {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("MAX GIF DURATION", style = MaterialTheme.typography.labelSmall, color = NullPalette.MutedWhite)
                        Text("${maxDurationSec.toInt()}s", style = MaterialTheme.typography.labelMedium)
                    }
                    Slider(
                        value = maxDurationSec,
                        onValueChange = { maxDurationSec = it },
                        valueRange = 1f..30f
                    )
                }
            }

            if (isVideoMode || isGifMode) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Audio Track (16 kHz PCM)", style = MaterialTheme.typography.titleMedium)
                        Text(
                            "Include video audio as 16 kHz mono PCM",
                            style = MaterialTheme.typography.bodyMedium,
                            color = NullPalette.MutedWhite
                        )
                    }
                    Switch(checked = includeAudio, onCheckedChange = { includeAudio = it })
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("OLED Contrast Boost", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "Punchy blacks & contrast for round screen",
                        style = MaterialTheme.typography.bodyMedium,
                        color = NullPalette.MutedWhite
                    )
                }
                Switch(checked = boostContrast, onCheckedChange = { boostContrast = it })
            }

            val activeProgress = encodeFraction ?: previewRenderFraction
            if (activeProgress != null) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        if (encodeFraction != null) {
                            "Encoding MJPEG AVI (${(activeProgress * 100).toInt()}%)..."
                        } else {
                            "Rendering exact ${fps}fps • ${quality.label} preview (${(activeProgress * 100).toInt()}%)..."
                        },
                        style = MaterialTheme.typography.labelMedium
                    )
                    LinearWavyProgressIndicator(
                        progress = { activeProgress },
                        modifier = Modifier.fillMaxWidth(),
                        color = NullPalette.PureWhite,
                        trackColor = NullPalette.Surface4,
                        stopSize = 0.dp
                    )
                }
            }

            LaunchedEffect(mode, finalConfig, trimStartMs, trimEndMs, secondsPerSlide, videoPreview, slideFramingSnapshot) {
                if (renderedPreview != null) return@LaunchedEffect
                if (isVideoMode && videoPreview == null) return@LaunchedEffect
                delay(120)
                sizeEstimate = when (mode) {
                    is CreatorSheetMode.VideoOrImage -> {
                        if (mode.isVideo) {
                            MediaConverter.estimateVideoSize(context, mode.uris.first(), finalConfig, trimStartMs, trimEndMs)
                        } else {
                            MediaConverter.estimateStillOrGifSize(context, mode.uris.first(), finalConfig)
                        }
                    }
                    is CreatorSheetMode.Slideshow -> {
                        MediaConverter.estimateSlideshowSize(context, mode.uris, secondsPerSlide, finalConfig, slideFramingSnapshot)
                    }
                    else -> null
                }
            }

            sizeEstimate?.let { est ->
                SizePredictionBanner(estimate = est, freeMemKb = freeMemKb)
            }
            val overBadgeMemory = sizeEstimate != null && freeMemKb != null && sizeEstimate!!.estimatedFlashClusterKb > freeMemKb

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                OutlinedButton(
                    onClick = {
                        onEncode(
                            remoteName,
                            finalConfig,
                            if (isVideoMode) trimStartMs else 0L,
                            if (isVideoMode) trimEndMs else null,
                            secondsPerSlide,
                            slideFramingSnapshot,
                            false
                        )
                    },
                    enabled = !isBusy,
                    modifier = Modifier.weight(1f)
                ) {
                    Text("Save Clip", maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                Button(
                    onClick = {
                        if (overBadgeMemory) {
                            showFreeSpaceModal = true
                        } else {
                            onEncode(
                                remoteName,
                                finalConfig,
                                if (isVideoMode) trimStartMs else 0L,
                                if (isVideoMode) trimEndMs else null,
                                secondsPerSlide,
                                slideFramingSnapshot,
                                true
                            )
                        }
                    },
                    enabled = !isBusy && badgeConnected,
                    colors = if (overBadgeMemory && badgeConnected) {
                        ButtonDefaults.buttonColors(
                            containerColor = NullPalette.Destructive,
                            contentColor = NullPalette.PitchBlack
                        )
                    } else {
                        ButtonDefaults.buttonColors()
                    },
                    modifier = Modifier.weight(1f)
                ) {
                    Text(
                        text = when {
                            !badgeConnected -> "Badge Offline"
                            overBadgeMemory -> "Free Space"
                            else -> "Save & Upload"
                        },
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
    }

    if (showFramingStudio) {
        FramingStudioDialog(
            isVideoMode = isVideoMode,
            videoUri = (mode as? CreatorSheetMode.VideoOrImage)?.uris?.firstOrNull(),
            videoPreview = videoPreview,
            stillBitmap = stillBitmap,
            initialFitMode = fitMode,
            initialZoom = zoom,
            initialPanX = panX,
            initialPanY = panY,
            initialStartMs = trimStartMs,
            initialEndMs = trimEndMs,
            onApply = { newFit, newZoom, newPanX, newPanY, newStart, newEnd ->
                fitMode = newFit
                zoom = newZoom
                panX = newPanX
                panY = newPanY
                trimStartMs = newStart
                trimEndMs = newEnd
                showFramingStudio = false
            },
            onDismiss = { showFramingStudio = false },
            slideBitmaps = if (isSlideshowMode) slideBitmaps.toList() else emptyList(),
            initialSlideIndex = selectedSlideIndex,
            initialSlideFramings = slideFramingSnapshot,
            onApplySlides = if (isSlideshowMode) { updatedFramings, activeIdx ->
                slideFramings.clear()
                slideFramings.addAll(updatedFramings)
                selectedSlideIndex = activeIdx
                showFramingStudio = false
            } else null,
            targetWidth = initialConfig.width,
            targetHeight = initialConfig.height
        )
    }

    if (showFreeSpaceModal && sizeEstimate != null && freeMemKb != null) {
        FreeBadgeSpaceDialog(
            neededKb = sizeEstimate!!.estimatedFlashClusterKb,
            freeMemKb = freeMemKb,
            badgeFiles = badgeFiles,
            knownClipSizesKb = knownClipSizesKb,
            onDeleteFiles = onDeleteBadgeFiles,
            onProceedToUpload = {
                showFreeSpaceModal = false
                onEncode(
                    remoteName,
                    finalConfig,
                    if (isVideoMode) trimStartMs else 0L,
                    if (isVideoMode) trimEndMs else null,
                    secondsPerSlide,
                    slideFramingSnapshot,
                    true
                )
            },
            onDismiss = { showFreeSpaceModal = false }
        )
    }
}

@Composable
private fun RenderedPreviewPlayer(
    preview: RenderedPreview,
    onBackToEdit: () -> Unit
) {
    var frameIndex by remember(preview) { mutableIntStateOf(0) }
    var isMuted by remember(preview) { mutableStateOf(false) }
    val intervalMs = (1000L / preview.fps.coerceIn(1, 60)).coerceAtLeast(16L)

    LaunchedEffect(preview) {
        if (preview.frames.size <= 1) return@LaunchedEffect
        while (true) {
            delay(intervalMs)
            frameIndex = (frameIndex + 1) % preview.frames.size
        }
    }

    LaunchedEffect(preview, isMuted) {
        if (!preview.hasAudio || isMuted) return@LaunchedEffect
        val pcm = preview.pcmAudioBytes
        if (pcm.isEmpty()) return@LaunchedEffect
        withContext(Dispatchers.IO) {
            val sampleRate = 16000
            val minBuf = AudioTrack.getMinBufferSize(
                sampleRate,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(3200)
            val track = runCatching {
                AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                            .build()
                    )
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(sampleRate)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build()
                    )
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .setBufferSizeInBytes(minBuf)
                    .build()
            }.getOrNull() ?: return@withContext

            try {
                track.play()
                var offset = 0
                val chunkBytes = 1600
                while (isActive) {
                    val toWrite = minOf(chunkBytes, pcm.size - offset)
                    if (toWrite > 0) {
                        val written = track.write(pcm, offset, toWrite)
                        if (written < 0) break
                        offset += written
                    }
                    if (offset >= pcm.size) {
                        offset = 0
                    }
                }
            } finally {
                runCatching { track.stop() }
                runCatching { track.release() }
            }
        }
    }

    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Box(
            modifier = Modifier
                .size(188.dp)
                .clip(CircleShape)
                .background(Color.Black),
            contentAlignment = Alignment.Center
        ) {
            val currentBmp = preview.frames.getOrNull(frameIndex)
            if (currentBmp != null && !currentBmp.isRecycled) {
                Image(
                    bitmap = currentBmp.asImageBitmap(),
                    contentDescription = "Rendered badge preview",
                    contentScale = ContentScale.FillBounds,
                    modifier = Modifier.fillMaxSize()
                )
            }
            BadgeCircleMaskOverlay(circleOnly = true, modifier = Modifier.fillMaxSize())
        }

        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Surface(
                shape = CircleShape,
                color = NullPalette.PureWhite
            ) {
                Text(
                    text = "EXACT ${preview.fps}FPS • ${preview.quality.label.uppercase()} • ${preview.aviSizeKb} KB",
                    style = MaterialTheme.typography.labelSmall,
                    color = NullPalette.PitchBlack,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
                )
            }
            if (preview.hasAudio) {
                Surface(
                    shape = CircleShape,
                    color = NullPalette.Surface2,
                    border = BorderStroke(1.dp, NullPalette.Hairline),
                    onClick = { isMuted = !isMuted },
                    modifier = Modifier.size(30.dp)
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = if (isMuted) Icons.AutoMirrored.Rounded.VolumeOff else Icons.AutoMirrored.Rounded.VolumeUp,
                            contentDescription = if (isMuted) "Unmute audio" else "Mute audio",
                            tint = NullPalette.PureWhite,
                            modifier = Modifier.size(16.dp)
                        )
                    }
                }
            }
            TextButton(onClick = onBackToEdit) {
                Text("Back to Edit")
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun TextCreatorSheet(
    initialConfig: EncodeConfig,
    encodeFraction: Float?,
    badgeConnected: Boolean,
    freeMemKb: Int?,
    badgeFiles: List<BadgeFile>,
    knownClipSizesKb: Map<String, Int> = emptyMap(),
    onEncodeText: (
        text: String,
        remoteName: String,
        textSizePx: Float,
        speedPxPerFrame: Float,
        styleMode: TextStyleMode,
        staticCentered: Boolean,
        config: EncodeConfig,
        uploadNow: Boolean
    ) -> Unit,
    onDeleteBadgeFiles: suspend (List<BadgeFile>) -> Result<ConnectionPhase.Connected>,
    onDismiss: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var text by remember { mutableStateOf("NULLBADGE") }
    var remoteName by remember { mutableStateOf("banner_${System.currentTimeMillis() % 10000}.avi") }
    var textSizePx by remember { mutableFloatStateOf(78f) }
    var speedPx by remember { mutableFloatStateOf(16f) }
    var staticCentered by remember { mutableStateOf(false) }
    var styleMode by remember { mutableStateOf(TextStyleMode.WHITE_ON_BLACK) }
    var sizeEstimate by remember { mutableStateOf<SizeEstimate?>(null) }
    var showFreeSpaceModal by remember { mutableStateOf(false) }
    val isBusy = encodeFraction != null
    val cfg = initialConfig.copy(boostContrast = false)

    val infiniteTransition = rememberInfiniteTransition(label = "marqueePreview")
    val animPhase by infiniteTransition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 3600, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "marqueePhase"
    )

    ModalBottomSheet(
        onDismissRequest = { if (!isBusy) onDismiss() },
        sheetState = sheetState,
        containerColor = NullPalette.Surface1,
        contentColor = NullPalette.PureWhite
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp)
                .padding(bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Text("Badge Text / Marquee", style = MaterialTheme.typography.titleLarge)

            Box(
                modifier = Modifier.fillMaxWidth(),
                contentAlignment = Alignment.Center
            ) {
                val bg = if (styleMode == TextStyleMode.WHITE_ON_BLACK) Color.Black else Color.White
                val fg = if (styleMode == TextStyleMode.WHITE_ON_BLACK) Color.White else Color.Black
                Surface(
                    shape = CircleShape,
                    border = BorderStroke(2.dp, NullPalette.Surface4),
                    color = bg,
                    modifier = Modifier.size(164.dp)
                ) {
                    Canvas(modifier = Modifier.clip(CircleShape).background(bg)) {
                        val scaleFactor = size.width / 368f
                        val paint = AndroidPaint(AndroidPaint.ANTI_ALIAS_FLAG).apply {
                            color = fg.toArgb()
                            textSize = textSizePx * scaleFactor
                            typeface = AndroidTypeface.create(AndroidTypeface.MONOSPACE, AndroidTypeface.BOLD)
                        }
                        val clean = text.ifBlank { "NULLBADGE" }
                        val tw = paint.measureText(clean)
                        val fm = paint.fontMetrics
                        val y = (size.height / 2f) - ((fm.ascent + fm.descent) / 2f)
                        val x = if (staticCentered) {
                            (size.width - tw) / 2f
                        } else {
                            size.width - (animPhase * (size.width + tw + 24f))
                        }
                        drawContext.canvas.nativeCanvas.drawText(clean, x, y, paint)
                        drawCircle(
                            color = NullPalette.Hairline,
                            radius = size.minDimension / 2f - 1f,
                            center = Offset(size.width / 2f, size.height / 2f),
                            style = Stroke(width = 2f)
                        )
                    }
                }
            }

            OutlinedTextField(
                value = text,
                onValueChange = { text = it },
                label = { Text("Badge Text") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )

            OutlinedTextField(
                value = remoteName,
                onValueChange = { remoteName = it },
                label = { Text("Filename (.avi)") },
                singleLine = true,
                textStyle = MaterialTheme.typography.labelMedium,
                modifier = Modifier.fillMaxWidth()
            )

            Text("POLARITY", style = MaterialTheme.typography.labelSmall, color = NullPalette.MutedWhite)
            ExpressiveSegmentedSelector(
                options = TextStyleMode.entries,
                selected = styleMode,
                labelFor = { if (it == TextStyleMode.WHITE_ON_BLACK) "Dark BG" else "Light BG" },
                onSelect = { styleMode = it }
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text("Static Centered (No Scroll)", style = MaterialTheme.typography.titleMedium)
                Switch(checked = staticCentered, onCheckedChange = { staticCentered = it })
            }

            Column {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("FONT SIZE", style = MaterialTheme.typography.labelSmall, color = NullPalette.MutedWhite)
                    Text("${textSizePx.toInt()} px", style = MaterialTheme.typography.labelMedium)
                }
                Slider(value = textSizePx, onValueChange = { textSizePx = it }, valueRange = 42f..150f)
            }

            if (!staticCentered) {
                Column {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("SCROLL SPEED", style = MaterialTheme.typography.labelSmall, color = NullPalette.MutedWhite)
                        Text("${speedPx.toInt()} px/frame", style = MaterialTheme.typography.labelMedium)
                    }
                    Slider(value = speedPx, onValueChange = { speedPx = it }, valueRange = 6f..34f)
                }
            }

            if (encodeFraction != null) {
                LinearWavyProgressIndicator(
                    progress = { encodeFraction },
                    modifier = Modifier.fillMaxWidth(),
                    color = NullPalette.PureWhite,
                    trackColor = NullPalette.Surface4,
                    stopSize = 0.dp
                )
            }

            LaunchedEffect(text, textSizePx, speedPx, styleMode, staticCentered, cfg) {
                delay(120)
                sizeEstimate = MediaConverter.estimateTextSize(
                    text = text,
                    textSizePx = textSizePx,
                    speedPxPerFrame = speedPx,
                    styleMode = styleMode,
                    staticCentered = staticCentered,
                    config = cfg
                )
            }

            sizeEstimate?.let { est ->
                SizePredictionBanner(estimate = est, freeMemKb = freeMemKb)
            }
            val overBadgeMemory = sizeEstimate != null && freeMemKb != null && sizeEstimate!!.estimatedFlashClusterKb > freeMemKb

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                OutlinedButton(
                    onClick = {
                        onEncodeText(text, remoteName, textSizePx, speedPx, styleMode, staticCentered, cfg, false)
                    },
                    enabled = !isBusy,
                    modifier = Modifier.weight(1f)
                ) {
                    Text("Save Clip")
                }
                Button(
                    onClick = {
                        if (overBadgeMemory) {
                            showFreeSpaceModal = true
                        } else {
                            onEncodeText(text, remoteName, textSizePx, speedPx, styleMode, staticCentered, cfg, true)
                        }
                    },
                    enabled = !isBusy && badgeConnected,
                    colors = if (overBadgeMemory && badgeConnected) {
                        ButtonDefaults.buttonColors(
                            containerColor = NullPalette.Destructive,
                            contentColor = NullPalette.PitchBlack
                        )
                    } else {
                        ButtonDefaults.buttonColors()
                    },
                    modifier = Modifier.weight(1f)
                ) {
                    Text(
                        when {
                            !badgeConnected -> "Badge Offline"
                            overBadgeMemory -> "Free Space"
                            else -> "Save & Upload"
                        }
                    )
                }
            }
        }
    }

    if (showFreeSpaceModal && sizeEstimate != null && freeMemKb != null) {
        FreeBadgeSpaceDialog(
            neededKb = sizeEstimate!!.estimatedFlashClusterKb,
            freeMemKb = freeMemKb,
            badgeFiles = badgeFiles,
            knownClipSizesKb = knownClipSizesKb,
            onDeleteFiles = onDeleteBadgeFiles,
            onProceedToUpload = {
                showFreeSpaceModal = false
                onEncodeText(text, remoteName, textSizePx, speedPx, styleMode, staticCentered, cfg, true)
            },
            onDismiss = { showFreeSpaceModal = false }
        )
    }
}

@Composable
private fun SizePredictionBanner(
    estimate: SizeEstimate,
    freeMemKb: Int?
) {
    val overBudget = freeMemKb != null && estimate.estimatedFlashClusterKb > freeMemKb
    val borderColor = if (overBudget) NullPalette.Destructive.copy(alpha = 0.7f) else NullPalette.Hairline
    val bg = if (overBudget) NullPalette.Surface2 else NullPalette.Surface2

    Surface(
        shape = RoundedCornerShape(18.dp),
        color = bg,
        border = BorderStroke(1.dp, borderColor),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "Est. ~${estimate.estimatedKb} KB (${estimate.estimatedFlashClusterKb} KB flash)",
                    style = MaterialTheme.typography.labelMedium,
                    color = if (overBudget) NullPalette.Destructive else NullPalette.PureWhite
                )
                Text(
                    text = if (freeMemKb != null) "$freeMemKb KB free" else "${estimate.frameCount} frames",
                    style = MaterialTheme.typography.labelSmall,
                    color = if (overBudget) NullPalette.Destructive else NullPalette.MutedWhite
                )
            }
            if (freeMemKb != null && freeMemKb > 0) {
                val frac = (estimate.estimatedFlashClusterKb.toFloat() / freeMemKb.toFloat()).coerceIn(0f, 1f)
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(5.dp)
                        .clip(CircleShape)
                        .background(NullPalette.Surface4)
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxHeight()
                            .fillMaxWidth(frac)
                            .clip(CircleShape)
                            .background(if (overBudget) NullPalette.Destructive else NullPalette.PureWhite)
                    )
                }
            }
            if (overBudget) {
                Text(
                    text = "Exceeds free badge memory (${estimate.estimatedFlashClusterKb} KB needed vs $freeMemKb KB free). Lower FPS/Quality, trim shorter, or delete old files in Storage.",
                    style = MaterialTheme.typography.labelSmall,
                    color = NullPalette.Destructive
                )
            }
        }
    }
}
