package org.nullbadge.app.media

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.ImageDecoder
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.Typeface
import android.media.MediaMetadataRetriever
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

enum class FitMode {
    CROP,
    FIT
}

enum class QualityTier(val label: String, val jpegQuality: Int) {
    LOW("Low", 65),
    MEDIUM("Medium", 78),
    HIGH("High", 88)
}

enum class TextStyleMode(val label: String) {
    WHITE_ON_BLACK("White / Black"),
    BLACK_ON_WHITE("Black / White")
}

data class ViewportRect(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
    val clampedZoom: Float,
    val clampedPanX: Float,
    val clampedPanY: Float
)

object ViewportMath {
    fun clampZoom(fitMode: FitMode, zoom: Float): Float = when (fitMode) {
        FitMode.CROP -> zoom.coerceIn(1.0f, 5.0f)
        FitMode.FIT -> zoom.coerceIn(0.35f, 5.0f)
    }

    fun computeDestRect(
        srcWidth: Float,
        srcHeight: Float,
        viewWidth: Float,
        viewHeight: Float,
        fitMode: FitMode,
        zoom: Float,
        panX: Float,
        panY: Float
    ): ViewportRect {
        val sw = srcWidth.coerceAtLeast(1f)
        val sh = srcHeight.coerceAtLeast(1f)
        val vw = viewWidth.coerceAtLeast(1f)
        val vh = viewHeight.coerceAtLeast(1f)

        val baseScale = if (fitMode == FitMode.CROP) max(vw / sw, vh / sh) else min(vw / sw, vh / sh)
        val z = clampZoom(fitMode, zoom)
        val drawW = sw * baseScale * z
        val drawH = sh * baseScale * z

        val clampedPanX: Float
        val clampedPanY: Float
        if (fitMode == FitMode.CROP) {
            val maxPanX = max(0f, (drawW - vw) / (2f * vw))
            val maxPanY = max(0f, (drawH - vh) / (2f * vh))
            clampedPanX = panX.coerceIn(-maxPanX, maxPanX)
            clampedPanY = panY.coerceIn(-maxPanY, maxPanY)
        } else {
            clampedPanX = panX.coerceIn(-1.25f, 1.25f)
            clampedPanY = panY.coerceIn(-1.25f, 1.25f)
        }

        val cx = vw / 2f + clampedPanX * vw
        val cy = vh / 2f + clampedPanY * vh
        return ViewportRect(
            left = cx - drawW / 2f,
            top = cy - drawH / 2f,
            right = cx + drawW / 2f,
            bottom = cy + drawH / 2f,
            clampedZoom = z,
            clampedPanX = clampedPanX,
            clampedPanY = clampedPanY
        )
    }
}

data class EncodeConfig(
    val fps: Int = 12,
    val quality: QualityTier = QualityTier.MEDIUM,
    val fitMode: FitMode = FitMode.CROP,
    val boostContrast: Boolean = true,
    val maxDurationMs: Int = 4000,
    val includeSilentAudio: Boolean = true,
    val width: Int = 368,
    val height: Int = 368,
    val zoom: Float = 1.0f,
    val panX: Float = 0f,
    val panY: Float = 0f
)

data class SlideFraming(
    val fitMode: FitMode = FitMode.CROP,
    val zoom: Float = 1.0f,
    val panX: Float = 0f,
    val panY: Float = 0f
) {
    fun applyTo(baseConfig: EncodeConfig): EncodeConfig =
        baseConfig.copy(fitMode = fitMode, zoom = zoom, panX = panX, panY = panY)
}

internal data class SlideshowCadence(
    val fps: Int,
    val framesPerSlide: Int,
    val effectiveSecondsPerSlide: Float
)

internal fun computeSlideshowCadence(secondsPerSlide: Float, slideCount: Int = 2): SlideshowCadence {
    val clamped = secondsPerSlide.coerceIn(0.5f, 5.0f)
    val halfSteps = (clamped * 2f).roundToInt().coerceIn(1, 10)
    // Whole seconds use 1 fps (1 frame/sec); half-second steps use 2 fps (1 frame/0.5s)
    // so every slide stores the fewest possible integer-FPS JPEG frames without duplicating at 12-24 fps.
    val fps = if ((halfSteps and 1) != 0) 2 else 1
    val minPerSlide = if (slideCount <= 1) 2 else 1
    val framesPerSlide = max(minPerSlide, (halfSteps * fps) / 2)
    return SlideshowCadence(
        fps = fps,
        framesPerSlide = framesPerSlide,
        effectiveSecondsPerSlide = framesPerSlide.toFloat() / fps.toFloat()
    )
}

internal data class VideoEncodeTimeline(
    val outputFps: Int,
    val frameCount: Int,
    val stepUs: Long,
    val encodedDurationMs: Int
)

