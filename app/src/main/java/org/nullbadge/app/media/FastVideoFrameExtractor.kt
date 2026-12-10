package org.nullbadge.app.media

import android.content.Context
import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.math.max
import kotlin.math.min

/**
 * Result of hardware-accelerated video frame extraction + badge framing + JPEG compression.
 */
internal data class ExtractedFrames(
    val jpegs: List<ByteArray>,
    val thumbnailJpeg: ByteArray
)

/**
 * Pure-Kotlin target timestamp scheduler for single-pass sequential video decoding.
 *
 * Assigns each decoded presentation timestamp [ptsUs] to matching output slots `[0 until frameCount]`.
 * Frames strictly before the next needed target slot are skipped without GPU rendering; if a single
 * decoded frame jumps over multiple target slots (e.g. VFR or source FPS < target FPS) and a prior
 * frame was already rendered, all skipped slots except the last inherit the held previous frame.
 */
internal class VideoSampleScheduler(
    private val startUs: Long,
    private val frameCount: Int,
    private val stepUs: Long,
    private val toleranceUs: Long = 1_000L
) {
    enum class SlotSource { PREVIOUS, CURRENT }

    data class MatchDecision(
        val shouldRender: Boolean,
        val startSlot: Int = -1,
        val slotSources: List<SlotSource> = emptyList(),
        val isComplete: Boolean = false
    )

    var nextSlot: Int = 0
        private set
    var hasRenderedAny: Boolean = false
        private set

    fun targetTimeUs(slot: Int): Long = startUs + slot * stepUs

    fun onDecodedFrame(ptsUs: Long): MatchDecision {
        if (nextSlot >= frameCount) {
            return MatchDecision(shouldRender = false, isComplete = true)
        }
        if (ptsUs < targetTimeUs(nextSlot) - toleranceUs) {
            return MatchDecision(shouldRender = false, isComplete = false)
        }

        var matchCount = 0
        while (nextSlot + matchCount < frameCount &&
            ptsUs >= targetTimeUs(nextSlot + matchCount) - toleranceUs
        ) {
            matchCount++
        }

        val startSlot = nextSlot
        val sources = ArrayList<SlotSource>(matchCount)
        if (matchCount > 1 && hasRenderedAny) {
            repeat(matchCount - 1) { sources += SlotSource.PREVIOUS }
            sources += SlotSource.CURRENT
        } else {
            repeat(matchCount) { sources += SlotSource.CURRENT }
        }

        nextSlot += matchCount
        hasRenderedAny = true
        return MatchDecision(
            shouldRender = true,
            startSlot = startSlot,
            slotSources = sources,
            isComplete = nextSlot >= frameCount
        )
    }
}

/**
 * High-speed single-pass video -> 368x368 MJPEG frame extractor using MediaExtractor + hardware
 * MediaCodec -> SurfaceTexture + GLES20 EGL pbuffer + parallel libjpeg compression.
 *
 * Replaces per-frame MediaMetadataRetriever.getFrameAtTime() GOP re-decoding (~1-2 min -> ~1-2 s).
 */
internal object FastVideoFrameExtractor {

    private const val DECODE_TIMEOUT_US = 10_000L
    private const val MAX_STALL_MS = 4_000L
    private const val FRAME_WAIT_TIMEOUT_MS = 2_000L

