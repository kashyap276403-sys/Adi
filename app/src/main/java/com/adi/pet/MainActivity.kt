package com.adi.pet

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.bluetooth.BluetoothDevice
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.BitmapDrawable
import android.provider.Settings
import android.widget.ImageView
import android.net.Uri
import android.text.Editable
import android.text.TextWatcher
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import android.content.res.ColorStateList
import java.util.TimeZone

class MainActivity : Activity(), BleClient.Listener {

    private companion object {
        const val REQ_ANIM = 43
        const val REQ_VIDEO = 44
    }

    private lateinit var ble: BleClient
    private lateinit var prefs: SharedPreferences
    private val h = Handler(Looper.getMainLooper())

    private val found = LinkedHashMap<String, BluetoothDevice>()
    private var status: StatusInfo? = null

    // views
    private lateinit var barText: TextView
    private lateinit var content: FrameLayout
    private val pages = ArrayList<View>()
    private val tabs = ArrayList<TextView>()
    private var currentPage = -1
    private lateinit var deviceBox: LinearLayout
    private lateinit var logText: TextView
    private lateinit var secretEdit: EditText
    private lateinit var statusText: TextView
    private lateinit var msgEdit: EditText
    private lateinit var draw: DrawView
    private lateinit var streamBtn: TextView
    private lateinit var streamText: EditText
    private lateinit var storageSummary: TextView
    private lateinit var storageFiles: LinearLayout
    private lateinit var cleanBtn: TextView
    private lateinit var wifiInfo: TextView
    private lateinit var binInfo: TextView
    private lateinit var verEdit: EditText
    private lateinit var otaBar: ProgressBar
    private lateinit var otaText: TextView

    // stream state
    private var streaming = false
    private var streamSeq = 0
    private var firstFrame = true
    private var frameDirty = true
    private var lastSend = 0L

    // player: animation.h / ZIP and video share one frame list
    private enum class Src { PAD, ANIM, VIDEO }
    private var src = Src.PAD
    private var loadedSrc = Src.PAD
    private var rawFrames: List<ByteArray> = emptyList()   // as read from animation.h
    private var frames: List<ByteArray> = emptyList()      // SSD1306 page layout, ready to send
    private var playName = ""
    private var frameIdx = 0
    private var playing = false
    private var pendingPlay = false
    private var playFps = 15
    private var lastAdv = 0L
    private var rowsMsb = true
    private var invertFrames = false
    private var ditherVideo = true
    private var converter: VideoConverter? = null
    private var liveTyping = false
    private var npOn = false
    private var pendingNp = false
    private var lastNp = 0L
    private val npRenderer = NowPlayingRenderer()
    private lateinit var npInfo: TextView
    private lateinit var npBtn: TextView
    private lateinit var gridBtn: TextView
    private lateinit var animInfo: TextView
    private lateinit var playInfo: TextView
    private lateinit var scrub: SeekBar
    private lateinit var fpsBar: SeekBar
    private lateinit var fpsText: TextView
    private lateinit var playBtn: TextView
    private lateinit var layoutBtn: TextView
    private lateinit var invertBtn: TextView
    private lateinit var ditherBtn: TextView
    private lateinit var liveBtn: TextView
    private lateinit var vidBar: ProgressBar
    private lateinit var vidText: TextView

    // OTA state
    private var binBytes: ByteArray? = null
    private var ota: OtaUploader? = null
    private val logLines = ArrayDeque<String>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = getSharedPreferences("adi", MODE_PRIVATE)
        ble = BleClient(this)
        ble.listener = this
        window.statusBarColor = BG
        window.navigationBarColor = BG

        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.setBackgroundColor(BG)

        // header: product name and live connection line
        val title = label("ECHO OS", 22f, TXT, bold = true)
        title.letterSpacing = 0.12f
        title.setShadowLayer(dp(12).toFloat(), 0f, 0f, ACCENT)
        barText = label("Not connected", 12f, DIM)
        val head = vbox()
        head.setPadding(dp(20), dp(36), dp(20), dp(8))
        head.addView(title)
        head.addView(barText)

        content = FrameLayout(this)
        pages.add(scroll(buildConnect()))
        pages.add(scroll(buildControl()))
        pages.add(scroll(buildStream()))
        pages.add(scroll(buildStorage()))
        pages.add(scroll(buildUpdate()))
        for (p in pages) {
            p.visibility = View.GONE
            content.addView(p, FrameLayout.LayoutParams(MATCH, MATCH))
        }

        // floating glass tab bar
        val names = listOf("Connect", "Control", "Stream", "Storage", "Update")
        val bar = LinearLayout(this)
        bar.orientation = LinearLayout.HORIZONTAL
        bar.background = glass(26)
        bar.setPadding(dp(6), dp(6), dp(6), dp(6))
        bar.glow(ACCENT, 8)
        for ((i, n) in names.withIndex()) {
            val t = label(n, 12f, DIM, bold = true)
            t.gravity = Gravity.CENTER
            t.setPadding(0, dp(11), 0, dp(11))
            t.pressScale()
            t.setOnClickListener { showPage(i) }
            tabs.add(t)
            bar.addView(t, LinearLayout.LayoutParams(0, WRAP, 1f))
        }

