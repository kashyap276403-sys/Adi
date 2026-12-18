package com.adi.pet

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView

/** Four rising bars, filled up to [bars]. */
class SignalBars(ctx: Context) : View(ctx) {
    var bars: Int = 0
        set(v) {
            field = v
            invalidate()
        }
    private val on = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = ACCENT }
    private val off = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#33FFFFFF") }

    override fun onDraw(c: Canvas) {
        val w = width.toFloat()
        val hh = height.toFloat()
        val bw = w / 6.25f
        for (i in 0 until 4) {
            val bh = hh * (i + 1) / 4f
            val left = i * bw * 1.75f
            c.drawRoundRect(left, hh - bh, left + bw, hh, bw / 3f, bw / 3f, if (i < bars) on else off)
        }
    }
}

/**
 * The "Device monitor" section: live health strip, I/O pills, RAM / flash / LittleFS meters, system card and
 * quick actions. It only draws what it is given ([render]); the activity decides when telemetry runs.
 *
 * @param send sends a pet command (the activity checks the link)
 * @param confirmRestart asks before a remote restart, then calls the given action
 * @param onPauseToggle the user pressed Pause / Resume
 */
class DeviceMonitor(
    private val ctx: Context,
    private val send: (String) -> Unit,
    private val confirmRestart: (() -> Unit) -> Unit,
    private val onPauseToggle: () -> Unit
) {
    val view: LinearLayout = ctx.vbox()

    private val AMBER = Color.parseColor("#FBBF24")

    // header
    private val stateText = ctx.label("Not connected", 12f, DIM, bold = true)
    private val pauseBtn = ctx.btn("Pause") { onPauseToggle() }

    // health strip
    private val batVal = ctx.label("--", 22f, TXT, bold = true)
    private val batSub = ctx.label("", 11f, DIM)
    private val tempVal = ctx.label("--", 22f, TXT, bold = true)
    private val tempSub = ctx.label("", 11f, DIM)
    private val bars = SignalBars(ctx)
    private val rssiSub = ctx.label("", 11f, DIM)
    private val upVal = ctx.label("--:--:--", 17f, TXT, bold = true)
    private val upSub = ctx.label("", 11f, DIM)

    // I/O
    private class Pill(val box: LinearLayout, val name: TextView, val sub: TextView)
    private val pTop = pill("TOP", "GPIO 3")
    private val pLeft = pill("LEFT", "GPIO 4")
    private val pRight = pill("RIGHT", "GPIO 5")
    private val pNext = pill("NEXT", "GPIO 0")
    private val pSel = pill("SELECT", "GPIO 1")
    private val pillState = HashMap<Pill, Boolean>()

    // meters
    private class Meter(val box: LinearLayout, val right: TextView, val bar: ProgressBar, val detail: TextView)
    private val mRam = meter("RAM (heap)")
    private val mFlash = meter("Firmware slot")
    private val mFs = meter("LittleFS storage")
    private val filesText = ctx.label("", 12f, TXT, mono = true)

    // system
    private val sysText = ctx.label("Waiting for data...", 12f, TXT, mono = true)

    // actions
    private var lastTel = Telemetry()
    private val wifiBtn = ctx.btn("Wi-Fi") { send(if (lastTel.wifi == "OFF") "WIFI:ON" else "WIFI:OFF") }
    private val cpuBtn = ctx.btn("CPU") { send("CPU:" + if (lastTel.cpuMhz >= 160) "80" else "160") }
    private val sleepBtn = ctx.btn("Sleep") {
        if (lastTel.asleep) {
            send("SLEEP:0")
            send("MOOD:IDLE")
        } else {
            send("SLEEP:1")
        }
    }

    init {
        // header
        val head = ctx.hbox(stateText, pauseBtn)
        (stateText.layoutParams as LinearLayout.LayoutParams).weight = 2f
        view.addView(head)

        // health strip
        val tBat = tile("BATTERY", batVal, batSub)
        val tTemp = tile("CHIP TEMP", tempVal, tempSub)
        val sigBox = ctx.vbox().apply {
            gravity = Gravity.CENTER_HORIZONTAL
            addView(ctx.label("SIGNAL", 10f, DIM, bold = true).apply { letterSpacing = 0.1f })
            addView(bars, LinearLayout.LayoutParams(ctx.dp(30), ctx.dp(24)).apply { topMargin = ctx.dp(6); bottomMargin = ctx.dp(4) })
            addView(rssiSub)
        }
        val tUp = tile("UPTIME", upVal, upSub)
        val strip = ctx.hbox(tBat, tTemp, sigBox, tUp)
        val stripCard = ctx.card(strip)
        stripCard.glow(ACCENT, 6)
        view.addView(stripCard, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = ctx.dp(4) })

        // I/O visualizer
        view.addView(ctx.section("Touch and buttons"))
        view.addView(ctx.label("Touch a sensor or press a button on the pet: its pill lights up. Handy to test the soldering.", 12f, DIM))
        val ioCard = ctx.card(
            ctx.hbox(pTop.box, pLeft.box, pRight.box),
            ctx.hbox(pNext.box, pSel.box)
        )
        view.addView(ioCard, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = ctx.dp(6) })

        // meters
        view.addView(ctx.section("Memory and storage"))
        val meters = ctx.card(mRam.box, mFlash.box, mFs.box, filesText)
        view.addView(meters)

        // system
        view.addView(ctx.section("System"))
        view.addView(ctx.card(sysText))

        // quick actions
        view.addView(ctx.section("Power and thermal"))
        view.addView(ctx.hbox(wifiBtn, cpuBtn))
        view.addView(ctx.hbox(sleepBtn, ctx.btn("Restart pet", DANGER_BG) { confirmRestart { send("RESTART") } }))
        view.addView(ctx.btn("Refresh now") { send("MON:ONCE") }, LinearLayout.LayoutParams(MATCH, WRAP).apply { setMargins(ctx.dp(3), ctx.dp(3), ctx.dp(3), ctx.dp(3)) })

        render(lastTel)
        setPillsOff()
    }

    private fun tile(title: String, value: TextView, sub: TextView): LinearLayout = ctx.vbox().apply {
        gravity = Gravity.CENTER_HORIZONTAL
        addView(ctx.label(title, 10f, DIM, bold = true).apply { letterSpacing = 0.1f })
        addView(value)
        addView(sub)
    }

    private fun pill(name: String, sub: String): Pill {
        val n = ctx.label(name, 14f, DIM, bold = true).apply { gravity = Gravity.CENTER }
        val s = ctx.label(sub, 10f, DIM).apply { gravity = Gravity.CENTER }
        val box = ctx.vbox().apply {
            gravity = Gravity.CENTER
            setPadding(ctx.dp(4), ctx.dp(10), ctx.dp(4), ctx.dp(10))
            background = ctx.glass(14)
            addView(n)
            addView(s)
        }
        return Pill(box, n, s)
    }

    private fun setPill(p: Pill, on: Boolean, subText: String) {
        p.sub.text = subText
        if (pillState[p] == on) return
        pillState[p] = on
        if (on) {
            p.box.background = ctx.glass(14, Color.parseColor("#6622D3EE"), ACCENT)
            p.box.glow(ACCENT, 10)
            p.name.setTextColor(ACCENT)
            p.name.setShadowLayer(ctx.dp(8).toFloat(), 0f, 0f, ACCENT)
        } else {
            p.box.background = ctx.glass(14)
            p.box.elevation = 0f
            p.name.setTextColor(DIM)
            p.name.setShadowLayer(0f, 0f, 0f, 0)
        }
    }

    private fun setPillsOff() {
        setPill(pTop, false, "GPIO 3")
        setPill(pLeft, false, "GPIO 4")
        setPill(pRight, false, "GPIO 5")
        setPill(pNext, false, "GPIO 0")
        setPill(pSel, false, "GPIO 1")
    }

    private fun meter(title: String): Meter {
        val t = ctx.label(title, 12f, TXT, bold = true)
        val r = ctx.label("--", 12f, DIM).apply { gravity = Gravity.END }
        val bar = ctx.progress().apply { max = 1000 }
        val d = ctx.label("", 11f, DIM)
        val box = ctx.vbox().apply {
            setPadding(0, ctx.dp(4), 0, ctx.dp(8))
            addView(ctx.hbox(t, r))
            addView(bar, LinearLayout.LayoutParams(MATCH, ctx.dp(8)).apply { topMargin = ctx.dp(2) })
            addView(d)
        }
        return Meter(box, r, bar, d)
    }

    private fun setMeter(m: Meter, frac: Float, right: String, detail: String, color: Int = ACCENT) {
        m.right.text = right
        m.detail.text = detail
        m.bar.progressTintList = android.content.res.ColorStateList.valueOf(color)
        m.bar.setProgress((frac * 1000f).toInt(), true)
    }

    /** One line at the top: LIVE, paused (why), or why there is no data. */
    fun setState(text: String, live: Boolean) {
        stateText.text = text
        stateText.setTextColor(if (live) ACCENT else DIM)
        stateText.setShadowLayer(if (live) ctx.dp(6).toFloat() else 0f, 0f, 0f, ACCENT)
    }

    fun setPaused(paused: Boolean) {
        pauseBtn.text = if (paused) "Resume" else "Pause"
    }

    fun render(t: Telemetry) {
        lastTel = t

        // health strip
        if (t.gotLive) {
            batVal.text = if (t.batPct >= 0) "${t.batPct}%" else "n/a"
            batSub.text = if (t.batPct >= 0) Telemetry.volts(t.batMv) + "\n" + Telemetry.batteryWord(t.batState) else "no battery"
            val col = when (t.thermal) {
                Thermal.COOL -> ACCENT
                Thermal.WARM -> AMBER
                Thermal.HOT -> DANGER
            }
            tempVal.text = String.format("%.1f\u00B0C", t.tempC)
            tempVal.setTextColor(col)
            tempSub.text = when (t.thermal) {
                Thermal.COOL -> "cool"
                Thermal.WARM -> "warm"
                Thermal.HOT -> "hot"
            }
            tempSub.setTextColor(col)
            bars.bars = Telemetry.rssiBars(t.rssi)
            rssiSub.text = if (t.rssi != 0) "${t.rssi} dBm" else "n/a"
            upVal.text = Telemetry.uptime(t.upSec)
            upSub.text = "pet clock " + t.clock
        }
        batVal.setTextColor(if (t.batState == "L") DANGER else TXT)

        // I/O pills
        if (t.gotIo) {
            setPill(pTop, t.pin(0x01), "GPIO 3 \u00B7 ${t.tapTop} taps")
            setPill(pLeft, t.pin(0x02), "GPIO 4 \u00B7 ${t.tapLeft} taps")
            setPill(pRight, t.pin(0x04), "GPIO 5 \u00B7 ${t.tapRight} taps")
            setPill(pNext, t.pin(0x08), "GPIO 0 \u00B7 " + if (t.pin(0x08)) "PRESSED" else "released")
            setPill(pSel, t.pin(0x10), "GPIO 1 \u00B7 " + if (t.pin(0x10)) "PRESSED" else "released")
        }

        // meters
        if (t.gotLive && t.heapTotalKb > 0) {
            val used = (t.heapTotalKb - t.heapFreeKb).coerceAtLeast(0)
            setMeter(
                mRam, Telemetry.frac(used, t.heapTotalKb), "${t.heapFreeKb} KB free",
                "used $used of ${t.heapTotalKb} KB   lowest free ${t.heapMinKb} KB   biggest block ${t.heapMaxBlockKb} KB",
                if (t.heapFreeKb < 30) DANGER else ACCENT
            )
        }
        if (t.gotSys) {
            val slot = t.sketchKb + t.freeOtaKb
            setMeter(
                mFlash, Telemetry.frac(t.sketchKb, slot), "${t.freeOtaKb} KB free",
                "firmware ${t.sketchKb} KB of ${slot} KB slot   flash ${t.flashKb} KB   active ${t.partition}"
            )
            setMeter(
                mFs, Telemetry.frac(t.fsUsedKb, t.fsTotalKb), "${t.fsFreeKb} KB free",
                "used ${t.fsUsedKb} of ${t.fsTotalKb} KB"
            )
        }
        val files = t.allFiles
        filesText.text = when {
            !t.gotSys -> ""
            files.isEmpty() -> "no files saved"
            else -> files.joinToString("\n") { String.format("%-22s %s", it.name.take(22), ctx.fmtBytes(it.size)) } +
                if (t.fileTotal > files.size) "\n... ${t.fileTotal - files.size} more" else ""
        }

        // system card
        if (t.gotSys || t.gotLive || t.gotIo) {
            val sb = StringBuilder()
            sb.append("Firmware   ").append(t.fw.ifEmpty { "?" }).append("\n")
            sb.append("Chip       ").append(t.chip).append("   ").append(t.cpuMhz).append(" MHz\n")
            sb.append("Reset      ").append(t.resetReason.ifEmpty { "?" }).append("   boots ").append(t.bootCount).append("\n")
            sb.append("Wi-Fi      ").append(t.wifi)
            if (t.ip.isNotEmpty()) sb.append("  ").append(t.ip)
            sb.append("\n")
            sb.append("MAC        ").append(t.mac.ifEmpty { "?" }).append("\n")
            sb.append("OLED       ").append(if (t.oledOk) "OK" else "DISCONNECTED").append("   contrast ").append(t.contrast).append("\n")
            sb.append("Screen     ").append(t.screen).append(" / ").append(t.page).append("   mood ").append(t.mood).append("\n")
            sb.append("Pet        ").append(if (t.asleep) "asleep" else "awake").append("   link MTU ").append(t.mtu)
            sysText.text = sb.toString()
        }

        // actions follow the real state
        wifiBtn.text = if (t.wifi == "OFF") "Turn Wi-Fi on" else "Turn Wi-Fi off (cooler)"
        cpuBtn.text = if (t.cpuMhz >= 160) "CPU 160 \u2192 80 MHz" else "CPU 80 \u2192 160 MHz"
        sleepBtn.text = if (t.asleep) "Wake pet" else "Put pet to sleep"
    }
}
