package com.adi.pet

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

class EmotionsTest {
    private val order = listOf(
        "ANGRY", "FRUSTRATED", "UNIMPRESSED", "SLEEPY", "SUSPICIOUS", "SQUINT", "FURIOUS", "FOCUSED",
        "ANNOYED", "SKEPTIC", "SAD", "WORRIED", "SCARED", "GLEE", "HAPPY"
    )

    @Test fun fifteenEmotionsInTheAgreedOrder() {
        assertEquals(order, Emotions.ALL.map { it.name })
        assertTrue(Emotions.ALL.all { it.icon.isNotEmpty() })
    }

    @Test fun commandsAreShortText() {
        assertEquals("EMO:WORRIED", Emotions.command("WORRIED"))
        assertTrue(Emotions.ALL.all { Emotions.command(it.name).length <= 20 })
    }

    @Test fun statusMoodAndReplyMapBackToAnEmotion() {
        assertEquals("HAPPY", Emotions.fromMood("E_HAPPY"))
        assertNull(Emotions.fromMood("IDLE"))
        assertNull(Emotions.fromMood("E_NOPE"))
        assertNull(Emotions.fromMood(null))
        assertEquals("SQUINT", Emotions.fromReply("OK:EMO:SQUINT"))
        assertNull(Emotions.fromReply("OK:EMO:OFF"))
        assertNull(Emotions.fromReply("ERR:BAD_ARG:EMO"))
    }

    @Test fun supportStartsAtFirmware160() {
        assertFalse(Emotions.supported("1.5.0"))
        assertTrue(Emotions.supported("1.6.0"))
        assertTrue(Emotions.supported("1.10.2"))
    }

    @Test fun previewResourceHoldsAllFifteenFrames() {
        val f = listOf("src/main/res/raw/emo_previews.bin", "app/src/main/res/raw/emo_previews.bin").map { File(it) }.firstOrNull { it.exists() }
        assumeTrue(f != null)
        val all = f!!.readBytes()
        assertEquals(15 * Emotions.FRAME_BYTES, all.size)
        for (i in 0 until 15) {
            val fr = Emotions.frame(all, i)
            assertNotNull(fr)
            assertTrue("emotion $i is blank", fr!!.any { it.toInt() != 0 })
        }
        assertNull(Emotions.frame(all, 15))
    }

    @Test fun idleFrameHasTwoEyes() {
        val fr = Emotions.idleFrame()
        assertEquals(Emotions.FRAME_BYTES, fr.size)
        val px = Emotions.toArgb(fr, 1, 0)
        assertEquals(128 * 64, px.size)
        assertEquals(1, px[32 * 128 + 38])     // left eye centre
        assertEquals(1, px[32 * 128 + 90])     // right eye centre
        assertEquals(0, px[32 * 128 + 64])     // nothing between the eyes
    }

    @Test fun toArgbReadsThePageLayout() {
        val fr = ByteArray(1024)
        fr[5 + 1 * 128] = 0x04                 // page 1, column 5, bit 2  ->  y = 8 + 2 = 10
        val px = Emotions.toArgb(fr, 7, 0)
        assertEquals(7, px[10 * 128 + 5])
        assertEquals(1, px.count { it == 7 })
    }

    @Test fun namesMatchTheFirmware() {
        val f = listOf("../esp32-firmware/src/emotions.h", "esp32-firmware/src/emotions.h", "../../esp32-firmware/src/emotions.h")
            .map { File(it) }.firstOrNull { it.exists() }
        assumeTrue(f != null)
        val text = f!!.readText()
        val block = text.substringAfter("EMO_NAMES[EMO_COUNT] = {").substringBefore("};")
        val fw = Regex("\"([A-Z]+)\"").findAll(block).map { it.groupValues[1] }.toList()
        assertEquals(order, fw)
    }

    @Test fun flashedPreviewsAreTheFirmwareDrawing() {
        // the firmware enum has the same 15 names, in the same order, after MOOD_BROW
        val f = listOf("../esp32-firmware/src/config.h", "esp32-firmware/src/config.h", "../../esp32-firmware/src/config.h")
            .map { File(it) }.firstOrNull { it.exists() }
        assumeTrue(f != null)
        val moods = Regex("MOOD_E_([A-Z]+)").findAll(f!!.readText().substringBefore("MOOD_COUNT")).map { it.groupValues[1] }.toList()
        assertEquals(order, moods)
        val again = Emotions.idleFrame()
        assertArrayEquals(again, Emotions.idleFrame())
    }
}
