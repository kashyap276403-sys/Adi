package com.adi.pet

import java.io.ByteArrayInputStream
import java.util.zip.ZipInputStream

/** Result of loading an animation file: raw 1024-byte frames, or a reason why there are none. */
class AnimLoad(val name: String, val frames: List<ByteArray>, val error: String?, val pageLayout: Boolean = false)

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
                        // a plain decimal 0
                        if (prevOk && stack.isNotEmpty() && (i + 1 >= n || !(text[i + 1].isLetterOrDigit() || text[i + 1] == '_' || text[i + 1] == '.'))) {
                            stack.last().add(0)
                        }
                        i++
                    }
                }
                in '1'..'9' -> {   // plain decimal data, as some converters write it
                    val prevOk = i == 0 || !(text[i - 1].isLetterOrDigit() || text[i - 1] == '_' || text[i - 1] == '.')
                    var j = i
                    var v = 0
                    while (j < n && text[j].isDigit() && j - i < 4) {
                        v = v * 10 + (text[j] - '0')
                        j++
                    }
                    if (prevOk && stack.isNotEmpty() && v <= 255 && (j >= n || !(text[j].isLetter() || text[j] == '_' || text[j] == '.'))) {
                        stack.last().add(v)
                    }
                    while (j < n && (text[j].isLetterOrDigit() || text[j] == '_')) j++   // skip the rest of the token
                    i = if (j > i) j else i + 1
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

    /**
     * Loads a `.zip` or a plain `.h` / text / `.bin` file. In a ZIP, `animation.h` wins; otherwise every source file is read
     * in natural name order (frame2 before frame10) and the frames are joined; raw `.bin` files (a multiple of 1024 bytes)
     * work too. If nothing usable is inside, the error names what the ZIP holds.
     */
    fun load(name: String, data: ByteArray): AnimLoad {
        val isZip = data.size > 4 && data[0] == 'P'.code.toByte() && data[1] == 'K'.code.toByte()
        if (!isZip) {
            if (name.lowercase().endsWith(".bin") && data.size >= FRAME_BYTES && data.size % FRAME_BYTES == 0) {
                return result(name, cutFrames(data))
            }
            return result(name, parseFrames(String(data, Charsets.ISO_8859_1)))
        }
        val srcs = ArrayList<Pair<String, ByteArray>>()
        val bins = ArrayList<Pair<String, ByteArray>>()
        val names = ArrayList<String>()
        try {
            ZipInputStream(ByteArrayInputStream(data)).use { z ->
                while (true) {
                    val e = z.nextEntry ?: break
                    if (e.isDirectory) continue
                    val en = e.name.lowercase()
                    if (en.contains("__macosx/") || en.substringAfterLast('/').startsWith("._")) continue
                    names.add(e.name)
                    val text = en.endsWith(".h") || en.endsWith(".hpp") || en.endsWith(".c") ||
                        en.endsWith(".cpp") || en.endsWith(".ino") || en.endsWith(".txt") || en.endsWith(".inc")
                    val bin = en.endsWith(".bin") || en.endsWith(".raw")
                    if (!text && !bin) continue
                    val bytes = readLimited(z) ?: continue
                    if (text) srcs.add(e.name to bytes) else bins.add(e.name to bytes)
                }
            }
        } catch (e: Exception) {
            return AnimLoad(name, emptyList(), "Could not read the ZIP: ${e.message}")
        }
        // 1. animation.h on its own
        val main = srcs.firstOrNull { it.first.lowercase().endsWith("animation.h") }
        if (main != null) {
            val f = parseFrames(String(main.second, Charsets.ISO_8859_1))
            if (f.isNotEmpty()) return AnimLoad("$name / ${main.first}", f, null)
        }
        // 2. all source files, in name order
        val all = ArrayList<ByteArray>()
        var used = 0
        for ((n, b) in srcs.sortedWith(compareBy(NATURAL) { it.first })) {
            val f = parseFrames(String(b, Charsets.ISO_8859_1))
            if (f.isNotEmpty()) {
                used++
                for (x in f) if (all.size < MAX_FRAMES) all.add(x)
            }
        }
        if (all.isNotEmpty()) return AnimLoad(if (used == 1) name else "$name ($used files)", all, null)
        // 3. raw frame files
        for ((_, b) in bins.sortedWith(compareBy(NATURAL) { it.first })) {
            if (b.size >= FRAME_BYTES && b.size % FRAME_BYTES == 0) for (x in cutFrames(b)) if (all.size < MAX_FRAMES) all.add(x)
        }
        if (all.isNotEmpty()) return AnimLoad(name, all, null)
        val shown = names.take(6).joinToString(", ") + if (names.size > 6) " (+${names.size - 6} more)" else ""
        return AnimLoad(
            name, emptyList(),
            if (names.isEmpty()) "The ZIP is empty"
            else "No 128x64 frames (1024 bytes each) found. The ZIP holds: $shown"
        )
    }

    /** Names that contain numbers sort by the number: frame2 before frame10. */
    val NATURAL: Comparator<String> = Comparator { a, b ->
        var i = 0
        var j = 0
        var r = 0
        while (r == 0 && i < a.length && j < b.length) {
            if (a[i].isDigit() && b[j].isDigit()) {
                var x = i
                while (x < a.length && a[x].isDigit()) x++
                var y = j
                while (y < b.length && b[y].isDigit()) y++
                val na = a.substring(i, x).trimStart('0')
                val nb = b.substring(j, y).trimStart('0')
                r = if (na.length != nb.length) na.length - nb.length else na.compareTo(nb)
                i = x
                j = y
            } else {
                r = a[i].lowercaseChar().compareTo(b[j].lowercaseChar())
                i++
                j++
            }
        }
        if (r != 0) r else (a.length - i) - (b.length - j)
    }

    private fun cutFrames(all: ByteArray): List<ByteArray> {
        val out = ArrayList<ByteArray>()
        var o = 0
        while (o + FRAME_BYTES <= all.size && out.size < MAX_FRAMES) {
            out.add(all.copyOfRange(o, o + FRAME_BYTES))
            o += FRAME_BYTES
        }
        return out
    }

    /** Picture files inside a ZIP (png, jpg, bmp, webp), in natural name order, for the phone to convert. */
    fun imageEntries(data: ByteArray, limit: Int = 600): List<Pair<String, ByteArray>> {
        val out = ArrayList<Pair<String, ByteArray>>()
        try {
            ZipInputStream(ByteArrayInputStream(data)).use { z ->
                while (true) {
                    val e = z.nextEntry ?: break
                    if (e.isDirectory) continue
                    val en = e.name.lowercase()
                    if (en.contains("__macosx/") || en.substringAfterLast('/').startsWith("._")) continue
                    if (!(en.endsWith(".png") || en.endsWith(".jpg") || en.endsWith(".jpeg") || en.endsWith(".bmp") || en.endsWith(".webp"))) continue
                    val b = readLimited(z) ?: continue
                    out.add(e.name to b)
                }
            }
        } catch (e: Exception) {
            return emptyList()
        }
        return out.sortedWith(compareBy(NATURAL) { it.first }).take(limit)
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
