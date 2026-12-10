package org.nullbadge.app.ui.screens

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.util.Range
import android.util.Size
import android.view.Surface
import android.view.TextureView
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.VectorConverter
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.ResultPoint
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import com.google.zxing.qrcode.detector.Detector
import kotlinx.coroutines.delay
import org.nullbadge.app.ui.theme.NullPalette
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

private data class TrackedQuad(
    val corners: List<Offset>, // [TL, TR, BR, BL]
    val locked: Boolean,
    val timestampMs: Long
)

@Composable
fun QrScannerDialog(
    onQrDecoded: (String) -> Unit,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val mainHandler = remember { Handler(context.mainLooper) }
    val done = remember { AtomicBoolean(false) }

    var viewSize by remember { mutableStateOf(IntSize.Zero) }
    var trackedQuad by remember { mutableStateOf<TrackedQuad?>(null) }
    var lockedPayload by remember { mutableStateOf<String?>(null) }

    // Drop stale tracked quad back to idle reticle after 320ms without sight
    LaunchedEffect(trackedQuad) {
        val current = trackedQuad ?: return@LaunchedEffect
        if (!current.locked) {
            delay(320)
            if (trackedQuad?.timestampMs == current.timestampMs) {
                trackedQuad = null
            }
        }
    }

    // Brief visual lock snap (~180ms) before returning decoded MAC so user sees reticle lock onto the QR
    LaunchedEffect(lockedPayload) {
        val payload = lockedPayload ?: return@LaunchedEffect
        delay(180)
        onQrDecoded(payload)
    }

    // Smoothly spring-animate 4 corners in screen pixel coordinates
    val animTL = remember { Animatable(Offset.Zero, Offset.VectorConverter) }
    val animTR = remember { Animatable(Offset.Zero, Offset.VectorConverter) }
    val animBR = remember { Animatable(Offset.Zero, Offset.VectorConverter) }
    val animBL = remember { Animatable(Offset.Zero, Offset.VectorConverter) }

    val idleQuad = remember(viewSize) {
        if (viewSize.width <= 0 || viewSize.height <= 0) {
            listOf(Offset.Zero, Offset.Zero, Offset.Zero, Offset.Zero)
        } else {
            val box = min(viewSize.width, viewSize.height) * 0.64f
            val left = (viewSize.width - box) / 2f
            val top = (viewSize.height - box) / 2f
            listOf(
                Offset(left, top),
                Offset(left + box, top),
                Offset(left + box, top + box),
                Offset(left, top + box)
            )
        }
    }

    val targetQuad = trackedQuad?.corners ?: idleQuad

    LaunchedEffect(targetQuad) {
        if (viewSize.width <= 0) return@LaunchedEffect
        val spec = spring<Offset>(dampingRatio = 0.78f, stiffness = Spring.StiffnessMediumLow)
        if (animTL.value == Offset.Zero && targetQuad[0] != Offset.Zero) {
            animTL.snapTo(targetQuad[0])
            animTR.snapTo(targetQuad[1])
            animBR.snapTo(targetQuad[2])
            animBL.snapTo(targetQuad[3])
        } else {
            animTL.animateTo(targetQuad[0], spec)
        }
    }
    LaunchedEffect(targetQuad) {
        if (viewSize.width > 0 && animTR.value != Offset.Zero) {
            animTR.animateTo(targetQuad[1], spring(dampingRatio = 0.78f, stiffness = Spring.StiffnessMediumLow))
        }
    }
    LaunchedEffect(targetQuad) {
        if (viewSize.width > 0 && animBR.value != Offset.Zero) {
            animBR.animateTo(targetQuad[2], spring(dampingRatio = 0.78f, stiffness = Spring.StiffnessMediumLow))
        }
    }
    LaunchedEffect(targetQuad) {
        if (viewSize.width > 0 && animBL.value != Offset.Zero) {
            animBL.animateTo(targetQuad[3], spring(dampingRatio = 0.78f, stiffness = Spring.StiffnessMediumLow))
        }
    }

    val isLocked = trackedQuad?.locked == true
    val strokeColor by animateColorAsState(
        targetValue = if (trackedQuad != null) NullPalette.PureWhite else Color.White.copy(alpha = 0.85f),
        label = "reticleColor"
    )

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black)
                .onSizeChanged { viewSize = it }
        ) {
            Camera2QrPreview(
                viewSizeProvider = { viewSize },
                onCornersTracked = { pts, locked ->
                    mainHandler.post {
                        if (!done.get() || locked) {
                            trackedQuad = TrackedQuad(
                                corners = pts.map { Offset(it.x, it.y) },
                                locked = locked,
                                timestampMs = System.currentTimeMillis()
                            )
                        }
                    }
                },
                onRawDecoded = { raw, pts ->
                    if (done.compareAndSet(false, true)) {
                        mainHandler.post {
                            if (pts != null) {
                                trackedQuad = TrackedQuad(
                                    corners = pts.map { Offset(it.x, it.y) },
                                    locked = true,
                                    timestampMs = System.currentTimeMillis()
                                )
                            }
                            lockedPayload = raw
                        }
                    }
                }
            )

            // Dynamic perspective-following quad overlay
            Canvas(modifier = Modifier.fillMaxSize()) {
                val tl = animTL.value
                val tr = animTR.value
                val br = animBR.value
                val bl = animBL.value
                if (tl == Offset.Zero && br == Offset.Zero) return@Canvas

                // Soft vignette frame around edges leaving generous 84% scan zone clearly visible
                drawRect(color = Color.Black.copy(alpha = 0.24f))

                val quadPath = Path().apply {
                    moveTo(tl.x, tl.y)
                    lineTo(tr.x, tr.y)
                    lineTo(br.x, br.y)
                    lineTo(bl.x, bl.y)
                    close()
                }
                drawPath(
                    path = quadPath,
                    color = if (isLocked) Color.White.copy(alpha = 0.16f) else Color.White.copy(alpha = 0.05f)
                )
                drawPath(
                    path = quadPath,
                    color = strokeColor.copy(alpha = if (trackedQuad != null) 0.9f else 0.45f),
                    style = Stroke(
                        width = if (isLocked) 3.5.dp.toPx() else 2.dp.toPx(),
                        join = StrokeJoin.Round,
                        cap = StrokeCap.Round
                    )
                )

                // Bold L-shaped corner brackets along quad edges
                fun drawCornerBracket(corner: Offset, nextA: Offset, nextB: Offset) {
                    val dirA = nextA - corner
                    val lenA = dirA.getDistance().coerceAtLeast(1f)
                    val dirB = nextB - corner
                    val lenB = dirB.getDistance().coerceAtLeast(1f)
                    val arm = min(28.dp.toPx(), min(lenA, lenB) * 0.28f)
                    val pA = corner + dirA * (arm / lenA)
                    val pB = corner + dirB * (arm / lenB)
                    val bracketPath = Path().apply {
                        moveTo(pA.x, pA.y)
                        lineTo(corner.x, corner.y)
                        lineTo(pB.x, pB.y)
                    }
                    drawPath(
                        path = bracketPath,
                        color = NullPalette.PureWhite,
                        style = Stroke(width = 4.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
                    )
                }

                drawCornerBracket(tl, tr, bl)
                drawCornerBracket(tr, tl, br)
                drawCornerBracket(br, tr, bl)
                drawCornerBracket(bl, tl, br)
            }

            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .statusBarsPadding()
                    .padding(20.dp),
                verticalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "SCAN BADGE QR",
                            style = MaterialTheme.typography.titleLarge,
                            color = NullPalette.PureWhite
                        )
                        Text(
                            text = "Point anywhere near the QR on the badge display",
                            style = MaterialTheme.typography.bodyMedium,
                            color = NullPalette.MutedWhite
                        )
                    }
                    Surface(
                        shape = CircleShape,
                        color = NullPalette.Surface2.copy(alpha = 0.85f),
                        onClick = onDismiss
                    ) {
                        Icon(
                            Icons.Rounded.Close,
                            contentDescription = "Close camera",
                            tint = NullPalette.PureWhite,
                            modifier = Modifier.padding(10.dp)
                        )
                    }
                }

                Surface(
                    shape = CircleShape,
                    color = NullPalette.Surface2.copy(alpha = 0.88f),
                    modifier = Modifier.align(Alignment.CenterHorizontally)
                ) {
                    Text(
                        text = when {
                            isLocked -> "QR Locked — Connecting..."
                            trackedQuad != null -> "Tracking QR..."
                            else -> "Scanning wide area"
                        },
                        style = MaterialTheme.typography.labelMedium,
                        color = NullPalette.PureWhite,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp)
                    )
                }
            }
        }
    }
}

