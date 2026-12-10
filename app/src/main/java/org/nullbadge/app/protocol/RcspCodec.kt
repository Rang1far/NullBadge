package org.nullbadge.app.protocol

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.Charset
import java.util.UUID

data class RcspPacket(
    val isCmd: Boolean,
    val needsRsp: Boolean,
    val op: Int,
    val sn: Int,
    val status: Int,
    val xmOp: Int?,
    val payload: ByteArray,
    val raw: ByteArray
)

data class BadgeFile(
    val name: String,
    val cluster: Int,
    val fileNum: Int,
    val isFile: Boolean,
    val isUnicode: Boolean,
    val devIndex: Int
)

data class BadgeTargetInfo(
    val sdkName: String? = null,
    val versionTag: String? = null,
    val bleMac: String? = null,
    val edrMac: String? = null,
    val storageMask: Int = 0x04
)

data class TransferPullRequest(
    val subOp: Int,
    val bufSize: Int,
    val offset: Long
)

object RcspCodec {
    val SERVICE_RCSP: UUID = UUID.fromString("0000ae00-0000-1000-8000-00805f9b34fb")
    val CHAR_RCSP_TX: UUID = UUID.fromString("0000ae01-0000-1000-8000-00805f9b34fb")
    val CHAR_RCSP_RX: UUID = UUID.fromString("0000ae02-0000-1000-8000-00805f9b34fb")
    val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

    const val OP_DATA = 0x01
    const val OP_GET_TARGET_INFO = 0x03
    const val OP_AUTH_RESET = 0x06
    const val OP_START_FILE_BROWSE = 0x0C
    const val OP_STOP_FILE_BROWSE = 0x0D
    const val OP_START_LARGE_TRANSFER = 0x1B
    const val OP_STOP_LARGE_TRANSFER = 0x1C
    const val OP_LARGE_TRANSFER_OP = 0x1D
    const val OP_CANCEL_LARGE_TRANSFER = 0x1E
    const val OP_DEL_DEV_FILE = 0x1F
    const val OP_LARGE_TRANSFER_GET_NAME = 0x20
    const val OP_NOTIFY_PREPARE_ENV = 0x21
    const val OP_DEVICE_EXTEND_PARAM = 0x27
    const val OP_NOTIFY_FILE_CHANGE = 0xF2

    private val GBK_CHARSET: Charset = runCatching { Charset.forName("GBK") }.getOrDefault(Charsets.UTF_8)

    fun packCmd(
        op: Int,
        sn: Int,
        data: ByteArray = ByteArray(0),
        hasRsp: Boolean = true,
        xmOp: Int? = null
    ): ByteArray {
        val flags = 0x80 or (if (hasRsp) 0x40 else 0x00)
        val paramBlock = if (op == OP_DATA) {
            requireNotNull(xmOp) { "DataCmd (0x01) requires xmOp" }
            ByteArray(2 + data.size).apply {
                this[0] = (sn and 0xFF).toByte()
                this[1] = (xmOp and 0xFF).toByte()
                System.arraycopy(data, 0, this, 2, data.size)
            }
        } else {
            ByteArray(1 + data.size).apply {
                this[0] = (sn and 0xFF).toByte()
                System.arraycopy(data, 0, this, 1, data.size)
            }
        }
        return wrapEnvelope(flags, op, paramBlock)
    }

    fun packRsp(
        op: Int,
        sn: Int,
        status: Int = 0x00,
        data: ByteArray = ByteArray(0)
    ): ByteArray {
        val paramBlock = ByteArray(2 + data.size).apply {
            this[0] = (status and 0xFF).toByte()
            this[1] = (sn and 0xFF).toByte()
            System.arraycopy(data, 0, this, 2, data.size)
        }
        return wrapEnvelope(0x00, op, paramBlock)
    }

    private fun wrapEnvelope(flags: Int, op: Int, paramBlock: ByteArray): ByteArray {
        val out = ByteArray(8 + paramBlock.size)
        out[0] = 0xFE.toByte()
        out[1] = 0xDC.toByte()
        out[2] = 0xBA.toByte()
        out[3] = (flags and 0xFF).toByte()
        out[4] = (op and 0xFF).toByte()
        out[5] = ((paramBlock.size ushr 8) and 0xFF).toByte()
        out[6] = (paramBlock.size and 0xFF).toByte()
        System.arraycopy(paramBlock, 0, out, 7, paramBlock.size)
        out[out.lastIndex] = 0xEF.toByte()
        return out
    }

