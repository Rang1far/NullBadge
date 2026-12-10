package org.nullbadge.app.protocol

/**
 * Pure Kotlin port of JieLi libjl_auth.so mutual authentication cipher.
 * Verified against E87 hardware and btsnoop_hci.log captures.
 */
object RcspAuth {
    private val RO_TABLE = hexToBytes(
        "77f156247e471b86bd708e1e3b731603" + "64ac285ac9b337c50a10b7a3bab19746" +
            "3d05dc666ef69af80d589567c6aaabec" + "a0689b96d4ebbf434936e96a89d8c38a" +
            "946399bc7bbec122bb5c71d51f92575d" + "8f44411d51e64017fbfd193234b8612a" +
            "ca236fda39f7a2017fd631e7de8004dd" + "2c5982afa8e00fcda1123e30d11cd03a" +
            "33722e4f9002130675ce87c2efb2ad7d" + "3815e1529f7a6c2f27c4e281a9cf8dc0" +
            "d7dfff6076148c5e5509e408c74220fc" + "d25091d94c629ee8b9a6f91a00210bfa" +
            "359c4e4b6948cb0ec8a45bea8407b418" + "f4ae6bdba7cc3f8b4a0c3c25e5544d45" +
            "83ed11f0b05393f27426b59d6d7cf32d" + "f156247e471b86bd708e1e3b731603b6" +
            "ac285ac9b337c50a10b7a3bab1974688"
    )

    private val S1 = hexToBytes(
        "012de293be4515ae780387a4b838cf3f08670994eb26a86bbd18341bbbbf72f7" +
            "4035489c512f3b55e3c09fd8d3f38db1ffa73edc8677d7a611fbf4ba92916483" +
            "f133efda2cb5b22b88d199cb8c841d14819771ca5fa38b573c82c4525c1ce8a0" +
            "04b4854af61354b6df0c1a8edee039fc209b244ea9989eabf260d06ceafac7d9" +
            "00d41f6e43bcec5389fe7a5d49c932c2f99af86d16db599644e9cde646428f0a" +
            "c1ccb965b0d2c6ac1e4162292e0e7450025ac3257b8a2a5bf0060d476f709d7e" +
            "10ce1227d54c4fd679306836757de4ed806a9037a25e76aac57f3dafa5e51961" +
            "fd4d7cb70beead4b22f5e7732321c805e166ddb3586963560fa1319517073a28"
    )

    private val S2 = hexToBytes(
        "8000b00960efb9fd10129fe469baadf8c038c2654f0694fc19de6a1b5d4ea882" +
            "70ede8ec72b315c3ffabb6474401ac25c9fa8e411a21cbd30d6efe2658da320f" +
            "20a99d8498059cbb228c63e7c5e173c6af245b876627f757f496b1b75c8bd554" +
            "79dfaaf63ea3f111caf5d1177b9383bcbd521eebaeccd63508c88ab4e2cdbfd9" +
            "d050593f4d62340a4888b5564c2e6b9ed23d3c0313fb9751754a917123be762a" +
            "5ff9d4550bdc37311674d777a7e607dba42f46f3614567e30ca23b1c8518041d" +
            "29a08fb25ad8a67eee8d534ba19ac10e7a49a52c81c4c7362b7f439533f26c68" +
            "6df00228cedd9bea5e997c1486cfe542b840782d3ae9641f92907d396fe08930"
    )

    private val K6_DEFAULT = hexToBytes("112233332211")
    private val K16_DEFAULT = hexToBytes("06775f87918dd423005df1d8cf0c142b")

    private val S1_INDICES = intArrayOf(0, 3, 4, 7, 8, 11, 12, 15)
    private val S2_INDICES = intArrayOf(1, 2, 5, 6, 9, 10, 13, 14)

    private fun u(b: Byte): Int = b.toInt() and 0xFF

