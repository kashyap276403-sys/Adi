package com.adi.pet

import java.text.Normalizer

/**
 * Decides which MUS: command the pet should get for what the phone is playing (firmware 1.4.0).
 * Pure logic, no Android classes: [onTrack] takes what the media session says, [poll] hands out the commands that are
 * due. It waits a moment after every change (apps update title and play state a few milliseconds apart), never sends
 * the same thing twice and never sends faster than every 300 ms, so Bluetooth is not spammed.
 */
class EchoMediaSync {
    companion object {
        const val TITLE_MAX = 48
        const val ARTIST_MAX = 32
        const val SETTLE_MS = 350L
        const val MIN_GAP_MS = 300L
        const val STOP = "MUS:STOP"
        const val PAUSE = "MUS:PAUSE"
        const val FALLBACK_TITLE = "Now playing"

        /** ASCII only (the OLED font has nothing else): accents are stripped, other letters become '?', '|' is the separator. */
        fun clean(raw: String?, max: Int): String {
            if (raw.isNullOrBlank()) return ""
            val mapped = raw
                .replace('\u2018', '\'').replace('\u2019', '\'').replace('\u201C', '"').replace('\u201D', '"')
                .replace('\u2013', '-').replace('\u2014', '-').replace('\u2026', '.').replace('\u00A0', ' ')
                .replace('|', '/')
            val plain = Normalizer.normalize(mapped, Normalizer.Form.NFD).filter { Character.getType(it) != Character.NON_SPACING_MARK.toInt() }
            val sb = StringBuilder()
            for (ch in plain) {
                val c = when {
                    ch == '\t' || ch == '\n' || ch == '\r' -> ' '
                    ch.code < 0x20 || ch.code == 0x7F -> continue
                    ch.code >= 0x80 -> '?'
                    else -> ch
                }
                if (c == ' ' && (sb.isEmpty() || sb.last() == ' ')) continue
                if (c == '?' && ch.code >= 0x80 && sb.isNotEmpty() && sb.last() == '?') continue
                sb.append(c)
            }
            var s = sb.toString().trim()
            if (s.length > max) s = s.substring(0, max).trimEnd()
            return s
        }

        /** The play command for a track. A title made only of letters the OLED cannot show becomes "Now playing". */
        fun playCommand(title: String?, artist: String?): String {
            var t = clean(title, TITLE_MAX)
            if (t.none { it.isLetterOrDigit() }) t = FALLBACK_TITLE
            var a = clean(artist, ARTIST_MAX)
            if (a.none { it.isLetterOrDigit() }) a = ""
            return "MUS:PLAY:$t|$a"
        }
    }

    var enabled = true
        private set

    private var title = ""
    private var artist = ""
    private var playing = false
    private var changedAt = 0L
    private var lastSent: String = STOP          // what the pet was last told; a fresh link starts in "no music mode"
    private var lastPlayKey = ""                 // track the pet is showing
    private var lastSendAt = 0L
    private var suppressKey: String? = null      // the user left music mode on the pet: stay out until the track changes
    private var forced = false
    private var pendingStop = false

    private val hasTrack get() = title.isNotBlank() || artist.isNotBlank()
    private fun key() = clean(title, TITLE_MAX) + "|" + clean(artist, ARTIST_MAX)

    /** What the media session reports. Safe to call often, only real changes restart the settle timer. */
    fun onTrack(title: String?, artist: String?, playing: Boolean, now: Long) {
        val t = title ?: ""
        val a = artist ?: ""
        if (t == this.title && a == this.artist && playing == this.playing) return
        val keyBefore = key()
        val wasPlaying = this.playing
        this.title = t
        this.artist = a
        this.playing = playing
        changedAt = now
        // a different track, or playing again after a pause, brings music mode back after the user left it
        if (suppressKey != null && (key() != keyBefore || (playing && !wasPlaying))) suppressKey = null
    }

    fun setEnabled(on: Boolean) {
        if (enabled == on) return
        enabled = on
        if (!on) pendingStop = true   // turning it back on needs nothing: the next poll sends the current state
    }

    /** The pet reported EVT:MUS_EXIT (NEXT pressed on the pet). */
    fun petExited() {
        suppressKey = key()
        lastSent = STOP
    }

    /** The user pressed "Stop music mode" in the app. */
    fun stopByUser() {
        suppressKey = key()
        forced = false
        pendingStop = true
    }

    /** Link (re)started or the pet restarted: it knows nothing, tell it again. */
    fun reset() {
        lastSent = STOP
        lastPlayKey = ""
        suppressKey = null
    }

    /** The pet did not show it (screen off): forget what was sent so the next poll tries again. */
    fun forgetSent() {
        lastSent = STOP
        lastPlayKey = ""
    }

    /** "Send now": send the current state even if it was sent before, without waiting. */
    fun sendNow() {
        suppressKey = null
        lastSent = ""
        lastPlayKey = ""
        forced = true
    }

    val trackTitle get() = title
    val trackArtist get() = artist
    val isPlaying get() = playing
    val hasSomething get() = hasTrack

    /**
     * Commands that are due right now (usually none). [ready] = the pet is linked and logged in; nothing is consumed
     * while it is not.
     */
    fun poll(now: Long, ready: Boolean): List<String> {
        if (!ready) return emptyList()
        if (pendingStop) {
            pendingStop = false
            lastSent = STOP
            lastPlayKey = ""
            lastSendAt = now
            return listOf(STOP)
        }
        if (!enabled) return emptyList()
        if (!forced && now - changedAt < SETTLE_MS) return emptyList()
        if (!forced && now - lastSendAt < MIN_GAP_MS) return emptyList()
        val out = ArrayList<String>(2)
        val k = key()
        when {
            !hasTrack -> if (lastSent != STOP) out.add(STOP)
            suppressKey == k -> {}
            playing -> {
                val cmd = playCommand(title, artist)
                if (cmd != lastSent) out.add(cmd)
            }
            else -> {   // paused
                if (lastSent == STOP && !forced) return emptyList()   // the pet is not in music mode, nothing to pause
                if (k != lastPlayKey) out.add(playCommand(title, artist))   // new track while paused: show it first
                if (out.isNotEmpty() || lastSent != PAUSE) out.add(PAUSE)
            }
        }
        if (out.isEmpty()) {
            forced = false
            return out
        }
        lastSent = out.last()
        if (out.any { it.startsWith("MUS:PLAY") }) lastPlayKey = k
        if (lastSent == STOP) lastPlayKey = ""
        lastSendAt = now
        forced = false
        return out
    }
}