    fun parsePacket(raw: ByteArray): RcspPacket? {
        if (raw.size < 8) return null
        if ((raw[0].toInt() and 0xFF) != 0xFE ||
            (raw[1].toInt() and 0xFF) != 0xDC ||
            (raw[2].toInt() and 0xFF) != 0xBA ||
            (raw[raw.lastIndex].toInt() and 0xFF) != 0xEF
        ) return null

        val flags = raw[3].toInt() and 0xFF
        val op = raw[4].toInt() and 0xFF
        val paramLen = ((raw[5].toInt() and 0xFF) shl 8) or (raw[6].toInt() and 0xFF)
        if (raw.size != 8 + paramLen) return null
        val pblock = raw.copyOfRange(7, 7 + paramLen)
        val isCmd = (flags and 0x80) != 0
        val needsRsp = (flags and 0x40) != 0

        return if (isCmd) {
            if (pblock.isEmpty()) return null
            val sn = pblock[0].toInt() and 0xFF
            if (op == OP_DATA) {
                if (pblock.size < 2) return null
                RcspPacket(
                    isCmd = true,
                    needsRsp = needsRsp,
                    op = op,
                    sn = sn,
                    status = 0,
                    xmOp = pblock[1].toInt() and 0xFF,
                    payload = pblock.copyOfRange(2, pblock.size),
                    raw = raw
                )
            } else {
                RcspPacket(
                    isCmd = true,
                    needsRsp = needsRsp,
                    op = op,
                    sn = sn,
                    status = 0,
                    xmOp = null,
                    payload = if (pblock.size > 1) pblock.copyOfRange(1, pblock.size) else ByteArray(0),
                    raw = raw
                )
            }
        } else {
            if (pblock.size < 2) return null
            val status = pblock[0].toInt() and 0xFF
            val sn = pblock[1].toInt() and 0xFF
            RcspPacket(
                isCmd = false,
                needsRsp = false,
                op = op,
                sn = sn,
                status = status,
                xmOp = null,
                payload = if (pblock.size > 2) pblock.copyOfRange(2, pblock.size) else ByteArray(0),
                raw = raw
            )
        }
    }

    /**
     * Matches LargeFileTransferGetNameCmd.Param.getNameDataByDefault:
     * 8.3 short name -> GBK + \x00\x00; long/non-ASCII -> "\U" + UTF-16LE + \x00\x00.
     */
    fun encodeRemoteName(name: String): ByteArray {
        val dotIdx = name.lastIndexOf('.')
        val (stem, ext) = if (dotIdx <= 0) {
            name to ""
        } else {
            name.substring(0, dotIdx) to name.substring(dotIdx)
        }
        val stemBytes = stem.toByteArray(GBK_CHARSET)
        val isAsciiClean = name.all { it.code in 0x20..0x7E }
        return if (isAsciiClean && stemBytes.size < 9 && ext.length < 5) {
            (stem + ext).toByteArray(GBK_CHARSET) + byteArrayOf(0x00, 0x00)
        } else {
            "\\U".toByteArray(Charsets.US_ASCII) +
                name.toByteArray(Charsets.UTF_16LE) +
                byteArrayOf(0x00, 0x00)
        }
    }

    fun buildBrowsePayload(
        pathClusters: List<Int>,
        readNum: Int = 10,
        startIndex: Int = 1,
        devHandler: Int = 2,
        type: Int = 0
    ): ByteArray {
        val pathLen = pathClusters.size * 4
        val buf = ByteBuffer.allocate(10 + pathLen).order(ByteOrder.BIG_ENDIAN)
        buf.put((type and 0xFF).toByte())
        buf.put((readNum and 0xFF).toByte())
        buf.putShort((startIndex and 0xFFFF).toShort())
        buf.putInt(devHandler)
        buf.putShort((pathLen and 0xFFFF).toShort())
        for (c in pathClusters) buf.putInt(c)
        return buf.array()
    }

