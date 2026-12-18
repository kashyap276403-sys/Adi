package com.adi.pet

import android.app.Notification
import android.content.ComponentName
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import androidx.core.app.NotificationManagerCompat
import kotlin.math.PI
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sin

/** What the phone is playing right now, filled by [NowPlayingService]. */
object NowPlaying {
    @Volatile var title = ""
    @Volatile var artist = ""
    @Volatile var playing = false
    var onChange: (() -> Unit)? = null
    /** More listeners next to [onChange]: the background music sync and the Control tab card. Called on the main thread. */
    val observers = java.util.concurrent.CopyOnWriteArrayList<() -> Unit>()
    /** The media session that is playing (or last played): used to pause and resume the real player. */
    @Volatile var controller: MediaController? = null
    private val main = Handler(Looper.getMainLooper())

    /** Pause if playing, otherwise play. False if there is no media session to talk to. */
    fun togglePlayPause(): Boolean {
        val c = controller ?: return false
        return try {
            if (c.playbackState?.state == PlaybackState.STATE_PLAYING) c.transportControls.pause() else c.transportControls.play()
            true
        } catch (e: Exception) {
            false
        }
    }

    fun set(t: String, a: String, p: Boolean) {
        val changed = t != title || a != artist || p != playing
        title = t
        artist = a
        playing = p
        if (changed) main.post {
            onChange?.invoke()
            for (o in observers) o()
        }
    }

    /** True once the user switched "Notification access" on for this app (needed to read media sessions). */
    fun isEnabled(ctx: Context): Boolean =
        NotificationManagerCompat.getEnabledListenerPackages(ctx).contains(ctx.packageName)
}

/**
 * Reads the active media sessions (Echo Music, YouTube Music, Spotify, ...) through the notification
 * listener permission. It never reads notification text, it only needs the permission to be allowed
 * to look at media sessions.
 */
class NowPlayingService : NotificationListenerService() {
    private var msm: MediaSessionManager? = null
    private var controllers: List<MediaController> = emptyList()
    private val callbacks = HashMap<MediaController, MediaController.Callback>()
    private val component by lazy { ComponentName(this, NowPlayingService::class.java) }

    private var lastKey = ""
    private var lastKeyAt = 0L
    private var lastAnyAt = 0L

    // ---- notification mirroring: sender name only, never the message text ----
    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        sbn ?: return
        val app = application as EchoApp
        val p = app.prefs
        if (!p.getBoolean("nm", false) || sbn.packageName == packageName) return
        val n = sbn.notification ?: return
        if (n.flags and Notification.FLAG_GROUP_SUMMARY != 0) return
        val icon = NotifMirror.classify(
            sbn.packageName, n.category,
            p.getBoolean("nm_wa", true), p.getBoolean("nm_tg", true), p.getBoolean("nm_call", true), p.getBoolean("nm_oth", false)
        ) ?: return
        val title = n.extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString()
        val key = sbn.packageName + "|" + title
        val now = SystemClock.elapsedRealtime()
        if ((key == lastKey && now - lastKeyAt < 6000) || now - lastAnyAt < 1500) return   // repeats and bursts
        lastKey = key
        lastKeyAt = now
        lastAnyAt = now
        val fallback = when (icon) { 'C' -> "Call"; 'W' -> "WhatsApp"; 'T' -> "Telegram"; else -> "New message" }
        app.sendIfReady("NOTIF:$icon:" + NoteText.banner(title, fallback))
    }

    private val sessionsListener = MediaSessionManager.OnActiveSessionsChangedListener { list ->
        attach(list ?: emptyList())
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        try {
            val m = getSystemService(Context.MEDIA_SESSION_SERVICE) as MediaSessionManager
            msm = m
            m.addOnActiveSessionsChangedListener(sessionsListener, component)
            attach(m.getActiveSessions(component))
        } catch (e: SecurityException) {
            NowPlaying.set("", "", false)
        }
    }

    override fun onListenerDisconnected() {
        detach()
        try {
            msm?.removeOnActiveSessionsChangedListener(sessionsListener)
        } catch (e: Exception) {
            // ignore
        }
        NowPlaying.controller = null
        NowPlaying.set("", "", false)
        super.onListenerDisconnected()
    }

    private fun detach() {
        for ((c, cb) in callbacks) {
            try {
                c.unregisterCallback(cb)
            } catch (e: Exception) {
                // ignore
            }
        }
        callbacks.clear()
        controllers = emptyList()
    }

    private fun attach(list: List<MediaController>) {
        detach()
        controllers = list
        for (c in list) {
            val cb = object : MediaController.Callback() {
                override fun onMetadataChanged(metadata: MediaMetadata?) = publish()
                override fun onPlaybackStateChanged(state: PlaybackState?) = publish()
                override fun onSessionDestroyed() = publish()
            }
            callbacks[c] = cb
            try {
                c.registerCallback(cb)
            } catch (e: Exception) {
                // ignore
            }
        }
        publish()
    }

    private fun isPlaying(c: MediaController) = c.playbackState?.state == PlaybackState.STATE_PLAYING

    private fun publish() {
        val best = controllers.firstOrNull { isPlaying(it) && it.metadata != null }
            ?: controllers.firstOrNull { it.metadata != null }
        val md = best?.metadata
        NowPlaying.controller = best
        if (best == null || md == null) {
            NowPlaying.set("", "", false)
            return
        }
        val title = md.getString(MediaMetadata.METADATA_KEY_TITLE) ?: md.getString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE) ?: ""
        val artist = md.getString(MediaMetadata.METADATA_KEY_ARTIST)
            ?: md.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST)
            ?: md.getString(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE) ?: ""
        NowPlaying.set(title, artist, isPlaying(best))
    }
}

