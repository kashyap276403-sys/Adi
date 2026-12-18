package com.adi.pet

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Handler
import android.os.Looper

/** Turns pictures into the 1024-byte 1-bit frames the pet's OLED takes (SSD1306 page layout). */
object Frames {
    // 4x4 Bayer matrix, ordered dithering is stable from frame to frame, so video does not shimmer
    private val BAYER = intArrayOf(0, 8, 2, 10, 12, 4, 14, 6, 3, 11, 1, 9, 15, 7, 13, 5)

    /** The picture is centred on a black 128x64 field. [dither] = Bayer dithering, otherwise a plain threshold. */
    fun bitmapToPages(bmp: Bitmap, dither: Boolean, threshold: Int = 128): ByteArray {
        val out = ByteArray(Proto.W * Proto.H / 8)
        val w = minOf(bmp.width, Proto.W)
        val h = minOf(bmp.height, Proto.H)
        val ox = (Proto.W - w) / 2
        val oy = (Proto.H - h) / 2
        val px = IntArray(w * h)
        bmp.getPixels(px, 0, w, 0, 0, w, h)
        for (y in 0 until h) {
            for (x in 0 until w) {
                val c = px[y * w + x]
                val r = (c shr 16) and 0xFF
                val g = (c shr 8) and 0xFF
                val b = c and 0xFF
                val luma = (r * 299 + g * 587 + b * 114) / 1000
                val limit = if (dither) ((BAYER[(y and 3) * 4 + (x and 3)] * 16 + 8)) else threshold
                if (luma > limit) {
                    val xx = x + ox
                    val yy = y + oy
                    val idx = xx + (yy / 8) * Proto.W
                    out[idx] = (out[idx].toInt() or (1 shl (yy % 8))).toByte()
                }
            }
        }
        return out
    }
}

/**
 * Decodes an MP4 into 1-bit frames on a background thread. Frames are taken at [fps] steps of the timeline
 * (MediaMetadataRetriever, so no extra libraries) and kept in memory so the player can pause, scrub and loop.
 */
/** Anything that can be stopped while it works. */
interface Cancelable {
    var cancelled: Boolean
}

/**
 * Turns a GIF (or a still picture) into 1-bit 128x64 frames. Animated GIFs are sampled at [fps] using
 * android.graphics.Movie, which handles frame timing and disposal for us.
 */
@Suppress("DEPRECATION")
class GifConverter(
    private val ctx: Context,
    private val uri: Uri,
    private val fps: Int,
    private val dither: Boolean,
    private val onProgress: (done: Int, total: Int) -> Unit,
    private val onDone: (frames: List<ByteArray>, note: String?, error: String?) -> Unit
) : Cancelable {
    @Volatile
    override var cancelled = false

    private val main = Handler(Looper.getMainLooper())

    fun start() {
        Thread({ run() }, "gif-convert").start()
    }

    private fun post(r: () -> Unit) {
        main.post(r)
    }

    private fun run() {
        try {
            val bytes = ctx.contentResolver.openInputStream(uri)?.use { it.readBytes() }
            if (bytes == null || bytes.isEmpty()) {
                post { onDone(emptyList(), null, "Could not open this file") }
                return
            }
            if (bytes.size > 25 * 1024 * 1024) {
                post { onDone(emptyList(), null, "This file is too big (limit 25 MB)") }
                return
            }
            val movie = try { android.graphics.Movie.decodeByteArray(bytes, 0, bytes.size) } catch (e: Exception) { null }
            val out = ArrayList<ByteArray>()
            if (movie != null && movie.duration() > 0 && movie.width() > 0 && movie.height() > 0) {
                val dur = movie.duration()
                val w = movie.width()
                val h = movie.height()
                val scale = minOf(Proto.W / w.toFloat(), Proto.H / h.toFloat())
                val wanted = (dur.toLong() * fps / 1000L).toInt().coerceAtLeast(1)
                val total = minOf(wanted, MAX_FRAMES)
                val bmp = android.graphics.Bitmap.createBitmap(Proto.W, Proto.H, android.graphics.Bitmap.Config.ARGB_8888)
                val cv = android.graphics.Canvas(bmp)
                for (i in 0 until total) {
                    if (cancelled) {
                        post { onDone(emptyList(), null, "Cancelled") }
                        return
                    }
                    movie.setTime((i.toLong() * 1000L / fps).toInt() % dur)
                    cv.drawColor(android.graphics.Color.BLACK)
                    cv.save()
                    cv.translate((Proto.W - w * scale) / 2f, (Proto.H - h * scale) / 2f)
                    cv.scale(scale, scale)
                    movie.draw(cv, 0f, 0f)
                    cv.restore()
                    out.add(Frames.bitmapToPages(bmp, dither))
                    if ((i + 1) % 4 == 0 || i + 1 == total) post { onProgress(i + 1, total) }
                }
                bmp.recycle()
                val note = if (wanted > total) "Only the first ${total / fps} s were converted (limit $MAX_FRAMES frames)" else null
                post { onDone(out, note, null) }
            } else {
                val src = android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                if (src == null) {
                    post { onDone(emptyList(), null, "This is not a GIF or picture the phone can read") }
                    return
                }
                val scale = minOf(Proto.W / src.width.toFloat(), Proto.H / src.height.toFloat())
                val dw = maxOf(1, Math.round(src.width * scale))
                val dh = maxOf(1, Math.round(src.height * scale))
                val scaled = android.graphics.Bitmap.createScaledBitmap(src, dw, dh, true)
                out.add(Frames.bitmapToPages(scaled, dither))
                post { onProgress(1, 1); onDone(out, "Still picture: 1 frame", null) }
            }
        } catch (e: Exception) {
            post { onDone(emptyList(), null, "Could not read the file: ${e.message}") }
        }
    }

    companion object {
        const val MAX_FRAMES = 1500
    }
}

