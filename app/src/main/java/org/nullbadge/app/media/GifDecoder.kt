package org.nullbadge.app.media

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

data class GifFrame(
    val bitmap: Bitmap,
    val delayMs: Int
)

/**
 * Pure Kotlin GIF87a/GIF89a frame extractor preserving exact per-frame delays and disposal methods.
 */
object GifDecoder {
    private const val MAX_STACK_SIZE = 4096

    fun isGif(headerBytes: ByteArray): Boolean =
        headerBytes.size >= 6 &&
            headerBytes[0] == 'G'.code.toByte() &&
            headerBytes[1] == 'I'.code.toByte() &&
            headerBytes[2] == 'F'.code.toByte()

    fun decode(bytes: ByteArray): List<GifFrame> {
        val stream = ByteArrayInputStream(bytes)
        val header = ByteArray(6)
        if (stream.read(header) < 6 || !isGif(header)) return emptyList()

        val lsd = ByteArray(7)
        if (stream.read(lsd) < 7) return emptyList()
        val width = u16Le(lsd, 0).coerceAtLeast(1)
        val height = u16Le(lsd, 2).coerceAtLeast(1)
        val packed = lsd[4].toInt() and 0xFF
        val hasGct = (packed and 0x80) != 0
        val gctSize = 2 shl (packed and 0x07)
        val bgIndex = lsd[5].toInt() and 0xFF

        val gct = if (hasGct) readColorTable(stream, gctSize) else IntArray(0)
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

        val clearPaint = Paint().apply {
            color = Color.TRANSPARENT
            xfermode = PorterDuffXfermode(PorterDuff.Mode.CLEAR)
        }

        while (true) {
            val block = stream.read()
            if (block < 0 || block == 0x3B) break
            when (block) {
                0x21 -> {
                    when (stream.read()) {
                        0xF9 -> {
                            val size = stream.read()
                            if (size >= 4) {
                                val gce = ByteArray(size)
                                stream.readFully(gce)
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
                    if (stream.read(desc) < 9) break
                    val ix = u16Le(desc, 0)
                    val iy = u16Le(desc, 2)
                    val iw = u16Le(desc, 4)
                    val ih = u16Le(desc, 6)
                    val iPacked = desc[8].toInt() and 0xFF
                    val hasLct = (iPacked and 0x80) != 0
                    val interlace = (iPacked and 0x40) != 0
                    val lctSize = 2 shl (iPacked and 0x07)
                    val act = if (hasLct) readColorTable(stream, lctSize) else gct

                    val minCodeSize = stream.read()
                    if (minCodeSize < 2 || iw <= 0 || ih <= 0) break

                    val indices = decodeLzw(stream, iw * ih, minCodeSize)
                    if (disposal == 3) {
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

                    frames += GifFrame(
                        bitmap = canvasBitmap.copy(Bitmap.Config.ARGB_8888, false),
                        delayMs = delayMs
                    )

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
        prevSnapshot?.recycle()
        canvasBitmap.recycle()
        return frames
    }

    private fun readColorTable(stream: InputStream, colors: Int): IntArray {
        val raw = ByteArray(colors * 3)
        stream.readFully(raw)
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
                        stream.readFully(block, blockLen)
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
            stream.readFully(buf, count)
        }
    }

    private fun InputStream.readFully(dst: ByteArray, len: Int = dst.size) {
        var read = 0
        while (read < len) {
            val r = read(dst, read, len - read)
            if (r < 0) break
            read += r
        }
    }

    private fun u16Le(b: ByteArray, off: Int): Int =
        (b[off].toInt() and 0xFF) or ((b[off + 1].toInt() and 0xFF) shl 8)
}