/**
 * Draws the "now playing" screen on the phone (128x64, 1 bit): DJ sunglasses, song title and artist as a
 * scrolling ticker, and 16 animated bars. The bars are animated while music plays, they are not a real spectrum.
 */
class NowPlayingRenderer {
    private val bmp = Bitmap.createBitmap(Proto.W, Proto.H, Bitmap.Config.ARGB_8888)
    private val cv = Canvas(bmp)
    private val px = IntArray(Proto.W * Proto.H)
    private val lit = BooleanArray(Proto.W * Proto.H)

    private fun paint(size: Float, face: Typeface) = Paint().apply {
        color = Color.WHITE
        isAntiAlias = false
        textSize = size
        typeface = face
    }

    private val head = paint(9f, Typeface.create(Typeface.MONOSPACE, Typeface.BOLD))
    private val titleP = paint(17f, Typeface.DEFAULT_BOLD)
    private val artistP = paint(11f, Typeface.DEFAULT)
    private val fill = Paint().apply { color = Color.WHITE; isAntiAlias = false }
    private var lastKey = ""
    private var startMs = 0L

    private fun ticker(text: String, p: Paint, baseline: Float, speed: Float, now: Long) {
        val w = p.measureText(text)
        if (w <= Proto.W - 2) {
            cv.drawText(text, (Proto.W - w) / 2f, baseline, p)
            return
        }
        val loop = w + 32f
        val off = ((now - startMs) * speed) % loop
        cv.drawText(text, 2f - off, baseline, p)
        cv.drawText(text, 2f - off + loop, baseline, p)
    }

    fun render(now: Long): ByteArray {
        val title = NowPlaying.title
        val artist = NowPlaying.artist
        val playing = NowPlaying.playing
        val key = "$title\u0001$artist"
        if (key != lastKey) {
            lastKey = key
            startMs = now
        }
        cv.drawColor(Color.BLACK)

        cv.drawText(if (playing) "NOW PLAYING" else "PAUSED", 1f, 8f, head)
        // DJ sunglasses
        cv.drawRect(100f, 2f, 112f, 8f, fill)
        cv.drawRect(114f, 2f, 126f, 8f, fill)
        cv.drawRect(112f, 3f, 114f, 4f, fill)
        cv.drawRect(98f, 3f, 100f, 4f, fill)
        cv.drawRect(126f, 3f, 128f, 4f, fill)

        ticker(title.ifBlank { "Nothing playing" }, titleP, 29f, 0.032f, now)
        if (artist.isNotBlank()) ticker(artist, artistP, 43f, 0.022f, now)

        // equaliser bars
        val beat = ((sin(now / 73.0) + 1.0) / 2.0).pow(2.0)
        for (i in 0 until 16) {
            val h = if (playing) {
                val noise = (sin(now * (0.003 + 0.0009 * (i % 5)) + i * 1.9) + 1.0) / 2.0
                val shape = 0.6 + 0.4 * sin(PI * (i + 0.5) / 16.0)
                1 + (max(0.0, 0.25 * beat + 0.75 * noise) * shape * 15.0).toInt()
            } else 1
            val x = i * 8 + 1f
            cv.drawRect(x, 64f - h, x + 6f, 64f, fill)
        }

        bmp.getPixels(px, 0, Proto.W, 0, 0, Proto.W, Proto.H)
        for (i in px.indices) lit[i] = Color.red(px[i]) > 127
        return Proto.packFrame(lit)
    }
}

/** Which notifications go to the pet. Pure logic, unit tested. */
object NotifMirror {
    private val WHATSAPP = setOf("com.whatsapp", "com.whatsapp.w4b")
    private val TELEGRAM = setOf("org.telegram.messenger", "org.telegram.messenger.web", "org.telegram.plus", "org.thunderdog.challegram")
    private val CALLS = setOf(
        "com.google.android.dialer", "com.android.dialer", "com.samsung.android.dialer", "com.samsung.android.incallui",
        "com.android.incallui", "com.android.server.telecom", "com.oneplus.dialer", "com.miui.voip"
    )

    /** 'W' WhatsApp, 'T' Telegram, 'C' call, 'N' other messaging app, null = do not forward. */
    fun classify(pkg: String, category: String?, wa: Boolean, tg: Boolean, call: Boolean, other: Boolean): Char? = when {
        pkg in WHATSAPP -> if (wa) 'W' else null
        pkg in TELEGRAM -> if (tg) 'T' else null
        pkg in CALLS || category == "call" -> if (call) 'C' else null
        category == "msg" -> if (other) 'N' else null
        else -> null
    }
}
