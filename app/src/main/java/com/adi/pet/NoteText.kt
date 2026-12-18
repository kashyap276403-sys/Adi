package com.adi.pet

/** Pure text helpers for notes and banners (no Android classes, unit tested). */
object NoteText {
    /** Letters, digits, underscore, dash and dot only, always ends with .txt. Empty name gives note.txt */
    fun fileName(raw: String): String {
        var n = raw.trim().lowercase().replace(' ', '_')
            .filter { (it.isLetterOrDigit() && it.code < 128) || it == '_' || it == '-' || it == '.' }
        n = n.trimStart('.')
        if (n.endsWith(".txt")) n = n.dropLast(4)
        n = n.take(20).ifEmpty { "note" }
        return "$n.txt"
    }

    /** The pet shows plain ASCII only: anything else becomes '?'. */
    fun asciiBytes(text: String): ByteArray {
        val sb = StringBuilder()
        for (c in text.replace("\r", "")) {
            sb.append(
                when {
                    c == '\n' || c.code in 0x20..0x7E -> c
                    c == '\t' -> ' '
                    else -> '?'
                }
            )
        }
        return sb.toString().toByteArray(Charsets.US_ASCII)
    }

    /** Sender name for a banner: ASCII only, single line, at most [max] characters. */
    fun banner(title: String?, fallback: String, max: Int = 17): String {
        val t = (title ?: "").replace('\n', ' ').filter { it.code in 0x20..0x7E && it != '"' }.trim().replace(Regex("\\s+"), " ")
        val shown = if (t.isEmpty() || t.all { it == '?' }) fallback else t
        return if (shown.length > max) shown.take(max - 1) + "." else shown
    }
}
