package com.adi.pet

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView

val BG: Int = Color.parseColor("#0E0F14")
val CARD: Int = Color.parseColor("#1D2030")
val ACCENT: Int = Color.parseColor("#8FA8FF")
val TXT: Int = Color.parseColor("#E8E9EF")
val DIM: Int = Color.parseColor("#9498AC")
val DANGER: Int = Color.parseColor("#FF7A7A")
val DANGER_BG: Int = Color.parseColor("#44FF7A7A")

const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT

fun Context.dp(v: Int): Int = (v * resources.displayMetrics.density + 0.5f).toInt()

fun rounded(color: Int, radiusPx: Float): GradientDrawable = GradientDrawable().apply {
    setColor(color)
    cornerRadius = radiusPx
}

fun Context.label(text: String, size: Float = 14f, color: Int = TXT, bold: Boolean = false, mono: Boolean = false): TextView =
    TextView(this).apply {
        this.text = text
        textSize = size
        setTextColor(color)
        if (bold) setTypeface(typeface, Typeface.BOLD)
        if (mono) typeface = Typeface.MONOSPACE
    }

fun Context.section(text: String): TextView = label(text.uppercase(), 12f, ACCENT, bold = true).apply {
    setPadding(0, dp(18), 0, dp(6))
}

fun Context.btn(text: String, color: Int = CARD, onClick: () -> Unit): Button = Button(this).apply {
    this.text = text
    isAllCaps = false
    setTextColor(TXT)
    background = rounded(color, dp(12).toFloat())
    setPadding(dp(10), dp(8), dp(10), dp(8))
    setOnClickListener { onClick() }
}

fun Context.edit(hint: String, init: String = "", password: Boolean = false): EditText = EditText(this).apply {
    this.hint = hint
    setText(init)
    setTextColor(TXT)
    setHintTextColor(DIM)
    setSingleLine(true)
    inputType = if (password) InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
    else InputType.TYPE_CLASS_TEXT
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