    private fun keySchedule(key16: ByteArray): IntArray {
        val sched = IntArray(0x110)
        val s = IntArray(17)
        var w11 = 0
        for (i in 0 until 16) {
            val v = u(key16[i])
            sched[i] = v
            s[i] = v
            w11 = w11 xor v
        }
        for (r in 0 until 16) {
            w11 = ((w11 shl 3) or (w11 ushr 5)) and 0xFF
            for (i in 0 until 16) {
                s[i] = ((s[i] shl 3) or (s[i] ushr 5)) and 0xFF
            }
            s[16] = w11
            var x16 = r + 1
            val base = 0x1F + 16 * r
            for (j in 0 until 16) {
                sched[16 + 16 * r + j] = (u(RO_TABLE[base - j]) + s[x16]) and 0xFF
                x16 = if (x16 > 15) 0 else x16 + 1
            }
        }
        return sched
    }

    private fun mixLayer(b: IntArray) {
        val w16In = b[0]; val w17In = b[1]; val w3In0 = b[2]; val w4In0 = b[3]
        val w6In0 = b[4]; val w20In = b[5]; val w21In0 = b[6]; val w22In0 = b[7]
        val w3In1 = b[8]; val w4In1 = b[9]; val w6In1 = b[10]; val w21In1 = b[11]
        val w22In1 = b[12]; val w26In = b[13]; val w3In2 = b[14]; val w4In2 = b[15]

        var w7 = w17In + (w16In shl 1)
        var w16 = w17In + w16In
        var w17 = w4In0 + (w3In0 shl 1)
        var w5 = w4In0 + w3In0
        val w19Init = w20In + (w6In0 shl 1)
        var w23 = w20In + w6In0
        var w24 = w22In0 + (w21In0 shl 1)
        var w25 = w22In0 + w21In0
        var w20 = w4In1 + (w3In1 shl 1)
        var w27 = w4In1 + w3In1
        var w30 = w26In + (w22In1 shl 1)
        val w26 = w26In + w22In1
        var w8 = w4In2 + (w3In2 shl 1)
        var w22 = w4In2 + w3In2

        var w1 = w5 + (w19Init shl 1)
        val w28Init = w21In1 + (w6In1 shl 1)
        var w21 = w21In1 + w6In1
        val w4 = w22 + (w30 shl 1)
        val w6 = w21 + (w20 shl 1)
        val w3 = w21 + w20
        w21 = w22 + w30
        w30 = w26 + (w8 shl 1)
        var w13 = w28Init + w27
        w20 = w23 + (w24 shl 1)
        w23 = w24 + w23
        w24 = w25 + w7
        w22 = w16 + (w17 shl 1)
        var w2 = w13 + (w30 shl 1)
        w7 = w25 + (w7 shl 1)
        w25 = w24 + w1
        w27 += (w28Init shl 1)
        w5 = w19Init + w5
        w8 += w26
        val w28 = w25 + (w2 shl 1)
        val w2Out1 = w2 + w25
        w25 = w23 + (w6 shl 1)
        b[1] = w2Out1 and 0xFF
        w2 = w21 + w22
        w16 = w17 + w16
        var w19 = w2 + (w25 shl 1)
        w2 += w25
        w17 = w8 + w27
        b[3] = w2 and 0xFF
        w2 = w5 + (w7 shl 1)
        w1 = w24 + (w1 shl 1)
        b[2] = w19 and 0xFF
        w13 += w30
        w8 += (w27 shl 1)
        w19 = w17 + (w2 shl 1)
        w17 += w2
        w2 = w16 + (w20 shl 1)
        b[5] = w17 and 0xFF
        w17 = w4 + w3
        w16 += w20
        b[4] = w19 and 0xFF
        w19 = w17 + (w2 shl 1)
        w17 += w2
        w2 = w21 + (w22 shl 1)
        b[7] = w17 and 0xFF
        w17 = w13 + (w1 shl 1)
        w13 += w1
        w1 = w6 + w23
        b[9] = w13 and 0xFF
        w13 = w1 + (w2 shl 1)
        b[8] = w17 and 0xFF
        w17 = w2 + w1
        b[10] = w13 and 0xFF
        w13 = w16 + (w8 shl 1)
        w8 += w16
        w16 = w3 + (w4 shl 1)
        b[13] = w8 and 0xFF
        w8 = w7 + w5
        b[12] = w13 and 0xFF
        w13 = w8 + (w16 shl 1)
        w8 += w16
        b[0] = w28 and 0xFF
        b[6] = w19 and 0xFF
        b[11] = w17 and 0xFF
        b[15] = w8 and 0xFF
        b[14] = w13 and 0xFF
    }

