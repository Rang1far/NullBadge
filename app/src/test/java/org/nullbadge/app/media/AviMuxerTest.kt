package org.nullbadge.app.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.nullbadge.app.data.ClipIndexStore
import org.nullbadge.app.data.SavedClip
import org.nullbadge.app.ui.screens.computeTrimScrubTargetMs
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files

class AviMuxerTest {

    @Test
    fun muxerEmitsValidRiffAviHeadersAndEvenAlignedChunks() {
        val dummyOddJpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0x11, 0x22, 0xFF.toByte(), 0xD9.toByte(), 0x00) // 7 bytes odd!
        val dummyEvenJpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0x33, 0x44, 0xFF.toByte(), 0xD9.toByte())
        val avi = AviMuxer.muxMjpegAvi(
            jpegFrames = listOf(dummyOddJpeg, dummyEvenJpeg),
            width = 368,
            height = 368,
            fps = 12,
            includeSilentAudio = true
        )

        val buf = ByteBuffer.wrap(avi).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals("RIFF", String(avi, 0, 4, Charsets.US_ASCII))
        val riffSize = buf.getInt(4)
        assertEquals(avi.size - 8, riffSize)
        assertEquals("AVI ", String(avi, 8, 4, Charsets.US_ASCII))

        val aviStr = String(avi, Charsets.US_ASCII)
        assertTrue(aviStr.contains("MJPG"))
        assertTrue(aviStr.contains("00dc"))
        assertTrue(aviStr.contains("01wb"))
        assertTrue(aviStr.contains("idx1"))
        assertEquals(0, avi.size % 2)
    }

    @Test
    fun sizeEstimatorMatchesActualMuxedSizeWithinSmallMargin() {
        val fakeJpeg = ByteArray(8500) { it.toByte() }
        val frames = List(36) { fakeJpeg } // 3s @ 12 fps
        val actualAvi = AviMuxer.muxMjpegAvi(frames, width = 368, height = 368, fps = 12, includeSilentAudio = true)
        val est = AviSizeEstimator.estimate(
            durationMs = 3000L,
            fps = 12,
            avgJpegBytes = fakeJpeg.size,
            includeSilentAudio = true,
            isSampled = true
        )
        assertEquals(actualAvi.size, est.estimatedBytes)
        assertEquals(396, AviSizeEstimator.roundUpToFlashClusterKb(actualAvi.size))
    }

    @Test
    fun viewportMathClampsCropInsideBordersAndAllowsFitOffscreen() {
        // 16:9 landscape 1920x1080 on 368x368 square
        val cropAt1x = ViewportMath.computeDestRect(1920f, 1080f, 368f, 368f, FitMode.CROP, zoom = 0.5f, panX = 5f, panY = 5f)
        assertEquals(1.0f, cropAt1x.clampedZoom, 0.001f)
        // Height fills 368 exactly at 1.0x crop -> cannot pan vertically off border
        assertEquals(0f, cropAt1x.clampedPanY, 0.001f)
        assertEquals(0f, cropAt1x.top, 0.01f)
        assertEquals(368f, cropAt1x.bottom, 0.01f)
        // Horizontal still stays strictly covering left <= 0 and right >= 368
        assertTrue(cropAt1x.left <= 0.01f)
        assertTrue(cropAt1x.right >= 367.99f)

        // FIT lets you shrink below 1.0x and push off borders on black padding
        val fitMoved = ViewportMath.computeDestRect(1920f, 1080f, 368f, 368f, FitMode.FIT, zoom = 0.5f, panX = 0.9f, panY = -0.8f)
        assertEquals(0.5f, fitMoved.clampedZoom, 0.001f)
        assertEquals(0.9f, fitMoved.clampedPanX, 0.001f)
        assertEquals(-0.8f, fitMoved.clampedPanY, 0.001f)
        assertTrue(fitMoved.left > 100f)
    }

    @Test
    fun videoSampleSchedulerSkipsIntermediateFramesAndReusesHeldFrames() {
        // Target: 4 frames @ 16 fps starting at 1,000,000 us -> targets at 1.000s, 1.0625s, 1.125s, 1.1875s
        val scheduler = VideoSampleScheduler(startUs = 1_000_000L, frameCount = 4, stepUs = 62_500L)

        // Pre-trim GOP keyframe frames before 1.000s must be skipped without GPU render
        val preTrim = scheduler.onDecodedFrame(500_000L)
        assertEquals(false, preTrim.shouldRender)
        assertEquals(0, scheduler.nextSlot)

        // Frame at 1.000s renders slot 0
        val f0 = scheduler.onDecodedFrame(1_000_000L)
        assertEquals(true, f0.shouldRender)
        assertEquals(0, f0.startSlot)
        assertEquals(listOf(VideoSampleScheduler.SlotSource.CURRENT), f0.slotSources)
        assertEquals(1, scheduler.nextSlot)

        // Intermediate 30fps frame at 1.033s is skipped without GPU render
        val mid = scheduler.onDecodedFrame(1_033_333L)
        assertEquals(false, mid.shouldRender)
        assertEquals(1, scheduler.nextSlot)

        // Frame at 1.066s renders slot 1
        val f1 = scheduler.onDecodedFrame(1_066_666L)
        assertEquals(true, f1.shouldRender)
        assertEquals(1, f1.startSlot)
        assertEquals(2, scheduler.nextSlot)

        // Sparse jump to 1.200s covers both remaining slots (2 and 3): slot 2 inherits PREVIOUS, slot 3 gets CURRENT
        val fJump = scheduler.onDecodedFrame(1_200_000L)
        assertEquals(true, fJump.shouldRender)
        assertEquals(2, fJump.startSlot)
        assertEquals(
            listOf(VideoSampleScheduler.SlotSource.PREVIOUS, VideoSampleScheduler.SlotSource.CURRENT),
            fJump.slotSources
        )
        assertEquals(true, fJump.isComplete)
        assertEquals(4, scheduler.nextSlot)
    }

    @Test
    fun pcmResamplerDownmixesStereo48kHzToMono16kHzAcrossChunks() {
        val targetSamples = 16 // 1 ms @ 16 kHz
        val resampler = Pcm16kMonoResampler(
            srcSampleRate = 48000,
            channels = 2,
            maxOutputSamples = targetSamples
        )
        // 48 kHz * 0.001s = 48 frames -> split into chunks of 20 frames and 28 frames
        val allStereo = ShortArray(48 * 2) { i ->
            if ((i and 1) == 0) 1000.toShort() else 3000.toShort() // mono avg = 2000
        }
        resampler.feedInterleaved16Bit(allStereo, startFrame = 0, frameCount = 20)
        resampler.feedInterleaved16Bit(allStereo, startFrame = 20, frameCount = 28)

        val pcm = resampler.finishBytes()
        assertEquals(targetSamples * 2, pcm.size)
        val buf = ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until targetSamples) {
            assertEquals(2000.toShort(), buf.getShort(i * 2))
        }
    }

    @Test
    fun muxerEmbedsNonZeroPcmAudioIn01wbChunksAndZeroPadsTail() {
        val dummyJpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0x11, 0x22, 0xFF.toByte(), 0xD9.toByte())
        // 1 frame @ 10 fps = 1600 samples = 3200 bytes of 01wb audio
        val partialPcm = ByteArray(100) { 0x5A }
        val avi = AviMuxer.muxMjpegAvi(
            jpegFrames = listOf(dummyJpeg),
            width = 368,
            height = 368,
            fps = 10,
            includeSilentAudio = true,
            pcmAudio16kMonoLe = partialPcm
        )

        val marker = "01wb".toByteArray(Charsets.US_ASCII)
        val idx = (0 until avi.size - 8).firstOrNull { pos ->
            avi[pos] == marker[0] && avi[pos + 1] == marker[1] &&
                avi[pos + 2] == marker[2] && avi[pos + 3] == marker[3]
        } ?: error("01wb chunk missing")

        val chunkSize = ByteBuffer.wrap(avi, idx + 4, 4).order(ByteOrder.LITTLE_ENDIAN).int
        assertEquals(3200, chunkSize)
        for (b in 0 until 100) {
            assertEquals(0x5A.toByte(), avi[idx + 8 + b])
        }
        for (b in 100 until 3200) {
            assertEquals(0.toByte(), avi[idx + 8 + b])
        }
    }

    @Test
    fun trimScrubTargetFollowsActiveStartOrEndHandle() {
        assertEquals(
            2400L,
            computeTrimScrubTargetMs(
                prevStartMs = 1000L,
                prevEndMs = 8000L,
                newStartMs = 2400L,
                newEndMs = 8000L,
                durationMs = 10_000L
            )
        )
        assertEquals(
            6500L,
            computeTrimScrubTargetMs(
                prevStartMs = 1000L,
                prevEndMs = 8000L,
                newStartMs = 1000L,
                newEndMs = 6500L,
                durationMs = 10_000L
            )
        )
        // Clamps just inside durationMs so codecs show the actual last frame instead of EOS black
        assertEquals(
            9970L,
            computeTrimScrubTargetMs(
                prevStartMs = 1000L,
                prevEndMs = 8000L,
                newStartMs = 1000L,
                newEndMs = 10_000L,
                durationMs = 10_000L
            )
        )
    }

    @Test
    fun slideFramingAppliesPerSlideViewportWithoutOverwritingSharedSettings() {
        val base = EncodeConfig(
            fps = 16,
            quality = QualityTier.HIGH,
            fitMode = FitMode.CROP,
            boostContrast = false,
            includeSilentAudio = true
        )
        val slide1 = SlideFraming(FitMode.CROP, zoom = 2.2f, panX = -0.15f, panY = 0.08f).applyTo(base)
        val slide2 = SlideFraming(FitMode.FIT, zoom = 0.65f, panX = 0.4f, panY = -0.3f).applyTo(base)

        assertEquals(FitMode.CROP, slide1.fitMode)
        assertEquals(2.2f, slide1.zoom, 0.001f)
        assertEquals(-0.15f, slide1.panX, 0.001f)
        assertEquals(16, slide1.fps)
        assertEquals(QualityTier.HIGH, slide1.quality)
        assertEquals(false, slide1.boostContrast)

        assertEquals(FitMode.FIT, slide2.fitMode)
        assertEquals(0.65f, slide2.zoom, 0.001f)
        assertEquals(0.4f, slide2.panX, 0.001f)
        assertEquals(-0.3f, slide2.panY, 0.001f)
        assertEquals(16, slide2.fps)
        assertEquals(QualityTier.HIGH, slide2.quality)
    }

    @Test
    fun slideshowCadenceUsesOneOrTwoFpsWithoutAudio() {
        val halfSec = computeSlideshowCadence(0.5f, slideCount = 3)
        assertEquals(2, halfSec.fps)
        assertEquals(1, halfSec.framesPerSlide)

        val oneSec = computeSlideshowCadence(1.0f, slideCount = 3)
        assertEquals(1, oneSec.fps)
        assertEquals(1, oneSec.framesPerSlide)

        val oneHalfSec = computeSlideshowCadence(1.5f, slideCount = 3)
        assertEquals(2, oneHalfSec.fps)
        assertEquals(3, oneHalfSec.framesPerSlide)

        val twoSec = computeSlideshowCadence(2.0f, slideCount = 3)
        assertEquals(1, twoSec.fps)
        assertEquals(2, twoSec.framesPerSlide)

        val singleSlide = computeSlideshowCadence(1.0f, slideCount = 1)
        assertEquals(1, singleSlide.fps)
        assertEquals(2, singleSlide.framesPerSlide)

        // Video-only slideshow AVI contains no 01wb audio stream
        val dummyJpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0x11, 0x22, 0xFF.toByte(), 0xD9.toByte())
        val avi = AviMuxer.muxMjpegAvi(
            jpegFrames = List(3) { dummyJpeg },
            width = 368,
            height = 368,
            fps = oneSec.fps,
            includeSilentAudio = false
        )
        val aviStr = String(avi, Charsets.US_ASCII)
        assertTrue(!aviStr.contains("01wb"))
    }

    @Test
    fun staticPictureEstimateAndMuxUseMinimalTwoFramesAtOneFpsWithoutAudio() {
        val dummyJpeg = ByteArray(9000) { it.toByte() }
        val est = AviSizeEstimator.estimate(
            durationMs = 2000L,
            fps = 1,
            avgJpegBytes = dummyJpeg.size,
            includeSilentAudio = false,
            isSampled = true,
            exactFrameCount = 2
        )
        val actual = AviMuxer.muxMjpegAvi(
            jpegFrames = List(2) { dummyJpeg },
            width = 368,
            height = 368,
            fps = 1,
            includeSilentAudio = false
        )
        assertEquals(actual.size, est.estimatedBytes)
        assertEquals(2, est.frameCount)
        assertTrue(!String(actual, Charsets.US_ASCII).contains("01wb"))
    }

    @Test
    fun idx1EntriesMatchMoviOffsetsAndUnpaddedSizesForOddFramesAndAudio() {
        val oddJpeg1 = ByteArray(11) { 0x55 }
        val evenJpeg2 = ByteArray(14) { 0x66 }
        val pcm = ByteArray(640) { 0x22 }
        val avi = AviMuxer.muxMjpegAvi(
            jpegFrames = listOf(oddJpeg1, evenJpeg2),
            width = 368,
            height = 368,
            fps = 12,
            includeSilentAudio = true,
            pcmAudio16kMonoLe = pcm
        )

        val buf = ByteBuffer.wrap(avi).order(ByteOrder.LITTLE_ENDIAN)
        fun fourCc(offset: Int): String = String(avi, offset, 4, Charsets.US_ASCII)

        var pos = 12
        var moviListDataStart = -1
        var moviChunksEnd = -1
        var idx1DataStart = -1
        var idx1Size = -1
        while (pos + 8 <= avi.size) {
            val id = fourCc(pos)
            val size = buf.getInt(pos + 4)
            if (id == "LIST") {
                val listType = fourCc(pos + 8)
                if (listType == "movi") {
                    moviListDataStart = pos + 8 // 'movi' FourCC offset
                    moviChunksEnd = pos + 8 + size
                }
            } else if (id == "idx1") {
                idx1DataStart = pos + 8
                idx1Size = size
            }
            pos += 8 + size + (size and 1)
        }
        assertTrue(moviListDataStart > 0)
        assertTrue(idx1DataStart > moviChunksEnd)

        val observedMovi = mutableListOf<Triple<String, Int, Int>>()
        var m = moviListDataStart + 4
        while (m + 8 <= moviChunksEnd) {
            val id = fourCc(m)
            val size = buf.getInt(m + 4)
            val relOffset = m - moviListDataStart
            observedMovi += Triple(id, relOffset, size)
            m += 8 + size + (size and 1)
        }

        assertEquals(observedMovi.size * 16, idx1Size)
        for (i in observedMovi.indices) {
            val base = idx1DataStart + i * 16
            assertEquals(observedMovi[i].first, fourCc(base))
            assertEquals(observedMovi[i].second, buf.getInt(base + 8))
            assertEquals(observedMovi[i].third, buf.getInt(base + 12))
        }
        val videoChunks = observedMovi.filter { it.first == "00dc" }
        val audioChunks = observedMovi.filter { it.first == "01wb" }
        assertEquals(2, videoChunks.size)
        assertEquals(2, audioChunks.size)
        assertEquals(11, videoChunks[0].third)
        assertEquals(14, videoChunks[1].third)
    }

    @Test
    fun sizeEstimatorMatchesActualMuxedSizeWithOddJpegsAndReducedTimeline() {
        val oddJpeg = ByteArray(8501) { it.toByte() }
        val timeline = computeVideoEncodeTimeline(durationMs = 60_000L, requestedFps = 24, maxFrames = 720)
        assertEquals(12, timeline.outputFps)
        assertTrue(timeline.frameCount <= 720)
        assertTrue(timeline.encodedDurationMs in 59_000..61_000)

        val frames = List(36) { oddJpeg }
        val actualWithAudio = AviMuxer.muxMjpegAvi(
            jpegFrames = frames,
            width = 368,
            height = 368,
            fps = 12,
            includeSilentAudio = true
        )
        val estWithAudio = AviSizeEstimator.estimate(
            durationMs = 3000L,
            fps = 12,
            avgJpegBytes = oddJpeg.size,
            includeSilentAudio = true,
            isSampled = true
        )
        assertEquals(actualWithAudio.size, estWithAudio.estimatedBytes)

        val actualVideoOnly = AviMuxer.muxMjpegAvi(
            jpegFrames = frames,
            width = 368,
            height = 368,
            fps = 12,
            includeSilentAudio = false
        )
        val estVideoOnly = AviSizeEstimator.estimate(
            durationMs = 3000L,
            fps = 12,
            avgJpegBytes = oddJpeg.size,
            includeSilentAudio = false,
            isSampled = true
        )
        assertEquals(actualVideoOnly.size, estVideoOnly.estimatedBytes)
    }

    @Test
    fun gifLzwValidationAndMarqueeTimelineRespectBounds() {
        assertFalse(GifDecoder.validateLzwParameters(1, 368, 368))
        assertFalse(GifDecoder.validateLzwParameters(9, 368, 368))
        assertFalse(GifDecoder.validateLzwParameters(8, 0, 368))
        assertFalse(GifDecoder.validateLzwParameters(8, 4000, 4000))
        assertTrue(GifDecoder.validateLzwParameters(8, 368, 368))

        val marquee = computeMarqueeTimeline(500f, 368, 16f, 12, staticCentered = false)
        assertTrue(marquee.totalFrames in 8..96)
        assertTrue(marquee.cycleDurationMs >= 300)
    }

    @Test
    fun clipIndexStoreFallsBackToBackupAndThrowsOnDoubleCorruption() {
        val dir = Files.createTempDirectory("nullbadge-index-test").toFile()
        try {
            val avi1 = File(dir, "clip1.avi").apply { writeBytes(byteArrayOf(1, 2, 3)) }
            val avi2 = File(dir, "clip2.avi").apply { writeBytes(byteArrayOf(4, 5, 6)) }
            val clip1 = SavedClip("1", "c1", "c1.avi", "Video", avi1.absolutePath, "", 3, 12, 2, 166, 100L)
            val clip2 = SavedClip("2", "c2", "c2.avi", "Video", avi2.absolutePath, "", 3, 12, 2, 166, 200L)

            val serialize = { items: List<SavedClip> ->
                items.joinToString("\n") { "${it.id}|${it.title}|${it.remoteName}|${it.aviPath}|${it.sizeBytes}" }
            }
            val parse = { raw: String ->
                if (raw.startsWith("CORRUPT")) error("Corrupted JSON")
                if (raw.isBlank()) emptyList() else raw.lines().map { line ->
                    val p = line.split('|')
                    SavedClip(p[0], p[1], p[2], "Video", p[3], "", p[4].toInt(), 12, 2, 166, 100L)
                }
            }

            val store = ClipIndexStore(dir, serializeFn = serialize, parseFn = parse)
            store.writeUnlocked(listOf(clip1))
            store.writeUnlocked(listOf(clip2, clip1))
            assertEquals(listOf("2", "1"), store.readUnlocked().map { it.id })

            // Corrupt primary index -> must recover prior valid .bak
            File(dir, "index.json").writeText("CORRUPT_PRIMARY")
            assertEquals(listOf("1"), store.readUnlocked().map { it.id })

            // Corrupt backup too -> must fail loudly rather than return empty list
            File(dir, "index.json.bak").writeText("CORRUPT_BACKUP")
            var threw = false
            try {
                store.readUnlocked()
            } catch (_: IllegalStateException) {
                threw = true
            }
            assertTrue(threw)
        } finally {
            dir.deleteRecursively()
        }
    }
}
