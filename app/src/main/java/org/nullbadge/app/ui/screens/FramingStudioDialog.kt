package org.nullbadge.app.ui.screens

import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.Rect as AndroidRect
import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import android.view.Surface
import android.view.TextureView
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.VolumeOff
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.CenterFocusStrong
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.DoneAll
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RangeSlider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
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
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.delay
import org.nullbadge.app.media.FitMode
import org.nullbadge.app.media.SlideFraming
import org.nullbadge.app.media.VideoPreviewData
import org.nullbadge.app.media.ViewportMath
import org.nullbadge.app.ui.theme.NullPalette
import kotlin.math.abs
import kotlin.math.max

/**
 * Full-screen Sub-Studio dedicated to framing, zooming, panning, and trimming
 * inside the 368x368 circular badge viewport without fighting bottom-sheet scrolling.
 */
@Composable
fun FramingStudioDialog(
    isVideoMode: Boolean,
    videoUri: Uri?,
    videoPreview: VideoPreviewData?,
    stillBitmap: Bitmap?,
    initialFitMode: FitMode,
    initialZoom: Float,
    initialPanX: Float,
    initialPanY: Float,
    initialStartMs: Long,
    initialEndMs: Long,
    onApply: (
        fitMode: FitMode,
        zoom: Float,
        panX: Float,
        panY: Float,
        startMs: Long,
        endMs: Long
    ) -> Unit,
    onDismiss: () -> Unit,
    slideBitmaps: List<Bitmap?> = emptyList(),
    initialSlideIndex: Int = 0,
    initialSlideFramings: List<SlideFraming> = emptyList(),
    onApplySlides: ((slideFramings: List<SlideFraming>, selectedSlideIndex: Int) -> Unit)? = null,
    targetWidth: Int = 368,
    targetHeight: Int = 368
) {
    val isSlideshow = onApplySlides != null && slideBitmaps.isNotEmpty()
    val slideFramings = remember(slideBitmaps, initialSlideFramings) {
        mutableStateListOf<SlideFraming>().apply {
            if (isSlideshow) {
                slideBitmaps.indices.forEach { idx ->
                    add(
                        initialSlideFramings.getOrElse(idx) {
                            SlideFraming(initialFitMode, initialZoom, initialPanX, initialPanY)
                        }
                    )
                }
            }
        }
    }
    var activeSlideIdx by remember {
        mutableIntStateOf(initialSlideIndex.coerceIn(0, (slideBitmaps.size - 1).coerceAtLeast(0)))
    }

    var singleFitMode by remember { mutableStateOf(initialFitMode) }
    var singleZoom by remember { mutableFloatStateOf(initialZoom) }
    var singlePanX by remember { mutableFloatStateOf(initialPanX) }
    var singlePanY by remember { mutableFloatStateOf(initialPanY) }
    var startMs by remember { mutableLongStateOf(initialStartMs) }
    var endMs by remember { mutableLongStateOf(initialEndMs) }
    var scrubSeekMs by remember { mutableStateOf<Long?>(null) }
    var isScrubbingTrim by remember { mutableStateOf(false) }

    val currentFraming = if (isSlideshow) {
        slideFramings.getOrElse(activeSlideIdx) { SlideFraming(initialFitMode) }
    } else {
        SlideFraming(singleFitMode, singleZoom, singlePanX, singlePanY)
    }
    val fitMode = currentFraming.fitMode
    val zoom = currentFraming.zoom
    val panX = currentFraming.panX
    val panY = currentFraming.panY

    fun updateActiveFraming(
        newFit: FitMode? = null,
        newZoom: Float? = null,
        newPanX: Float? = null,
        newPanY: Float? = null
    ) {
        val base = if (isSlideshow) {
            slideFramings.getOrElse(activeSlideIdx) { SlideFraming(initialFitMode) }
        } else {
            SlideFraming(singleFitMode, singleZoom, singlePanX, singlePanY)
        }
        val updated = SlideFraming(
            fitMode = newFit ?: base.fitMode,
            zoom = newZoom ?: base.zoom,
            panX = newPanX ?: base.panX,
            panY = newPanY ?: base.panY
        )
        if (isSlideshow && activeSlideIdx in slideFramings.indices) {
            slideFramings[activeSlideIdx] = updated
        } else {
            singleFitMode = updated.fitMode
            singleZoom = updated.zoom
            singlePanX = updated.panX
            singlePanY = updated.panY
        }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false
        )
    ) {
        Surface(
            modifier = Modifier.fillMaxSize(),
            color = NullPalette.PitchBlack,
            contentColor = NullPalette.PureWhite
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .statusBarsPadding()
                    .navigationBarsPadding()
                    .padding(horizontal = 20.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                // Top Bar
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        IconButton(onClick = onDismiss) {
                            Icon(
                                imageVector = Icons.Rounded.Close,
                                contentDescription = "Cancel framing edits",
                                tint = NullPalette.PureWhite
                            )
                        }
                        Column {
                            Text(
                                text = if (isSlideshow) "Crop Slide ${activeSlideIdx + 1}/${slideBitmaps.size}" else "Crop & Framing",
                                style = MaterialTheme.typography.titleLarge
                            )
                            Text(
                                text = "${targetWidth}×${targetHeight} Circle Viewport",
                                style = MaterialTheme.typography.labelSmall,
                                color = NullPalette.MutedWhite
                            )
                        }
                    }

                    Button(
                        onClick = {
                            if (isSlideshow) {
                                onApplySlides?.invoke(slideFramings.toList(), activeSlideIdx)
                            } else {
                                onApply(fitMode, zoom, panX, panY, startMs, endMs)
                            }
                        },
                        colors = ButtonDefaults.buttonColors(
                            containerColor = NullPalette.PureWhite,
                            contentColor = NullPalette.PitchBlack
                        ),
                        shape = CircleShape,
                        contentPadding = PaddingValues(horizontal = 18.dp, vertical = 8.dp)
                    ) {
                        Text("Apply", style = MaterialTheme.typography.labelLarge)
                    }
                }

                // Body (scrollable on small screens, centered viewport)
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState()),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(14.dp)
                ) {
                    Spacer(Modifier.height(4.dp))

                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .widthIn(max = 310.dp)
                            .aspectRatio(1f),
                        contentAlignment = Alignment.Center
                    ) {
                        if (isVideoMode && videoUri != null) {
                            VideoViewportSurface(
                                uri = videoUri,
                                previewData = videoPreview,
                                fitMode = fitMode,
                                zoom = zoom,
                                panX = panX,
                                panY = panY,
                                startMs = startMs,
                                endMs = endMs,
                                seekPreviewMs = scrubSeekMs,
                                externalPause = isScrubbingTrim,
                                interactive = true,
                                circleOnly = false,
                                showPlayButton = true,
                                onTransformChange = { z, px, py ->
                                    updateActiveFraming(newZoom = z, newPanX = px, newPanY = py)
                                },
                                modifier = Modifier.fillMaxSize()
                            )
                        } else {
                            val activeBitmap = if (isSlideshow) slideBitmaps.getOrNull(activeSlideIdx) else stillBitmap
                            if (activeBitmap != null && !activeBitmap.isRecycled) {
                                StillViewportSurface(
                                    bitmap = activeBitmap,
                                    fitMode = fitMode,
                                    zoom = zoom,
                                    panX = panX,
                                    panY = panY,
                                    interactive = true,
                                    circleOnly = false,
                                    onTransformChange = { z, px, py ->
                                        updateActiveFraming(newZoom = z, newPanX = px, newPanY = py)
                                    },
                                    modifier = Modifier.fillMaxSize()
                                )
                            }
                        }
                    }

                    Text(
                        text = if (fitMode == FitMode.CROP) {
                            "Pinch to zoom • Drag within borders"
                        } else {
                            "Pinch to zoom • Drag freely on black"
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = NullPalette.MutedWhite
                    )

                    Row(
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Surface(
                            shape = CircleShape,
                            color = NullPalette.Surface2,
                            border = BorderStroke(1.dp, NullPalette.Hairline)
                        ) {
                            Text(
                                text = "%.1f×".format(zoom),
                                style = MaterialTheme.typography.labelMedium,
                                color = NullPalette.PureWhite,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
                            )
                        }
                        if (zoom != 1.0f || panX != 0f || panY != 0f) {
                            Surface(
                                shape = CircleShape,
                                color = NullPalette.Surface3,
                                border = BorderStroke(1.dp, NullPalette.Hairline),
                                onClick = {
                                    updateActiveFraming(newZoom = 1.0f, newPanX = 0f, newPanY = 0f)
                                }
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(5.dp)
                                ) {
                                    Icon(
                                        Icons.Rounded.CenterFocusStrong,
                                        contentDescription = null,
                                        modifier = Modifier.size(15.dp)
                                    )
                                    Text("Center", style = MaterialTheme.typography.labelMedium)
                                }
                            }
                        }
                        if (isSlideshow && slideBitmaps.size > 1) {
                            Surface(
                                shape = CircleShape,
                                color = NullPalette.Surface3,
                                border = BorderStroke(1.dp, NullPalette.Hairline),
                                onClick = {
                                    val copy = SlideFraming(fitMode, zoom, panX, panY)
                                    for (i in slideFramings.indices) {
                                        slideFramings[i] = copy
                                    }
                                }
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(5.dp)
                                ) {
                                    Icon(
                                        Icons.Rounded.DoneAll,
                                        contentDescription = null,
                                        modifier = Modifier.size(15.dp)
                                    )
                                    Text("Apply to All", style = MaterialTheme.typography.labelMedium)
                                }
                            }
                        }
                    }

                    if (isSlideshow && slideBitmaps.size > 1) {
                        SlideThumbStrip(
                            bitmaps = slideBitmaps,
                            framings = slideFramings,
                            selectedIndex = activeSlideIdx,
                            onSelectSlide = { activeSlideIdx = it }
                        )
                    }

                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text("FRAMING", style = MaterialTheme.typography.labelSmall, color = NullPalette.MutedWhite)
                        ExpressiveSegmentedSelector(
                            options = FitMode.entries,
                            selected = fitMode,
                            labelFor = { if (it == FitMode.CROP) "Crop (Lock)" else "Fit (Free)" },
                            onSelect = { newMode ->
                                val activeBitmap = if (isSlideshow) slideBitmaps.getOrNull(activeSlideIdx) else stillBitmap
                                val sw = (videoPreview?.videoWidth ?: activeBitmap?.width ?: targetWidth).toFloat()
                                val sh = (videoPreview?.videoHeight ?: activeBitmap?.height ?: targetHeight).toFloat()
                                val vr = ViewportMath.computeDestRect(
                                    sw,
                                    sh,
                                    targetWidth.toFloat(),
                                    targetHeight.toFloat(),
                                    newMode,
                                    zoom,
                                    panX,
                                    panY
                                )
                                updateActiveFraming(
                                    newFit = newMode,
                                    newZoom = vr.clampedZoom,
                                    newPanX = vr.clampedPanX,
                                    newPanY = vr.clampedPanY
                                )
                            }
                        )
                    }

                    if (isVideoMode) {
                        VideoTrimTimeline(
                            previewData = videoPreview,
                            startMs = startMs,
                            endMs = endMs,
                            onRangeChange = { s, e ->
                                val totalDurationMs = videoPreview?.durationMs ?: max(e, 10_000L)
                                scrubSeekMs = computeTrimScrubTargetMs(
                                    prevStartMs = startMs,
                                    prevEndMs = endMs,
                                    newStartMs = s,
                                    newEndMs = e,
                                    durationMs = totalDurationMs
                                )
                                startMs = s
                                endMs = e
                                isScrubbingTrim = true
                            },
                            onRangeChangeFinished = {
                                isScrubbingTrim = false
                                scrubSeekMs = null
                            }
                        )
                    }
                }
            }
        }
    }
}

