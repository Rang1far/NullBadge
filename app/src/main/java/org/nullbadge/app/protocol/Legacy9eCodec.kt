package org.nullbadge.app.protocol

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID

data class BadgeBatteryInfo(
    val status: Int,
    val percent: Int
) {
    val isCharging: Boolean get() = status != 0
}

data class BadgeHardwareInfo(
    val width: Int,
    val height: Int,
    val pictureWidth: Int,
    val pictureHeight: Int,
    val freeMemKb: Int
)

data class Legacy9eFrame(
    val checksum: Int,
    val flags: Int,
    val cmd: Int,
    val payload: ByteArray
) {
    val isAck: Boolean get() = (flags and 0x80) != 0
    val serial: Int get() = (flags ushr 3) and 0x0F
}

object Legacy9eCodec {
    val SERVICE_LEGACY: UUID = UUID.fromString("c2e6fd00-e966-1000-8000-bef9c223df6a")
    val CHAR_LEGACY_RX1: UUID = UUID.fromString("c2e6fd01-e966-1000-8000-bef9c223df6a")
    val CHAR_LEGACY_TX: UUID = UUID.fromString("c2e6fd02-e966-1000-8000-bef9c223df6a")
    val CHAR_LEGACY_RX2: UUID = UUID.fromString("c2e6fd03-e966-1000-8000-bef9c223df6a")
    val SERVICE_BATTERY: UUID = UUID.fromString("0000180f-0000-1000-8000-00805f9b34fb")
    val CHAR_BATTERY_LEVEL: UUID = UUID.fromString("00002a19-0000-1000-8000-00805f9b34fb")

    const val CMD_TELEMETRY_REQ = 0x16
    const val CMD_BATTERY = 0x27
    const val CMD_REQ_DATA = 0x29
    const val CMD_BADGE_INFO_REQ = 0xC6
    const val CMD_BADGE_INFO_RSP = 0xC7
    const val CMD_SET_SEND_FILE_TYPE = 0xDC
    const val CMD_ACK = 0xFF

    const val FILE_TYPE_BADGE = 0x0C

    fun pack(
        cmd: Int,
        payload: ByteArray = ByteArray(0),
        serial: Int = 0,
        isAck: Boolean = false,
        needAck: Boolean = !isAck
    ): ByteArray {
        val isMulti = (payload.size + 6) > 20
        val fl = (if (isAck) 0x80 else 0x00) or
            ((serial and 0x0F) shl 3) or
            (if (isMulti) 0x04 else 0x00) or
            (if (needAck) 0x02 else 0x00)
        val out = ByteArray(6 + payload.size)
        out[0] = 0x9E.toByte()
        out[2] = (fl and 0xFF).toByte()
        out[3] = (cmd and 0xFF).toByte()
        out[4] = (payload.size and 0xFF).toByte()
        out[5] = ((payload.size ushr 8) and 0xFF).toByte()
        System.arraycopy(payload, 0, out, 6, payload.size)
        var ck = 0
        for (i in 2 until out.size) {
            ck = (ck + (out[i].toInt() and 0xFF)) and 0xFF
        }
        out[1] = ck.toByte()
        return out
    }

    fun parse(raw: ByteArray): Legacy9eFrame? {
        if (raw.size < 6 || (raw[0].toInt() and 0xFF) != 0x9E) return null
        val plen = (raw[4].toInt() and 0xFF) or ((raw[5].toInt() and 0xFF) shl 8)
        if (raw.size != 6 + plen) return null
        var expectedCk = 0
        for (i in 2 until 6 + plen) {
            expectedCk = (expectedCk + (raw[i].toInt() and 0xFF)) and 0xFF
        }
        val checksum = raw[1].toInt() and 0xFF
        if (checksum != expectedCk) return null
        return Legacy9eFrame(
            checksum = checksum,
            flags = raw[2].toInt() and 0xFF,
            cmd = raw[3].toInt() and 0xFF,
            payload = raw.copyOfRange(6, 6 + plen)
        )
    }

    fun parseBadgeInfoSub1(payload: ByteArray): BadgeHardwareInfo? {
        if (payload.size < 13 || (payload[0].toInt() and 0xFF) != 0x01) return null
        val buf = ByteBuffer.wrap(payload, 1, 12).order(ByteOrder.LITTLE_ENDIAN)
        val w = buf.short.toInt() and 0xFFFF
        val h = buf.short.toInt() and 0xFFFF
        val pw = buf.short.toInt() and 0xFFFF
        val ph = buf.short.toInt() and 0xFFFF
        val freeKb = buf.int
        return BadgeHardwareInfo(
            width = w,
            height = h,
            pictureWidth = pw,
            pictureHeight = ph,
            freeMemKb = freeKb
        )
    }

    fun parseBattery(payload: ByteArray): BadgeBatteryInfo? {
        if (payload.size != 2) return null
        val status = payload[0].toInt() and 0xFF
        val percent = (payload[1].toInt() and 0xFF).coerceIn(0, 100)
        return BadgeBatteryInfo(status = status, percent = percent)
    }

    /** Parses a `CMD_ACK` (`0xFF`) response payload into `(ackedCmd, status)`. */
    fun parseAckResponse(frame: Legacy9eFrame): Pair<Int, Int>? {
        if (frame.cmd != CMD_ACK || frame.payload.size < 2) return null
        val ackedCmd = frame.payload[0].toInt() and 0xFF
        val status = frame.payload[1].toInt() and 0xFF
        return ackedCmd to status
    }
}
