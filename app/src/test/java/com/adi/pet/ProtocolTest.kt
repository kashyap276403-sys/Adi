package com.adi.pet

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProtocolTest {

    @Test
    fun crc32MatchesStandardCheckValue() {
        assertEquals(0xCBF43926L, Proto.crc32("123456789".toByteArray()))
    }

    @Test
    fun frameUsesSsd1306PageLayout() {
        val px = BooleanArray(Proto.W * Proto.H)
        px[0 * Proto.W + 0] = true      // x=0,y=0 -> byte 0 bit 0
        px[9 * Proto.W + 3] = true      // x=3,y=9 -> page 1, byte 128+3, bit 1
        px[63 * Proto.W + 127] = true   // last pixel -> byte 1023 bit 7
        val f = Proto.packFrame(px)
        assertEquals(1024, f.size)
        assertEquals(0x01, f[0].toInt())
        assertEquals(0x02, f[128 + 3].toInt())
        assertEquals(0x80, f[1023].toInt() and 0xFF)
        assertEquals(0, f[1].toInt())
    }

    @Test
    fun streamPacketsCoverTheWholeFrame() {
        val frame = ByteArray(1024) { (it % 251).toByte() }
        val pk = Proto.streamPackets(frame, 7, true, 247)
        assertEquals(5, pk.size)                              // 4 x 240 + 64
        var expectedOffset = 0
        for ((i, p) in pk.withIndex()) {
            assertEquals(7, p[0].toInt())
            val off = (p[1].toInt() and 0xFF) or ((p[2].toInt() and 0xFF) shl 8)
            assertEquals(expectedOffset, off)
            assertEquals(if (i == 0) 1 else 0, p[3].toInt())  // RESET only on the first chunk
            for (k in 4 until p.size) assertEquals(frame[off + k - 4], p[k])
            expectedOffset += p.size - 4
        }
        assertEquals(1024, expectedOffset)
        assertTrue(pk.all { it.size <= 244 })
    }

    @Test
    fun otaBeginLayout() {
        val b = Proto.otaBegin(0x00123456, 0xAABBCCDDL, "1.2.3")
        assertEquals(30, b.size)
        assertEquals(0x01, b[0].toInt())
        assertEquals("ADIO", String(b, 1, 4, Charsets.US_ASCII))
        assertEquals(1, b[5].toInt())
        assertEquals(0x56, b[6].toInt() and 0xFF)
        assertEquals(0x34, b[7].toInt() and 0xFF)
        assertEquals(0x12, b[8].toInt() and 0xFF)
        assertEquals(0x00, b[9].toInt() and 0xFF)
        assertEquals(0xDD, b[10].toInt() and 0xFF)
        assertEquals(0xAA, b[13].toInt() and 0xFF)
        assertEquals("1.2.3", String(b, 14, 5, Charsets.US_ASCII))
        assertEquals(0, b[19].toInt())
    }

    @Test
    fun otaDataHeaderIsLittleEndianSeq() {
        val src = ByteArray(10) { it.toByte() }
        val p = Proto.otaData(0x0102, src, 4, 3)
        assertEquals(5, p.size)
        assertEquals(0x02, p[0].toInt())
        assertEquals(0x01, p[1].toInt())
        assertEquals(4, p[2].toInt())
        assertEquals(6, p[4].toInt())
    }

    @Test
    fun parsesOtaNotifications() {
        val ready = Proto.parseOta(byteArrayOf(0x80.toByte(), 0xEE.toByte(), 0x00, 16))
        assertEquals(OtaMsg.Ready(238, 16), ready)
        val ack = Proto.parseOta(byteArrayOf(0x81.toByte(), 0x08, 0x00, 0x10, 0x00, 0x01, 0x00))
        assertEquals(OtaMsg.Ack(8, 0x00010010L), ack)
        assertEquals(OtaMsg.Error(8), Proto.parseOta(byteArrayOf(0x8E.toByte(), 8)))
        assertEquals(OtaMsg.Nak(300), Proto.parseOta(byteArrayOf(0x8F.toByte(), 0x2C, 0x01)))
        assertEquals(OtaMsg.Done, Proto.parseOta(byteArrayOf(0x82.toByte())))
        assertNull(Proto.parseOta(byteArrayOf()))
        assertNull(Proto.parseOta(byteArrayOf(0x55)))
    }

    @Test
    fun parsesStatusJson() {
        val s = StatusInfo.parse(
            """{"v":"1.0.0","mode":"HOME","mood":"DJ","scr":1,"bat":87,"mv":3987,"wifi":"OFF","ip":"",
               "strm":0,"ota":"idle","heap":187432,"up":123,"mute":1,"lock":0,"tmr":1500,"run":1,
               "clk":"12:34","auth":1}"""
        )
        assertNotNull(s)
        assertEquals("HOME", s!!.mode)
        assertEquals("DJ", s.mood)
        assertEquals(87, s.battery)
        assertEquals(1500L, s.timerSec)
        assertTrue(s.timerRunning)
        assertTrue(s.mute)
        assertTrue(!s.keyLock)
        assertEquals("12:34", s.clock)
        assertTrue(s.screenOn)
        assertTrue(s.authed)
        assertNull(StatusInfo.parse("not json"))
    }

    @Test
    fun parsesStorageJson() {
        val s = StorageInfo.parse(
            """{"flash":{"chip":4194304,"slot":1966080,"sketch":1234567,"sketchFree":731513},
                "heap":{"free":187432,"min":150112},
                "ota":{"active":"app0","standby":"app1","standbyUsed":true,"state":"valid","confirmed":true,"canClean":true},
                "fs":{"ok":true,"total":131072,"used":4096,"free":126976,"files":[{"p":"/notes.txt","s":120}],"more":false}}"""
        )
        assertNotNull(s)
        assertEquals("app1", s!!.standby)
        assertTrue(s.canClean)
        assertEquals(1, s.files.size)
        assertEquals("/notes.txt", s.files[0].path)
        assertEquals(120L, s.files[0].size)
    }
}