@Composable
internal fun StillViewportSurface(
    bitmap: Bitmap,
    fitMode: FitMode,
    zoom: Float,
    panX: Float,
    panY: Float,
    interactive: Boolean,
    circleOnly: Boolean,
    modifier: Modifier = Modifier,
    onTransformChange: (Float, Float, Float) -> Unit = { _, _, _ -> }
) {
    val curBitmap by rememberUpdatedState(bitmap)
    val curFit by rememberUpdatedState(fitMode)
    val curZoom by rememberUpdatedState(zoom)
    val curPanX by rememberUpdatedState(panX)
    val curPanY by rememberUpdatedState(panY)
    val curOnTransform by rememberUpdatedState(onTransformChange)

    val containerShape = if (circleOnly) CircleShape else RoundedCornerShape(20.dp)
    val gestureMod = if (interactive) {
        Modifier.pointerInput(Unit) {
            detectTransformGestures { _, pan, gestureZoom, _ ->
                val bmp = curBitmap
                val vr = ViewportMath.computeDestRect(
                    srcWidth = bmp.width.toFloat(),
                    srcHeight = bmp.height.toFloat(),
                    viewWidth = size.width.toFloat(),
                    viewHeight = size.height.toFloat(),
                    fitMode = curFit,
                    zoom = curZoom * gestureZoom,
                    panX = curPanX + (pan.x / size.width.toFloat().coerceAtLeast(1f)),
                    panY = curPanY + (pan.y / size.height.toFloat().coerceAtLeast(1f))
                )
                curOnTransform(vr.clampedZoom, vr.clampedPanX, vr.clampedPanY)
            }
        }
    } else {
        Modifier
    }

    Box(
        modifier = modifier
            .clip(containerShape)
            .background(Color.Black)
            .then(gestureMod),
        contentAlignment = Alignment.Center
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val vr = ViewportMath.computeDestRect(
                srcWidth = bitmap.width.toFloat(),
                srcHeight = bitmap.height.toFloat(),
                viewWidth = size.width,
                viewHeight = size.height,
                fitMode = fitMode,
                zoom = zoom,
                panX = panX,
                panY = panY
            )
            drawContext.canvas.nativeCanvas.drawBitmap(
                bitmap,
                AndroidRect(0, 0, bitmap.width, bitmap.height),
                RectF(vr.left, vr.top, vr.right, vr.bottom),
                null
            )
        }
        BadgeCircleMaskOverlay(
            circleOnly = circleOnly,
            modifier = Modifier.fillMaxSize()
        )
    }
}

