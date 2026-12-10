package org.nullbadge.app.media

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import java.io.ByteArrayInputStream
import java.io.InputStream
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

data class GifFrame(
    val bitmap: Bitmap,
    val delayMs: Int
)

/**
 * Pure Kotlin GIF87a/GIF89a frame extractor preserving exact per-frame delays and disposal methods,
 * with bounded pixel/frame/byte limits and safe LZW validation.
 */
object GifDecoder {
    private const val MAX_STACK_SIZE = 4096
    private const val DEFAULT_MAX_CANVAS_PIXELS = 4_000_000L
    private const val DEFAULT_MAX_TOTAL_BYTES = 40L * 1024L * 1024L

    fun isGif(headerBytes: ByteArray): Boolean =
        headerBytes.size >= 6 &&
            headerBytes[0] == 'G'.code.toByte() &&
            headerBytes[1] == 'I'.code.toByte() &&
            headerBytes[2] == 'F'.code.toByte()

    internal fun validateLzwParameters(minCodeSize: Int, width: Int, height: Int): Boolean {
        if (minCodeSize !in 2..8) return false
        if (width <= 0 || height <= 0) return false
        val pixels = width.toLong() * height.toLong()
        return pixels in 1L..DEFAULT_MAX_CANVAS_PIXELS
    }

    fun decodeFirstFrame(stream: InputStream, maxDim: Int = 736): Bitmap? {
        val frames = decodeStream(stream, maxDurationMs = 100, maxFrames = 1, maxDim = maxDim)
        return frames.firstOrNull()?.bitmap
    }

    fun decode(bytes: ByteArray): List<GifFrame> =
        decodeStream(ByteArrayInputStream(bytes))