    fun buildDeleteFilePayload(
        cluster: Int,
        devHandler: Int = 2,
        isFile: Boolean = true,
        isLast: Boolean = true
    ): ByteArray {
        val buf = ByteBuffer.allocate(10).order(ByteOrder.BIG_ENDIAN)
        buf.put(if (isLast) 1.toByte() else 0.toByte())
        buf.putInt(devHandler)
        buf.put(if (isFile) 1.toByte() else 0.toByte())
        buf.putInt(cluster)
        return buf.array()
    }

    fun buildStartTransferPayload(
        fileSize: Int,
        wholeCrc16: Int,
        tempName: String
    ): ByteArray {
        val tmpBytes = tempName.toByteArray(Charsets.US_ASCII) + byteArrayOf(0x00)
        val buf = ByteBuffer.allocate(6 + tmpBytes.size).order(ByteOrder.BIG_ENDIAN)
        buf.putInt(fileSize)
        buf.putShort((wholeCrc16 and 0xFFFF).toShort())
        buf.put(tmpBytes)
        return buf.array()
    }

    fun parsePullRequest(payload: ByteArray): TransferPullRequest? {
        if (payload.size < 7) return null
        val buf = ByteBuffer.wrap(payload).order(ByteOrder.BIG_ENDIAN)
        val subOp = buf.get().toInt() and 0xFF
        val bufSize = buf.short.toInt() and 0xFFFF
        val offset = buf.int.toLong() and 0xFFFFFFFFL
        return TransferPullRequest(subOp = subOp, bufSize = bufSize, offset = offset)
    }

    fun parseFileStructs(raw: ByteArray): List<BadgeFile> {
        val out = mutableListOf<BadgeFile>()
        var i = 0
        while (i + 8 <= raw.size) {
            val flags = raw[i].toInt() and 0xFF
            val isFile = (flags and 0x01) != 0
            val isUnicode = (flags and 0x02) == 0
            val devIndex = (flags ushr 2) and 0x1F
            val cluster = ByteBuffer.wrap(raw, i + 1, 4).order(ByteOrder.BIG_ENDIAN).int
            val fileNum = ByteBuffer.wrap(raw, i + 5, 2).order(ByteOrder.BIG_ENDIAN).short.toInt() and 0xFFFF
            val nameLen = raw[i + 7].toInt() and 0xFF
            val end = i + 8 + nameLen
            if (end > raw.size) break
            val nameBytes = raw.copyOfRange(i + 8, end)
            val name = if (isUnicode) {
                String(nameBytes, Charsets.UTF_16LE).trimEnd('\u0000')
            } else {
                String(nameBytes, GBK_CHARSET).trimEnd('\u0000')
            }
            out += BadgeFile(
                name = name,
                cluster = cluster,
                fileNum = fileNum,
                isFile = isFile,
                isUnicode = isUnicode,
                devIndex = devIndex
            )
            i = end
        }
        return out
    }

    fun parseTargetInfo(payload: ByteArray): BadgeTargetInfo {
        var sdkName: String? = null
        var versionTag: String? = null
        var bleMac: String? = null
        var edrMac: String? = null
        var storageMask = 0x04

        var i = 0
        while (i + 2 <= payload.size) {
            val len = payload[i].toInt() and 0xFF
            if (len < 1 || i + 1 + len > payload.size) break
            val tag = payload[i + 1].toInt() and 0xFF
            val valBytes = payload.copyOfRange(i + 2, i + 1 + len)
            when (tag) {
                0x02 -> if (valBytes.size >= 6) edrMac = formatMac(valBytes.copyOfRange(0, 6))
                0x04 -> if (valBytes.size >= 4) {
                    storageMask = ByteBuffer.wrap(valBytes, 0, 4).order(ByteOrder.BIG_ENDIAN).int
                }
                0x0B -> versionTag = String(valBytes, Charsets.UTF_8)
                0x0C -> sdkName = String(valBytes, Charsets.UTF_8)
                0x11 -> if (valBytes.size >= 7) bleMac = formatMac(valBytes.copyOfRange(1, 7))
            }
            i += 1 + len
        }
        return BadgeTargetInfo(
            sdkName = sdkName,
            versionTag = versionTag,
            bleMac = bleMac,
            edrMac = edrMac,
            storageMask = storageMask
        )
    }

    private fun formatMac(bytes: ByteArray): String =
        bytes.joinToString(":") { "%02X".format(it.toInt() and 0xFF) }
}