@Composable
internal fun VideoViewportSurface(
    uri: Uri,
    previewData: VideoPreviewData?,
    fitMode: FitMode,
    zoom: Float,
    panX: Float,
    panY: Float,
    startMs: Long,
    endMs: Long,
    seekPreviewMs: Long? = null,
    externalPause: Boolean = false,
    interactive: Boolean,
    circleOnly: Boolean,
    showPlayButton: Boolean,
    modifier: Modifier = Modifier,
    onError: (String) -> Unit = {},
    onTransformChange: (Float, Float, Float) -> Unit = { _, _, _ -> }
) {
    var isPlaying by remember(uri) { mutableStateOf(true) }
    var isMuted by remember(uri) { mutableStateOf(false) }
    var player by remember(uri) { mutableStateOf<MediaPlayer?>(null) }
    var previewSurface by remember(uri) { mutableStateOf<Surface?>(null) }
    var textureViewRef by remember(uri) { mutableStateOf<TextureView?>(null) }
    var mediaVideoSize by remember(uri) { mutableStateOf<Pair<Int, Int>?>(null) }
    var playbackError by remember(uri) { mutableStateOf<String?>(null) }

    val curFit by rememberUpdatedState(fitMode)
    val curZoom by rememberUpdatedState(zoom)
    val curPanX by rememberUpdatedState(panX)
    val curPanY by rememberUpdatedState(panY)
    val curStartMs by rememberUpdatedState(startMs)
    val curPlaying by rememberUpdatedState(isPlaying && !externalPause)
    val curMuted by rememberUpdatedState(isMuted)
    val curSeekPreviewMs by rememberUpdatedState(seekPreviewMs)
    val curPreview by rememberUpdatedState(previewData)
    val curMediaSize by rememberUpdatedState(mediaVideoSize)
    val curOnError by rememberUpdatedState(onError)
    val curOnTransform by rememberUpdatedState(onTransformChange)
    val effectivePlaying = isPlaying && !externalPause

    fun releaseActivePlayer() {
        runCatching { player?.setSurface(null) }
        runCatching { player?.release() }
        player = null
        runCatching { previewSurface?.release() }
        previewSurface = null
    }

    fun applyTransformMatrix(tv: TextureView, vw: Int, vh: Int, mode: FitMode, z: Float, px: Float, py: Float) {
        if (tv.width == 0 || tv.height == 0 || vw <= 0 || vh <= 0) return
        val viewW = tv.width.toFloat()
        val viewH = tv.height.toFloat()
        val vr = ViewportMath.computeDestRect(vw.toFloat(), vh.toFloat(), viewW, viewH, mode, z, px, py)
        val m = Matrix().apply {
            setRectToRect(RectF(0f, 0f, viewW, viewH), RectF(vr.left, vr.top, vr.right, vr.bottom), Matrix.ScaleToFit.FILL)
        }
        tv.setTransform(m)
        // Paused TextureView does not receive new SurfaceTexture frames, so force redraw after matrix updates.
        tv.invalidate()
    }

    fun seekCompat(mp: MediaPlayer, targetMs: Long) {
        val clamped = targetMs.coerceAtLeast(0L)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            mp.seekTo(clamped, MediaPlayer.SEEK_CLOSEST)
        } else {
            mp.seekTo(clamped.toInt())
        }
    }

    LaunchedEffect(fitMode, zoom, panX, panY, previewData, mediaVideoSize, textureViewRef) {
        val tv = textureViewRef ?: return@LaunchedEffect
        val vw = previewData?.videoWidth ?: mediaVideoSize?.first ?: return@LaunchedEffect
        val vh = previewData?.videoHeight ?: mediaVideoSize?.second ?: return@LaunchedEffect
        applyTransformMatrix(tv, vw, vh, fitMode, zoom, panX, panY)
    }

    LaunchedEffect(seekPreviewMs, effectivePlaying) {
        val target = seekPreviewMs ?: return@LaunchedEffect
        val mp = player ?: return@LaunchedEffect
        if (!effectivePlaying) {
            runCatching {
                if (mp.isPlaying) mp.pause()
                seekCompat(mp, target)
                textureViewRef?.invalidate()
            }
        }
    }

    LaunchedEffect(player, isMuted) {
        val mp = player ?: return@LaunchedEffect
        val vol = if (isMuted) 0f else 1f
        runCatching { mp.setVolume(vol, vol) }
    }

    LaunchedEffect(player, effectivePlaying, startMs, endMs) {
        val mp = player ?: return@LaunchedEffect
        if (effectivePlaying) {
            runCatching {
                val pos = mp.currentPosition.toLong()
                if (pos < startMs || pos > endMs) {
                    seekCompat(mp, startMs)
                } else if (pos >= endMs - 120L) {
                    seekCompat(mp, max(startMs, endMs - 800L))
                }
                if (!mp.isPlaying) mp.start()
            }
            while (effectivePlaying) {
                delay(80)
                runCatching {
                    if (mp.isPlaying && mp.currentPosition >= endMs) {
                        seekCompat(mp, startMs)
                    }
                }
            }
        } else {
            runCatching {
                if (mp.isPlaying) mp.pause()
                textureViewRef?.invalidate()
            }
        }
    }

    DisposableEffect(uri) {
        onDispose {
            releaseActivePlayer()
        }
    }

    val containerShape = if (circleOnly) CircleShape else RoundedCornerShape(20.dp)
    val gestureMod = if (interactive) {
        Modifier.pointerInput(Unit) {
            detectTransformGestures { _, pan, gestureZoom, _ ->
                val sw = (curPreview?.videoWidth ?: curMediaSize?.first ?: 368).toFloat()
                val sh = (curPreview?.videoHeight ?: curMediaSize?.second ?: 368).toFloat()
                val vr = ViewportMath.computeDestRect(
                    srcWidth = sw,
                    srcHeight = sh,
                    viewWidth = size.width.toFloat(),
                    viewHeight = size.height.toFloat(),
                    fitMode = curFit,
                    zoom = curZoom * gestureZoom,
                    panX = curPanX + (pan.x / size.width.toFloat().coerceAtLeast(1f)),
                    panY = curPanY + (pan.y / size.height.toFloat().coerceAtLeast(1f))
                )
                curOnTransform(vr.clampedZoom, vr.clampedPanX, vr.clampedPanY)
            }
        }
    } else {
        Modifier
    }

    Box(
        modifier = modifier
            .clip(containerShape)
            .background(Color.Black)
            .then(gestureMod),
        contentAlignment = Alignment.Center
    ) {
        AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = { ctx ->
                TextureView(ctx).apply {
                    val tv = this
                    textureViewRef = tv
                    surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                        override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) {
                            releaseActivePlayer()
                            playbackError = null
                            val surface = Surface(st)
                            previewSurface = surface
                            var createdPlayer: MediaPlayer? = null
                            try {
                                val mp = MediaPlayer().apply {
                                    createdPlayer = this
                                    setAudioAttributes(
                                        AudioAttributes.Builder()
                                            .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                                            .setUsage(AudioAttributes.USAGE_MEDIA)
                                            .build()
                                    )
                                    setDataSource(ctx, uri)
                                    setSurface(surface)
                                    isLooping = true
                                    setOnSeekCompleteListener { tv.invalidate() }
                                    setOnErrorListener { failedMp, what, _ ->
                                        if (player === failedMp) {
                                            player = null
                                        }
                                        val msg = "Unable to preview video (code $what)"
                                        playbackError = msg
                                        curOnError(msg)
                                        runCatching { failedMp.setSurface(null) }
                                        runCatching { failedMp.release() }
                                        true
                                    }
                                    setOnPreparedListener { ready ->
                                        if (player !== ready) {
                                            runCatching { ready.setSurface(null) }
                                            runCatching { ready.release() }
                                            return@setOnPreparedListener
                                        }
                                        mediaVideoSize = ready.videoWidth to ready.videoHeight
                                        applyTransformMatrix(tv, ready.videoWidth, ready.videoHeight, curFit, curZoom, curPanX, curPanY)
                                        val initialPos = if (!curPlaying && curSeekPreviewMs != null) curSeekPreviewMs!! else curStartMs
                                        seekCompat(ready, initialPos)
                                        val vol = if (curMuted) 0f else 1f
                                        runCatching { ready.setVolume(vol, vol) }
                                        if (curPlaying) ready.start()
                                    }
                                    prepareAsync()
                                }
                                player = mp
                            } catch (t: Throwable) {
                                runCatching { createdPlayer?.setSurface(null) }
                                runCatching { createdPlayer?.release() }
                                player = null
                                runCatching { surface.release() }
                                previewSurface = null
                                val msg = "Unable to open video: ${t.message ?: "unsupported format"}"
                                playbackError = msg
                                curOnError(msg)
                            }
                        }

                        override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) {
                            val vw = curPreview?.videoWidth ?: curMediaSize?.first ?: return
                            val vh = curPreview?.videoHeight ?: curMediaSize?.second ?: return
                            applyTransformMatrix(tv, vw, vh, curFit, curZoom, curPanX, curPanY)
                        }

                        override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                            releaseActivePlayer()
                            return true
                        }
                        override fun onSurfaceTextureUpdated(st: SurfaceTexture) = Unit
                    }
                }
            },
            update = { tv ->
                val vw = previewData?.videoWidth ?: mediaVideoSize?.first ?: return@AndroidView
                val vh = previewData?.videoHeight ?: mediaVideoSize?.second ?: return@AndroidView
                applyTransformMatrix(tv, vw, vh, fitMode, zoom, panX, panY)
            }
        )
        BadgeCircleMaskOverlay(
            circleOnly = circleOnly,
            modifier = Modifier.fillMaxSize()
        )
        if (playbackError != null) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.78f))
                    .padding(16.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = playbackError!!,
                    style = MaterialTheme.typography.labelSmall,
                    color = NullPalette.Destructive
                )
            }
        }
        if (showPlayButton && playbackError == null) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .align(if (circleOnly) Alignment.BottomCenter else Alignment.BottomEnd)
                    .padding(10.dp)
            ) {
                Surface(
                    shape = CircleShape,
                    color = Color.Black.copy(alpha = 0.65f),
                    border = BorderStroke(1.dp, NullPalette.PureWhite.copy(alpha = 0.5f)),
                    onClick = { isMuted = !isMuted },
                    modifier = Modifier.size(34.dp)
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = if (isMuted) Icons.AutoMirrored.Rounded.VolumeOff else Icons.AutoMirrored.Rounded.VolumeUp,
                            contentDescription = if (isMuted) "Unmute preview" else "Mute preview",
                            tint = NullPalette.PureWhite,
                            modifier = Modifier.size(17.dp)
                        )
                    }
                }
                Surface(
                    shape = CircleShape,
                    color = Color.Black.copy(alpha = 0.65f),
                    border = BorderStroke(1.dp, NullPalette.PureWhite.copy(alpha = 0.5f)),
                    onClick = { isPlaying = !isPlaying },
                    modifier = Modifier.size(34.dp)
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = if (isPlaying) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                            contentDescription = if (isPlaying) "Pause preview" else "Play preview",
                            tint = NullPalette.PureWhite,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun VideoTrimTimeline(
    previewData: VideoPreviewData?,
    startMs: Long,
    endMs: Long,
    onRangeChange: (Long, Long) -> Unit,
    onRangeChangeFinished: () -> Unit
) {
    val totalMs = previewData?.durationMs ?: 10_000L
    val selectedSec = ((endMs - startMs) / 1000f).coerceAtLeast(0.5f)

    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Text(
            text = "Range: ${formatTimeSec(startMs)} - ${formatTimeSec(endMs)} (Duration: %.1fs)".format(selectedSec),
            style = MaterialTheme.typography.labelMedium,
            color = NullPalette.PureWhite
        )

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(52.dp)
                .clip(RoundedCornerShape(14.dp))
                .background(NullPalette.Surface3),
            contentAlignment = Alignment.Center
        ) {
            val thumbs = previewData?.thumbnails.orEmpty()
            if (thumbs.isNotEmpty()) {
                Row(modifier = Modifier.fillMaxSize()) {
                    thumbs.forEach { bmp ->
                        Image(
                            bitmap = bmp.asImageBitmap(),
                            contentDescription = null,
                            contentScale = ContentScale.Crop,
                            alpha = 0.55f,
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxHeight()
                        )
                    }
                }
            }
            RangeSlider(
                value = startMs.toFloat()..endMs.toFloat(),
                onValueChange = { range ->
                    val minGap = 500f
                    var s = range.start
                    var e = range.endInclusive
                    if (e - s < minGap) {
                        if (s + minGap <= totalMs) e = s + minGap else s = max(0f, e - minGap)
                    }
                    onRangeChange(s.toLong(), e.toLong())
                },
                onValueChangeFinished = onRangeChangeFinished,
                valueRange = 0f..totalMs.toFloat().coerceAtLeast(1000f),
                colors = SliderDefaults.colors(
                    thumbColor = NullPalette.PureWhite,
                    activeTrackColor = NullPalette.PureWhite,
                    inactiveTrackColor = Color.Black.copy(alpha = 0.45f)
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 6.dp)
            )
        }

        if (selectedSec > 15f) {
            Text(
                text = "Clips over 15s use more flash memory — ensure enough free KB on the badge.",
                style = MaterialTheme.typography.labelSmall,
                color = NullPalette.MutedWhite
            )
        }
    }
}