    fun decodeStream(
        stream: InputStream,
        maxDurationMs: Int = 60_000,
        maxFrames: Int = 360,
        maxDim: Int = 736
    ): List<GifFrame> {
        val header = ByteArray(6)
        if (!readExact(stream, header, 6) || !isGif(header)) return emptyList()

        val lsd = ByteArray(7)
        if (!readExact(stream, lsd, 7)) return emptyList()
        val width = u16Le(lsd, 0).coerceAtLeast(1)
        val height = u16Le(lsd, 2).coerceAtLeast(1)
        if (width.toLong() * height.toLong() > DEFAULT_MAX_CANVAS_PIXELS) return emptyList()

        val packed = lsd[4].toInt() and 0xFF
        val hasGct = (packed and 0x80) != 0
        val gctSize = 2 shl (packed and 0x07)
        val bgIndex = lsd[5].toInt() and 0xFF

        val gct = if (hasGct) readColorTable(stream, gctSize) ?: return emptyList() else IntArray(0)

        val scale = if (max(width, height) > maxDim) {
            maxDim.toFloat() / max(width, height).toFloat()
        } else 1f
        val outW = max(1, (width * scale).roundToInt())
        val outH = max(1, (height * scale).roundToInt())

        val canvasBitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(canvasBitmap)
        if (hasGct && bgIndex < gct.size) {
            canvas.drawColor(gct[bgIndex])
        }

        val frames = mutableListOf<GifFrame>()
        var disposal = 0
        var hasTransparency = false
        var transIndex = 0
        var delayMs = 100
        var prevSnapshot: Bitmap? = null
        var accumulatedMs = 0
        var totalRetainedBytes = 0L

        val clearPaint = Paint().apply {
            color = Color.TRANSPARENT
            xfermode = PorterDuffXfermode(PorterDuff.Mode.CLEAR)
        }

        try {
            while (frames.size < maxFrames) {
                val block = stream.read()
                if (block < 0 || block == 0x3B) break
                when (block) {
                    0x21 -> {
                        when (stream.read()) {
                            0xF9 -> {
                                val size = stream.read()
                                if (size >= 4) {
                                    val gce = ByteArray(size)
                                    if (!readExact(stream, gce, size)) break
                                    val flags = gce[0].toInt() and 0xFF
                                    disposal = (flags ushr 2) and 0x07
                                    hasTransparency = (flags and 0x01) != 0
                                    val rawDelay = u16Le(gce, 1)
                                    delayMs = (if (rawDelay < 2) 10 else rawDelay) * 10
                                    transIndex = gce[3].toInt() and 0xFF
                                }
                                skipSubBlocks(stream)
                            }
                            else -> skipSubBlocks(stream)
                        }
                    }
                    0x2C -> {
                        val desc = ByteArray(9)
                        if (!readExact(stream, desc, 9)) break
                        val ix = u16Le(desc, 0)
                        val iy = u16Le(desc, 2)
                        val iw = u16Le(desc, 4)
                        val ih = u16Le(desc, 6)
                        val iPacked = desc[8].toInt() and 0xFF
                        val hasLct = (iPacked and 0x80) != 0
                        val interlace = (iPacked and 0x40) != 0
                        val lctSize = 2 shl (iPacked and 0x07)
                        val act = if (hasLct) readColorTable(stream, lctSize) ?: break else gct

                        val minCodeSize = stream.read()
                        if (!validateLzwParameters(minCodeSize, iw, ih)) break

                        val indices = decodeLzw(stream, iw * ih, minCodeSize)
                        if (disposal == 3) {
                            prevSnapshot?.recycle()
                            prevSnapshot = canvasBitmap.copy(Bitmap.Config.ARGB_8888, false)
                        }

                        val pixels = IntArray(iw * ih)
                        var srcRow = 0
                        if (interlace) {
                            val starts = intArrayOf(0, 4, 2, 1)
                            val steps = intArrayOf(8, 8, 4, 2)
                            for (pass in 0 until 4) {
                                var y = starts[pass]
                                while (y < ih && srcRow < ih) {
                                    val dstBase = y * iw
                                    val srcBase = srcRow * iw
                                    for (x in 0 until iw) {
                                        val ci = indices[srcBase + x].toInt() and 0xFF
                                        if (!(hasTransparency && ci == transIndex) && ci < act.size) {
                                            pixels[dstBase + x] = act[ci]
                                        }
                                    }
                                    srcRow++
                                    y += steps[pass]
                                }
                            }
                        } else {
                            for (p in indices.indices) {
                                val ci = indices[p].toInt() and 0xFF
                                if (!(hasTransparency && ci == transIndex) && ci < act.size) {
                                    pixels[p] = act[ci]
                                }
                            }
                        }

                        val frameBmp = Bitmap.createBitmap(pixels, iw, ih, Bitmap.Config.ARGB_8888)
                        canvas.drawBitmap(frameBmp, ix.toFloat(), iy.toFloat(), null)
                        frameBmp.recycle()

                        val storedBmp = if (outW != width || outH != height) {
                            Bitmap.createScaledBitmap(canvasBitmap, outW, outH, true)
                        } else {
                            canvasBitmap.copy(Bitmap.Config.ARGB_8888, false)
                        }
                        totalRetainedBytes += storedBmp.allocationByteCount.toLong()
                        frames += GifFrame(bitmap = storedBmp, delayMs = delayMs)
                        accumulatedMs += delayMs

                        if (accumulatedMs >= maxDurationMs || totalRetainedBytes >= DEFAULT_MAX_TOTAL_BYTES) {
                            break
                        }

                        when (disposal) {
                            2 -> canvas.drawRect(ix.toFloat(), iy.toFloat(), (ix + iw).toFloat(), (iy + ih).toFloat(), clearPaint)
                            3 -> {
                                canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
                                prevSnapshot?.let {
                                    canvas.drawBitmap(it, 0f, 0f, null)
                                    it.recycle()
                                }
                                prevSnapshot = null
                            }
                        }
                        disposal = 0
                        hasTransparency = false
                        delayMs = 100
                    }
                    else -> Unit
                }
            }
        } finally {
            prevSnapshot?.recycle()
            canvasBitmap.recycle()
        }
        return frames
    }