internal fun computeVideoEncodeTimeline(
    durationMs: Long,
    requestedFps: Int,
    maxFrames: Int = 720
): VideoEncodeTimeline {
    val safeDurMs = durationMs.coerceAtLeast(250L)
    val safeReqFps = requestedFps.coerceIn(1, 60)
    val rawFrames = max(1, ((safeDurMs / 1000.0) * safeReqFps).roundToInt())
    if (rawFrames <= maxFrames) {
        val frameCount = max(1, rawFrames)
        return VideoEncodeTimeline(
            outputFps = safeReqFps,
            frameCount = frameCount,
            stepUs = (safeDurMs * 1000L) / frameCount,
            encodedDurationMs = ((frameCount * 1000L) / safeReqFps).toInt().coerceAtLeast(250)
        )
    }
    // Lower output FPS cleanly when long trims exceed 720 frames so playback speed and A/V sync stay 1:1
    val reducedFps = max(1, ((maxFrames.toLong() * 1000L) / safeDurMs).toInt()).coerceAtMost(safeReqFps)
    val cappedFrames = max(1, ((safeDurMs / 1000.0) * reducedFps).roundToInt()).coerceAtMost(maxFrames)
    return VideoEncodeTimeline(
        outputFps = reducedFps,
        frameCount = cappedFrames,
        stepUs = (safeDurMs * 1000L) / cappedFrames,
        encodedDurationMs = ((cappedFrames * 1000L) / reducedFps).toInt().coerceAtLeast(250)
    )
}

internal data class MarqueeTimeline(
    val totalTravelPx: Float,
    val totalFrames: Int,
    val actualStepPx: Float,
    val cycleDurationMs: Int
)

internal fun computeMarqueeTimeline(
    textWidth: Float,
    viewWidth: Int,
    speedPxPerFrame: Float,
    fps: Int,
    staticCentered: Boolean
): MarqueeTimeline {
    val safeFps = fps.coerceIn(1, 60)
    if (staticCentered || speedPxPerFrame <= 0.1f) {
        val frames = safeFps.coerceIn(2, 12)
        return MarqueeTimeline(
            totalTravelPx = 0f,
            totalFrames = frames,
            actualStepPx = 0f,
            cycleDurationMs = ((frames * 1000L) / safeFps).toInt().coerceAtLeast(250)
        )
    }
    val totalTravel = viewWidth + textWidth + 48f
    val step = speedPxPerFrame.coerceIn(4f, 40f)
    val frames = max(8, (totalTravel / step).roundToInt()).coerceAtMost(96)
    val actualStep = totalTravel / frames
    return MarqueeTimeline(
        totalTravelPx = totalTravel,
        totalFrames = frames,
        actualStepPx = actualStep,
        cycleDurationMs = ((frames * 1000L) / safeFps).toInt().coerceAtLeast(300)
    )
}

data class RenderedPreview(
    val frameJpegs: List<ByteArray>,
    val fps: Int,
    val quality: QualityTier,
    val aviSizeBytes: Int,
    val pcmAudioBytes: ByteArray = ByteArray(0)
) {
    val frameCount: Int get() = frameJpegs.size
    val aviSizeKb: Int get() = (aviSizeBytes + 1023) / 1024
    val flashClusterKb: Int get() = AviSizeEstimator.roundUpToFlashClusterKb(aviSizeBytes)
    val hasAudio: Boolean get() = pcmAudioBytes.any { it != 0.toByte() }
}

data class EncodedClip(
    val aviBytes: ByteArray,
    val thumbnailJpeg: ByteArray,
    val width: Int,
    val height: Int,
    val fps: Int,
    val frameCount: Int,
    val durationMs: Int
)

data class VideoPreviewData(
    val durationMs: Long,
    val thumbnails: List<Bitmap>,
    val videoWidth: Int,
    val videoHeight: Int
)

object MediaConverter {

