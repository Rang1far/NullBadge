package org.nullbadge.app.media

import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToInt

/**
 * Pure Kotlin RIFF/AVI muxer targeting E87 badge specifications:
 * - Video stream: vids / MJPG, 368x368 (or custom), 24bpp, baseline SOF0 JPEGs
 * - Audio stream: auds / PCM 16kHz mono 16-bit signed LE (real track audio or silence)
 */
object AviMuxer {
    private data class IndexEntry(
        val id: String,
        val flags: Int,
        val offsetFromMovi: Int,
        val size: Int
    )

    fun muxMjpegAvi(
        jpegFrames: List<ByteArray>,
        width: Int = 368,
        height: Int = 368,
        fps: Int = 12,
        includeSilentAudio: Boolean = true,
        pcmAudio16kMonoLe: ByteArray? = null
    ): ByteArray {
        require(jpegFrames.isNotEmpty()) { "At least one JPEG frame is required" }
        require(fps in 1..60) { "Unsupported FPS: $fps" }

        val audioSampleRate = 16000
        val bytesPerSample = 2
        val totalFrames = jpegFrames.size
        val usPerFrame = 1_000_000 / fps
        val maxVideoFrameSize = jpegFrames.maxOf { it.size }.coerceAtLeast(1024)

        // Precompute exact per-frame audio byte counts (even number of samples per frame)
        val audioSizes = IntArray(totalFrames)
        var totalAudioSamples = 0
        if (includeSilentAudio) {
            var accSamples = 0.0
            val exactPerFrame = audioSampleRate.toDouble() / fps.toDouble()
            for (i in 0 until totalFrames) {
                accSamples += exactPerFrame
                val count = accSamples.roundToInt()
                accSamples -= count
                audioSizes[i] = count * bytesPerSample
                totalAudioSamples += count
            }
        }

        // Build movi payload first to compute exact offsets for idx1
        val moviBody = ByteArrayOutputStream(jpegFrames.sumOf { it.size + 16 } + totalAudioSamples * bytesPerSample)
        val indexEntries = ArrayList<IndexEntry>(totalFrames * if (includeSilentAudio) 2 else 1)

        // Offset in idx1 is relative to the 'movi' FourCC (4 bytes into LIST payload -> first chunk at offset 4)
        var currentMoviOffset = 4
        var audioByteOffset = 0
        for (i in 0 until totalFrames) {
            val frame = jpegFrames[i]
            indexEntries += IndexEntry("00dc", 0x10, currentMoviOffset, frame.size)
            writeChunk(moviBody, "00dc", frame)
            currentMoviOffset += 8 + paddedSize(frame.size)

            if (includeSilentAudio && audioSizes[i] > 0) {
                val chunkSize = audioSizes[i]
                val audioChunk = ByteArray(chunkSize)
                if (pcmAudio16kMonoLe != null && audioByteOffset < pcmAudio16kMonoLe.size) {
                    val avail = minOf(chunkSize, pcmAudio16kMonoLe.size - audioByteOffset)
                    System.arraycopy(pcmAudio16kMonoLe, audioByteOffset, audioChunk, 0, avail)
                }
                audioByteOffset += chunkSize
                indexEntries += IndexEntry("01wb", 0x10, currentMoviOffset, audioChunk.size)
                writeChunk(moviBody, "01wb", audioChunk)
                currentMoviOffset += 8 + paddedSize(audioChunk.size)
            }
        }
        val moviBytes = moviBody.toByteArray()

        // Build hdrl LIST
        val avih = ByteBuffer.allocate(56).order(ByteOrder.LITTLE_ENDIAN).apply {
            putInt(usPerFrame)
            putInt(maxVideoFrameSize * fps + (if (includeSilentAudio) audioSampleRate * bytesPerSample else 0))
            putInt(0) // padding granularity
            putInt(0x10 or 0x100) // AVIF_HASINDEX | AVIF_ISINTERLEAVED
            putInt(totalFrames)
            putInt(0) // initialFrames
            putInt(if (includeSilentAudio) 2 else 1)
            putInt(maxVideoFrameSize)
            putInt(width)
            putInt(height)
            putInt(0); putInt(0); putInt(0); putInt(0)
        }.array()

        val vStrh = ByteBuffer.allocate(56).order(ByteOrder.LITTLE_ENDIAN).apply {
            putFourCc("vids")
            putFourCc("MJPG")
            putInt(0) // flags
            putShort(0); putShort(0) // priority, language
            putInt(0) // initialFrames
            putInt(1) // dwScale
            putInt(fps) // dwRate
            putInt(0) // dwStart
            putInt(totalFrames)
            putInt(maxVideoFrameSize)
            putInt(10000) // quality
            putInt(0) // sampleSize
            putShort(0); putShort(0); putShort(width.toShort()); putShort(height.toShort())
        }.array()

        val vStrf = ByteBuffer.allocate(40).order(ByteOrder.LITTLE_ENDIAN).apply {
            putInt(40) // BITMAPINFOHEADER.biSize
            putInt(width)
            putInt(height)
            putShort(1) // planes
            putShort(24) // bitCount
            putFourCc("MJPG")
            putInt(width * height * 3)
            putInt(0); putInt(0); putInt(0); putInt(0)
        }.array()

        val vStrl = listChunk("strl") { out ->
            writeChunk(out, "strh", vStrh)
            writeChunk(out, "strf", vStrf)
        }

        val aStrl = if (includeSilentAudio) {
            val aStrh = ByteBuffer.allocate(56).order(ByteOrder.LITTLE_ENDIAN).apply {
                putFourCc("auds")
                putInt(1) // PCM
                putInt(0)
                putShort(0); putShort(0)
                putInt(0)
                putInt(1)
                putInt(audioSampleRate)
                putInt(0)
                putInt(totalAudioSamples)
                putInt(audioSampleRate * bytesPerSample)
                putInt(0)
                putInt(bytesPerSample)
                putShort(0); putShort(0); putShort(0); putShort(0)
            }.array()

            val aStrf = ByteBuffer.allocate(18).order(ByteOrder.LITTLE_ENDIAN).apply {
                putShort(1) // WAVE_FORMAT_PCM
                putShort(1) // mono
                putInt(audioSampleRate)
                putInt(audioSampleRate * bytesPerSample)
                putShort(bytesPerSample.toShort())
                putShort(16) // bits per sample
                putShort(0) // cbSize
            }.array()

            listChunk("strl") { out ->
                writeChunk(out, "strh", aStrh)
                writeChunk(out, "strf", aStrf)
            }
        } else null

        val hdrl = listChunk("hdrl") { out ->
            writeChunk(out, "avih", avih)
            out.write(vStrl)
            if (aStrl != null) out.write(aStrl)
        }

        val idx1 = ByteBuffer.allocate(indexEntries.size * 16).order(ByteOrder.LITTLE_ENDIAN).apply {
            for (e in indexEntries) {
                putFourCc(e.id)
                putInt(e.flags)
                putInt(e.offsetFromMovi)
                putInt(e.size)
            }
        }.array()

        val moviChunk = ByteArrayOutputStream(12 + moviBytes.size).apply {
            write(ascii4("LIST"))
            writeIntLe(4 + moviBytes.size)
            write(ascii4("movi"))
            write(moviBytes)
        }.toByteArray()

        val riffPayloadSize = 4 + hdrl.size + moviChunk.size + 8 + idx1.size
        return ByteArrayOutputStream(8 + riffPayloadSize).apply {
            write(ascii4("RIFF"))
            writeIntLe(riffPayloadSize)
            write(ascii4("AVI "))
            write(hdrl)
            write(moviChunk)
            writeChunk(this, "idx1", idx1)
        }.toByteArray()
    }

    private fun paddedSize(size: Int): Int = if ((size and 1) != 0) size + 1 else size

    private inline fun listChunk(type: String, block: (ByteArrayOutputStream) -> Unit): ByteArray {
        val body = ByteArrayOutputStream().apply(block).toByteArray()
        return ByteArrayOutputStream(12 + body.size).apply {
            write(ascii4("LIST"))
            writeIntLe(4 + body.size)
            write(ascii4(type))
            write(body)
        }.toByteArray()
    }

    private fun writeChunk(out: OutputStream, fourCc: String, data: ByteArray) {
        out.write(ascii4(fourCc))
        out.write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(data.size).array())
        out.write(data)
        if ((data.size and 1) != 0) out.write(0)
    }

    private fun OutputStream.writeIntLe(v: Int) {
        write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(v).array())
    }

    private fun ByteBuffer.putFourCc(s: String) {
        put(ascii4(s))
    }

    private fun ascii4(s: String): ByteArray {
        require(s.length == 4)
        return s.toByteArray(Charsets.US_ASCII)
    }
}