    private fun readColorTable(stream: InputStream, colors: Int): IntArray? {
        val raw = ByteArray(colors * 3)
        if (!readExact(stream, raw, raw.size)) return null
        return IntArray(colors) { i ->
            val r = raw[i * 3].toInt() and 0xFF
            val g = raw[i * 3 + 1].toInt() and 0xFF
            val b = raw[i * 3 + 2].toInt() and 0xFF
            Color.rgb(r, g, b)
        }
    }

    private fun decodeLzw(stream: InputStream, pixelCount: Int, dataSize: Int): ByteArray {
        val out = ByteArray(pixelCount)
        val clearCode = 1 shl dataSize
        val endCode = clearCode + 1
        var available = clearCode + 2
        var oldCode = -1
        var codeSize = dataSize + 1
        var codeMask = (1 shl codeSize) - 1

        val prefix = IntArray(MAX_STACK_SIZE)
        val suffix = ByteArray(MAX_STACK_SIZE)
        val stack = ByteArray(MAX_STACK_SIZE + 1)
        for (c in 0 until clearCode) {
            prefix[c] = 0
            suffix[c] = c.toByte()
        }

        val block = ByteArray(256)
        var blockLen = 0
        var blockPos = 0
        var datum = 0
        var bits = 0
        var first = 0
        var top = 0
        var pi = 0

        while (pi < pixelCount) {
            if (top == 0) {
                while (bits < codeSize) {
                    if (blockLen == 0) {
                        blockLen = stream.read()
                        if (blockLen <= 0) break
                        if (!readExact(stream, block, blockLen)) {
                            blockLen = 0
                            break
                        }
                        blockPos = 0
                    }
                    datum += (block[blockPos++].toInt() and 0xFF) shl bits
                    bits += 8
                    blockLen--
                }
                if (bits < codeSize) break
                var code = datum and codeMask
                datum = datum ushr codeSize
                bits -= codeSize

                if (code > available || code == endCode) break
                if (code == clearCode) {
                    codeSize = dataSize + 1
                    codeMask = (1 shl codeSize) - 1
                    available = clearCode + 2
                    oldCode = -1
                    continue
                }
                if (oldCode == -1) {
                    if (code >= clearCode) break
                    stack[top++] = suffix[code]
                    oldCode = code
                    first = code
                    continue
                }
                val inCode = code
                if (code == available) {
                    stack[top++] = first.toByte()
                    code = oldCode
                }
                while (code > clearCode) {
                    if (top >= MAX_STACK_SIZE) break
                    stack[top++] = suffix[code]
                    code = prefix[code]
                }
                first = suffix[code].toInt() and 0xFF
                stack[top++] = first.toByte()
                if (available < MAX_STACK_SIZE) {
                    prefix[available] = oldCode
                    suffix[available] = first.toByte()
                    available++
                    if ((available and codeMask) == 0 && available < MAX_STACK_SIZE) {
                        codeSize++
                        codeMask += available
                    }
                }
                oldCode = inCode
            }
            top--
            out[pi++] = stack[top]
        }
        skipSubBlocks(stream)
        return out
    }

    private fun skipSubBlocks(stream: InputStream) {
        val buf = ByteArray(256)
        while (true) {
            val count = stream.read()
            if (count <= 0) break
            if (!readExact(stream, buf, count)) break
        }
    }

    private fun readExact(stream: InputStream, dst: ByteArray, len: Int): Boolean {
        var read = 0
        while (read < len) {
            val r = stream.read(dst, read, len - read)
            if (r < 0) return false
            read += r
        }
        return true
    }

    private fun u16Le(b: ByteArray, off: Int): Int =
        (b[off].toInt() and 0xFF) or ((b[off + 1].toInt() and 0xFF) shl 8)
}