@Composable
internal fun SlideThumbStrip(
    bitmaps: List<Bitmap?>,
    framings: List<SlideFraming>,
    selectedIndex: Int,
    onSelectSlide: (Int) -> Unit,
    modifier: Modifier = Modifier
) {
    LazyRow(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        contentPadding = PaddingValues(horizontal = 2.dp)
    ) {
        itemsIndexed(bitmaps) { idx, bmp ->
            val framing = framings.getOrElse(idx) { SlideFraming() }
            val selected = idx == selectedIndex
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = NullPalette.Surface2,
                border = BorderStroke(
                    width = if (selected) 2.dp else 1.dp,
                    color = if (selected) NullPalette.PureWhite else NullPalette.Hairline
                ),
                onClick = { onSelectSlide(idx) },
                modifier = Modifier.size(54.dp)
            ) {
                Box(modifier = Modifier.fillMaxSize()) {
                    if (bmp != null && !bmp.isRecycled) {
                        Canvas(modifier = Modifier.fillMaxSize()) {
                            val vr = ViewportMath.computeDestRect(
                                srcWidth = bmp.width.toFloat(),
                                srcHeight = bmp.height.toFloat(),
                                viewWidth = size.width,
                                viewHeight = size.height,
                                fitMode = framing.fitMode,
                                zoom = framing.zoom,
                                panX = framing.panX,
                                panY = framing.panY
                            )
                            drawContext.canvas.nativeCanvas.drawBitmap(
                                bmp,
                                AndroidRect(0, 0, bmp.width, bmp.height),
                                RectF(vr.left, vr.top, vr.right, vr.bottom),
                                null
                            )
                        }
                    }
                    Surface(
                        shape = RoundedCornerShape(6.dp),
                        color = if (selected) NullPalette.PureWhite else Color.Black.copy(alpha = 0.72f),
                        modifier = Modifier
                            .align(Alignment.BottomStart)
                            .padding(3.dp)
                    ) {
                        Text(
                            text = "${idx + 1}",
                            style = MaterialTheme.typography.labelSmall,
                            color = if (selected) NullPalette.PitchBlack else NullPalette.PureWhite,
                            modifier = Modifier.padding(horizontal = 4.dp, vertical = 1.dp)
                        )
                    }
                }
            }
        }
    }
}

