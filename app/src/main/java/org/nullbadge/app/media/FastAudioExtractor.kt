package org.nullbadge.app.media

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.Build
import kotlinx.coroutines.CancellationException
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Pure-Kotlin streaming downmixer + linear resampler targeting E87's 16 kHz mono 16-bit LE PCM
 * format (`01wb`). Preserves phase and tail sample continuity across arbitrary chunk boundaries.
 */
internal class Pcm16kMonoResampler(
    srcSampleRate: Int,
    channels: Int,
    private val maxOutputSamples: Int
) {
    private val safeSrcRate = srcSampleRate.coerceAtLeast(1)
    private val safeChannels = channels.coerceAtLeast(1)
    private val step = safeSrcRate.toDouble() / TARGET_SAMPLE_RATE.toDouble()

    private val out = ByteArrayOutputStream(maxOutputSamples.coerceIn(0, 480_000) * 2)
    private var srcPos = 0.0
    private var prevTailSample: Short = 0
    private var hasAnyInput = false

    var emittedSamples: Int = 0
        private set

    fun feedInterleaved16Bit(samples: ShortArray, startFrame: Int = 0, frameCount: Int = samples.size / safeChannels) {
        if (frameCount <= 0 || emittedSamples >= maxOutputSamples) return
        val mono = ShortArray(frameCount)
        if (safeChannels == 1) {
            System.arraycopy(samples, startFrame, mono, 0, frameCount)
        } else {
            var idx = startFrame * safeChannels
            for (f in 0 until frameCount) {
                var sum = 0
                for (c in 0 until safeChannels) {
                    sum += samples[idx++].toInt()
                }
                mono[f] = (sum / safeChannels).coerceIn(-32768, 32767).toShort()
            }
        }
        feedMono(mono)
    }

    fun feedMono(mono: ShortArray) {
        if (mono.isEmpty() || emittedSamples >= maxOutputSamples) return
        if (!hasAnyInput) {
            prevTailSample = mono[0]
            hasAnyInput = true
        }

        val lastIdx = mono.size - 1
        while (srcPos < lastIdx && emittedSamples < maxOutputSamples) {
            val base = floor(srcPos).toInt()
            val frac = srcPos - base
            val s0 = if (base < 0) prevTailSample else mono[base]
            val s1 = mono[base + 1]
            val interpolated = (s0 + (s1 - s0) * frac).roundToInt().coerceIn(-32768, 32767)
            out.write(interpolated and 0xFF)
            out.write((interpolated ushr 8) and 0xFF)
            emittedSamples++
            srcPos += step
        }

        prevTailSample = mono[lastIdx]
        srcPos -= mono.size.toDouble()
    }

    fun finishBytes(): ByteArray {
        // Flush any final fractional boundary sample using prevTailSample if we stopped just short of target
        if (hasAnyInput && emittedSamples < maxOutputSamples && srcPos <= 0.0) {
            val v = prevTailSample.toInt()
            out.write(v and 0xFF)
            out.write((v ushr 8) and 0xFF)
            emittedSamples++
        }
        return out.toByteArray()
    }

    companion object {
        const val TARGET_SAMPLE_RATE = 16000
    }
}

/**
 * Extracts and resamples a video clip's audio track (inside `[effectiveStartMs, effectiveEndMs]`)
 * to 16 kHz mono 16-bit signed LE PCM for AVI `01wb` muxing.
 *
 * Returns `null` cleanly if the source media has no audio track or cannot be decoded, allowing
 * callers to fall back to silent `01wb` frames.
 */
internal object FastAudioExtractor {
    private const val TIMEOUT_US = 10_000L
    private const val MAX_STALL_MS = 4_000L

