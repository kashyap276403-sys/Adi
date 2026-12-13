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
class VideoConverter(
    private val ctx: Context,
    private val uri: Uri,
    private val fps: Int,
    private val dither: Boolean,
    private val onProgress: (done: Int, total: Int) -> Unit,
    private val onDone: (frames: List<ByteArray>, note: String?, error: String?) -> Unit
) {
    @Volatile
    var cancelled = false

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
