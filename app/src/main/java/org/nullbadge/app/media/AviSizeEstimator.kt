package org.nullbadge.app.media

import kotlin.math.max
import kotlin.math.roundToInt

data class SizeEstimate(
    val estimatedBytes: Int,
    val estimatedKb: Int,
    val estimatedFlashClusterKb: Int,
    val frameCount: Int,
    val isSampled: Boolean
)

object AviSizeEstimator {
    private const val HEADER_WITH_AUDIO_BYTES = 334
    private const val HEADER_VIDEO_ONLY_BYTES = 232
    private const val OVERHEAD_PER_FRAME_WITH_AUDIO = 48
    private const val OVERHEAD_PER_FRAME_VIDEO_ONLY = 24
    private const val AUDIO_SAMPLE_RATE = 16_000
    private const val AUDIO_BYTES_PER_SAMPLE = 2

    fun paddedSize(size: Int): Int = if ((size and 1) != 0) size + 1 else size

    fun roundUpToFlashClusterKb(sizeBytes: Int): Int {
        val clusters = (sizeBytes.coerceAtLeast(1) + 4095) / 4096
        return clusters * 4
    }

    fun exactAudioBytes(frameCount: Int, fps: Int, includeSilentAudio: Boolean): Int {
        if (!includeSilentAudio || frameCount <= 0 || fps <= 0) return 0
        var accSamples = 0.0
        val exactPerFrame = AUDIO_SAMPLE_RATE.toDouble() / fps.toDouble()
        var totalSamples = 0
        for (i in 0 until frameCount) {
            accSamples += exactPerFrame
            val count = accSamples.roundToInt()
            accSamples -= count
            totalSamples += count
        }
        return totalSamples * AUDIO_BYTES_PER_SAMPLE
    }

    fun estimateFromPaddedVideoTotal(
        totalPaddedVideoBytes: Long,
        frameCount: Int,
        fps: Int,
        includeSilentAudio: Boolean,
        isSampled: Boolean = true
    ): SizeEstimate {
        val safeFrames = frameCount.coerceAtLeast(1)
        val safeFps = fps.coerceIn(1, 60)
        val header = if (includeSilentAudio) HEADER_WITH_AUDIO_BYTES else HEADER_VIDEO_ONLY_BYTES
        val perFrame = if (includeSilentAudio) OVERHEAD_PER_FRAME_WITH_AUDIO else OVERHEAD_PER_FRAME_VIDEO_ONLY
        val audioBytes = exactAudioBytes(safeFrames, safeFps, includeSilentAudio)
        val total = (header + totalPaddedVideoBytes + safeFrames.toLong() * perFrame + audioBytes)
            .coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        return SizeEstimate(
            estimatedBytes = total,
            estimatedKb = (total + 1023) / 1024,
            estimatedFlashClusterKb = roundUpToFlashClusterKb(total),
            frameCount = safeFrames,
            isSampled = isSampled
        )
    }

    fun estimate(
        durationMs: Long,
        fps: Int,
        avgJpegBytes: Int,
        includeSilentAudio: Boolean,
        isSampled: Boolean = true,
        exactFrameCount: Int? = null
    ): SizeEstimate {
        val clampedMs = durationMs.coerceAtLeast(100L)
        val safeFps = fps.coerceIn(1, 60)
        val frameCount = exactFrameCount ?: max(1, ((clampedMs / 1000.0) * safeFps).roundToInt()).coerceAtMost(720)
        val paddedAvg = paddedSize(avgJpegBytes.coerceAtLeast(0))
        return estimateFromPaddedVideoTotal(
            totalPaddedVideoBytes = frameCount.toLong() * paddedAvg.toLong(),
            frameCount = frameCount,
            fps = safeFps,
            includeSilentAudio = includeSilentAudio,
            isSampled = isSampled
        )
    }

    fun baselineJpegBytes(quality: QualityTier, boostContrast: Boolean = true): Int {
        val base = when (quality) {
            QualityTier.LOW -> 5_500
            QualityTier.MEDIUM -> 8_800
            QualityTier.HIGH -> 13_500
        }
        return if (boostContrast) (base * 1.08).roundToInt() else base
    }
}