    suspend fun extractFrames(
        context: Context,
        uri: Uri,
        config: EncodeConfig,
        effectiveStartMs: Long,
        effectiveEndMs: Long,
        frameCount: Int,
        stepUs: Long,
        videoWidthHint: Int,
        videoHeightHint: Int,
        rotationHint: Int,
        isActiveCheck: () -> Boolean,
        onProgress: (Float) -> Unit
    ): ExtractedFrames = coroutineScope {
        val workerCount = Runtime.getRuntime().availableProcessors().coerceIn(2, 4)
        val poolCapacity = workerCount * 2
        val allocatedBitmaps = ArrayList<Bitmap>(poolCapacity)
        val freeBitmaps = ArrayBlockingQueue<Bitmap>(poolCapacity)
        repeat(poolCapacity) {
            val bmp = Bitmap.createBitmap(config.width, config.height, Bitmap.Config.ARGB_8888)
            allocatedBitmaps += bmp
            freeBitmaps.offer(bmp)
        }

        val slotJobs = arrayOfNulls<Deferred<ByteArray>>(frameCount)
        val thumbFuture = CompletableDeferred<ByteArray>()
        val spawnedJobs = mutableListOf<Deferred<ByteArray>>()

        try {
            // Run MediaExtractor + MediaCodec + EGL/GLES synchronously on this thread without suspending
            // so EGLContext remains bound to the exact thread for its entire lifetime.
            extractOnCurrentThread(
                scope = this,
                context = context,
                uri = uri,
                config = config,
                effectiveStartMs = effectiveStartMs,
                effectiveEndMs = effectiveEndMs,
                frameCount = frameCount,
                stepUs = stepUs,
                videoWidthHint = videoWidthHint,
                videoHeightHint = videoHeightHint,
                rotationHint = rotationHint,
                freeBitmaps = freeBitmaps,
                slotJobs = slotJobs,
                spawnedJobs = spawnedJobs,
                thumbFuture = thumbFuture,
                isActiveCheck = isActiveCheck,
                onProgress = onProgress
            )

            val jpegs = ArrayList<ByteArray>(frameCount)
            for (i in 0 until frameCount) {
                val job = slotJobs[i] ?: error("Missing encoded frame at slot $i")
                jpegs += job.await()
            }
            val thumb = if (thumbFuture.isCompleted) thumbFuture.await() else jpegs.first()
            ExtractedFrames(jpegs = jpegs, thumbnailJpeg = thumb)
        } catch (t: Throwable) {
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                spawnedJobs.forEach { job ->
                    runCatching { job.cancelAndJoin() }
                }
            }
            throw t
        } finally {
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                spawnedJobs.forEach { job ->
                    if (!job.isCompleted) {
                        runCatching { job.cancelAndJoin() }
                    }
                }
            }
            allocatedBitmaps.forEach { bmp ->
                if (!bmp.isRecycled) bmp.recycle()
            }
        }
    }

    private fun extractOnCurrentThread(
        scope: CoroutineScope,
        context: Context,
        uri: Uri,
        config: EncodeConfig,
        effectiveStartMs: Long,
        effectiveEndMs: Long,
        frameCount: Int,
        stepUs: Long,
        videoWidthHint: Int,
        videoHeightHint: Int,
        rotationHint: Int,
        freeBitmaps: ArrayBlockingQueue<Bitmap>,
        slotJobs: Array<Deferred<ByteArray>?>,
        spawnedJobs: MutableList<Deferred<ByteArray>>,
        thumbFuture: CompletableDeferred<ByteArray>,
        isActiveCheck: () -> Boolean,
        onProgress: (Float) -> Unit
    ) {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        var surface: Surface? = null
        var surfaceTexture: SurfaceTexture? = null
        var callbackThread: HandlerThread? = null
        var renderer: BadgeGlRenderer? = null
        var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
        var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
        var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE

        try {
            extractor.setDataSource(context, uri, null)
            var trackIndex = -1
            var trackFormat: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("video/")) {
                    trackIndex = i
                    trackFormat = fmt
                    break
                }
            }
            if (trackIndex < 0 || trackFormat == null) {
                error("No video track found")
            }

            extractor.selectTrack(trackIndex)
            val mime = trackFormat.getString(MediaFormat.KEY_MIME) ?: error("Missing video MIME")
            val codedW = if (trackFormat.containsKey(MediaFormat.KEY_WIDTH)) {
                trackFormat.getInteger(MediaFormat.KEY_WIDTH)
            } else videoWidthHint
            val codedH = if (trackFormat.containsKey(MediaFormat.KEY_HEIGHT)) {
                trackFormat.getInteger(MediaFormat.KEY_HEIGHT)
            } else videoHeightHint
            val rotation = if (trackFormat.containsKey(MediaFormat.KEY_ROTATION)) {
                trackFormat.getInteger(MediaFormat.KEY_ROTATION)
            } else rotationHint

            val displayW = if (rotation == 90 || rotation == 270) codedH else codedW
            val displayH = if (rotation == 90 || rotation == 270) codedW else codedH
            if (displayW <= 0 || displayH <= 0) {
                error("Invalid video dimensions: ${displayW}x${displayH}")
            }

            val destRect = ViewportMath.computeDestRect(
                srcWidth = displayW.toFloat(),
                srcHeight = displayH.toFloat(),
                viewWidth = config.width.toFloat(),
                viewHeight = config.height.toFloat(),
                fitMode = config.fitMode,
                zoom = config.zoom,
                panX = config.panX,
                panY = config.panY
            )

            // 1. Setup headless EGL14 368x368 Pbuffer on current thread
            eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
            if (eglDisplay == EGL14.EGL_NO_DISPLAY) error("eglGetDisplay failed")
            val version = IntArray(2)
            if (!EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) {
                error("eglInitialize failed")
            }
            val configAttribs = intArrayOf(
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
                EGL14.EGL_NONE
            )
            val eglConfigs = arrayOfNulls<EGLConfig>(1)
            val numConfigs = IntArray(1)
            if (!EGL14.eglChooseConfig(eglDisplay, configAttribs, 0, eglConfigs, 0, 1, numConfigs, 0) ||
                numConfigs[0] <= 0 || eglConfigs[0] == null
            ) {
                error("eglChooseConfig failed")
            }
            val ctxAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE)
            eglContext = EGL14.eglCreateContext(eglDisplay, eglConfigs[0], EGL14.EGL_NO_CONTEXT, ctxAttribs, 0)
            if (eglContext == EGL14.EGL_NO_CONTEXT) error("eglCreateContext failed")

            val pbufferAttribs = intArrayOf(
                EGL14.EGL_WIDTH, config.width,
                EGL14.EGL_HEIGHT, config.height,
                EGL14.EGL_NONE
            )
            eglSurface = EGL14.eglCreatePbufferSurface(eglDisplay, eglConfigs[0], pbufferAttribs, 0)
            if (eglSurface == EGL14.EGL_NO_SURFACE) error("eglCreatePbufferSurface failed")
            if (!EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) {
                error("eglMakeCurrent failed")
            }

            // 2. Setup GLES20 shader + OES SurfaceTexture
            renderer = BadgeGlRenderer(config.width, config.height, destRect, config.boostContrast)
            val frameLock = Object()
            var frameAvailable = false
            callbackThread = HandlerThread("NullBadgeFrameWait").apply { start() }
            surfaceTexture = SurfaceTexture(renderer.oesTexId).apply {
                setOnFrameAvailableListener(
                    {
                        synchronized(frameLock) {
                            frameAvailable = true
                            frameLock.notifyAll()
                        }
                    },
                    Handler(callbackThread.looper)
                )
            }
            surface = Surface(surfaceTexture)

            // 3. Configure MediaCodec decoder feeding directly to Surface
            val createdCodec = MediaCodec.createDecoderByType(mime)
            codec = createdCodec
            createdCodec.configure(trackFormat, surface, null, 0)
            createdCodec.start()

            val startUs = effectiveStartMs * 1000L
            val endFeedLimitUs = effectiveEndMs * 1000L + 500_000L
            extractor.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)

            val scheduler = VideoSampleScheduler(startUs = startUs, frameCount = frameCount, stepUs = stepUs)
            val bufferInfo = MediaCodec.BufferInfo()
            val pixelBuf = ByteBuffer.allocateDirect(config.width * config.height * 4)
                .order(ByteOrder.nativeOrder())

            var inputDone = false
            var outputDone = false
            var lastRenderedJob: Deferred<ByteArray>? = null
            var lastProgressMs = System.currentTimeMillis()
            var needThumb = true

            while (!outputDone && !scheduler.hasCompleted(frameCount)) {
                if (!isActiveCheck()) throw CancellationException("Video encode cancelled")

                if (!inputDone) {
                    val inIdx = codec.dequeueInputBuffer(DECODE_TIMEOUT_US)
                    if (inIdx >= 0) {
                        val sampleTimeUs = extractor.sampleTime
                        val inBuf = codec.getInputBuffer(inIdx)
                        val sampleSize = if (inBuf != null) extractor.readSampleData(inBuf, 0) else -1
                        if (sampleSize < 0 || (sampleTimeUs >= 0 && sampleTimeUs > endFeedLimitUs)) {
                            codec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            codec.queueInputBuffer(
                                inIdx,
                                0,
                                sampleSize,
                                max(0L, sampleTimeUs),
                                extractor.sampleFlags
                            )
                            extractor.advance()
                            lastProgressMs = System.currentTimeMillis()
                        }
                    }
                }

                val outIdx = codec.dequeueOutputBuffer(bufferInfo, DECODE_TIMEOUT_US)
                when {
                    outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                        if (System.currentTimeMillis() - lastProgressMs > MAX_STALL_MS) {
                            error("Hardware decoder stalled waiting for output")
                        }
                    }
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> Unit
                    outIdx >= 0 -> {
                        lastProgressMs = System.currentTimeMillis()
                        val isEos = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                        if (isEos) outputDone = true

                        if (bufferInfo.size > 0) {
                            val decision = scheduler.onDecodedFrame(bufferInfo.presentationTimeUs)
                            if (decision.shouldRender) {
                                synchronized(frameLock) { frameAvailable = false }
                                codec.releaseOutputBuffer(outIdx, true)

                                val deadline = System.currentTimeMillis() + FRAME_WAIT_TIMEOUT_MS
                                synchronized(frameLock) {
                                    while (!frameAvailable) {
                                        val remain = deadline - System.currentTimeMillis()
                                        if (remain <= 0L) error("Timed out waiting for SurfaceTexture frame")
                                        frameLock.wait(remain)
                                    }
                                    frameAvailable = false
                                }

                                surfaceTexture.updateTexImage()
                                renderer.renderFrame(surfaceTexture, pixelBuf)
                                pixelBuf.rewind()

                                val bmp = freeBitmaps.poll(10, TimeUnit.SECONDS)
                                    ?: error("Bitmap encode pool exhausted")
                                bmp.copyPixelsFromBuffer(pixelBuf)

                                val captureThumb = needThumb
                                needThumb = false
                                val job = scope.async(Dispatchers.Default) {
                                    try {
                                        if (captureThumb && !thumbFuture.isCompleted) {
                                            val thumbJpg = compressBitmap(bmp, 85)
                                            thumbFuture.complete(thumbJpg)
                                            if (config.quality.jpegQuality == 85) {
                                                return@async thumbJpg
                                            }
                                        }
                                        compressBitmap(bmp, config.quality.jpegQuality)
                                    } finally {
                                        freeBitmaps.offer(bmp)
                                    }
                                }
                                spawnedJobs += job

                                decision.slotSources.forEachIndexed { offset, source ->
                                    slotJobs[decision.startSlot + offset] = when (source) {
                                        VideoSampleScheduler.SlotSource.PREVIOUS -> lastRenderedJob ?: job
                                        VideoSampleScheduler.SlotSource.CURRENT -> job
                                    }
                                }
                                lastRenderedJob = job
                                onProgress(
                                    min(frameCount, scheduler.nextSlot).toFloat() / frameCount.toFloat() * 0.9f
                                )
                                if (decision.isComplete) {
                                    outputDone = true
                                }
                            } else {
                                codec.releaseOutputBuffer(outIdx, false)
                            }
                        } else {
                            codec.releaseOutputBuffer(outIdx, false)
                        }
                    }
                }
            }

            if (!scheduler.hasRenderedAny || lastRenderedJob == null) {
                error("Decoder produced no frames in trimmed window")
            }
            for (slot in scheduler.nextSlot until frameCount) {
                slotJobs[slot] = lastRenderedJob
            }
            onProgress(0.9f)
        } finally {
            try {
                codec?.stop()
            } catch (_: Throwable) {
            }
            try {
                codec?.release()
            } catch (_: Throwable) {
            }
            try {
                extractor.release()
            } catch (_: Throwable) {
            }
            try {
                surface?.release()
            } catch (_: Throwable) {
            }
            try {
                surfaceTexture?.release()
            } catch (_: Throwable) {
            }
            try {
                callbackThread?.quitSafely()
            } catch (_: Throwable) {
            }
            try {
                renderer?.release()
            } catch (_: Throwable) {
            }
            if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
                EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                if (eglSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(eglDisplay, eglSurface)
                if (eglContext != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(eglDisplay, eglContext)
                EGL14.eglReleaseThread()
                EGL14.eglTerminate(eglDisplay)
            }
        }
    }

    private fun VideoSampleScheduler.hasCompleted(frameCount: Int): Boolean = nextSlot >= frameCount

    private fun compressBitmap(bitmap: Bitmap, quality: Int): ByteArray {
        val baos = ByteArrayOutputStream(24 * 1024)
        bitmap.compress(Bitmap.CompressFormat.JPEG, quality, baos)
        return baos.toByteArray()
    }

    private class BadgeGlRenderer(
        private val width: Int,
        private val height: Int,
        destRect: ViewportRect,
        boostContrast: Boolean
    ) {
        val oesTexId: Int
        private val programId: Int
        private val aPosLoc: Int
        private val aTexLoc: Int
        private val uStMatrixLoc: Int
        private val stMatrix = FloatArray(16)
        private val vertexBuffer: FloatBuffer

        init {
            val ndcLeft = (destRect.left / width.toFloat()) * 2f - 1f
            val ndcRight = (destRect.right / width.toFloat()) * 2f - 1f
            // Map Android top (y=0) -> GL -1 (glReadPixels row 0) so Bitmap.copyPixelsFromBuffer needs no CPU flip
            val ndcTop = (destRect.top / height.toFloat()) * 2f - 1f
            val ndcBottom = (destRect.bottom / height.toFloat()) * 2f - 1f

            val vertices = floatArrayOf(
                ndcLeft, ndcTop, 0f, 1f,
                ndcRight, ndcTop, 1f, 1f,
                ndcLeft, ndcBottom, 0f, 0f,
                ndcRight, ndcBottom, 1f, 0f
            )
            vertexBuffer = ByteBuffer.allocateDirect(vertices.size * 4)
                .order(ByteOrder.nativeOrder())
                .asFloatBuffer()
                .apply {
                    put(vertices)
                    position(0)
                }

            val fragShader = if (boostContrast) FRAGMENT_SHADER_CONTRAST else FRAGMENT_SHADER_PLAIN
            programId = createProgram(VERTEX_SHADER, fragShader)
            aPosLoc = GLES20.glGetAttribLocation(programId, "aPosition")
            aTexLoc = GLES20.glGetAttribLocation(programId, "aTexCoord")
            uStMatrixLoc = GLES20.glGetUniformLocation(programId, "uSTMatrix")

            val textures = IntArray(1)
            GLES20.glGenTextures(1, textures, 0)
            oesTexId = textures[0]
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexId)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        }

        fun renderFrame(surfaceTexture: SurfaceTexture, pixelOut: ByteBuffer) {
            surfaceTexture.getTransformMatrix(stMatrix)
            GLES20.glViewport(0, 0, width, height)
            GLES20.glDisable(GLES20.GL_BLEND)
            GLES20.glDisable(GLES20.GL_DEPTH_TEST)
            GLES20.glDisable(GLES20.GL_CULL_FACE)
            GLES20.glClearColor(0f, 0f, 0f, 1f)
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)

            GLES20.glUseProgram(programId)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexId)
            GLES20.glUniformMatrix4fv(uStMatrixLoc, 1, false, stMatrix, 0)

            vertexBuffer.position(0)
            GLES20.glVertexAttribPointer(aPosLoc, 2, GLES20.GL_FLOAT, false, 16, vertexBuffer)
            GLES20.glEnableVertexAttribArray(aPosLoc)

            vertexBuffer.position(2)
            GLES20.glVertexAttribPointer(aTexLoc, 2, GLES20.GL_FLOAT, false, 16, vertexBuffer)
            GLES20.glEnableVertexAttribArray(aTexLoc)

            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

            pixelOut.rewind()
            GLES20.glReadPixels(0, 0, width, height, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, pixelOut)
        }

        fun release() {
            GLES20.glDeleteTextures(1, intArrayOf(oesTexId), 0)
            GLES20.glDeleteProgram(programId)
        }

        private fun createProgram(vertexSrc: String, fragmentSrc: String): Int {
            val vs = compileShader(GLES20.GL_VERTEX_SHADER, vertexSrc)
            val fs = compileShader(GLES20.GL_FRAGMENT_SHADER, fragmentSrc)
            val program = GLES20.glCreateProgram()
            GLES20.glAttachShader(program, vs)
            GLES20.glAttachShader(program, fs)
            GLES20.glLinkProgram(program)
            val linked = IntArray(1)
            GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, linked, 0)
            GLES20.glDeleteShader(vs)
            GLES20.glDeleteShader(fs)
            if (linked[0] == 0) {
                val log = GLES20.glGetProgramInfoLog(program)
                GLES20.glDeleteProgram(program)
                error("GL program link failed: $log")
            }
            return program
        }

        private fun compileShader(type: Int, src: String): Int {
            val shader = GLES20.glCreateShader(type)
            GLES20.glShaderSource(shader, src)
            GLES20.glCompileShader(shader)
            val compiled = IntArray(1)
            GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, compiled, 0)
            if (compiled[0] == 0) {
                val log = GLES20.glGetShaderInfoLog(shader)
                GLES20.glDeleteShader(shader)
                error("GL shader compile failed: $log")
            }
            return shader
        }

        companion object {
            private const val VERTEX_SHADER = """
                attribute vec2 aPosition;
                attribute vec2 aTexCoord;
                uniform mat4 uSTMatrix;
                varying vec2 vTexCoord;
                void main() {
                    gl_Position = vec4(aPosition, 0.0, 1.0);
                    vTexCoord = (uSTMatrix * vec4(aTexCoord, 0.0, 1.0)).xy;
                }
            """

            private const val FRAGMENT_SHADER_PLAIN = """
                #extension GL_OES_EGL_image_external : require
                precision mediump float;
                varying vec2 vTexCoord;
                uniform samplerExternalOES sTexture;
                void main() {
                    vec4 c = texture2D(sTexture, vTexCoord);
                    gl_FragColor = vec4(c.rgb, 1.0);
                }
            """

            private const val FRAGMENT_SHADER_CONTRAST = """
                #extension GL_OES_EGL_image_external : require
                precision mediump float;
                varying vec2 vTexCoord;
                uniform samplerExternalOES sTexture;
                void main() {
                    vec3 rgb = texture2D(sTexture, vTexCoord).rgb;
                    float luma = dot(rgb, vec3(0.213, 0.715, 0.072));
                    rgb = mix(vec3(luma), rgb, 1.18);
                    rgb = clamp(rgb * 1.15 - vec3(10.0 / 255.0), 0.0, 1.0);
                    gl_FragColor = vec4(rgb, 1.0);
                }
            """
        }
    }
}
