package com.adi.pet

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TelemetryTest {
    // These strings are real output of the firmware builders (telemetry.h) from the host test.
    private val live = """{"t":1,"bv":4190,"bp":99,"bs":"D","tc":41.5,"mhz":160,"up":123456,"ht":292,"hp":175,"hm":146,"hx":107,"rs":-100,"mtu":247,"wf":"AP","clk":"--:--:--"}"""
    private val io = """{"t":2,"io":19,"tn":[12,3,0],"scr":"HOME","pg":"EYES","md":"IDLE","ct":207,"sl":0,"ol":1}"""
    private val sys = """{"t":3,"fw":"1.3.0","chip":"ESP32-C3","rr":"BROWNOUT","bc":7,"fl":4096,"sk":1464,"fo":1855,"ap":"app0","fsT":128,"fsU":40,"fsF":88,"mac":"AA:BB:CC:DD:EE:FF","ip":"192.168.4.1"}"""

    @Test fun mergesAllPacketKinds() {
        var t = Telemetry()
        t = t.merge(live)!!.merge(io)!!.merge(sys)!!
        assertTrue(t.gotLive && t.gotIo && t.gotSys)
        assertEquals(4190, t.batMv); assertEquals(99, t.batPct); assertEquals("D", t.batState)
        assertEquals(41.5, t.tempC, 0.001); assertEquals(160, t.cpuMhz); assertEquals(123456L, t.upSec)
        assertEquals(292L, t.heapTotalKb); assertEquals(175L, t.heapFreeKb); assertEquals(107L, t.heapMaxBlockKb)
        assertEquals(-100, t.rssi); assertEquals(247, t.mtu); assertEquals("AP", t.wifi)
        assertTrue(t.pin(0x01)); assertTrue(t.pin(0x02)); assertFalse(t.pin(0x04)); assertFalse(t.pin(0x08)); assertTrue(t.pin(0x10))
        assertEquals(12L, t.tapTop); assertEquals(3L, t.tapLeft); assertEquals(0L, t.tapRight)
        assertEquals("EYES", t.page); assertEquals(207, t.contrast); assertFalse(t.asleep); assertTrue(t.oledOk)
        assertEquals("1.3.0", t.fw); assertEquals("BROWNOUT", t.resetReason); assertEquals("app0", t.partition)
        assertEquals(88L, t.fsFreeKb); assertEquals("AA:BB:CC:DD:EE:FF", t.mac)
    }

    @Test fun laterPacketsKeepEarlierData() {
        val t = Telemetry().merge(live)!!.merge(io)!!
        assertEquals(4190, t.batMv)
        assertEquals("EYES", t.page)
    }

    @Test fun filePagesMergeAndShrink() {
        var t = Telemetry()
        t = t.merge("""{"t":4,"p":0,"np":2,"n":5,"f":[["a.txt",10],["boot.bin",1024]]}""")!!
        t = t.merge("""{"t":4,"p":1,"np":2,"n":5,"f":[["b.txt",7]]}""")!!
        assertEquals(listOf("a.txt", "boot.bin", "b.txt"), t.allFiles.map { it.name })
        assertEquals(1024L, t.allFiles[1].size)
        assertEquals(5, t.fileTotal)
        t = t.merge("""{"t":4,"p":0,"np":1,"n":1,"f":[["a.txt",10]]}""")!!
        assertEquals(1, t.allFiles.size)   // page 1 no longer exists
    }

    @Test fun badInputIsNull() {
        assertNull(Telemetry().merge("not json"))
        assertNull(Telemetry().merge("""{"t":9}"""))
        assertNull(Telemetry().merge("{}"))
        assertNotNull(Telemetry().merge("""{"t":4,"p":0,"np":1,"n":0,"f":[]}"""))
    }

    @Test fun thermalBands() {
        assertEquals(Thermal.COOL, Telemetry.thermalOf(49.9))
        assertEquals(Thermal.WARM, Telemetry.thermalOf(50.0))
        assertEquals(Thermal.WARM, Telemetry.thermalOf(65.0))
        assertEquals(Thermal.HOT, Telemetry.thermalOf(65.1))
    }

    @Test fun signalBars() {
        assertEquals(0, Telemetry.rssiBars(0))
        assertEquals(4, Telemetry.rssiBars(-55))
        assertEquals(3, Telemetry.rssiBars(-65))
        assertEquals(2, Telemetry.rssiBars(-75))
        assertEquals(1, Telemetry.rssiBars(-95))
    }

    @Test fun formatting() {
        assertEquals("00:00:00", Telemetry.uptime(0))
        assertEquals("01:02:03", Telemetry.uptime(3723))
        assertEquals("100:00:00", Telemetry.uptime(360000))
        assertEquals("3.92 V", Telemetry.volts(3920))
        assertEquals(0f, Telemetry.frac(5, 0), 0f)
        assertEquals(1f, Telemetry.frac(9, 3), 0f)
        assertEquals(0.5f, Telemetry.frac(1, 2), 0f)
    }

    @Test fun firmwareVersionCheck() {
        assertTrue(Telemetry.fwAtLeast("1.3.0", 1, 3, 0))
        assertTrue(Telemetry.fwAtLeast("1.10.0", 1, 3, 0))
        assertTrue(Telemetry.fwAtLeast("2.0", 1, 3, 0))
        assertFalse(Telemetry.fwAtLeast("1.2.9", 1, 3, 0))
        assertFalse(Telemetry.fwAtLeast("", 1, 3, 0))
        assertFalse(Telemetry.fwAtLeast("abc", 1, 3, 0))
    }
}
