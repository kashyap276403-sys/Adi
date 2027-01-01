package com.adi.pet

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.view.View
import android.view.animation.LinearInterpolator

val OLED_ON: Int = Color.parseColor("#00E5FF")
val AMBER: Int = Color.parseColor("#FFB300")
val GREEN: Int = Color.parseColor("#2CF5B0")

/**
 * A 128x64 monochrome screen drawn the way the real OLED looks: cyan pixels on black, crisp (no smoothing).
 * Used for the live card, the emoji gallery and the GIF preview, so what you see is what the pet will show.
 */
class OledView(ctx: Context) : View(ctx) {
    private val bmp = Bitmap.createBitmap(128, 64, Bitmap.Config.ARGB_8888)
    private val paint = Paint(0)                       // no filtering: nearest neighbour
    private val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK }
    private val edge = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = ctx.dp(1).toFloat()
        color = Color.parseColor("#26324A")
    }
    private val rect = RectF()
    private val dest = RectF()
    private var frame: ByteArray? = null

    /** true: every OLED pixel is the same size (big preview); false: fill the width smoothly (small gallery thumbnails). */
    var integerScale: Boolean = true
        set(v) { field = v; paint.isFilterBitmap = !v; invalidate() }

    /** Dimmed = the pet is not connected, the picture is only a reminder. */
    var dimmed: Boolean = false
        set(v) { field = v; paint.alpha = if (v) 70 else 255; invalidate() }

    fun setFrame(f: ByteArray?) {
        if (f === frame) return
        frame = f
        if (f != null && f.size >= Emotions.FRAME_BYTES) bmp.setPixels(Emotions.toArgb(f, OLED_ON, Color.BLACK), 0, 128, 0, 0, 128, 64)
        else bmp.eraseColor(Color.BLACK)
        invalidate()
    }

    override fun onMeasure(w: Int, h: Int) {
        val width = MeasureSpec.getSize(w)
        setMeasuredDimension(width, width / 2)         // 2:1 like the panel
    }

    override fun onDraw(c: Canvas) {
        val r = context.dp(10).toFloat()
        rect.set(0f, 0f, width.toFloat(), height.toFloat())
        c.drawRoundRect(rect, r, r, bg)
        val pad = context.dp(6).toFloat()
        // integer scale where possible keeps every OLED pixel the same size
        val fit = (width - 2 * pad) / 128f
        val scale = if (integerScale) Math.max(1f, Math.floor(fit.toDouble()).toFloat()) else fit
        val dw = 128f * scale
        val dh = 64f * scale
        val x = (width - dw) / 2f
        val y = (height - dh) / 2f
        dest.set(x, y, x + dw, y + dh)
        c.drawBitmap(bmp, null, dest, paint)
        c.drawRoundRect(rect, r, r, edge)
    }
}

/** The status pill in the header: a coloured dot (pulsing amber while it works) and one short word. */
class StatusPill(ctx: Context) : View(ctx) {
    private val dot = Paint(Paint.ANTI_ALIAS_FLAG)
    private val txt = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = ctx.dp(12).toFloat() * 1.0f
        color = TXT
        isFakeBoldText = true
    }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = ctx.dp(1).toFloat()
    }
    private val rect = RectF()
    private var pill = Pill.DISCONNECTED
    private var pulse = 1f
    private val anim = ValueAnimator.ofFloat(0.25f, 1f).apply {
        duration = 700
        repeatMode = ValueAnimator.REVERSE
        repeatCount = ValueAnimator.INFINITE
        interpolator = LinearInterpolator()
        addUpdateListener { pulse = it.animatedValue as Float; invalidate() }
    }

    init {
        setPill(Pill.DISCONNECTED)
        minimumHeight = ctx.dp(34)
    }

    fun colorOf(p: Pill): Int = when (p) {
        Pill.CONNECTED -> GREEN
        Pill.SCANNING, Pill.CONNECTING, Pill.RECONNECTING -> AMBER
        Pill.WRONG_PIN, Pill.BT_OFF -> DANGER
        else -> DIM
    }

    fun setPill(p: Pill) {
        pill = p
        if (p.pulse) { if (!anim.isStarted) anim.start() } else { anim.cancel(); pulse = 1f }
        contentDescription = p.text
        requestLayout()
        invalidate()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (pill.pulse && !anim.isStarted) anim.start()
    }

    override fun onDetachedFromWindow() {
        anim.cancel()
        super.onDetachedFromWindow()
    }

    override fun onMeasure(w: Int, h: Int) {
        val d = context.dp(1)
        val width = (txt.measureText(pill.text) + 36 * d + 12 * d).toInt()
        setMeasuredDimension(width, context.dp(34))
    }

    override fun onDraw(c: Canvas) {
        val d = context.dp(1).toFloat()
        val col = colorOf(pill)
        rect.set(d, d, width - d, height - d)
        fill.color = Color.argb(40, Color.red(col), Color.green(col), Color.blue(col))
        c.drawRoundRect(rect, height / 2f, height / 2f, fill)
        line.color = Color.argb(150, Color.red(col), Color.green(col), Color.blue(col))
        c.drawRoundRect(rect, height / 2f, height / 2f, line)
        dot.color = col
        dot.alpha = (255 * pulse).toInt()
        c.drawCircle(14 * d, height / 2f, 5 * d, dot)
        val fm = txt.fontMetrics
        c.drawText(pill.text, 26 * d, height / 2f - (fm.ascent + fm.descent) / 2f, txt)
    }
}
