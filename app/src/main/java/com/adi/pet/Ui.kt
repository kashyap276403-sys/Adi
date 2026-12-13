package com.adi.pet

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.InputType
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView

// AMOLED pitch black + liquid glass: translucent white layers on #000000, glowing cyan/blue accents.
val BG: Int = Color.parseColor("#000000")
val GLASS_TOP: Int = Color.parseColor("#26FFFFFF")
val GLASS_BOTTOM: Int = Color.parseColor("#0DFFFFFF")
val GLASS_EDGE: Int = Color.parseColor("#33FFFFFF")
val CARD: Int = Color.parseColor("#14FFFFFF")
val ACCENT: Int = Color.parseColor("#22D3EE")
val ACCENT2: Int = Color.parseColor("#3B82F6")
val ACCENT_BG: Int = Color.parseColor("#3322D3EE")
val TXT: Int = Color.parseColor("#F2F6FA")
val DIM: Int = Color.parseColor("#8A96A8")
val DANGER: Int = Color.parseColor("#FF6B7A")
val DANGER_BG: Int = Color.parseColor("#33FF3B5C")

const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT

fun Context.dp(v: Int): Int = (v * resources.displayMetrics.density + 0.5f).toInt()

fun rounded(color: Int, radiusPx: Float): GradientDrawable = GradientDrawable().apply {
    setColor(color)
    cornerRadius = radiusPx
}

/** Frosted glass surface: light-to-dark translucent fill with a hairline edge. */
fun Context.glass(radiusDp: Int = 16, tint: Int = 0, edge: Int = GLASS_EDGE): GradientDrawable =
    GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(GLASS_TOP, GLASS_BOTTOM)).apply {
        cornerRadius = dp(radiusDp).toFloat()
        setStroke(dp(1), edge)
        if (tint != 0) setColors(intArrayOf(tint, GLASS_BOTTOM))
    }

/** Soft glow around a view (coloured shadow, API 28+; minSdk is 29). */
fun View.glow(color: Int, elevationDp: Int = 10) {
    elevation = resources.displayMetrics.density * elevationDp
    outlineSpotShadowColor = color
    outlineAmbientShadowColor = color
}

/** Gentle press feedback: shrink a little while the finger is down. */
@Suppress("ClickableViewAccessibility")
fun View.pressScale() {
    setOnTouchListener { v, e ->
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> v.animate().scaleX(0.96f).scaleY(0.96f).setDuration(90).start()
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> v.animate().scaleX(1f).scaleY(1f).setDuration(160).start()
        }
        false
    }
}

fun Context.label(text: String, size: Float = 14f, color: Int = TXT, bold: Boolean = false, mono: Boolean = false): TextView =
    TextView(this).apply {
        this.text = text
        textSize = size
        setTextColor(color)
        if (bold) setTypeface(typeface, Typeface.BOLD)
        if (mono) typeface = Typeface.MONOSPACE
    }

fun Context.section(text: String): TextView = label(text.uppercase(), 11f, ACCENT, bold = true).apply {
    setPadding(dp(4), dp(22), 0, dp(8))
    letterSpacing = 0.14f
    setShadowLayer(dp(8).toFloat(), 0f, 0f, ACCENT)
}

/** Glass card that wraps its children. */
fun Context.card(vararg views: View): LinearLayout = LinearLayout(this).apply {
    orientation = LinearLayout.VERTICAL
    background = glass(18)
    setPadding(dp(14), dp(12), dp(14), dp(12))
    for (v in views) addView(v)
}

/**
 * Glass button. Pass an accent colour (ACCENT_BG / DANGER_BG) for a tinted, glowing variant;
 * the default CARD colour gives the plain frosted look.
 */
fun Context.btn(text: String, color: Int = CARD, onClick: () -> Unit): Button = Button(this).apply {
    this.text = text
    isAllCaps = false
    textSize = 13f
    setTextColor(if (color == DANGER_BG) DANGER else TXT)
    stateListAnimator = null
    val edge = when (color) {
        DANGER_BG -> Color.parseColor("#88FF3B5C")
        ACCENT_BG -> Color.parseColor("#9922D3EE")
        else -> GLASS_EDGE
    }
    background = glass(14, if (color == CARD) 0 else color, edge)
    if (color != CARD) glow(if (color == DANGER_BG) DANGER else ACCENT, 6)
    minHeight = dp(40)
    minimumHeight = dp(40)
    setPadding(dp(10), dp(8), dp(10), dp(8))
    pressScale()
    setOnClickListener { onClick() }
}

fun Context.edit(hint: String, init: String = "", password: Boolean = false): EditText = EditText(this).apply {
    this.hint = hint
    setText(init)
    setTextColor(TXT)
    setHintTextColor(DIM)
    setSingleLine(true)
    background = glass(12)
    setPadding(dp(12), dp(10), dp(12), dp(10))
    inputType = if (password) InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
    else InputType.TYPE_CLASS_TEXT
}

fun Context.progress(): ProgressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
    max = 100
    progressTintList = ColorStateList.valueOf(ACCENT)
    progressBackgroundTintList = ColorStateList.valueOf(Color.parseColor("#22FFFFFF"))
}

fun Context.vbox(): LinearLayout = LinearLayout(this).apply {
    orientation = LinearLayout.VERTICAL
}

/** Equal-width row. */
fun Context.hbox(vararg views: View): LinearLayout = LinearLayout(this).apply {
    orientation = LinearLayout.HORIZONTAL
    gravity = Gravity.CENTER_VERTICAL
    for (v in views) {
        addView(v, LinearLayout.LayoutParams(0, WRAP, 1f).apply { setMargins(dp(3), dp(3), dp(3), dp(3)) })
    }
}

fun Context.fmtBytes(n: Long): String = when {
    n >= 1024L * 1024L -> String.format("%.2f MB", n / 1048576.0)
    n >= 1024L -> String.format("%.1f KB", n / 1024.0)
    else -> "$n B"
}
