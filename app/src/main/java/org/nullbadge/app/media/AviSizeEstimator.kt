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
    private const val AUDIO_BYTES_PER_SEC = 32_000

    fun roundUpToFlashClusterKb(sizeBytes: Int): Int {
        val clusters = (sizeBytes.coerceAtLeast(1) + 4095) / 4096
        return clusters * 4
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
        val frameCount = exactFrameCount ?: max(1, ((clampedMs / 1000.0) * fps).roundToInt()).coerceAtMost(720)
        val header = if (includeSilentAudio) HEADER_WITH_AUDIO_BYTES else HEADER_VIDEO_ONLY_BYTES
        val perFrame = if (includeSilentAudio) OVERHEAD_PER_FRAME_WITH_AUDIO else OVERHEAD_PER_FRAME_VIDEO_ONLY
        val audioBytes = if (includeSilentAudio) {
            ((clampedMs / 1000.0) * AUDIO_BYTES_PER_SEC).roundToInt()
        } else 0
        val total = (header + frameCount.toLong() * (avgJpegBytes + perFrame) + audioBytes)
            .coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        return SizeEstimate(
            estimatedBytes = total,
            estimatedKb = (total + 1023) / 1024,
            estimatedFlashClusterKb = roundUpToFlashClusterKb(total),
            frameCount = frameCount,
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