    suspend fun loadVideoMetadataAndThumbnails(
        context: Context,
        uri: Uri,
        thumbCount: Int = 8
    ): VideoPreviewData = withContext(Dispatchers.IO) {
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(context, uri)
            val rawDurationMs = retriever.extractMetadata(
                MediaMetadataRetriever.METADATA_KEY_DURATION
            )?.toLongOrNull()?.coerceAtLeast(500L) ?: 5000L
            val rawW = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 368
            val rawH = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 368
            val rot = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
            val vw = if (rot == 90 || rot == 270) rawH else rawW
            val vh = if (rot == 90 || rot == 270) rawW else rawH

            val thumbs = ArrayList<Bitmap>(thumbCount)
            for (i in 0 until thumbCount) {
                val us = ((rawDurationMs * 1000L) * i) / thumbCount.coerceAtLeast(1)
                val raw = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O_MR1) {
                    retriever.getScaledFrameAtTime(us, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 180, 180)
                        ?: retriever.getScaledFrameAtTime(us, MediaMetadataRetriever.OPTION_CLOSEST, 180, 180)
                } else {
                    retriever.getFrameAtTime(us, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                        ?: retriever.getFrameAtTime(us, MediaMetadataRetriever.OPTION_CLOSEST)
                }
                if (raw != null) {
                    val scaled = Bitmap.createScaledBitmap(raw, 120, 120, true)
                    if (scaled !== raw) raw.recycle()
                    thumbs += scaled
                }
            }
            VideoPreviewData(durationMs = rawDurationMs, thumbnails = thumbs, videoWidth = vw, videoHeight = vh)
        } finally {
            runCatching { retriever.release() }
        }
    }

    fun isGifUri(context: Context, uri: Uri): Boolean = runCatching {
        context.contentResolver.openInputStream(uri)?.use { stream ->
            val hdr = ByteArray(6)
            stream.read(hdr) >= 6 && GifDecoder.isGif(hdr)
        } ?: false
    }.getOrDefault(false)

    private fun decodeSizedStillBitmap(context: Context, uri: Uri, maxTargetDim: Int = 736): Bitmap {
        val source = ImageDecoder.createSource(context.contentResolver, uri)
        return ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            val maxDim = max(info.size.width, info.size.height)
            if (maxDim > maxTargetDim) {
                val scale = maxTargetDim.toFloat() / maxDim.toFloat()
                decoder.setTargetSize(
                    (info.size.width * scale).roundToInt().coerceAtLeast(1),
                    (info.size.height * scale).roundToInt().coerceAtLeast(1)
                )
            }
        }
    }

    suspend fun loadStillPreview(context: Context, uri: Uri): Bitmap? = withContext(Dispatchers.IO) {
        runCatching {
            if (isGifUri(context, uri)) {
                return@runCatching context.contentResolver.openInputStream(uri)?.use { stream ->
                    GifDecoder.decodeFirstFrame(stream, maxDim = 736)
                }
            }
            decodeSizedStillBitmap(context, uri, maxTargetDim = 736)
        }.getOrNull()
    }

    suspend fun estimateVideoSize(
        context: Context,
        uri: Uri,
        config: EncodeConfig,
        startMs: Long,
        endMs: Long
    ): SizeEstimate = withContext(Dispatchers.Default) {
        val durationMs = (endMs - startMs).coerceAtLeast(250L)
        val timeline = computeVideoEncodeTimeline(durationMs, config.fps)
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(context, uri)
            val samples = listOf(0.15, 0.5, 0.85).mapNotNull { ratio ->
                val us = (startMs + (durationMs * ratio).toLong()) * 1000L
                val raw = retriever.getFrameAtTime(us, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                    ?: retriever.getFrameAtTime(us, MediaMetadataRetriever.OPTION_CLOSEST)
                raw?.let { src ->
                    val prepared = prepareBadgeFrame(src, config)
                    if (src !== prepared) src.recycle()
                    val size = compressJpeg(prepared, config.quality.jpegQuality).size
                    prepared.recycle()
                    size
                }
            }
            val avgJpeg = if (samples.isNotEmpty()) samples.average().roundToInt() else AviSizeEstimator.baselineJpegBytes(config.quality, config.boostContrast)
            AviSizeEstimator.estimate(
                durationMs = timeline.encodedDurationMs.toLong(),
                fps = timeline.outputFps,
                avgJpegBytes = avgJpeg,
                includeSilentAudio = config.includeSilentAudio,
                isSampled = samples.isNotEmpty(),
                exactFrameCount = timeline.frameCount
            )
        } catch (_: Throwable) {
            AviSizeEstimator.estimate(
                durationMs = timeline.encodedDurationMs.toLong(),
                fps = timeline.outputFps,
                avgJpegBytes = AviSizeEstimator.baselineJpegBytes(config.quality, config.boostContrast),
                includeSilentAudio = config.includeSilentAudio,
                isSampled = false,
                exactFrameCount = timeline.frameCount
            )
        } finally {
            runCatching { retriever.release() }
        }
    }

    suspend fun estimateStillOrGifSize(
        context: Context,
        uri: Uri,
        config: EncodeConfig
    ): SizeEstimate = withContext(Dispatchers.Default) {
        runCatching {
            if (isGifUri(context, uri)) {
                val maxTargetDim = (max(config.width, config.height) * config.zoom.coerceIn(1f, 3f)).roundToInt().coerceAtMost(1472)
                val gifFrames = context.contentResolver.openInputStream(uri)?.use { stream ->
                    GifDecoder.decodeStream(stream, maxDurationMs = config.maxDurationMs, maxDim = maxTargetDim)
                }.orEmpty()
                if (gifFrames.isEmpty()) error("GIF contains no frames")
                val totalGifMs = gifFrames.sumOf { it.delayMs }.coerceAtLeast(250)
                val cappedMs = min(totalGifMs, config.maxDurationMs)
                val targetCount = max(2, ((cappedMs / 1000.0) * config.fps).roundToInt()).coerceAtMost(720)
                val stepMs = 1000.0 / config.fps

                val endTimes = IntArray(gifFrames.size)
                var acc = 0
                for (i in gifFrames.indices) {
                    acc += gifFrames[i].delayMs
                    endTimes[i] = acc
                }

                // Weight estimate along the exact same output timeline slots used by convertImageOrGif
                val paddedSizeCache = HashMap<Int, Int>()
                var totalPaddedVideoBytes = 0L
                for (i in 0 until targetCount) {
                    val sampleTime = (i * stepMs).roundToInt() % totalGifMs
                    var srcIdx = endTimes.indexOfFirst { sampleTime < it }
                    if (srcIdx < 0) srcIdx = gifFrames.lastIndex
                    val paddedLen = paddedSizeCache.getOrPut(srcIdx) {
                        val prepared = prepareBadgeFrame(gifFrames[srcIdx].bitmap, config)
                        val len = compressJpeg(prepared, config.quality.jpegQuality).size
                        prepared.recycle()
                        AviSizeEstimator.paddedSize(len)
                    }
                    totalPaddedVideoBytes += paddedLen
                }
                gifFrames.forEach { it.bitmap.recycle() }
                return@withContext AviSizeEstimator.estimateFromPaddedVideoTotal(
                    totalPaddedVideoBytes = totalPaddedVideoBytes,
                    frameCount = targetCount,
                    fps = config.fps,
                    includeSilentAudio = config.includeSilentAudio,
                    isSampled = true
                )
            }
            val maxTargetDim = (max(config.width, config.height) * config.zoom.coerceIn(1f, 3f)).roundToInt().coerceAtMost(1472)
            val decoded = decodeSizedStillBitmap(context, uri, maxTargetDim = maxTargetDim)
            val prepared = prepareBadgeFrame(decoded, config)
            if (decoded !== prepared) decoded.recycle()
            val jpgSize = compressJpeg(prepared, config.quality.jpegQuality).size
            prepared.recycle()
            val repeatFrames = 2
            val staticFps = 1
            AviSizeEstimator.estimateFromPaddedVideoTotal(
                totalPaddedVideoBytes = AviSizeEstimator.paddedSize(jpgSize).toLong() * repeatFrames,
                frameCount = repeatFrames,
                fps = staticFps,
                includeSilentAudio = false,
                isSampled = true
            )
        }.getOrElse {
            AviSizeEstimator.estimate(
                durationMs = 2000L,
                fps = 1,
                avgJpegBytes = AviSizeEstimator.baselineJpegBytes(config.quality, config.boostContrast),
                includeSilentAudio = false,
                isSampled = false,
                exactFrameCount = 2
            )
        }
    }

    suspend fun estimateSlideshowSize(
        context: Context,
        uris: List<Uri>,
        secondsPerSlide: Float,
        config: EncodeConfig,
        slideFramings: List<SlideFraming> = emptyList()
    ): SizeEstimate = withContext(Dispatchers.Default) {
        val cadence = computeSlideshowCadence(secondsPerSlide, uris.size)
        var totalFrames = 0
        var totalPaddedVideoBytes = 0L
        var anySampled = false
        for (idx in uris.indices) {
            val uri = uris[idx]
            val slideConfig = slideFramings.getOrNull(idx)?.applyTo(config) ?: config
            val maxTargetDim = (max(slideConfig.width, slideConfig.height) * slideConfig.zoom.coerceIn(1f, 3f))
                .roundToInt().coerceAtMost(1472)
            val paddedSlideBytes = runCatching {
                val decoded = decodeSizedStillBitmap(context, uri, maxTargetDim = maxTargetDim)
                val prepared = prepareBadgeFrame(decoded, slideConfig)
                if (decoded !== prepared) decoded.recycle()
                val sz = compressJpeg(prepared, slideConfig.quality.jpegQuality).size
                prepared.recycle()
                anySampled = true
                AviSizeEstimator.paddedSize(sz)
            }.getOrElse {
                AviSizeEstimator.paddedSize(AviSizeEstimator.baselineJpegBytes(slideConfig.quality, slideConfig.boostContrast))
            }
            totalFrames += cadence.framesPerSlide
            totalPaddedVideoBytes += paddedSlideBytes.toLong() * cadence.framesPerSlide
        }
        AviSizeEstimator.estimateFromPaddedVideoTotal(
            totalPaddedVideoBytes = totalPaddedVideoBytes,
            frameCount = totalFrames.coerceAtLeast(1),
            fps = cadence.fps,
            includeSilentAudio = false,
            isSampled = anySampled
        )
    }

    suspend fun estimateTextSize(
        text: String,
        textSizePx: Float,
        speedPxPerFrame: Float,
        styleMode: TextStyleMode,
        staticCentered: Boolean,
        config: EncodeConfig
    ): SizeEstimate = withContext(Dispatchers.Default) {
        val cleanText = text.ifBlank { "NULLBADGE" }
        val bgColor = if (styleMode == TextStyleMode.WHITE_ON_BLACK) Color.BLACK else Color.WHITE
        val fgColor = if (styleMode == TextStyleMode.WHITE_ON_BLACK) Color.WHITE else Color.BLACK
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = fgColor
            textSize = textSizePx.coerceIn(36f, 180f)
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            letterSpacing = 0.04f
        }
        val fm = paint.fontMetrics
        val baselineOffset = -(fm.ascent + fm.descent) / 2f
        val textWidth = paint.measureText(cleanText)
        val timeline = computeMarqueeTimeline(textWidth, config.width, speedPxPerFrame, config.fps, staticCentered)

        val bmp = Bitmap.createBitmap(config.width, config.height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val sampleSizes = if (timeline.actualStepPx <= 0f) {
            canvas.drawColor(bgColor)
            canvas.drawText(cleanText, (config.width - textWidth) / 2f, (config.height / 2f) + baselineOffset, paint)
            listOf(AviSizeEstimator.paddedSize(compressJpeg(bmp, config.quality.jpegQuality).size))
        } else {
            val indices = listOf(0, timeline.totalFrames / 3, (timeline.totalFrames * 2) / 3).distinct()
            indices.map { idx ->
                canvas.drawColor(bgColor)
                val x = config.width - (idx * timeline.actualStepPx)
                val y = (config.height / 2f) + baselineOffset
                canvas.drawText(cleanText, x, y, paint)
                AviSizeEstimator.paddedSize(compressJpeg(bmp, config.quality.jpegQuality).size)
            }
        }
        bmp.recycle()

        val avgPadded = sampleSizes.average().roundToInt()
        AviSizeEstimator.estimateFromPaddedVideoTotal(
            totalPaddedVideoBytes = avgPadded.toLong() * timeline.totalFrames,
            frameCount = timeline.totalFrames,
            fps = config.fps,
            includeSilentAudio = config.includeSilentAudio,
            isSampled = true
        )
    }

    suspend fun convertVideo(
        context: Context,
        uri: Uri,
        config: EncodeConfig,
        startMs: Long = 0L,
        endMs: Long? = null,
        onProgress: (Float) -> Unit = {}
    ): EncodedClip = withContext(Dispatchers.Default) {
        val retriever = MediaMetadataRetriever()
        val jpegs = mutableListOf<ByteArray>()
        var thumbBytes = ByteArray(0)
        try {
            retriever.setDataSource(context, uri)
            val rawDurationMs = retriever.extractMetadata(
                MediaMetadataRetriever.METADATA_KEY_DURATION
            )?.toLongOrNull() ?: config.maxDurationMs.toLong()

            val effectiveStart = startMs.coerceIn(0L, max(0L, rawDurationMs - 100L))
            val defaultEnd = min(rawDurationMs, effectiveStart + config.maxDurationMs.toLong())
            val effectiveEnd = (endMs ?: defaultEnd).coerceIn(
                effectiveStart + 250L,
                rawDurationMs.coerceAtLeast(effectiveStart + 250L)
            )
            val durationMs = (effectiveEnd - effectiveStart).toInt().coerceAtLeast(250)

            val rawW = retriever.extractMetadata(
                MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH
            )?.toIntOrNull() ?: 0
            val rawH = retriever.extractMetadata(
                MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT
            )?.toIntOrNull() ?: 0
            val rawRot = retriever.extractMetadata(
                MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION
            )?.toIntOrNull() ?: 0

            val timeline = computeVideoEncodeTimeline(durationMs.toLong(), config.fps)
            val audioEndMs = min(effectiveEnd, effectiveStart + timeline.encodedDurationMs.toLong())

            val audioJob = if (config.includeSilentAudio) {
                val targetAudioSamples = ((timeline.frameCount.toDouble() / timeline.outputFps.toDouble()) *
                    Pcm16kMonoResampler.TARGET_SAMPLE_RATE.toDouble()).roundToInt()
                async(Dispatchers.Default) {
                    FastAudioExtractor.extractPcm16kMonoLe(
                        context = context,
                        uri = uri,
                        effectiveStartMs = effectiveStart,
                        effectiveEndMs = audioEndMs,
                        targetSampleCount = targetAudioSamples,
                        isActiveCheck = { coroutineContext[kotlinx.coroutines.Job]?.isActive != false }
                    )
                }
            } else null

            val fastResult = try {
                FastVideoFrameExtractor.extractFrames(
                    context = context,
                    uri = uri,
                    config = config,
                    effectiveStartMs = effectiveStart,
                    effectiveEndMs = effectiveEnd,
                    frameCount = timeline.frameCount,
                    stepUs = timeline.stepUs,
                    videoWidthHint = rawW,
                    videoHeightHint = rawH,
                    rotationHint = rawRot,
                    isActiveCheck = { coroutineContext[kotlinx.coroutines.Job]?.isActive != false },
                    onProgress = onProgress
                )
            } catch (t: Throwable) {
                if (t is kotlinx.coroutines.CancellationException) throw t
                android.util.Log.w("NullBadgeMedia", "Fast video extract failed, falling back to retriever: ${t.message}")
                null
            }

            if (fastResult != null) {
                jpegs += fastResult.jpegs
                thumbBytes = fastResult.thumbnailJpeg
            } else {
                val shortSide = min(rawW, rawH)
                val longSide = max(rawW, rawH)
                val desiredShort = (max(config.width, config.height) * config.zoom.coerceIn(1f, 3f)).roundToInt()
                val canScale = shortSide > 0 && shortSide > desiredShort && android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O_MR1
                val dstBox = if (canScale) {
                    ((longSide.toFloat() / shortSide.toFloat()) * desiredShort).roundToInt()
                } else {
                    longSide
                }

                var lastValidJpg: ByteArray? = null
                for (i in 0 until timeline.frameCount) {
                    if (coroutineContext[kotlinx.coroutines.Job]?.isActive == false) {
                        throw kotlinx.coroutines.CancellationException("Video encode cancelled")
                    }
                    val timeUs = (effectiveStart * 1000L) + (i * timeline.stepUs)
                    val raw = if (canScale) {
                        retriever.getScaledFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST, dstBox, dstBox)
                            ?: retriever.getScaledFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, dstBox, dstBox)
                    } else {
                        retriever.getFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST)
                            ?: retriever.getFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                    }
                    val jpg = if (raw != null) {
                        val prepared = prepareBadgeFrame(raw, config)
                        if (raw !== prepared) raw.recycle()
                        val encoded = compressJpeg(prepared, config.quality.jpegQuality)
                        if (thumbBytes.isEmpty()) thumbBytes = compressJpeg(prepared, 85)
                        prepared.recycle()
                        lastValidJpg = encoded
                        encoded
                    } else {
                        lastValidJpg
                    }
                    if (jpg != null) {
                        jpegs += jpg
                    }
                    onProgress((i + 1).toFloat() / timeline.frameCount.toFloat() * 0.9f)
                }
            }
            if (jpegs.isEmpty()) error("Unable to extract video frames from selected clip")
            val pcmAudio = audioJob?.await()
            val avi = AviMuxer.muxMjpegAvi(
                jpegFrames = jpegs,
                width = config.width,
                height = config.height,
                fps = timeline.outputFps,
                includeSilentAudio = config.includeSilentAudio,
                pcmAudio16kMonoLe = pcmAudio
            )
            onProgress(1f)
            EncodedClip(
                aviBytes = avi,
                thumbnailJpeg = thumbBytes,
                width = config.width,
                height = config.height,
                fps = timeline.outputFps,
                frameCount = jpegs.size,
                durationMs = (jpegs.size * 1000) / timeline.outputFps
            )
        } finally {
            runCatching { retriever.release() }
        }
    }

    suspend fun convertImageOrGif(
        context: Context,
        uri: Uri,
        config: EncodeConfig,
        onProgress: (Float) -> Unit = {}
    ): EncodedClip = withContext(Dispatchers.Default) {
        val maxTargetDim = (max(config.width, config.height) * config.zoom.coerceIn(1f, 3f))
            .roundToInt().coerceAtMost(1472)

        if (isGifUri(context, uri)) {
            val gifFrames = context.contentResolver.openInputStream(uri)?.use { stream ->
                GifDecoder.decodeStream(stream, maxDurationMs = config.maxDurationMs, maxDim = maxTargetDim)
            } ?: error("Unable to open selected GIF")
            if (gifFrames.isEmpty()) error("GIF contains no readable frames")
            val totalGifMs = gifFrames.sumOf { it.delayMs }.coerceAtLeast(250)
            val cappedMs = min(totalGifMs, config.maxDurationMs)
            val targetCount = max(2, ((cappedMs / 1000.0) * config.fps).roundToInt()).coerceAtMost(720)
            val stepMs = 1000.0 / config.fps

            // Build cumulative timeline over GIF frames
            val endTimes = IntArray(gifFrames.size)
            var acc = 0
            for (i in gifFrames.indices) {
                acc += gifFrames[i].delayMs
                endTimes[i] = acc
            }

            val jpegs = ArrayList<ByteArray>(targetCount)
            var thumb = ByteArray(0)
            val cachedEncoded = HashMap<Int, ByteArray>()

            for (i in 0 until targetCount) {
                if (coroutineContext[kotlinx.coroutines.Job]?.isActive == false) {
                    gifFrames.forEach { it.bitmap.recycle() }
                    throw kotlinx.coroutines.CancellationException("GIF encode cancelled")
                }
                val sampleTime = (i * stepMs).roundToInt() % totalGifMs
                var srcIdx = endTimes.indexOfFirst { sampleTime < it }
                if (srcIdx < 0) srcIdx = gifFrames.lastIndex
                val jpg = cachedEncoded.getOrPut(srcIdx) {
                    val prepared = prepareBadgeFrame(gifFrames[srcIdx].bitmap, config)
                    if (thumb.isEmpty()) thumb = compressJpeg(prepared, 85)
                    val encoded = compressJpeg(prepared, config.quality.jpegQuality)
                    prepared.recycle()
                    encoded
                }
                jpegs += jpg
                onProgress((i + 1).toFloat() / targetCount * 0.9f)
            }
            gifFrames.forEach { it.bitmap.recycle() }
            val avi = AviMuxer.muxMjpegAvi(
                jpegFrames = jpegs,
                width = config.width,
                height = config.height,
                fps = config.fps,
                includeSilentAudio = config.includeSilentAudio
            )
            onProgress(1f)
            return@withContext EncodedClip(
                aviBytes = avi,
                thumbnailJpeg = thumb,
                width = config.width,
                height = config.height,
                fps = config.fps,
                frameCount = jpegs.size,
                durationMs = (jpegs.size * 1000) / config.fps
            )
        }

        // Static image (JPEG / PNG / WebP / HEIC) -> minimal 2-frame 1 fps video-only loop
        val decoded = decodeSizedStillBitmap(context, uri, maxTargetDim = maxTargetDim)
        val prepared = prepareBadgeFrame(decoded, config)
        if (decoded !== prepared) decoded.recycle()
        val jpg = compressJpeg(prepared, config.quality.jpegQuality)
        val thumb = compressJpeg(prepared, 85)
        prepared.recycle()
        onProgress(0.8f)

        val staticFps = 1
        val repeatFrames = 2
        val jpegs = List(repeatFrames) { jpg }
        val avi = AviMuxer.muxMjpegAvi(
            jpegFrames = jpegs,
            width = config.width,
            height = config.height,
            fps = staticFps,
            includeSilentAudio = false
        )
        onProgress(1f)
        EncodedClip(
            aviBytes = avi,
            thumbnailJpeg = thumb,
            width = config.width,
            height = config.height,
            fps = staticFps,
            frameCount = jpegs.size,
            durationMs = (jpegs.size * 1000) / staticFps
        )
    }

    suspend fun convertSlideshow(
        context: Context,
        uris: List<Uri>,
        secondsPerSlide: Float,
        config: EncodeConfig,
        slideFramings: List<SlideFraming> = emptyList(),
        onProgress: (Float) -> Unit = {}
    ): EncodedClip = withContext(Dispatchers.Default) {
        require(uris.isNotEmpty()) { "Select at least one image" }
        val cadence = computeSlideshowCadence(secondsPerSlide, uris.size)
        val jpegs = mutableListOf<ByteArray>()
        var thumb = ByteArray(0)

        uris.forEachIndexed { idx, uri ->
            if (coroutineContext[kotlinx.coroutines.Job]?.isActive == false) {
                throw kotlinx.coroutines.CancellationException("Slideshow encode cancelled")
            }
            val slideConfig = slideFramings.getOrNull(idx)?.applyTo(config) ?: config
            val maxTargetDim = (max(slideConfig.width, slideConfig.height) * slideConfig.zoom.coerceIn(1f, 3f))
                .roundToInt().coerceAtMost(1472)
            val decoded = decodeSizedStillBitmap(context, uri, maxTargetDim = maxTargetDim)
            val prepared = prepareBadgeFrame(decoded, slideConfig)
            if (decoded !== prepared) decoded.recycle()
            if (thumb.isEmpty()) thumb = compressJpeg(prepared, 85)
            val jpg = compressJpeg(prepared, slideConfig.quality.jpegQuality)
            prepared.recycle()
            repeat(cadence.framesPerSlide) { jpegs += jpg }
            onProgress((idx + 1).toFloat() / uris.size * 0.9f)
        }

        val avi = AviMuxer.muxMjpegAvi(
            jpegFrames = jpegs,
            width = config.width,
            height = config.height,
            fps = cadence.fps,
            includeSilentAudio = false
        )
        onProgress(1f)
        EncodedClip(
            aviBytes = avi,
            thumbnailJpeg = thumb,
            width = config.width,
            height = config.height,
            fps = cadence.fps,
            frameCount = jpegs.size,
            durationMs = (jpegs.size * 1000) / cadence.fps
        )
    }

    suspend fun convertScrollingText(
        text: String,
        textSizePx: Float,
        speedPxPerFrame: Float,
        styleMode: TextStyleMode,
        staticCentered: Boolean,
        config: EncodeConfig,
        onProgress: (Float) -> Unit = {}
    ): EncodedClip = withContext(Dispatchers.Default) {
        val cleanText = text.ifBlank { "NULLBADGE" }
        val bgColor = if (styleMode == TextStyleMode.WHITE_ON_BLACK) Color.BLACK else Color.WHITE
        val fgColor = if (styleMode == TextStyleMode.WHITE_ON_BLACK) Color.WHITE else Color.BLACK

        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = fgColor
            textSize = textSizePx.coerceIn(36f, 180f)
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            letterSpacing = 0.04f
        }
        val fm = paint.fontMetrics
        val baselineOffset = -(fm.ascent + fm.descent) / 2f
        val textWidth = paint.measureText(cleanText)

        val frameBitmap = Bitmap.createBitmap(config.width, config.height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(frameBitmap)
        val jpegs = mutableListOf<ByteArray>()
        var thumb = ByteArray(0)

        val timeline = computeMarqueeTimeline(textWidth, config.width, speedPxPerFrame, config.fps, staticCentered)

        if (timeline.actualStepPx <= 0f) {
            canvas.drawColor(bgColor)
            val x = (config.width - textWidth) / 2f
            val y = (config.height / 2f) + baselineOffset
            canvas.drawText(cleanText, x, y, paint)
            val jpg = compressJpeg(frameBitmap, config.quality.jpegQuality)
            thumb = compressJpeg(frameBitmap, 85)
            repeat(timeline.totalFrames) { jpegs += jpg }
        } else {
            for (i in 0 until timeline.totalFrames) {
                canvas.drawColor(bgColor)
                val x = config.width - (i * timeline.actualStepPx)
                val y = (config.height / 2f) + baselineOffset
                canvas.drawText(cleanText, x, y, paint)
                jpegs += compressJpeg(frameBitmap, config.quality.jpegQuality)
                if (i == timeline.totalFrames / 3) {
                    thumb = compressJpeg(frameBitmap, 85)
                }
                onProgress((i + 1).toFloat() / timeline.totalFrames * 0.9f)
            }
            if (thumb.isEmpty()) {
                canvas.drawColor(bgColor)
                canvas.drawText(cleanText, (config.width - textWidth) / 2f, (config.height / 2f) + baselineOffset, paint)
                thumb = compressJpeg(frameBitmap, 85)
            }
        }
        frameBitmap.recycle()

        val avi = AviMuxer.muxMjpegAvi(
            jpegFrames = jpegs,
            width = config.width,
            height = config.height,
            fps = config.fps,
            includeSilentAudio = config.includeSilentAudio
        )
        onProgress(1f)
        EncodedClip(
            aviBytes = avi,
            thumbnailJpeg = thumb,
            width = config.width,
            height = config.height,
            fps = config.fps,
            frameCount = jpegs.size,
            durationMs = (jpegs.size * 1000) / config.fps
        )
    }

    suspend fun renderExactPreview(
        encoded: EncodedClip,
        quality: QualityTier
    ): RenderedPreview = withContext(Dispatchers.Default) {
        // Structurally walk RIFF/LIST 'movi' so exact preview retains compressed JPEG slices + PCM audio
        // instead of allocating hundreds of MiB of upfront decoded Bitmaps.
        val bytes = encoded.aviBytes
        val frameJpegs = mutableListOf<ByteArray>()
        val pcmOut = ByteArrayOutputStream()

        fun u32Le(off: Int): Long = (bytes[off].toLong() and 0xFFL) or
            ((bytes[off + 1].toLong() and 0xFFL) shl 8) or
            ((bytes[off + 2].toLong() and 0xFFL) shl 16) or
            ((bytes[off + 3].toLong() and 0xFFL) shl 24)

        fun matches4(off: Int, a: Char, b: Char, c: Char, d: Char): Boolean =
            off + 4 <= bytes.size &&
                bytes[off] == a.code.toByte() &&
                bytes[off + 1] == b.code.toByte() &&
                bytes[off + 2] == c.code.toByte() &&
                bytes[off + 3] == d.code.toByte()

        if (bytes.size >= 12 && matches4(0, 'R', 'I', 'F', 'F') && matches4(8, 'A', 'V', 'I', ' ')) {
            val riffEnd = min(bytes.size.toLong(), 8L + u32Le(4)).toInt()
            var pos = 12
            var moviStart = -1
            var moviEnd = -1
            while (pos + 8 <= riffEnd) {
                val chunkSize = u32Le(pos + 4).coerceAtLeast(0L)
                val dataStart = pos + 8
                val dataEnd = min(riffEnd.toLong(), dataStart + chunkSize).toInt()
                if (matches4(pos, 'L', 'I', 'S', 'T') && dataStart + 4 <= dataEnd && matches4(dataStart, 'm', 'o', 'v', 'i')) {
                    moviStart = dataStart + 4
                    moviEnd = dataEnd
                    break
                }
                val step = 8L + ((chunkSize + 1L) and -2L)
                if (step <= 8L || pos + step > riffEnd) break
                pos += step.toInt()
            }

            if (moviStart in 0 until moviEnd) {
                var cPos = moviStart
                while (cPos + 8 <= moviEnd) {
                    if (coroutineContext[kotlinx.coroutines.Job]?.isActive == false) {
                        throw kotlinx.coroutines.CancellationException("Preview parse cancelled")
                    }
                    val subSize = u32Le(cPos + 4).coerceAtLeast(0L)
                    val payloadStart = cPos + 8
                    val payloadEnd = min(moviEnd.toLong(), payloadStart + subSize).toInt()
                    if (matches4(cPos, '0', '0', 'd', 'c') && subSize > 16L && payloadEnd > payloadStart) {
                        frameJpegs += bytes.copyOfRange(payloadStart, payloadEnd)
                    } else if (matches4(cPos, '0', '1', 'w', 'b') && payloadEnd > payloadStart) {
                        pcmOut.write(bytes, payloadStart, payloadEnd - payloadStart)
                    }
                    val step = 8L + ((subSize + 1L) and -2L)
                    if (step <= 8L || cPos + step > moviEnd) break
                    cPos += step.toInt()
                }
            }
        }
        RenderedPreview(
            frameJpegs = frameJpegs,
            fps = encoded.fps,
            quality = quality,
            aviSizeBytes = bytes.size,
            pcmAudioBytes = pcmOut.toByteArray()
        )
    }

    fun prepareBadgeFrame(src: Bitmap, config: EncodeConfig): Bitmap {
        val dst = Bitmap.createBitmap(config.width, config.height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(dst)
        canvas.drawColor(Color.BLACK)

        val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG)
        if (config.boostContrast) {
            val cm = ColorMatrix().apply { setSaturation(1.18f) }
            val c = 1.15f
            val t = -10f
            val contrast = ColorMatrix(
                floatArrayOf(
                    c, 0f, 0f, 0f, t,
                    0f, c, 0f, 0f, t,
                    0f, 0f, c, 0f, t,
                    0f, 0f, 0f, 1f, 0f
                )
            )
            cm.postConcat(contrast)
            paint.colorFilter = ColorMatrixColorFilter(cm)
        }

        val vr = ViewportMath.computeDestRect(
            srcWidth = src.width.toFloat(),
            srcHeight = src.height.toFloat(),
            viewWidth = config.width.toFloat(),
            viewHeight = config.height.toFloat(),
            fitMode = config.fitMode,
            zoom = config.zoom,
            panX = config.panX,
            panY = config.panY
        )
        canvas.drawBitmap(
            src,
            Rect(0, 0, src.width, src.height),
            android.graphics.RectF(vr.left, vr.top, vr.right, vr.bottom),
            paint
        )
        return dst
    }

    private fun compressJpeg(bitmap: Bitmap, quality: Int): ByteArray {
        val baos = ByteArrayOutputStream(24 * 1024)
        bitmap.compress(Bitmap.CompressFormat.JPEG, quality, baos)
        return baos.toByteArray()
    }
}