        root.addView(head, LinearLayout.LayoutParams(MATCH, WRAP))
        root.addView(content, LinearLayout.LayoutParams(MATCH, 0, 1f))
        root.addView(bar, LinearLayout.LayoutParams(MATCH, WRAP).apply { setMargins(dp(14), dp(6), dp(14), dp(14)) })
        setContentView(root)
        showPage(0)
        renderStatus()
        NowPlaying.onChange = { updateNpUi() }
    }

    override fun onResume() {
        super.onResume()
        updateNpUi()                 // the user may just have allowed notification access
        // open the app and it links by itself: no scan, straight to the last pet
        h.postDelayed({ autoConnect() }, 250)
    }

    private fun autoConnect() {
        if (ble.state != BleClient.State.IDLE) return
        if (!hasPermissions() || !ble.isBluetoothOn()) return
        if (!prefs.getBoolean("auto", true)) return
        val addr = prefs.getString("last", null) ?: return
        val d = ble.deviceFor(addr) ?: return
        connectTo(d)
    }

    override fun onDestroy() {
        converter?.cancelled = true
        NowPlaying.onChange = null
        ble.listener = null
        ble.disconnect()
        super.onDestroy()
    }

    private fun scroll(v: View): ScrollView {
        v.setPadding(dp(16), dp(2), dp(16), dp(20))
        return ScrollView(this).apply {
            overScrollMode = View.OVER_SCROLL_NEVER
            isVerticalScrollBarEnabled = false
            addView(v, FrameLayout.LayoutParams(MATCH, WRAP))
        }
    }

    /** Cross-fade with a small slide. The page that is leaving slides the opposite way. */
    private fun showPage(i: Int) {
        if (i == currentPage) return
        val incoming = pages[i]
        val outgoing = pages.getOrNull(currentPage)
        val dir = if (i > currentPage) 1 else -1
        for (p in pages) {
            if (p !== incoming && p !== outgoing) {
                p.animate().cancel()
                p.visibility = View.GONE
            }
        }
        incoming.animate().cancel()
        incoming.visibility = View.VISIBLE
        if (outgoing == null) {
            incoming.alpha = 1f
            incoming.translationX = 0f
        } else {
            incoming.alpha = 0f
            incoming.translationX = dp(28) * dir.toFloat()
            incoming.animate().alpha(1f).translationX(0f).setDuration(240).start()
            outgoing.animate().cancel()
            outgoing.animate().alpha(0f).translationX(-dp(28) * dir.toFloat()).setDuration(160)
                .withEndAction {
                    if (pages[currentPage] !== outgoing) outgoing.visibility = View.GONE
                    outgoing.translationX = 0f
                }.start()
        }
        currentPage = i
        for ((k, t) in tabs.withIndex()) {
            val on = k == i
            t.setTextColor(if (on) ACCENT else DIM)
            t.background = if (on) glass(20, ACCENT_BG, Color.parseColor("#9922D3EE")) else null
            t.setShadowLayer(if (on) dp(8).toFloat() else 0f, 0f, 0f, ACCENT)
        }
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()

    private fun authed(): Boolean {
        if (ble.state != BleClient.State.AUTHED) {
            toast("Connect to ECHO-BOT first (Connect tab)")
            return false
        }
        return true
    }

    private fun cmd(text: String) {
        if (authed()) ble.command(text)
    }

    /** Pads a short last row so its buttons keep the same width as the rows above. */
    private fun chipRows(items: List<Pair<String, () -> Unit>>, perRow: Int = 4): List<LinearLayout> =
        items.chunked(perRow).map { row ->
            val views = ArrayList<View>()
            for ((name, action) in row) views.add(btn(name) { action() })
            while (views.size < perRow) views.add(View(this))
            hbox(*views.toTypedArray())
        }

    // ------------------------------------------------------------------ Connect tab
    private fun buildConnect(): View {
        val v = vbox()
        v.addView(section("App secret"))
        v.addView(label("Same as the pairing passkey (849273). Android asks for the passkey once, in a system dialog.", 12f, DIM))
        secretEdit = edit("App secret", prefs.getString("secret", "849273") ?: "849273")
        v.addView(secretEdit, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(8) })
        v.addView(section("Device"))
        v.addView(hbox(btn("Scan", ACCENT_BG) { startScan() }, btn("Disconnect") { prefs.edit().putBoolean("auto", false).apply(); ble.disconnect() }))
        v.addView(hbox(
            btn("Reconnect last") { reconnectLast() },
            btn("Forget pairing", DANGER_BG) { forgetLast() }
        ))
        deviceBox = vbox()
        v.addView(deviceBox)
        v.addView(section("Log"))
        logText = label("", 11f, DIM, mono = true)
        v.addView(card(logText))
        return v
    }

    private fun permissionsNeeded(): Array<String> =
        if (Build.VERSION.SDK_INT >= 31) arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        else arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)

    private fun hasPermissions(): Boolean =
        permissionsNeeded().all { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }

    private fun startScan() {
        if (!hasPermissions()) {
            requestPermissions(permissionsNeeded(), 1)
            return
        }
        if (!ble.isBluetoothOn()) {
            toast("Turn Bluetooth on first")
            return
        }
        found.clear()
        deviceBox.removeAllViews()
        ble.startScan()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != 1) return   // 2 = notification permission, nothing to do
        if (grantResults.isNotEmpty() && grantResults.all { it == PackageManager.PERMISSION_GRANTED }) startScan()
        else toast("Bluetooth permission is required")
    }

    private fun connectTo(d: BluetoothDevice) {
        val secret = secretEdit.text.toString()
        prefs.edit().putString("secret", secret).putString("last", d.address).putBoolean("auto", true).apply()
        ble.connect(d, secret)
    }

    private fun reconnectLast() {
        if (!hasPermissions()) { requestPermissions(permissionsNeeded(), 1); return }
        val addr = prefs.getString("last", null)
        val d = if (addr != null) ble.deviceFor(addr) else null
        if (d == null) toast("No previous device, scan first") else connectTo(d)
    }

    private fun forgetLast() {
        val addr = prefs.getString("last", null)
        val d = if (addr != null) ble.deviceFor(addr) else null
        if (d != null && ble.forgetBond(d)) toast("Pairing removed, also remove it in system Bluetooth settings if scan still fails")
        else toast("Could not remove pairing, remove it in system Bluetooth settings")
    }

    // ------------------------------------------------------------------ Control tab
    private fun buildControl(): View {
        val v = vbox()
        v.addView(section("Status"))
        statusText = label("Not connected", 13f, TXT, mono = true)
        v.addView(card(statusText).also { it.glow(ACCENT, 6) })

        v.addView(section("Mood"))
        val moods = listOf(
            "Idle" to "IDLE", "Happy" to "HAPPY", "Surprised" to "SURPRISED", "Dizzy" to "DIZZY",
            "Angry" to "ANGRY", "Look L" to "LOOK_LEFT", "Look R" to "LOOK_RIGHT", "Wink" to "WINK",
            "Whistle" to "WHISTLE", "Tickle" to "TICKLE", "Sleep" to "SLEEP", "DJ" to "DJ", "Brow" to "BROW"
        )
        for (row in chipRows(moods.map { (n, c) -> n to { cmd("MOOD:$c") } })) v.addView(row)

        v.addView(section("Screen"))
        v.addView(hbox(btn("Home") { cmd("MODE:HOME") }, btn("Menu") { cmd("MODE:MENU") }))

        v.addView(section("Message on the pet"))
        msgEdit = edit("Up to 60 characters", "HELLO")
        v.addView(msgEdit)
        v.addView(btn("Show message", ACCENT_BG) { cmd("TEXT:" + msgEdit.text.toString()) })

        v.addView(section("Study timer"))
        v.addView(hbox(
            btn("15 min") { cmd("TIMER:START:15") }, btn("25 min") { cmd("TIMER:START:25") },
            btn("45 min") { cmd("TIMER:START:45") }, btn("60 min") { cmd("TIMER:START:60") }
        ))
        v.addView(hbox(btn("Resume") { cmd("TIMER:START") }, btn("Pause") { cmd("TIMER:PAUSE") }, btn("Reset") { cmd("TIMER:RESET") }))

        v.addView(section("Alarm countdown"))
        v.addView(hbox(
            btn("5 min") { cmd("ALARM:5") }, btn("15 min") { cmd("ALARM:15") },
            btn("30 min") { cmd("ALARM:30") }, btn("Off") { cmd("ALARM:0") }
        ))

        v.addView(section("Switches"))
        v.addView(hbox(
            btn("Mute on / off") { cmd("MUTE:" + if (status?.mute == true) "0" else "1") },
            btn("Key lock on / off") { cmd("KEYLOCK:" + if (status?.keyLock == true) "0" else "1") }
        ))

        v.addView(section("Display and clock"))
        v.addView(hbox(btn("Display off") { cmd("SLEEP:1") }, btn("Display on") { cmd("SLEEP:0") }))
        v.addView(btn("Sync time from phone", ACCENT_BG) {
            val now = System.currentTimeMillis()
            val tz = TimeZone.getDefault().getOffset(now) / 60000
            cmd("TIME:${now / 1000}:$tz")
        })
        return v
    }

    private fun renderStatus() {
        val s = status
        statusText.text = if (s == null) "Not connected" else s.summary()
    }

    // ------------------------------------------------------------------ Stream tab
    private fun buildStream(): View {
        val v = vbox()
        v.addView(section("Draw on the OLED"))
        v.addView(label("Start the stream, then draw. The pad is the 128x64 screen. Button 1 or a left touch on the pet stops it.", 12f, DIM))
        draw = DrawView(this)
        draw.onChange = { frameDirty = true }
        draw.onUserDraw = {
            if (src != Src.PAD) stopPlayer()
            if (npOn || pendingNp) stopNp()
        }
        v.addView(draw, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(10) })
        streamBtn = btn("Start stream", ACCENT_BG) { toggleStream() }
        v.addView(streamBtn, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(8) })
        v.addView(hbox(
            btn("Clear") { padMode(); draw.clear() },
            btn("Invert") { padMode(); draw.invert() },
            btn("Pen / eraser") {
                draw.erase = !draw.erase
                toast(if (draw.erase) "Eraser" else "Pen")
            }
        ))
        gridBtn = btn("Grid: 128x64 (fine)") { toggleGrid() }
        v.addView(hbox(
            btn("Preview") { previewPad() },
            btn("Send to Pet", ACCENT_BG) { sendPad() },
            gridBtn
        ))
        streamText = edit("Text to stamp", "HI")
        v.addView(streamText)
        liveBtn = btn("Live typing: off") { toggleLive() }
        v.addView(hbox(btn("Stamp text") { padMode(); draw.stamp(streamText.text.toString()) }, liveBtn))
        streamText.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                if (liveTyping) liveText(s?.toString() ?: "")
            }
        })

        v.addView(section("Now playing"))
        v.addView(label("Shows the song from Echo Music, YouTube Music or any media app on the pet: DJ sunglasses, a scrolling title and artist, and moving bars. The bars are animated while music plays, not a real spectrum. Keep this app open.", 12f, DIM))
        npInfo = label("", 12f, TXT, mono = true)
        v.addView(card(npInfo), LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(6) })
        npBtn = btn("Start now playing", ACCENT_BG) { toggleNp() }
        v.addView(hbox(npBtn, btn("Notification access") { openListenerSettings() }))
        updateNpUi()

        v.addView(section("Play ZIP / animation.h"))
        v.addView(label("Pick a .zip (for example KOLAVERI.zip) or an animation.h with 1024-byte frames, 128x64, MSB first. Nothing is flashed, frames go live over BLE.", 12f, DIM))
        v.addView(btn("Choose .zip / .h", ACCENT_BG) { pickFile(REQ_ANIM, "*/*") }, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(8) })
        animInfo = label("Nothing loaded", 12f, TXT, mono = true)
        v.addView(card(animInfo), LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(6) })
        layoutBtn = btn("Frames: rows, MSB") { toggleLayout() }
        invertBtn = btn("Invert: off") { toggleInvert() }
        v.addView(hbox(layoutBtn, invertBtn))

        v.addView(section("Play video (MP4)"))
        v.addView(label("The video is converted to 128x64, 1 bit (shrunk to fit, black bars) and then streamed. Long clips take a while to convert. The phone screen stays on.", 12f, DIM))
        ditherBtn = btn("Dither: on") { toggleDither() }
        v.addView(hbox(btn("Choose video", ACCENT_BG) { pickFile(REQ_VIDEO, "video/*") }, ditherBtn),
            LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(8) })
        vidBar = progress()
        v.addView(vidBar)
        vidText = label("", 12f, DIM)
        v.addView(vidText)
        v.addView(btn("Cancel conversion", DANGER_BG) { converter?.cancelled = true })

        v.addView(section("Player"))
        playInfo = label("Nothing loaded", 13f, TXT, mono = true)
        v.addView(card(playInfo))
        scrub = SeekBar(this)
        tint(scrub)
        scrub.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser && frames.isNotEmpty()) {
                    frameIdx = progress.coerceIn(0, frames.size - 1)
                    frameDirty = true
                    updatePlayUi(false)
                }
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })
        v.addView(scrub, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(6) })
        fpsText = label("FPS: $playFps", 12f, DIM)
        v.addView(fpsText)
        fpsBar = SeekBar(this)
        tint(fpsBar)
        fpsBar.max = 15                       // 10 .. 25 fps
        fpsBar.progress = playFps - 10
        fpsBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                playFps = 10 + progress
                fpsText.text = "FPS: $playFps"
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })
        v.addView(fpsBar)
        playBtn = btn("Play", ACCENT_BG) { togglePlay() }
        v.addView(hbox(playBtn, btn("Back to pad") { stopPlayer() }))
        return v
    }

    private fun tint(sb: SeekBar) {
        sb.progressTintList = ColorStateList.valueOf(ACCENT)
        sb.thumbTintList = ColorStateList.valueOf(ACCENT)
        sb.progressBackgroundTintList = ColorStateList.valueOf(Color.parseColor("#33FFFFFF"))
    }

    private fun padMode() {
        if (src != Src.PAD) stopPlayer()
        if (npOn || pendingNp) stopNp()
    }

    // ----- pixel pad: grid, preview, send
    private fun toggleGrid() {
        draw.coarse = !draw.coarse
        gridBtn.text = if (draw.coarse) "Grid: 64x32 (big)" else "Grid: 128x64 (fine)"
    }

    private fun previewPad() {
        val iv = ImageView(this)
        val d = BitmapDrawable(resources, draw.toBitmap())
        d.setFilterBitmap(false)               // crisp pixels, like the real OLED
        iv.setImageDrawable(d)
        iv.scaleType = ImageView.ScaleType.FIT_CENTER
        iv.adjustViewBounds = true
        iv.setBackgroundColor(Color.BLACK)
        iv.setPadding(dp(8), dp(8), dp(8), dp(8))
        AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle("Preview (as on the OLED)")
            .setView(iv)
            .setPositiveButton("Send to Pet") { _, _ -> sendPad() }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun sendPad() {
        if (!authed()) return
        padMode()
        if (!streaming) ble.command("STREAM_START")   // startStreamLoop() sends the pad right away
        else {
            frameDirty = true
            toast("Sent to the pet")
        }
    }

    // ----- now playing
    private fun updateNpUi() {
        if (!::npInfo.isInitialized) return
        npInfo.text = when {
            !NowPlaying.isEnabled(this) -> "Notification access is off.\nTap \"Notification access\" and allow ECHO OS."
            NowPlaying.title.isBlank() -> "Nothing playing yet. Start a song."
            else -> (if (NowPlaying.playing) "playing  " else "paused   ") + NowPlaying.title +
                (if (NowPlaying.artist.isNotBlank()) "\n" + NowPlaying.artist else "")
        }
        npBtn.text = if (npOn || pendingNp) "Stop now playing" else "Start now playing"
    }

    private fun openListenerSettings() {
        try {
            startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
        } catch (e: Exception) {
            toast("Open Settings > Notifications > Notification access")
        }
    }

    private fun toggleNp() {
        if (npOn || pendingNp) { stopNp(); return }
        if (!NowPlaying.isEnabled(this)) {
            AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
                .setTitle("Allow notification access")
                .setMessage("Android only lets apps read the playing song through this permission. ECHO OS reads song title and artist, nothing else.")
                .setPositiveButton("Open settings") { _, _ -> openListenerSettings() }
                .setNegativeButton("Cancel", null)
                .show()
            return
        }
        if (!authed()) return
        stopPlayer()
        ble.command("MOOD:DJ")
        if (!streaming) {
            pendingNp = true                 // startStreamLoop() switches it on once the pet confirms
            ble.command("STREAM_START")
        } else {
            npOn = true
            frameDirty = true
        }
        updateNpUi()
    }

    private fun stopNp() {
        npOn = false
        pendingNp = false
        frameDirty = true
        updateNpUi()
    }

    private fun pickFile(code: Int, mime: String) {
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT)
        i.addCategory(Intent.CATEGORY_OPENABLE)
        i.type = mime
        startActivityForResult(i, code)
    }

    private fun displayName(uri: Uri): String {
        var name = "file"
        try {
            contentResolver.query(uri, null, null, null, null)?.use { c ->
                val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0 && c.moveToFirst()) name = c.getString(idx)
            }
        } catch (_: Exception) {
        }
        return name
    }

    /** Screen stays on while streaming, converting a video or running an update. */
    private fun updateKeepOn() {
        val on = streaming || converter != null || ota?.isRunning == true
        if (on) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    // ----- live typing
    private fun toggleLive() {
        liveTyping = !liveTyping
        liveBtn.text = if (liveTyping) "Live typing: on" else "Live typing: off"
        liveBtn.setTextColor(if (liveTyping) ACCENT else TXT)
        if (liveTyping) {
            if (!streaming) toast("Start the stream to see the text on the pet")
            liveText(streamText.text.toString())
        }
    }

    /** Every keystroke replaces the pad with the typed text, the stream tick sends it right away. */
    private fun liveText(t: String) {
        if (src != Src.PAD) stopPlayer()
        draw.setText(t)
    }

    // ----- animation.h / ZIP
    private fun loadAnim(uri: Uri) {
        val name = displayName(uri)
        animInfo.text = "Reading $name ..."
        Thread {
            val res: AnimLoad = try {
                val bytes = contentResolver.openInputStream(uri)?.use { it.readBytes() }
                if (bytes == null) AnimLoad(name, emptyList(), "Could not open the file") else Anim.load(name, bytes)
            } catch (t: Throwable) {
                AnimLoad(name, emptyList(), "Could not read the file: ${t.message}")
            }
            h.post { applyAnim(res) }
        }.start()
    }

    private fun applyAnim(r: AnimLoad) {
        if (r.error != null) {
            animInfo.text = r.error
            toast(r.error)
            return
        }
        rawFrames = r.frames
        rebuildAnimFrames()
        loadedSrc = Src.ANIM
        src = Src.ANIM
        playName = r.name
        frameIdx = 0
        playing = false
        frameDirty = true
        animInfo.text = "${r.name}\n${r.frames.size} frames, about ${String.format("%.1f", r.frames.size / 15.0)} s at 15 fps"
        updatePlayUi(true)
    }

    private fun rebuildAnimFrames() {
        frames = rawFrames.map { if (rowsMsb) Anim.rowMsbToPages(it) else it }
    }

    private fun toggleLayout() {
        rowsMsb = !rowsMsb
        layoutBtn.text = if (rowsMsb) "Frames: rows, MSB" else "Frames: pages"
        if (loadedSrc == Src.ANIM && rawFrames.isNotEmpty()) {
            rebuildAnimFrames()
            frameDirty = true
        }
    }

    private fun toggleInvert() {
        invertFrames = !invertFrames
        invertBtn.text = if (invertFrames) "Invert: on" else "Invert: off"
        frameDirty = true
    }

    private fun toggleDither() {
        ditherVideo = !ditherVideo
        ditherBtn.text = if (ditherVideo) "Dither: on" else "Dither: off (threshold)"
    }

    // ----- video
    private fun startVideo(uri: Uri) {
        if (converter != null) { toast("A video is already being converted"); return }
        val name = displayName(uri)
        val fps = playFps
        vidBar.progress = 0
        vidText.text = "Opening $name ..."
        val c = VideoConverter(this, uri, fps, ditherVideo,
            { done, total ->
                vidBar.progress = if (total > 0) done * 100 / total else 0
                vidText.text = "Converting $done / $total frames"
            },
            { fr, note, err ->
                converter = null
                updateKeepOn()
                if (err != null) {
                    vidText.text = err
                    toast(err)
                } else {
                    frames = fr
                    loadedSrc = Src.VIDEO
                    src = Src.VIDEO
                    playName = name
                    frameIdx = 0
                    playing = false
                    frameDirty = true
                    fpsBar.progress = fps - 10          // plays at the speed it was converted for
                    vidBar.progress = 100
                    vidText.text = "${fr.size} frames at $fps fps" + (if (note != null) "\n$note" else "")
                    updatePlayUi(true)
                }
            })
        converter = c
        updateKeepOn()
        c.start()
    }

    // ----- player
    private fun togglePlay() {
        if (frames.isEmpty()) { toast("Load a ZIP, .h or video first"); return }
        if (!authed()) return
        if (npOn || pendingNp) stopNp()
        src = loadedSrc
        if (!streaming) {
            pendingPlay = true               // startStreamLoop() begins playback once the pet confirms
            ble.command("STREAM_START")
            return
        }
        playing = !playing
        lastAdv = System.currentTimeMillis()
        frameDirty = true
        updatePlayUi(false)
    }

    private fun stopPlayer() {
        playing = false
        pendingPlay = false
        src = Src.PAD
        frameDirty = true
        updatePlayUi(false)
    }

    private fun updatePlayUi(resetBar: Boolean) {
        playBtn.text = if (playing) "Pause" else "Play"
        if (frames.isEmpty()) {
            playInfo.text = "Nothing loaded"
            return
        }
        if (resetBar) scrub.max = (frames.size - 1).coerceAtLeast(1)
        if (scrub.progress != frameIdx) scrub.progress = frameIdx
        val mode = when {
            src == Src.PAD -> "pad (player idle)"
            playing -> "playing"
            else -> "paused"
        }
        playInfo.text = "$playName\nframe ${frameIdx + 1} / ${frames.size}   $mode"
    }

    private fun toggleStream() {
        if (!streaming) {
            if (authed()) ble.command("STREAM_START")
        } else {
            ble.command("STREAM_STOP")
            stopStreamLoop()
        }
    }

    private fun startStreamLoop() {
        streaming = true
        streamSeq = 0
        firstFrame = true
        frameDirty = true
        streamBtn.text = "Stop stream"
        if (pendingPlay && frames.isNotEmpty()) {
            pendingPlay = false
            src = loadedSrc
            playing = true
            lastAdv = System.currentTimeMillis()
            updatePlayUi(false)
        }
        if (pendingNp) {
            pendingNp = false
            npOn = true
            src = Src.PAD
            playing = false
        }
        updateNpUi()
        updateKeepOn()
        h.removeCallbacks(streamTick)
        h.post(streamTick)
    }

    private fun stopStreamLoop() {
        streaming = false
        playing = false
        pendingPlay = false
        streamBtn.text = "Start stream"
        npOn = false
        pendingNp = false
        updateNpUi()
        h.removeCallbacks(streamTick)
        if (frames.isNotEmpty()) updatePlayUi(false)
        updateKeepOn()
    }

    private val streamTick = object : Runnable {
        override fun run() {
            if (!streaming) return
            val now = System.currentTimeMillis()
            val playerOn = !npOn && src != Src.PAD && frames.isNotEmpty()
            if (npOn && now - lastNp >= 66) {     // about 15 frames per second for the ticker and bars
                lastNp = now
                frameDirty = true
            }
            if (playerOn && playing && now - lastAdv >= 1000L / playFps) {
                lastAdv = now                      // time based: a backed-up link drops frames instead of slowing down
                frameIdx = (frameIdx + 1) % frames.size
                frameDirty = true
                updatePlayUi(false)
            }
            // keep-alive every 500 ms so the pet's 2 s timeout never fires, skip frames if the link is backed up
            if ((frameDirty || now - lastSend > 500) && ble.pending("strm") <= 6) {
                var frame = if (npOn) npRenderer.render(now) else if (playerOn) frames[frameIdx] else Proto.packFrame(draw.px)
                if (playerOn && invertFrames) frame = Anim.invert(frame)
                for (p in Proto.streamPackets(frame, streamSeq, firstFrame, ble.mtu)) ble.writeNr(Ble.STREAM, p, "strm")
                streamSeq = (streamSeq + 1) and 0xFF
                firstFrame = false
                frameDirty = false
                lastSend = now
            }
            h.postDelayed(this, 30)
        }
    }

    // ------------------------------------------------------------------ Storage tab
    private fun buildStorage(): View {
        val v = vbox()
        v.addView(section("Storage"))
        v.addView(btn("Refresh", ACCENT_BG) { if (authed()) ble.command("GET_STORAGE") })
        storageSummary = label("Press Refresh.", 13f, TXT, mono = true)
        v.addView(card(storageSummary), LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(8) })
        v.addView(section("Files on the pet"))
        storageFiles = vbox()
        v.addView(storageFiles)
        v.addView(section("Old firmware slot"))
        v.addView(label("Erases the standby OTA slot to free flash. After this the pet cannot roll back to the previous firmware until the next update.", 12f, DIM))
        cleanBtn = btn("Clean old OTA slot", DANGER_BG) { confirmClean() }
        v.addView(cleanBtn, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(8) })
        return v
    }

    private fun confirmClean() {
        if (!authed()) return
        AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle("Erase old firmware slot?")
            .setMessage("This removes the rollback copy. Continue only if the current firmware works.")
            .setPositiveButton("Erase") { _, _ -> ble.command("CLEAN_OLD_OTA") }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun renderStorage(s: StorageInfo) {
        val sb = StringBuilder()
        sb.append("Flash chip   ${fmtBytes(s.flashChip)}\n")
        sb.append("App slot     ${fmtBytes(s.slotSize)} each\n")
        sb.append("Firmware     ${fmtBytes(s.sketch)} (free in slot ${fmtBytes(s.sketchFree)})\n")
        sb.append("Active       ${s.active} (${s.state}${if (s.confirmed) ", confirmed" else ", not confirmed yet"})\n")
        sb.append("Standby      ${s.standby} (${if (s.standbyUsed) "holds old firmware" else "empty"})\n")
        sb.append("RAM free     ${fmtBytes(s.heapFree)}\n")
        if (s.fsOk) sb.append("Files        ${fmtBytes(s.fsUsed)} used / ${fmtBytes(s.fsTotal)} (${fmtBytes(s.fsFree)} free)")
        else sb.append("Files        filesystem not available")
        storageSummary.text = sb.toString()
        cleanBtn.isEnabled = s.canClean
        cleanBtn.alpha = if (s.canClean) 1f else 0.4f

        storageFiles.removeAllViews()
        if (s.files.isEmpty()) storageFiles.addView(label("No files", 13f, DIM))
        for (f in s.files) {
            val name = label("${f.path}\n${fmtBytes(f.size)}", 12f, TXT, mono = true)
            val del = btn("Delete", DANGER_BG) {
                AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
                    .setTitle("Delete file?")
                    .setMessage(f.path)
                    .setPositiveButton("Delete") { _, _ -> cmd("DELETE_FILE:${f.path}") }
                    .setNegativeButton("Cancel", null)
                    .show()
            }
            val row = LinearLayout(this)
            row.orientation = LinearLayout.HORIZONTAL
            row.gravity = Gravity.CENTER_VERTICAL
            row.background = glass(14)
            row.setPadding(dp(12), dp(8), dp(8), dp(8))
            row.addView(name, LinearLayout.LayoutParams(0, WRAP, 1f))
            row.addView(del, LinearLayout.LayoutParams(WRAP, WRAP))
            storageFiles.addView(row, LinearLayout.LayoutParams(MATCH, WRAP).apply { bottomMargin = dp(6) })
        }
        if (s.moreFiles) storageFiles.addView(label("More files exist than shown (first 10).", 12f, DIM))
    }

    // ------------------------------------------------------------------ Update tab
    private fun buildUpdate(): View {
        val v = vbox()
        v.addView(section("Firmware update over Bluetooth"))
        v.addView(label("Pick echo_firmware.bin from the GitHub build (the app-only image, not echo_factory.bin). Keep the phone close and the app open.", 12f, DIM))
        v.addView(btn("Choose .bin file", ACCENT_BG) { pickBin() }, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(8) })
        binInfo = label("No file chosen", 12f, TXT, mono = true)
        v.addView(card(binInfo), LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(6) })
        verEdit = edit("Firmware version of this file", "1.0.0")
        v.addView(label("Version of the new firmware (major.minor.patch, not older than the running one).", 12f, DIM),
            LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(8) })
        v.addView(verEdit)
        v.addView(btn("Upload firmware", ACCENT_BG) { confirmOta() })
        otaBar = progress()
        v.addView(otaBar, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(8) })
        otaText = label("", 13f, TXT)
        v.addView(otaText)
        v.addView(btn("Abort update", DANGER_BG) { ota?.abort() })

        v.addView(section("Wi-Fi backup (ECHO-BOT)"))
        v.addView(label("Turns the pet's own Wi-Fi hotspot on. It switches itself off after 10 minutes idle and never joins your router.", 12f, DIM))
        v.addView(hbox(
            btn("Wi-Fi on", ACCENT_BG) { cmd("WIFI:ON") },
            btn("Wi-Fi off") { cmd("WIFI:OFF") }
        ))
        wifiInfo = label("Wi-Fi is off", 12f, TXT, mono = true)
        v.addView(card(wifiInfo))
        return v
    }

    private fun pickBin() {
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT)
        i.addCategory(Intent.CATEGORY_OPENABLE)
        i.type = "*/*"
        startActivityForResult(i, 42)
    }

    @Deprecated("simple file picker")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK) return
        val picked = data?.data ?: return
        if (requestCode == REQ_ANIM) { loadAnim(picked); return }
        if (requestCode == REQ_VIDEO) { startVideo(picked); return }
        if (requestCode != 42) return
        val uri = picked
        try {
            val bytes = contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: return
            var name = "file"
            contentResolver.query(uri, null, null, null, null)?.use { c ->
                val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0 && c.moveToFirst()) name = c.getString(idx)
            }
            binBytes = bytes
            val magicOk = bytes.isNotEmpty() && (bytes[0].toInt() and 0xFF) == 0xE9
            binInfo.text = "$name\n${fmtBytes(bytes.size.toLong())}  CRC32 " + String.format("%08X", Proto.crc32(bytes)) +
                if (magicOk) "" else "\nWARNING: does not look like an ESP32 app image"
        } catch (e: Exception) {
            toast("Could not read file: ${e.message}")
        }
    }

    private fun confirmOta() {
        if (!authed()) return
        val bytes = binBytes
        if (bytes == null) { toast("Choose a .bin file first"); return }
        if (ota?.isRunning == true) { toast("An update is already running"); return }
        val ver = verEdit.text.toString().trim()
        if (!Regex("""\d+\.\d+\.\d+""").matches(ver)) { toast("Version must look like 1.2.3"); return }
        AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle("Install firmware $ver?")
            .setMessage("${fmtBytes(bytes.size.toLong())}. Do not close the app or power off the pet until it finishes.")
            .setPositiveButton("Install") { _, _ -> startOta(bytes, ver) }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun startOta(bytes: ByteArray, ver: String) {
        if (streaming) { ble.command("STREAM_STOP"); stopStreamLoop() }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        otaBar.progress = 0
        val u = OtaUploader(ble, bytes, ver,
            { pct, msg -> otaBar.progress = pct; otaText.text = msg },
            { ok, msg ->
                otaText.text = msg
                if (ok) otaBar.progress = 100
                toast(msg)
                ota = null
                updateKeepOn()
            })
        ota = u
        // a short pause lets the stream-stop command go out first
        h.postDelayed({ u.start() }, 400)
    }

    // ------------------------------------------------------------------ BleClient.Listener
    override fun onState(s: BleClient.State, msg: String) {
        barText.text = "● ${s.name.lowercase()}: $msg"
        barText.setTextColor(if (s == BleClient.State.AUTHED) ACCENT else DIM)
        if (s == BleClient.State.AUTHED) {
            // the pet shows --:-- until it knows the time: send it right after login, no Wi-Fi needed
            val now = System.currentTimeMillis()
            ble.command("TIME:${now / 1000}:${TimeZone.getDefault().getOffset(now) / 60000}")
            if (Build.VERSION.SDK_INT >= 33 && !prefs.getBoolean("askedNotif", false) &&
                checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) {
                prefs.edit().putBoolean("askedNotif", true).apply()
                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 2)   // for the "study done" alert
            }
        }
        if (s == BleClient.State.IDLE) {
            status = null
            renderStatus()
            if (streaming) stopStreamLoop()
            ota?.fail("Disconnected during the update, the pet keeps its old firmware")
        }
    }

    override fun onScanResult(d: BluetoothDevice, rssi: Int) {
        if (found.containsKey(d.address)) return
        found[d.address] = d
        @Suppress("MissingPermission")
        val name = d.name ?: "ECHO-BOT"
        deviceBox.addView(
            btn("$name  ${d.address}  ($rssi dBm)", ACCENT_BG) { connectTo(d) },
            LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(4) }
        )
    }

    override fun onCmd(text: String) {
        addLog("< $text")
        when {
            text.startsWith("OK:STREAM_START") -> startStreamLoop()
            text.startsWith("EVT:STREAM_STOP") -> {
                if (streaming) toast("Stream stopped (${text.substringAfterLast(':')})")
                stopStreamLoop()
            }
            text.startsWith("EVT:TIMER_DONE") -> {
                val min = text.substringAfterLast(':').toIntOrNull() ?: 0
                Alerts.timerDone(this, min)
                toast("Study session done: $min min")
            }
            text.startsWith("OK:GET_STORAGE") -> ble.readStorage()
            text.startsWith("OK:DELETE_FILE") -> ble.command("GET_STORAGE")
            text.startsWith("EVT:CLEAN_DONE") -> { toast("Old slot erased"); ble.command("GET_STORAGE") }
            text.startsWith("EVT:CLEAN_FAIL") -> toast("Erasing the old slot failed")
            text.startsWith("EVT:WIFI_ON") || text.startsWith("OK:WIFI_ON") ->
                wifiInfo.text = "Wi-Fi ON\nNetwork   ECHO-BOT\nPassword  Echo#8492\nAddress   192.168.4.1\n" +
                    "Update    POST the .bin to /update\n          header X-OTA-Key: ECHO_OTA_2026"
            text.startsWith("EVT:WIFI_OFF") || text.startsWith("OK:WIFI_OFF") -> wifiInfo.text = "Wi-Fi is off"
            text.startsWith("ERR:") -> {
                val p = text.split(":")
                toast("${p.getOrElse(2) { "command" }} failed: ${p.getOrElse(1) { "error" }}")
            }
        }
    }

    override fun onStatus(json: String) {
        val s = StatusInfo.parse(json) ?: return
        status = s
        if (s.version.isNotEmpty() && verEdit.text.toString() == "1.0.0") verEdit.setText(s.version)
        renderStatus()
    }

    override fun onStorage(json: String) {
        val s = StorageInfo.parse(json)
        if (s == null) toast("Could not read storage info") else renderStorage(s)
    }

    override fun onOta(m: OtaMsg) {
        ota?.onMessage(m)
    }

    override fun onWriteDone(tag: String) {
        if (tag == "ota") ota?.pump()
    }

    override fun onLog(s: String) = addLog(s)

    private fun addLog(s: String) {
        logLines.addLast(s)
        while (logLines.size > 40) logLines.removeFirst()
        logText.text = logLines.joinToString("\n")
    }
}
