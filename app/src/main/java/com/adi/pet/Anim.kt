package com.adi.pet

import java.io.ByteArrayInputStream
import java.util.zip.ZipInputStream

/** Result of loading an animation file: raw 1024-byte frames, or a reason why there are none. */
class AnimLoad(val name: String, val frames: List<ByteArray>, val error: String?)

object Anim {
    const val FRAME_BYTES = 1024
    private const val MAX_ENTRY = 64 * 1024 * 1024
    private const val MAX_FRAMES = 6000

    /**
     * Pulls every innermost `{ ... }` group of numbers out of C source. A group of exactly 1024 values is one frame,
     * which covers `const unsigned char frame_0[] PROGMEM = {...};` and `[][1024] = {{...},{...}}` alike.
     * Comments are skipped, numbers may be 0x.. hex or 0b.. binary. If no group has exactly 1024 values but one
     * holds a multiple of 1024, that group is cut into frames.
     */
    fun parseFrames(text: String): List<ByteArray> {
        val frames = ArrayList<ByteArray>()
        val stack = ArrayList<GrowBuf>()
        var biggest: GrowBuf? = null
        var i = 0
        val n = text.length
        while (i < n) {
            val c = text[i]
            if (c == '/' && i + 1 < n && text[i + 1] == '/') {
                while (i < n && text[i] != '\n') i++
                continue
            }
            if (c == '/' && i + 1 < n && text[i + 1] == '*') {
                val end = text.indexOf("*/", i + 2)
                i = if (end < 0) n else end + 2
                continue
            }
            when (c) {
                '{' -> {
                    stack.lastOrNull()?.hasChild = true
                    stack.add(GrowBuf())
                    i++
                }
                '}' -> {
                    if (stack.isNotEmpty()) {
                        val g = stack.removeAt(stack.size - 1)
                        if (!g.hasChild) {
                            if (g.size == FRAME_BYTES) {
                                if (frames.size < MAX_FRAMES) frames.add(g.toArray())
                            } else if (g.size > (biggest?.size ?: 0)) {
                                biggest = g
                            }
                        }
                    }
                    i++
                }
                '0' -> {
                    val prevOk = i == 0 || !(text[i - 1].isLetterOrDigit() || text[i - 1] == '_')
                    if (prevOk && stack.isNotEmpty() && i + 1 < n && (text[i + 1] == 'x' || text[i + 1] == 'X')) {
                        var j = i + 2
                        var v = 0
                        var digits = 0
                        while (j < n && digits < 8 && Character.digit(text[j], 16) >= 0) {
                            v = (v shl 4) or Character.digit(text[j], 16)
                            j++
                            digits++
                        }
                        if (digits > 0) stack.last().add(v and 0xFF)
                        i = j
                    } else if (prevOk && stack.isNotEmpty() && i + 1 < n && (text[i + 1] == 'b' || text[i + 1] == 'B')) {
                        var j = i + 2
                        var v = 0
                        var digits = 0
                        while (j < n && (text[j] == '0' || text[j] == '1') && digits < 32) {
                            v = (v shl 1) or (text[j] - '0')
                            j++
                            digits++
                        }
                        if (digits > 0) stack.last().add(v and 0xFF)
                        i = j
                    } else {
                        i++
                    }
                }
                else -> i++
            }
        }
        if (frames.isEmpty()) {
            val b = biggest
            if (b != null && b.size >= FRAME_BYTES && b.size % FRAME_BYTES == 0) {
                val all = b.toArray()
                var o = 0
                while (o + FRAME_BYTES <= all.size && frames.size < MAX_FRAMES) {
                    frames.add(all.copyOfRange(o, o + FRAME_BYTES))
                    o += FRAME_BYTES
                }
            }
        }
        return frames
    }

    /** Row-major, MSB first (Adafruit drawBitmap / image2cpp "horizontal") to the SSD1306 page layout the stream uses. */
    fun rowMsbToPages(src: ByteArray): ByteArray {
        val out = ByteArray(FRAME_BYTES)
        for (y in 0 until Proto.H) {
            for (xb in 0 until Proto.W / 8) {
                val b = src[y * (Proto.W / 8) + xb].toInt() and 0xFF
                if (b == 0) continue
                for (k in 0 until 8) {
                    if (b and (0x80 shr k) != 0) {
                        val x = xb * 8 + k
                        val idx = x + (y / 8) * Proto.W
                        out[idx] = (out[idx].toInt() or (1 shl (y % 8))).toByte()
                    }
                }
            }
        }
        return out
    }

    fun invert(frame: ByteArray): ByteArray = ByteArray(frame.size) { (frame[it].toInt() xor 0xFF).toByte() }

    /** Loads a `.zip` (first usable source file inside, `animation.h` preferred) or a plain `.h` / text file. */
    fun load(name: String, data: ByteArray): AnimLoad {
        val isZip = data.size > 4 && data[0] == 'P'.code.toByte() && data[1] == 'K'.code.toByte()
        if (!isZip) return result(name, parseFrames(String(data, Charsets.ISO_8859_1)))
        var best: Pair<String, ByteArray>? = null
        var firstSrc: Pair<String, ByteArray>? = null
        try {
            ZipInputStream(ByteArrayInputStream(data)).use { z ->
                while (true) {
                    val e = z.nextEntry ?: break
                    if (e.isDirectory) continue
                    val en = e.name.lowercase()
                    val usable = en.endsWith(".h") || en.endsWith(".hpp") || en.endsWith(".c") ||
                        en.endsWith(".cpp") || en.endsWith(".ino") || en.endsWith(".txt")
                    if (!usable) continue
                    val bytes = readLimited(z)
                    if (bytes == null) continue
                    if (en.endsWith("animation.h")) {
                        best = e.name to bytes
                        break
                    }
                    if (firstSrc == null) firstSrc = e.name to bytes
                }
            }
        } catch (e: Exception) {
            return AnimLoad(name, emptyList(), "Could not read the ZIP: ${e.message}")
        }
        val pick = best ?: firstSrc ?: return AnimLoad(name, emptyList(), "No .h file found inside the ZIP")
        return result("$name / ${pick.first}", parseFrames(String(pick.second, Charsets.ISO_8859_1)))
    }

    private fun result(name: String, frames: List<ByteArray>): AnimLoad =
        if (frames.isEmpty()) AnimLoad(name, frames, "No 1024-byte frames found (128x64, 1 bit per pixel)")
        else AnimLoad(name, frames, null)

    private fun readLimited(z: ZipInputStream): ByteArray? {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(65536)
        var total = 0
        while (true) {
            val r = z.read(buf)
            if (r < 0) break
            total += r
            if (total > MAX_ENTRY) return null
            out.write(buf, 0, r)
        }
        return out.toByteArray()
    }

    private class GrowBuf {
        var data = ByteArray(1024)
        var size = 0
        var hasChild = false
        fun add(v: Int) {
            if (size == data.size) data = data.copyOf(size * 2)
            data[size++] = v.toByte()
        }
        fun toArray(): ByteArray = data.copyOf(size)
    }
}
