package com.adi.pet

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class AnimTest {
    private fun frameArray(name: String, seed: Int): String {
        val sb = StringBuilder("const unsigned char $name[] PROGMEM = { /* $name */\n")
        for (i in 0 until 1024) sb.append(String.format("0x%02X,", (i + seed) and 0xFF)).append(if (i % 16 == 15) "\n" else " ")
        return sb.append("};\n").toString()
    }

    private fun sampleHeader(): String =
        "// KOLAVERI\n#define FRAME_COUNT 0x02\nconst unsigned short delays[] PROGMEM = {0x10, 0x20};\n" +
            frameArray("frame_0", 0) + frameArray("frame_1", 1) +
            "const unsigned char* const frames[] PROGMEM = {frame_0, frame_1};\n"

    @Test
    fun rowMsbMapsToSsd1306Pages() {
        val src = ByteArray(1024)
        src[0] = 0x80.toByte()      // pixel (0,0)
        src[16] = 0x40              // pixel (1,1)
        src[1023] = 0x01            // pixel (127,63)
        val out = Anim.rowMsbToPages(src)
        assertEquals(1, out[0].toInt() and 1)
        assertEquals(2, out[1].toInt() and 2)
        assertEquals(0x80, out[127 + 7 * 128].toInt() and 0x80)
        assertEquals(3, out.count { it.toInt() != 0 })
    }

    @Test
    fun parsesNamedFramesAndIgnoresOtherTables() {
        val fr = Anim.parseFrames(sampleHeader())
        assertEquals(2, fr.size)
        assertEquals(1, fr[1][0].toInt())
        assertEquals(1023 and 0xFF, fr[0][1023].toInt() and 0xFF)
    }

    @Test
    fun parsesTwoDimensionalArrayWithBinaryLiterals() {
        val sb = StringBuilder("const unsigned char anim[3][1024] PROGMEM = {\n")
        for (f in 0 until 3) {
            sb.append("{")
            for (i in 0 until 1024) sb.append(if (i % 2 == 0) "0b10000000," else "0x01,")
            sb.append("},\n")
        }
        sb.append("};")
        val fr = Anim.parseFrames(sb.toString())
        assertEquals(3, fr.size)
        assertEquals(0x80.toByte(), fr[2][0])
        assertEquals(1.toByte(), fr[2][1])
    }

    @Test
    fun cutsOneFlatArrayIntoFrames() {
        val sb = StringBuilder("const unsigned char all[] = {")
        for (i in 0 until 2048) sb.append("0x7F,")
        sb.append("};")
        assertEquals(2, Anim.parseFrames(sb.toString()).size)
        assertTrue(Anim.parseFrames("int x = {1,2,3};").isEmpty())
    }

    @Test
    fun zipPrefersAnimationHeader() {
        val bos = ByteArrayOutputStream()
        ZipOutputStream(bos).use { z ->
            z.putNextEntry(ZipEntry("KOLAVERI/readme.txt")); z.write("hello {0x01}".toByteArray()); z.closeEntry()
            z.putNextEntry(ZipEntry("KOLAVERI/animation.h")); z.write(sampleHeader().toByteArray()); z.closeEntry()
        }
        val r = Anim.load("KOLAVERI.zip", bos.toByteArray())
        assertNull(r.error)
        assertEquals(2, r.frames.size)
        assertTrue(r.name.endsWith("animation.h"))
        assertEquals(2, Anim.load("animation.h", sampleHeader().toByteArray()).frames.size)
        assertNotNull(Anim.load("broken.zip", byteArrayOf(0x50, 0x4B, 3, 4, 0, 0)).error)
    }

    @Test
    fun invertFlipsEveryBit() {
        assertTrue(Anim.invert(ByteArray(4)).all { it == 0xFF.toByte() })
    }

    private fun zipOf(vararg e: Pair<String, ByteArray>): ByteArray {
        val bos = ByteArrayOutputStream()
        ZipOutputStream(bos).use { z -> for ((n, b) in e) { z.putNextEntry(ZipEntry(n)); z.write(b); z.closeEntry() } }
        return bos.toByteArray()
    }

    private fun arrayText(name: String, fill: Int): String {
        val sb = StringBuilder("const unsigned char $name[] PROGMEM = {")
        for (i in 0 until 1024) sb.append("0x").append(String.format("%02X", fill)).append(',')
        return sb.append("};").toString()
    }

    @Test
    fun zipWithOneFileLikePerFrameIsJoinedInNaturalOrder() {
        val z = zipOf(
            "f/frame10.h" to arrayText("a", 0x10).toByteArray(),
            "f/frame2.h" to arrayText("b", 0x02).toByteArray(),
            "f/frame1.h" to arrayText("c", 0x01).toByteArray()
        )
        val r = Anim.load("x.zip", z)
        assertNull(r.error)
        assertEquals(listOf(1, 2, 16), r.frames.map { it[0].toInt() })
    }

    @Test
    fun decimalDataAndZeros() {
        val sb = StringBuilder("const unsigned char f[] = {")
        for (i in 0 until 1024) sb.append(if (i % 2 == 0) "0," else "255,")
        sb.append("};")
        val f = Anim.parseFrames(sb.toString())
        assertEquals(1, f.size)
        assertEquals(0.toByte(), f[0][0])
        assertEquals(0xFF.toByte(), f[0][1])
    }

    @Test
    fun rawBinFramesWork() {
        val two = ByteArray(2048) { 5 }
        assertEquals(2, Anim.load("a.bin", two).frames.size)
        assertEquals(2, Anim.load("pack.zip", zipOf("frames.bin" to two)).frames.size)
    }

    @Test
    fun emptyResultNamesTheZipContents() {
        val r = Anim.load("pics.zip", zipOf("a.png" to byteArrayOf(1, 2, 3), "b.png" to byteArrayOf(4)))
        assertNotNull(r.error)
        assertTrue(r.error!!.contains("a.png"))
        assertEquals(listOf("a.png", "b.png"), Anim.imageEntries(zipOf("b.png" to byteArrayOf(1), "a.png" to byteArrayOf(2), "x.txt" to byteArrayOf(3))).map { it.first })
    }
}