@SuppressLint("MissingPermission")
@Composable
private fun Camera2QrPreview(
    viewSizeProvider: () -> IntSize,
    onCornersTracked: (List<NormPoint>, Boolean) -> Unit,
    onRawDecoded: (String, List<NormPoint>?) -> Unit
) {
    val cameraHolder = remember {
        object {
            val lock = Any()
            var sessionId: Long = 0L
            var camera: CameraDevice? = null
            var session: CameraCaptureSession? = null
            var reader: ImageReader? = null
            var previewSurface: Surface? = null
            var cameraThread: HandlerThread? = null
            val decodeExecutor = Executors.newSingleThreadExecutor()
            val isDecoding = AtomicBoolean(false)
            val isDisposed = AtomicBoolean(false)
            var yBuffer: ByteArray = ByteArray(0)

            fun closeResourcesLocked() {
                sessionId++
                runCatching { session?.close() }
                session = null
                runCatching { camera?.close() }
                camera = null
                runCatching { reader?.close() }
                reader = null
                runCatching { previewSurface?.release() }
                previewSurface = null
                runCatching { cameraThread?.quitSafely() }
                cameraThread = null
            }
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            synchronized(cameraHolder.lock) {
                cameraHolder.isDisposed.set(true)
                cameraHolder.closeResourcesLocked()
            }
            runCatching { cameraHolder.decodeExecutor.shutdownNow() }
        }
    }

    val qrReader = remember { QRCodeReader() }
    val decodeHints = remember {
        mapOf(
            DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE),
            DecodeHintType.TRY_HARDER to false
        )
    }

    AndroidView(
        modifier = Modifier.fillMaxSize(),
        factory = { ctx ->
            val textureView = TextureView(ctx)

            fun configureCenterCropTransform(tv: TextureView, viewW: Int, viewH: Int, bufferSize: Size) {
                if (viewW <= 0 || viewH <= 0) return
                val isPortrait = viewH > viewW
                val bufW = if (isPortrait) min(bufferSize.width, bufferSize.height).toFloat() else max(bufferSize.width, bufferSize.height).toFloat()
                val bufH = if (isPortrait) max(bufferSize.width, bufferSize.height).toFloat() else min(bufferSize.width, bufferSize.height).toFloat()
                val viewRect = RectF(0f, 0f, viewW.toFloat(), viewH.toFloat())
                val scale = max(viewW / bufW, viewH / bufH)
                val matrix = Matrix().apply {
                    setScale(
                        (bufW * scale) / viewW.toFloat(),
                        (bufH * scale) / viewH.toFloat(),
                        viewRect.centerX(),
                        viewRect.centerY()
                    )
                }
                tv.setTransform(matrix)
            }

            textureView.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                private var previewSize = Size(1280, 720)
                private var sensorOrientation = 90

                override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) {
                    val mySessionId: Long
                    val cameraHandler: Handler
                    val previewSurface: Surface
                    val reader: ImageReader
                    val mgr = ctx.getSystemService(Context.CAMERA_SERVICE) as CameraManager
                    val camId = mgr.cameraIdList.firstOrNull { id ->
                        mgr.getCameraCharacteristics(id)
                            .get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
                    } ?: mgr.cameraIdList.firstOrNull() ?: return

                    val chars = mgr.getCameraCharacteristics(camId)
                    sensorOrientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
                    val fpsRanges = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
                    val bestFpsRange: Range<Int>? = fpsRanges
                        ?.filter { it.upper >= 30 }
                        ?.maxWithOrNull(compareBy<Range<Int>> { it.lower }.thenBy { it.upper })

                    val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                    val previewSizes = map?.getOutputSizes(SurfaceTexture::class.java)?.toList().orEmpty()
                    val yuvSizes = map?.getOutputSizes(ImageFormat.YUV_420_888)?.toList().orEmpty()

                    val targetRatio = max(w, h).toFloat() / max(1, min(w, h)).toFloat()
                    previewSize = previewSizes
                        .filter { it.width in 720..1920 && it.height in 480..1440 }
                        .minByOrNull { s ->
                            val r = max(s.width, s.height).toFloat() / min(s.width, s.height).toFloat()
                            abs(r - targetRatio) + abs(s.width - 1280) / 5000f
                        } ?: Size(1280, 720)

                    // Match YUV analysis aspect ratio closely to preview so quad coordinates stay 1:1 aligned,
                    // while keeping width compact (~640-960px) for fast decoding.
                    val previewRatio = max(previewSize.width, previewSize.height).toFloat() /
                        min(previewSize.width, previewSize.height).toFloat()
                    val analysisSize = yuvSizes
                        .filter { it.width in 640..1280 }
                        .minByOrNull { s ->
                            val r = max(s.width, s.height).toFloat() / min(s.width, s.height).toFloat()
                            abs(r - previewRatio) * 10f + abs(s.width - 800) / 2000f
                        } ?: previewSize

                    st.setDefaultBufferSize(previewSize.width, previewSize.height)
                    configureCenterCropTransform(textureView, w, h, previewSize)

                    synchronized(cameraHolder.lock) {
                        if (cameraHolder.isDisposed.get()) return
                        cameraHolder.closeResourcesLocked()
                        mySessionId = ++cameraHolder.sessionId
                        val thread = HandlerThread("NullBadgeCamera").apply { start() }
                        cameraHolder.cameraThread = thread
                        cameraHandler = Handler(thread.looper)
                        previewSurface = Surface(st)
                        cameraHolder.previewSurface = previewSurface

                        // maxImages=4 + immediate close keeps Camera2 preview pipeline running at full FPS
                        reader = ImageReader.newInstance(
                            analysisSize.width,
                            analysisSize.height,
                            ImageFormat.YUV_420_888,
                            4
                        ).apply {
                            setOnImageAvailableListener({ ir ->
                                val img = runCatching { ir.acquireLatestImage() }.getOrNull() ?: return@setOnImageAvailableListener
                                try {
                                    if (cameraHolder.isDisposed.get() ||
                                        cameraHolder.sessionId != mySessionId ||
                                        !cameraHolder.isDecoding.compareAndSet(false, true)
                                    ) {
                                        return@setOnImageAvailableListener
                                    }
                                    val plane = img.planes[0]
                                    val buf = plane.buffer
                                    val stride = plane.rowStride
                                    val imgW = img.width
                                    val imgH = img.height
                                    val needed = buf.remaining()
                                    if (cameraHolder.yBuffer.size < needed) {
                                        cameraHolder.yBuffer = ByteArray(needed)
                                    }
                                    buf.get(cameraHolder.yBuffer, 0, needed)
                                    val frameCopy = cameraHolder.yBuffer.copyOf(needed)

                                    try {
                                        cameraHolder.decodeExecutor.execute {
                                            try {
                                                if (!cameraHolder.isDisposed.get()) {
                                                    decodeAndTrack(
                                                        yuv = frameCopy,
                                                        stride = stride,
                                                        imgW = imgW,
                                                        imgH = imgH,
                                                        sensorOrientation = sensorOrientation,
                                                        viewSizeProvider = viewSizeProvider,
                                                        qrReader = qrReader,
                                                        decodeHints = decodeHints,
                                                        onCornersTracked = onCornersTracked,
                                                        onRawDecoded = onRawDecoded
                                                    )
                                                }
                                            } finally {
                                                cameraHolder.isDecoding.set(false)
                                            }
                                        }
                                    } catch (_: Throwable) {
                                        cameraHolder.isDecoding.set(false)
                                    }
                                } finally {
                                    runCatching { img.close() }
                                }
                            }, cameraHandler)
                        }
                        cameraHolder.reader = reader
                    }

                    runCatching {
                        mgr.openCamera(camId, object : CameraDevice.StateCallback() {
                            override fun onOpened(cam: CameraDevice) {
                                synchronized(cameraHolder.lock) {
                                    if (cameraHolder.isDisposed.get() || cameraHolder.sessionId != mySessionId) {
                                        runCatching { cam.close() }
                                        return
                                    }
                                    cameraHolder.camera = cam
                                }
                                val targets = listOf(previewSurface, reader.surface)
                                runCatching {
                                    @Suppress("DEPRECATION")
                                    cam.createCaptureSession(
                                        targets,
                                        object : CameraCaptureSession.StateCallback() {
                                            override fun onConfigured(session: CameraCaptureSession) {
                                                synchronized(cameraHolder.lock) {
                                                    if (cameraHolder.isDisposed.get() || cameraHolder.sessionId != mySessionId) {
                                                        runCatching { session.close() }
                                                        return
                                                    }
                                                    cameraHolder.session = session
                                                }
                                                runCatching {
                                                    val req = cam.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                                                        addTarget(previewSurface)
                                                        addTarget(reader.surface)
                                                        set(
                                                            CaptureRequest.CONTROL_AF_MODE,
                                                            CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE
                                                        )
                                                        if (bestFpsRange != null) {
                                                            set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, bestFpsRange)
                                                        }
                                                    }
                                                    session.setRepeatingRequest(req.build(), null, cameraHandler)
                                                }
                                            }

                                            override fun onConfigureFailed(session: CameraCaptureSession) {
                                                runCatching { session.close() }
                                            }
                                        },
                                        cameraHandler
                                    )
                                }
                            }

                            override fun onDisconnected(cam: CameraDevice) { runCatching { cam.close() } }
                            override fun onError(cam: CameraDevice, error: Int) { runCatching { cam.close() } }
                        }, cameraHandler)
                    }
                }

                override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) {
                    configureCenterCropTransform(textureView, w, h, previewSize)
                }

                override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                    synchronized(cameraHolder.lock) {
                        cameraHolder.closeResourcesLocked()
                    }
                    return true
                }

                override fun onSurfaceTextureUpdated(st: SurfaceTexture) = Unit
            }
            textureView
        }
    )
}