@Composable
internal fun BadgeCircleMaskOverlay(
    circleOnly: Boolean = false,
    modifier: Modifier = Modifier
) {
    Canvas(modifier = modifier) {
        if (!circleOnly) {
            val outer = Path().apply {
                addRect(androidx.compose.ui.geometry.Rect(0f, 0f, size.width, size.height))
                addOval(androidx.compose.ui.geometry.Rect(0f, 0f, size.width, size.height))
                fillType = PathFillType.EvenOdd
            }
            drawPath(outer, color = Color.Black.copy(alpha = 0.68f))
        }
        drawCircle(
            color = Color.White.copy(alpha = 0.8f),
            radius = size.minDimension / 2f - 1.5f,
            center = Offset(size.width / 2f, size.height / 2f),
            style = Stroke(width = 2.dp.toPx())
        )
    }
}

internal fun computeTrimScrubTargetMs(
    prevStartMs: Long,
    prevEndMs: Long,
    newStartMs: Long,
    newEndMs: Long,
    durationMs: Long
): Long {
    val movedEnd = abs(newEndMs - prevEndMs) > abs(newStartMs - prevStartMs)
    return if (movedEnd) {
        val safeEndEdge = max(0L, durationMs - 30L)
        newEndMs.coerceIn(newStartMs.coerceAtMost(safeEndEdge), max(newStartMs, safeEndEdge))
    } else {
        newStartMs.coerceIn(0L, max(0L, newEndMs))
    }
}

private fun formatTimeSec(ms: Long): String {
    val totalSec = (ms / 1000L).toInt().coerceAtLeast(0)
    val mins = totalSec / 60
    val secs = totalSec % 60
    return "%02d:%02d".format(mins, secs)
}