class VideoConverter(
    private val ctx: Context,
    private val uri: Uri,
    private val fps: Int,
    private val dither: Boolean,
    private val onProgress: (done: Int, total: Int) -> Unit,
    private val onDone: (frames: List<ByteArray>, note: String?, error: String?) -> Unit
) : Cancelable {
    @Volatile
    override var cancelled = false

    private val main = Handler(Looper.getMainLooper())

    fun start() {
        Thread({ run() }, "video-convert").start()
    }

    private fun run() {
        val mmr = MediaMetadataRetriever()
        val out = ArrayList<ByteArray>()
        try {
            mmr.setDataSource(ctx, uri)
            val durMs = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            var vw = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
            var vh = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
            val rot = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
            if (rot == 90 || rot == 270) {
                val t = vw
                vw = vh
                vh = t
            }
            if (durMs <= 0L || vw <= 0 || vh <= 0) {
                post { onDone(emptyList(), null, "This file has no readable video track") }
                return
            }
            val scale = minOf(Proto.W / vw.toFloat(), Proto.H / vh.toFloat())
            val dw = maxOf(1, minOf(Proto.W, Math.round(vw * scale)))
            val dh = maxOf(1, minOf(Proto.H, Math.round(vh * scale)))
            val wanted = (durMs * fps / 1000L).toInt().coerceAtLeast(1)
            val total = minOf(wanted, MAX_FRAMES)
            for (i in 0 until total) {
                if (cancelled) {
                    post { onDone(emptyList(), null, "Cancelled") }
                    return
                }
                val t = i * 1_000_000L / fps
                val bmp = mmr.getScaledFrameAtTime(t, MediaMetadataRetriever.OPTION_CLOSEST, dw, dh)
                if (bmp == null) {
                    out.add(out.lastOrNull() ?: ByteArray(Proto.W * Proto.H / 8))   // keep timing if a frame cannot be decoded
                } else {
                    out.add(Frames.bitmapToPages(bmp, dither))
                    bmp.recycle()
                }
                val done = i + 1
                if (done % 4 == 0 || done == total) post { onProgress(done, total) }
            }
            val note = if (wanted > total) "Only the first ${total / fps} s were converted (limit $MAX_FRAMES frames)" else null
            post { onDone(out, note, null) }
        } catch (e: Exception) {
            post { onDone(emptyList(), null, "Could not read the video: ${e.message}") }
        } finally {
            try {
                mmr.release()
            } catch (_: Exception) {
            }
        }
    }

    private fun post(r: () -> Unit) {
        main.post { r() }
    }

    companion object {
        const val MAX_FRAMES = 3000
    }
}