private fun decodeAndTrack(
    yuv: ByteArray,
    stride: Int,
    imgW: Int,
    imgH: Int,
    sensorOrientation: Int,
    viewSizeProvider: () -> IntSize,
    qrReader: QRCodeReader,
    decodeHints: Map<DecodeHintType, Any>,
    onCornersTracked: (List<NormPoint>, Boolean) -> Unit,
    onRawDecoded: (String, List<NormPoint>?) -> Unit
) {
    // Generous ~88% scan window (wider than center reticle while avoiding noisy outer edges)
    val cropLeft = (imgW * 0.06f).toInt()
    val cropTop = (imgH * 0.06f).toInt()
    val cropW = (imgW - cropLeft * 2).coerceAtMost(stride - cropLeft).coerceAtLeast(1)
    val cropH = (imgH - cropTop * 2).coerceAtLeast(1)

    val src = PlanarYUVLuminanceSource(
        yuv,
        stride,
        imgH,
        cropLeft,
        cropTop,
        cropW,
        cropH,
        false
    )
    val bitmap = BinaryBitmap(HybridBinarizer(src))

    fun toScreenQuad(points: Array<ResultPoint>?): List<NormPoint>? {
        if (points == null || points.size < 3) return null
        val vs = viewSizeProvider()
        if (vs.width <= 0 || vs.height <= 0) return null
        return QrTrackerMath.mapFinderPointsToScreenQuad(
            bottomLeft = points[0].x to points[0].y,
            topLeft = points[1].x to points[1].y,
            topRight = points[2].x to points[2].y,
            cropOffsetX = cropLeft,
            cropOffsetY = cropTop,
            imgWidth = imgW,
            imgHeight = imgH,
            sensorRotationDeg = sensorOrientation,
            viewWidth = vs.width.toFloat(),
            viewHeight = vs.height.toFloat()
        )
    }

    val decoded = runCatching { qrReader.decode(bitmap, decodeHints) }.getOrNull()
    qrReader.reset()
    if (decoded != null && decoded.text.isNotBlank()) {
        val quad = toScreenQuad(decoded.resultPoints)
        onRawDecoded(decoded.text, quad)
        return
    }

    // Track 3 finder patterns even if full data payload wasn't decoded cleanly yet (motion/angle)
    val detected = runCatching { Detector(bitmap.blackMatrix).detect(decodeHints) }.getOrNull()
    val quad = toScreenQuad(detected?.points)
    if (quad != null) {
        onCornersTracked(quad, false)
    }
}
