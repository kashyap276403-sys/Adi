package com.adi.pet

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.view.MotionEvent
import android.view.View
import kotlin.math.abs

/** 128x64 one-bit drawing pad. Whatever is drawn here is what the OLED shows while streaming. */
class DrawView(ctx: Context) : View(ctx) {
    val px = BooleanArray(Proto.W * Proto.H)
    var erase = false
    /** true = 64x32 grid, every touched cell is a 2x2 block (easier with a finger) */
    var coarse = false
        set(v) { field = v; invalidate() }
    var onChange: (() -> Unit)? = null
    var onUserDraw: (() -> Unit)? = null

    private val paint = Paint()
    private var lastX = -1
    private var lastY = -1

    override fun onMeasure(widthSpec: Int, heightSpec: Int) {
        val w = MeasureSpec.getSize(widthSpec)
        setMeasuredDimension(w, w / 2)
    }

    override fun onDraw(c: Canvas) {
        val cell = width / Proto.W.toFloat()
        paint.color = Color.BLACK
        c.drawRect(0f, 0f, width.toFloat(), height.toFloat(), paint)
        paint.color = Color.parseColor("#E8FBFF")
        for (y in 0 until Proto.H) {
            for (x in 0 until Proto.W) {
                if (px[y * Proto.W + x]) c.drawRect(x * cell, y * cell, (x + 1) * cell, (y + 1) * cell, paint)
            }
        }
        if (coarse) {
            paint.color = Color.parseColor("#1AFFFFFF")
            for (i in 1 until Proto.W / 2) c.drawRect(i * 2 * cell - 0.5f, 0f, i * 2 * cell + 0.5f, height.toFloat(), paint)
            for (i in 1 until Proto.H / 2) c.drawRect(0f, i * 2 * cell - 0.5f, width.toFloat(), i * 2 * cell + 0.5f, paint)
        }
        paint.color = Color.parseColor("#6622D3EE")
        paint.style = Paint.Style.STROKE
        c.drawRect(0f, 0f, width.toFloat() - 1f, height.toFloat() - 1f, paint)
        paint.style = Paint.Style.FILL
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        val cell = width / Proto.W.toFloat()
        val x = (e.x / cell).toInt().coerceIn(0, Proto.W - 1)
        val y = (e.y / cell).toInt().coerceIn(0, Proto.H - 1)
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                onUserDraw?.invoke()
                lastX = x; lastY = y
                dot(x, y)
            }
            MotionEvent.ACTION_MOVE -> {
                line(lastX, lastY, x, y)
                lastX = x; lastY = y
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> lastX = -1
        }
        invalidate()
        onChange?.invoke()
        return true
    }

    private fun dot(x: Int, y: Int) {
        val bx = if (coarse) x - (x % 2) else x
        val by = if (coarse) y - (y % 2) else y
        for (dy in 0..1) for (dx in 0..1) {
            val xx = bx + dx
            val yy = by + dy
            if (xx in 0 until Proto.W && yy in 0 until Proto.H) px[yy * Proto.W + xx] = !erase
        }
    }

    private fun line(x0: Int, y0: Int, x1: Int, y1: Int) {
        var x = x0
        var y = y0
        val dx = abs(x1 - x0)
        val dy = -abs(y1 - y0)
        val sx = if (x0 < x1) 1 else -1
        val sy = if (y0 < y1) 1 else -1
        var err = dx + dy
        while (true) {
            dot(x, y)
            if (x == x1 && y == y1) break
            val e2 = 2 * err
            if (e2 >= dy) { err += dy; x += sx }
            if (e2 <= dx) { err += dx; y += sy }
        }
    }

    /** The pad as the OLED shows it: lit pixels on black, 128x64. */
    fun toBitmap(): Bitmap {
        val bmp = Bitmap.createBitmap(Proto.W, Proto.H, Bitmap.Config.ARGB_8888)
        val on = Color.parseColor("#E8FBFF")
        for (y in 0 until Proto.H) for (x in 0 until Proto.W) bmp.setPixel(x, y, if (px[y * Proto.W + x]) on else Color.BLACK)
        return bmp
    }

    fun clear() {
        px.fill(false)
        invalidate()
        onChange?.invoke()
    }

    fun invert() {
        for (i in px.indices) px[i] = !px[i]
        invalidate()
        onChange?.invoke()
    }

    /** Replaces the pad with [text], word-wrapped and sized as large as fits (used by live typing). */
    fun setText(text: String) {
        px.fill(false)
        if (text.isNotEmpty()) {
            val bmp = Bitmap.createBitmap(Proto.W, Proto.H, Bitmap.Config.ARGB_8888)
            val cv = Canvas(bmp)
            cv.drawColor(Color.BLACK)
            val tp = TextPaint()
            tp.color = Color.WHITE
            tp.isAntiAlias = false
            tp.typeface = Typeface.DEFAULT_BOLD
            var size = 40f
            tp.textSize = size
            var layout = buildLayout(text, tp)
            while (layout.height > Proto.H - 2 && size > 8f) {
                size -= 2f
                tp.textSize = size
                layout = buildLayout(text, tp)
            }
            cv.translate(2f, (Proto.H - layout.height) / 2f)
            layout.draw(cv)
            for (y in 0 until Proto.H) for (x in 0 until Proto.W) {
                if (Color.red(bmp.getPixel(x, y)) > 127) px[y * Proto.W + x] = true
            }
            bmp.recycle()
        }
        invalidate()
        onChange?.invoke()
    }

    private fun buildLayout(text: String, tp: TextPaint): StaticLayout =
        StaticLayout.Builder.obtain(text, 0, text.length, tp, Proto.W - 4)
            .setAlignment(Layout.Alignment.ALIGN_CENTER)
            .build()

    /** Draws text centred on the pad (lit pixels are added to what is already there). */
    fun stamp(text: String) {
        if (text.isEmpty()) return
        val bmp = Bitmap.createBitmap(Proto.W, Proto.H, Bitmap.Config.ARGB_8888)
        val cv = Canvas(bmp)
        cv.drawColor(Color.BLACK)
        val p = Paint()
        p.color = Color.WHITE
        p.isAntiAlias = false
        p.typeface = Typeface.DEFAULT_BOLD
        p.textSize = 30f
        while (p.measureText(text) > 120f && p.textSize > 8f) p.textSize -= 2f
        val fm = p.fontMetrics
        cv.drawText(text, (Proto.W - p.measureText(text)) / 2f, Proto.H / 2f - (fm.ascent + fm.descent) / 2f, p)
        for (y in 0 until Proto.H) for (x in 0 until Proto.W) {
            if (Color.red(bmp.getPixel(x, y)) > 127) px[y * Proto.W + x] = true
        }
        bmp.recycle()
        invalidate()
        onChange?.invoke()
    }
}
