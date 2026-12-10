package org.nullbadge.app.protocol

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProtocolTest {

    @Test
    fun rcspAuthMatchesLiveVectors() {
        val vectors = listOf(
            "005896EF5B46F70B5DC542101C1AC6E0BF" to "01D039B9A06F5547AA17DAA10B2628AE58",
            "00FFA87732BA4892AFD0B6202EFC5D4D50" to "019D9328DB84CD18671E37E0F8FA65800C",
            "00B113ADEC35AC0C0D554420479DC187BC" to "01B1FCDCAA27BFC1AA429B7CE061B55D31",
            "00F289ACA7A340DB9B69540DE19E1DD081" to "017FEABC143A7A5CD0AEE01BA611C3E4BA"
        )
        for ((inputHex, expectedHex) in vectors) {
            val out = RcspAuth.encryptChallenge(RcspAuth.hexToBytes(inputHex))
            assertArrayEquals(RcspAuth.hexToBytes(expectedHex), out)
        }
    }

    @Test
    fun crc16XmodemMatchesKnownVector() {
        assertEquals(0x31C3, Crc16Xmodem.compute("123456789".toByteArray(Charsets.US_ASCII)))
    }

    @Test
    fun remoteNameEncodingFollows8Dot3AndUtf16Rules() {
        val shortName = RcspCodec.encodeRemoteName("deltest.avi")
        assertEquals(
            "64656C746573742E6176690000",
            shortName.joinToString("") { "%02X".format(it.toInt() and 0xFF) }
        )

        val longName = RcspCodec.encodeRemoteName("v_1796754042948.avi")
        assertEquals('\\'.code.toByte(), longName[0])
        assertEquals('U'.code.toByte(), longName[1])
        assertEquals(0.toByte(), longName[longName.size - 1])
        assertEquals(0.toByte(), longName[longName.size - 2])
    }

    @Test
    fun parseBagAndRootFileStructs() {
        val rootBytes = RcspAuth.hexToBytes("0A00000002000103424147")
        val root = RcspCodec.parseFileStructs(rootBytes)
        assertEquals(1, root.size)
        assertEquals("BAG", root[0].name)
        assertEquals(false, root[0].isFile)
        assertEquals(2, root[0].cluster)
        assertEquals(2, root[0].devIndex)

        val playPayload = RcspCodec.buildBrowsePayload(listOf(3), type = 1)
        assertEquals(
            "010A000100000002000400000003",
            playPayload.joinToString("") { "%02X".format(it.toInt() and 0xFF) }
        )
    }

    @Test
    fun parseLegacyC7FreeMemAndDelPayload() {
        val c7Raw = RcspAuth.hexToBytes("9EC800C70D000168016801700170013C030000")
        val frame = Legacy9eCodec.parse(c7Raw)
        assertNotNull(frame)
        assertEquals(Legacy9eCodec.CMD_BADGE_INFO_RSP, frame!!.cmd)
        val info = Legacy9eCodec.parseBadgeInfoSub1(frame.payload)
        assertNotNull(info)
        assertEquals(360, info!!.width)
        assertEquals(368, info.pictureWidth)
        assertEquals(828, info.freeMemKb)

        val delPkt = RcspCodec.packCmd(
            RcspCodec.OP_DEL_DEV_FILE,
            0x32,
            RcspCodec.buildDeleteFilePayload(cluster = 313)
        )
        assertEquals(
            "FEDCBA" + "C01F000B" + "32" + "01000000020100000139" + "EF",
            delPkt.joinToString("") { "%02X".format(it.toInt() and 0xFF) }
        )

        val battFrame = Legacy9eCodec.parse(RcspAuth.hexToBytes("9E7B312702000021"))
        assertNotNull(battFrame)
        assertEquals(Legacy9eCodec.CMD_BATTERY, battFrame!!.cmd)
        val batt = Legacy9eCodec.parseBattery(battFrame.payload)
        assertNotNull(batt)
        assertEquals(33, batt!!.percent)
        assertEquals(false, batt.isCharging)

        val charging = Legacy9eCodec.parseBattery(byteArrayOf(0x01, 0x64))
        assertNotNull(charging)
        assertEquals(100, charging!!.percent)
        assertEquals(true, charging.isCharging)

        val dcPkt = Legacy9eCodec.pack(
            cmd = Legacy9eCodec.CMD_SET_SEND_FILE_TYPE,
            payload = byteArrayOf(Legacy9eCodec.FILE_TYPE_BADGE.toByte()),
            serial = 2
        )
        assertEquals(
            "9EFB12DC01000C",
            dcPkt.joinToString("") { "%02X".format(it.toInt() and 0xFF) }
        )

        val dcAck = Legacy9eCodec.parse(RcspAuth.hexToBytes("9EEE11FF0200DC00"))
        assertNotNull(dcAck)
        assertEquals(Legacy9eCodec.CMD_SET_SEND_FILE_TYPE to 0, Legacy9eCodec.parseAckResponse(dcAck!!))
    }

    @Test
    fun qrMacParserExtractsMacFromRawOrUrl() {
        assertEquals("48:85:00:01:BB:47", org.nullbadge.app.ble.QrMacParser.extractMac("48:85:00:01:BB:47"))
        assertEquals(
            "48:85:00:01:BB:47",
            org.nullbadge.app.ble.QrMacParser.extractMac("https://zrun.example/app?mac=48850001bb47&name=E87")
        )
        assertEquals(
            "48:85:00:01:BB:47",
            org.nullbadge.app.ble.QrMacParser.extractMac("E87|48-85-00-01-bb-47")
        )
        assertEquals(null, org.nullbadge.app.ble.QrMacParser.extractMac("hello world"))
    }

    @Test
    fun qrTrackerMathMapsCenteredSensorQuadToCenteredScreenQuad() {
        // Centered 100x100 square around (320, 240) in 640x480 rotated 90 deg onto 1080x2400 portrait
        val quad = org.nullbadge.app.ui.screens.QrTrackerMath.mapFinderPointsToScreenQuad(
            bottomLeft = 270f to 290f,
            topLeft = 270f to 190f,
            topRight = 370f to 190f,
            cropOffsetX = 0,
            cropOffsetY = 0,
            imgWidth = 640,
            imgHeight = 480,
            sensorRotationDeg = 90,
            viewWidth = 1080f,
            viewHeight = 2400f,
            expansionFactor = 1.0f
        )
        assertEquals(4, quad.size)
        val avgX = quad.sumOf { it.x.toDouble() } / 4.0
        val avgY = quad.sumOf { it.y.toDouble() } / 4.0
        assertEquals(540.0, avgX, 1.0)
        assertEquals(1200.0, avgY, 1.0)
    }

    @Test
    fun blePermissionGuardRejectsEmptyDoubleTapResultWhenUnchecked() {
        assertEquals(
            false,
            org.nullbadge.app.shouldProceedAfterBlePermissionResult(
                results = emptyMap(),
                hasAllPermissionsNow = false
            )
        )
        assertEquals(
            false,
            org.nullbadge.app.shouldProceedAfterBlePermissionResult(
                results = mapOf("android.permission.BLUETOOTH_SCAN" to false),
                hasAllPermissionsNow = false
            )
        )
        assertEquals(
            true,
            org.nullbadge.app.shouldProceedAfterBlePermissionResult(
                results = mapOf(
                    "android.permission.BLUETOOTH_SCAN" to true,
                    "android.permission.BLUETOOTH_CONNECT" to true
                ),
                hasAllPermissionsNow = true
            )
        )
    }

    @Test
    fun badgeAdvertisementMatcherMatchesRcspUuidAndBadgeNames() {
        assertEquals(
            true,
            org.nullbadge.app.ble.isCompatibleBadgeAdvertisement(
                name = "Unknown Device",
                serviceUuids = listOf("0000ae00-0000-1000-8000-00805f9b34fb")
            )
        )
        assertEquals(
            true,
            org.nullbadge.app.ble.isCompatibleBadgeAdvertisement(
                name = "Smart Badge 2",
                serviceUuids = emptyList()
            )
        )
        assertEquals(
            false,
            org.nullbadge.app.ble.isCompatibleBadgeAdvertisement(
                name = "Living Room Speaker",
                serviceUuids = listOf("0000180d-0000-1000-8000-00805f9b34fb")
            )
        )
    }

    @Test
    fun resolveConfigForHardwareAppliesValidScreenDimensionsOnly() {
        val base = org.nullbadge.app.media.EncodeConfig(width = 368, height = 368)
        val badge128 = BadgeHardwareInfo(240, 240, 128, 128, 512)
        val resolved = org.nullbadge.app.ui.resolveConfigForHardware(base, badge128)
        assertEquals(128, resolved.width)
        assertEquals(128, resolved.height)

        val invalidZero = BadgeHardwareInfo(0, 0, 0, 0, 512)
        val fallback = org.nullbadge.app.ui.resolveConfigForHardware(base, invalidZero)
        assertEquals(368, fallback.width)
        assertEquals(368, fallback.height)
    }

    @Test
    fun formatBadgeDiagnosticsIncludesDeviceReasonAndServices() {
        val text = org.nullbadge.app.ble.formatBadgeDiagnostics(
            org.nullbadge.app.ble.UnsupportedBadgeInfo(
                address = "11:22:33:44:55:66",
                deviceName = "My Watch",
                reason = "Not a compatible Smart Badge",
                detail = "Missing JieLi RCSP service (0xAE00).",
                discoveredServices = listOf("0000180d-0000-1000-8000-00805f9b34fb", "0000180f-0000-1000-8000-00805f9b34fb"),
                sdkName = "AC701"
            )
        )
        assertTrue(text.contains("My Watch (11:22:33:44:55:66)"))
        assertTrue(text.contains("Not a compatible Smart Badge"))
        assertTrue(text.contains("Missing JieLi RCSP service"))
        assertTrue(text.contains("SDK/Target: AC701"))
        assertTrue(text.contains("GATT Services (2): 0000180d"))
    }

    @Test
    fun rcspAuthFilterRejectsDelayedRcspControlPackets() {
        // Delayed OP_AUTH_RESET (0x06) RCSP response frame starts with FE DC BA
        val rcspResetRsp = RcspCodec.packRsp(RcspCodec.OP_AUTH_RESET, sn = 1, status = 0)
        assertEquals(false, org.nullbadge.app.ble.isRawRcspAuthPacket(rcspResetRsp))

        // Valid 17-byte host/badge challenge or encrypted reply
        val chal = ByteArray(17).apply { this[0] = 0x00 }
        val reply = ByteArray(17).apply { this[0] = 0x01 }
        val pass = byteArrayOf(0x02) + "pass".toByteArray(Charsets.US_ASCII)
        assertTrue(org.nullbadge.app.ble.isRawRcspAuthPacket(chal))
        assertTrue(org.nullbadge.app.ble.isRawRcspAuthPacket(reply))
        assertTrue(org.nullbadge.app.ble.isRawRcspAuthPacket(pass))
    }

    @Test
    fun legacyAndRcspParsersRejectCorruptChecksumsTrailingJunkAndTruncatedData() {
        val validC7 = RcspAuth.hexToBytes("9EC800C70D000168016801700170013C030000")
        assertNotNull(Legacy9eCodec.parse(validC7))

        val badChecksum = validC7.copyOf().apply { this[1] = (this[1].toInt() xor 0xFF).toByte() }
        assertNull(Legacy9eCodec.parse(badChecksum))

        val trailingByte = validC7 + byteArrayOf(0x00)
        assertNull(Legacy9eCodec.parse(trailingByte))

        val dcAck = Legacy9eCodec.parse(RcspAuth.hexToBytes("9EEE11FF0200DC00"))
        assertNotNull(dcAck)
        assertEquals(2, dcAck!!.serial)

        // Valid RCSP packet parses cleanly; trailing garbage or truncated OP_DATA returns null
        val delPkt = RcspCodec.packCmd(RcspCodec.OP_DEL_DEV_FILE, 0x32, RcspCodec.buildDeleteFilePayload(313))
        assertNotNull(RcspCodec.parsePacket(delPkt))
        assertNull(RcspCodec.parsePacket(delPkt + byteArrayOf(0x00)))

        // Truncated OP_DATA (paramLen = 1: only sn, missing xmOp)
        val truncatedData = byteArrayOf(
            0xFE.toByte(), 0xDC.toByte(), 0xBA.toByte(),
            0x80.toByte(), RcspCodec.OP_DATA.toByte(), 0x00, 0x01, 0x05, 0xEF.toByte()
        )
        assertNull(RcspCodec.parsePacket(truncatedData))
    }

    @Test
    fun manualMacValidatorAcceptsStrictHexColonFormatOnly() {
        assertTrue(org.nullbadge.app.ui.screens.isValidMacAddress("AA:BB:CC:DD:EE:FF"))
        assertTrue(org.nullbadge.app.ui.screens.isValidMacAddress(" 48:85:00:01:bb:47 "))
        assertFalse(org.nullbadge.app.ui.screens.isValidMacAddress("12345678901234567"))
        assertFalse(org.nullbadge.app.ui.screens.isValidMacAddress("ZZ:BB:CC:DD:EE:FF"))
        assertFalse(org.nullbadge.app.ui.screens.isValidMacAddress("AA:BB:CC:DD:EE"))
    }
}