    private fun cipher16cc(buf: IntArray, sched: IntArray, mode: Int) {
        val orig = buf.copyOf()
        var x15 = 0
        for (r in 0 until 8) {
            if ((mode and 0xFF) != 0 && r == 2) {
                for (i in 0 until 16) {
                    buf[i] = if (((0x9999 ushr i) and 1) != 0) {
                        (buf[i] xor orig[i]) and 0xFF
                    } else {
                        (buf[i] + orig[i]) and 0xFF
                    }
                }
            }
            for (i in 0 until 16) {
                buf[i] = if (((0x9999 ushr i) and 1) != 0) {
                    (buf[i] xor sched[x15 + i]) and 0xFF
                } else {
                    (buf[i] + sched[x15 + i]) and 0xFF
                }
            }
            for (i in S1_INDICES) buf[i] = u(S1[buf[i]])
            for (i in S2_INDICES) buf[i] = u(S2[buf[i]])
            for (i in 0 until 16) {
                val kb = sched[x15 + 16 + i]
                buf[i] = if (((0x9999 ushr i) and 1) != 0) {
                    (buf[i] + kb) and 0xFF
                } else {
                    (buf[i] xor kb) and 0xFF
                }
            }
            x15 += 0x20
            mixLayer(buf)
        }
        for (i in 0 until 16) {
            val kb = sched[0x100 + i]
            buf[i] = if (((0x9999 ushr i) and 1) != 0) {
                (buf[i] xor kb) and 0xFF
            } else {
                (buf[i] + kb) and 0xFF
            }
        }
    }

    fun encryptChallenge(
        pkt17: ByteArray,
        k6: ByteArray = K6_DEFAULT,
        k16: ByteArray = K16_DEFAULT
    ): ByteArray {
        require(pkt17.size == 17 && pkt17[0] == 0x00.toByte()) {
            "Expected 17-byte challenge starting with 0x00"
        }
        val chal = IntArray(16) { u(pkt17[it + 1]) }
        val out = chal.copyOf()
        cipher16cc(out, keySchedule(k16), 0)
        for (i in 0 until 16) {
            out[i] = (u(k6[i % 6]) + (out[i] xor chal[i])) and 0xFF
        }
        val k2 = ByteArray(16)
        k2[0] = ((u(k16[0]) - 0x17) and 0xFF).toByte()
        k2[1] = ((u(k16[1]) xor 0xE5) and 0xFF).toByte()
        k2[2] = ((u(k16[2]) - 0x21) and 0xFF).toByte()
        k2[3] = ((u(k16[3]) xor 0xC1) and 0xFF).toByte()
        k2[4] = ((u(k16[4]) - 0x4D) and 0xFF).toByte()
        k2[5] = ((u(k16[5]) xor 0xA7) and 0xFF).toByte()
        k2[6] = ((u(k16[6]) - 0x6B) and 0xFF).toByte()
        k2[7] = ((u(k16[7]) xor 0x83) and 0xFF).toByte()
        k2[8] = ((u(k16[8]) xor 0xE9) and 0xFF).toByte()
        k2[9] = ((u(k16[9]) - 0x1B) and 0xFF).toByte()
        k2[10] = ((u(k16[10]) xor 0xDF) and 0xFF).toByte()
        k2[11] = ((u(k16[11]) - 0x3F) and 0xFF).toByte()
        k2[12] = ((u(k16[12]) xor 0xB3) and 0xFF).toByte()
        k2[13] = ((u(k16[13]) - 0x59) and 0xFF).toByte()
        k2[14] = ((u(k16[14]) xor 0x95) and 0xFF).toByte()
        k2[15] = ((u(k16[15]) - 0x7D) and 0xFF).toByte()
        cipher16cc(out, keySchedule(k2), 1)
        return ByteArray(17).also { res ->
            res[0] = 0x01
            for (i in 0 until 16) res[i + 1] = out[i].toByte()
        }
    }

    internal fun hexToBytes(hex: String): ByteArray {
        val len = hex.length
        return ByteArray(len / 2) { i ->
            hex.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
    }
}