    fun extractPcm16kMonoLe(
        context: Context,
        uri: Uri,
        effectiveStartMs: Long,
        effectiveEndMs: Long,
        targetSampleCount: Int,
        isActiveCheck: () -> Boolean
    ): ByteArray? {
        if (targetSampleCount <= 0) return null
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            extractor.setDataSource(context, uri, null)
            var trackIndex = -1
            var trackFormat: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("audio/")) {
                    trackIndex = i
                    trackFormat = fmt
                    break
                }
            }
            if (trackIndex < 0 || trackFormat == null) return null

            extractor.selectTrack(trackIndex)
            val mime = trackFormat.getString(MediaFormat.KEY_MIME) ?: return null
            var srcSampleRate = if (trackFormat.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                trackFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            } else 44100
            var srcChannels = if (trackFormat.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                trackFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            } else 1
            if (srcSampleRate <= 0 || srcChannels <= 0) return null
            var pcmEncoding = AudioFormat.ENCODING_PCM_16BIT

            val createdCodec = MediaCodec.createDecoderByType(mime)
            codec = createdCodec
            createdCodec.configure(trackFormat, null, null, 0)
            createdCodec.start()

            val startUs = effectiveStartMs * 1000L
            val endUs = effectiveEndMs * 1000L
            val feedLimitUs = endUs + 250_000L
            extractor.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)

            val assembledPcm = ByteArrayOutputStream(targetSampleCount.coerceAtMost(480_000) * 2)
            var totalEmittedSamples = 0
            var resampler = Pcm16kMonoResampler(srcSampleRate, srcChannels, targetSampleCount)
            val bufferInfo = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false
            var lastProgressMs = System.currentTimeMillis()
            var hasAnyAudio = false

            while (!outputDone && (totalEmittedSamples + resampler.emittedSamples) < targetSampleCount) {
                if (!isActiveCheck()) throw CancellationException("Audio extract cancelled")

                if (!inputDone) {
                    val inIdx = codec.dequeueInputBuffer(TIMEOUT_US)
                    if (inIdx >= 0) {
                        val sampleTimeUs = extractor.sampleTime
                        val inBuf = codec.getInputBuffer(inIdx)
                        val sampleSize = if (inBuf != null) extractor.readSampleData(inBuf, 0) else -1
                        if (sampleSize < 0 || (sampleTimeUs >= 0 && sampleTimeUs > feedLimitUs)) {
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

                val outIdx = codec.dequeueOutputBuffer(bufferInfo, TIMEOUT_US)
                when {
                    outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                        if (System.currentTimeMillis() - lastProgressMs > MAX_STALL_MS) {
                            return null
                        }
                    }
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val outFmt = codec.outputFormat
                        val newRate = if (outFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                            outFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        } else srcSampleRate
                        val newCh = if (outFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                            outFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                        } else srcChannels
                        val newEnc = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N &&
                            outFmt.containsKey(MediaFormat.KEY_PCM_ENCODING)
                        ) {
                            outFmt.getInteger(MediaFormat.KEY_PCM_ENCODING)
                        } else AudioFormat.ENCODING_PCM_16BIT

                        if (newRate <= 0 || newCh <= 0) return null
                        if (newRate != srcSampleRate || newCh != srcChannels) {
                            if (resampler.emittedSamples > 0) {
                                val seg = resampler.finishBytes()
                                assembledPcm.write(seg)
                                totalEmittedSamples += seg.size / 2
                            }
                            srcSampleRate = newRate
                            srcChannels = newCh
                            val remaining = (targetSampleCount - totalEmittedSamples).coerceAtLeast(0)
                            resampler = Pcm16kMonoResampler(srcSampleRate, srcChannels, remaining)
                        }
                        pcmEncoding = newEnc
                    }
                    outIdx >= 0 -> {
                        lastProgressMs = System.currentTimeMillis()
                        if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            outputDone = true
                        }
                        if (bufferInfo.size > 0) {
                            val outBuf = codec.getOutputBuffer(outIdx)
                            val shorts = if (outBuf != null) {
                                outBuf.position(bufferInfo.offset)
                                outBuf.limit(bufferInfo.offset + bufferInfo.size)
                                decodeBufferToShorts(outBuf, bufferInfo.size, pcmEncoding)
                            } else null
                            if (shorts != null) {
                                val safeChannels = srcChannels.coerceAtLeast(1)
                                val totalFrames = shorts.size / safeChannels
                                val ptsUs = bufferInfo.presentationTimeUs
                                val durUs = (totalFrames * 1_000_000L) / srcSampleRate.coerceAtLeast(1)
                                val bufEndUs = ptsUs + durUs

                                if (bufEndUs > startUs && ptsUs <= endUs && totalFrames > 0) {
                                    if (!hasAnyAudio && ptsUs > startUs + 20_000L) {
                                        val leadSamples = (((ptsUs - startUs) * Pcm16kMonoResampler.TARGET_SAMPLE_RATE) / 1_000_000L)
                                            .toInt()
                                            .coerceIn(0, (targetSampleCount - totalEmittedSamples).coerceAtLeast(0))
                                        if (leadSamples > 0) {
                                            assembledPcm.write(ByteArray(leadSamples * 2))
                                            totalEmittedSamples += leadSamples
                                            resampler = Pcm16kMonoResampler(
                                                srcSampleRate,
                                                srcChannels,
                                                (targetSampleCount - totalEmittedSamples).coerceAtLeast(0)
                                            )
                                        }
                                    }
                                    val skipFrames = if (ptsUs < startUs) {
                                        (((startUs - ptsUs) * srcSampleRate) / 1_000_000L)
                                            .toInt()
                                            .coerceIn(0, totalFrames)
                                    } else 0
                                    val maxEndFrames = if (bufEndUs > endUs) {
                                        (((endUs - max(ptsUs, startUs)) * srcSampleRate) / 1_000_000L)
                                            .toInt()
                                            .coerceIn(0, totalFrames - skipFrames)
                                    } else {
                                        totalFrames - skipFrames
                                    }
                                    if (maxEndFrames > 0) {
                                        hasAnyAudio = true
                                        resampler.feedInterleaved16Bit(shorts, skipFrames, maxEndFrames)
                                    }
                                }
                                if (ptsUs > endUs) {
                                    outputDone = true
                                }
                            }
                        }
                        codec.releaseOutputBuffer(outIdx, false)
                    }
                }
            }

            if (resampler.emittedSamples > 0) {
                val tail = resampler.finishBytes()
                assembledPcm.write(tail)
                totalEmittedSamples += tail.size / 2
            }
            if (!hasAnyAudio || totalEmittedSamples == 0) return null
            return assembledPcm.toByteArray()
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            return null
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
        }
    }

    private fun decodeBufferToShorts(buf: ByteBuffer, byteSize: Int, pcmEncoding: Int): ShortArray? {
        val dup = buf.slice().order(ByteOrder.LITTLE_ENDIAN)
        return when (pcmEncoding) {
            AudioFormat.ENCODING_PCM_FLOAT -> {
                val count = byteSize / 4
                val fBuf = dup.asFloatBuffer()
                ShortArray(count) {
                    min(1f, max(-1f, fBuf.get())).let { s ->
                        (s * 32767f).roundToInt().coerceIn(-32768, 32767).toShort()
                    }
                }
            }
            AudioFormat.ENCODING_PCM_8BIT -> {
                val out = ShortArray(byteSize)
                for (i in 0 until byteSize) {
                    val unsigned = dup.get().toInt() and 0xFF
                    out[i] = ((unsigned - 128) shl 8).toShort()
                }
                out
            }
            AudioFormat.ENCODING_PCM_16BIT -> {
                val count = byteSize / 2
                val sBuf = dup.asShortBuffer()
                ShortArray(count).also { sBuf.get(it) }
            }
            else -> null
        }
    }
}
