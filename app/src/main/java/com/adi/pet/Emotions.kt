package com.adi.pet

/**
 * The 15 built-in emotions of firmware 1.6.0. They are switched with a short text command (EMO:HAPPY), no picture data
 * goes over the air, so the face changes at once. The order is the firmware's order (emotions.h).
 */
object Emotions {
    class Emo(val name: String, val icon: String)

    val ALL: List<Emo> = listOf(
        Emo("ANGRY", "\uD83D\uDE20"), Emo("FRUSTRATED", "\uD83D\uDE24"), Emo("UNIMPRESSED", "\uD83D\uDE11"),
        Emo("SLEEPY", "\uD83D\uDE34"), Emo("SUSPICIOUS", "\uD83E\uDD28"), Emo("SQUINT", "\uD83D\uDE16"),
        Emo("FURIOUS", "\uD83E\uDD2C"), Emo("FOCUSED", "\uD83E\uDDD0"), Emo("ANNOYED", "\uD83D\uDE12"),
        Emo("SKEPTIC", "\uD83E\uDD14"), Emo("SAD", "\uD83D\uDE22"), Emo("WORRIED", "\uD83D\uDE1F"),
        Emo("SCARED", "\uD83D\uDE31"), Emo("GLEE", "\uD83D\uDE04"), Emo("HAPPY", "\uD83D\uDE0A")
    )

    const val OFF = "EMO:OFF"
    const val BOOT = "BOOT"
    const val FRAME_BYTES = 1024
    const val MIN_FW = "1.6.0"

    fun command(name: String): String = "EMO:$name"

    fun indexOf(name: String?): Int = ALL.indexOfFirst { it.name.equals(name, ignoreCase = true) }

    /** The status "mood" of an emotion is "E_HAPPY"; any other mood (IDLE, SLEEP, ...) is not one of the 15. */
    fun fromMood(mood: String?): String? {
        if (mood == null || !mood.startsWith("E_")) return null
        val n = mood.substring(2)
        return if (indexOf(n) >= 0) n else null
    }

    /** "OK:EMO:HAPPY" -> HAPPY. */
    fun fromReply(text: String): String? {
        if (!text.startsWith("OK:EMO:")) return null
        val n = text.substring(7)
        return if (indexOf(n) >= 0) n.uppercase() else null
    }

    /** Firmware 1.6.0 or newer understands EMO:, BOOT and BRIGHT:. */
    fun supported(version: String): Boolean = Telemetry.fwAtLeast(version, 1, 6, 0)

    /** The settled picture of emotion [idx] out of the 15 x 1024 byte resource (what the OLED shows). */
    fun frame(all: ByteArray, idx: Int): ByteArray? {
        if (idx < 0 || (idx + 1) * FRAME_BYTES > all.size) return null
        return all.copyOfRange(idx * FRAME_BYTES, (idx + 1) * FRAME_BYTES)
    }

    /** Plain idle eyes (what the pet shows when no emotion is held), same size as the firmware's idle face. */
    fun idleFrame(): ByteArray {
        val out = ByteArray(FRAME_BYTES)
        for (cx in intArrayOf(38, 90)) {
            val w = 28
            val h = 30
            val r = 8
            for (y in 0 until h) for (x in 0 until w) {
                val dx = if (x < r) r - x - 1 else if (x >= w - r) x - (w - r) else -1
                val dy = if (y < r) r - y - 1 else if (y >= h - r) y - (h - r) else -1
                val inside = !(dx >= 0 && dy >= 0 && (dx * dx + dy * dy) >= r * r)
                if (!inside) continue
                val px = cx - w / 2 + x
                val py = 32 - h / 2 + y
                val i = px + (py / 8) * 128
                out[i] = (out[i].toInt() or (1 shl (py % 8))).toByte()
            }
        }
        return out
    }

    /** SSD1306 page layout (1024 bytes) -> ARGB pixels, 128 x 64. */
    fun toArgb(frame: ByteArray, on: Int, off: Int): IntArray {
        val px = IntArray(128 * 64)
        for (y in 0 until 64) for (x in 0 until 128) {
            val lit = frame[x + (y / 8) * 128].toInt() shr (y and 7) and 1 == 1
            px[y * 128 + x] = if (lit) on else off
        }
        return px
    }
}
