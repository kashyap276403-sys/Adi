package com.adi.pet

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

class TouchMapTest {
    @Test fun tenSlotsInFirmwareOrder() {
        assertEquals(10, TouchMap.SLOT_IDS.size)
        assertEquals("TOP_SINGLE", TouchMap.SLOT_IDS.first())
        assertEquals("COMBO", TouchMap.SLOT_IDS.last())
        assertEquals(TouchMap.SLOT_IDS.size, TouchMap.SLOT_IDS.toSet().size)
    }

    @Test fun setCommandIsValidated() {
        assertEquals("TMAP:SET:TOP_HOLD:MUSIC_TOGGLE", TouchMap.setCommand("TOP_HOLD", "MUSIC_TOGGLE"))
        assertNull(TouchMap.setCommand("TOP_HOLD", "FLY"))
        assertNull(TouchMap.setCommand("TOP_TRIPLE", "NONE"))
    }

    @Test fun parsesThePetsAnswer() {
        val line = """TMAP:{"v":1,"s":["MOOD_SURPRISED","MOOD_WINK","MOOD_PURR","MOOD_LOOK_LEFT","MOOD_WINK","MOOD_ANGRY","MOOD_LOOK_RIGHT","MOOD_WHISTLE","MOOD_TICKLE","MOOD_TICKLE"]}"""
        val m = TouchMap.parse(line)!!
        assertEquals(10, m.size)
        assertEquals("MOOD_PURR", m[2])
        assertEquals("Purr", TouchMap.label(m[2]))
        assertNull(TouchMap.parse("""TMAP:{"v":1,"s":["A"]}"""))
        assertNull(TouchMap.parse("OK:TMAP"))
        assertNull(TouchMap.parse("TMAP:{broken"))
    }

    @Test fun supportCheck() {
        assertTrue(TouchMap.supported("1.5.0"))
        assertTrue(TouchMap.supported("1.10.2"))
        assertFalse(TouchMap.supported("1.4.0"))
        assertFalse(TouchMap.supported(""))
        assertFalse(TouchMap.supported(null))
    }

    /** The ids in the app must be exactly the ones in the firmware header (skipped when the header is not reachable). */
    @Test fun idsMatchTheFirmwareHeader() {
        val f = listOf("../esp32-firmware/src/touch_mapper.h", "esp32-firmware/src/touch_mapper.h", "../../esp32-firmware/src/touch_mapper.h")
            .map { File(it) }.firstOrNull { it.exists() }
        assumeTrue(f != null)
        val text = f!!.readText()
        fun names(array: String): List<String> {
            val body = Regex("$array\\[[^\\]]*\\]\\s*=\\s*\\{([^}]*)\\}").find(text)!!.groupValues[1]
            return Regex("\"([A-Z_]+)\"").findAll(body).map { it.groupValues[1] }.toList()
        }
        assertEquals(names("TMAP_SLOT_NAMES"), TouchMap.SLOT_IDS)
        assertEquals(names("TMAP_ACTION_NAMES"), TouchMap.ACTIONS.map { it.id })
    }
}
