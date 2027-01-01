package com.adi.pet

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.TimePickerDialog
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
import android.widget.Button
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
        const val REQ_GIF = 45
        // pages: the 3 tabs first, then the screens that open from Settings (or from the GIF tab)
        val SENSOR_OFF: Int = android.graphics.Color.parseColor("#1B2333")
        val SENSOR_IDLE: Int = android.graphics.Color.parseColor("#3A4760")
        const val PG_HOME = 0
        const val PG_GIF = 1
        const val PG_SET = 2
        const val PG_MORE = 3        // old Control tab: mood, timer, music, touch mapper, routine, notifications
        const val PG_STREAM = 4      // old Stream tab: draw pad, video, ZIP, live text, now playing
        const val PG_STORAGE = 5
        const val PG_UPDATE = 6
        const val PG_CONNECT = 7
    }

    private lateinit var ble: BleClient
    private lateinit var prefs: SharedPreferences
    private val h = Handler(Looper.getMainLooper())

    private val found = LinkedHashMap<String, BluetoothDevice>()
    private var status: StatusInfo? = null

    // views
    private lateinit var barText: TextView
    private lateinit var pill: StatusPill
    private var rssiNow = 0
    private var lastState = BleClient.State.IDLE
    private var linkLost = false                 // the link dropped by itself: the pill says "Reconnecting..."
    private var brightSent = false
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
    private var playFps = 10        // GIFs play at 8-12 fps over BLE: the pet never overflows or drops frames
    private var lastAdv = 0L
    private var rowsMsb = true
    private var pagesNative = false     // frames already in the pet's page layout (pictures), the rows/MSB switch must not touch them
    private var invertFrames = false
    private var ditherVideo = true
    private var converter: Cancelable? = null
    private var uploader: FileUploader? = null
    private lateinit var monitor: DeviceMonitor
    private lateinit var musicInfo: TextView
    private lateinit var tmapInfo: TextView
    private val tmapBtns = HashMap<String, TextView>()
    private var tmapState: List<String> = emptyList()
    private var tmapSynced = false
    private lateinit var musicBtn: TextView
    private val musicObs: () -> Unit = { updateMusicUi() }
    private var tel = Telemetry()
    private var resumed = false
    private var monWanted = false
    private var monUnsupported = false
    private var lastMonSent = 0L
    private var lastTelAt = 0L
    private val monTick = object : Runnable {
        override fun run() {
            if (!monWanted) return
            lastMonSent = System.currentTimeMillis()
            ble.command("MON:ON")          // keeps the pet's 12 s telemetry lease alive
            refreshMonState()
            h.postDelayed(this, 5000)
        }
    }
    private lateinit var bgBtn: TextView
    private lateinit var routineInfo: TextView
    private lateinit var nmInfo: TextView
    private lateinit var nmBtns: Map<String, TextView>
    private lateinit var noteName: EditText
    private lateinit var noteText: EditText
    private lateinit var noteBar: ProgressBar
    private lateinit var noteStatus: TextView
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
        val echo = application as EchoApp      // one BLE link for the whole app, it outlives this screen
        ble = echo.ble
        echo.mux.add(this)
        window.statusBarColor = BG
        window.navigationBarColor = BG

        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.setBackgroundColor(BG)

        // header: product name on the left, live connection pill on the right
        val title = label("ECHO OS", 22f, TXT, bold = true)
        title.letterSpacing = 0.12f
        title.setShadowLayer(dp(12).toFloat(), 0f, 0f, ACCENT)
        barText = label("Not connected", 12f, DIM)
        barText.maxLines = 1
        val titleCol = vbox()
        titleCol.addView(title)
        titleCol.addView(barText)
        pill = StatusPill(this)
        pill.setOnClickListener { onPillTap() }
        val head = LinearLayout(this)
        head.orientation = LinearLayout.HORIZONTAL
        head.gravity = Gravity.CENTER_VERTICAL
        head.setPadding(dp(20), dp(36), dp(20), dp(8))
        head.addView(titleCol, LinearLayout.LayoutParams(0, WRAP, 1f))
        head.addView(pill, LinearLayout.LayoutParams(WRAP, WRAP))

        content = FrameLayout(this)
        // 3 tabs (Control, GIF and Emoji, Settings) and the screens that open from them; nothing was removed
        pages.add(scroll(buildHome()))
        pages.add(scroll(buildGif()))
        pages.add(scroll(buildSettings()))
        pages.add(scroll(sub("More controls", PG_SET, buildControl())))
        pages.add(scroll(sub("Draw, video, ZIP and live text", PG_GIF, buildStream())))
        pages.add(scroll(sub("Storage and files", PG_SET, buildStorage())))
        pages.add(scroll(sub("Firmware update", PG_SET, buildUpdate())))
        pages.add(scroll(sub("Pairing and log", PG_SET, buildConnect())))
        for (p in pages) {
            p.visibility = View.GONE
            content.addView(p, FrameLayout.LayoutParams(MATCH, MATCH))
        }

        // floating glass tab bar
        val names = listOf("Control", "GIF & Emoji", "Settings")
        val bar = LinearLayout(this)
        bar.orientation = LinearLayout.HORIZONTAL
        bar.background = glass(26)
        bar.setPadding(dp(6), dp(6), dp(6), dp(6))
        bar.glow(ACCENT, 8)
        for ((i, n) in names.withIndex()) {
            val t = label(n, 13f, DIM, bold = true)
            t.gravity = Gravity.CENTER
            t.setPadding(0, dp(14), 0, dp(14))
            t.pressScale()
            t.setOnClickListener { showPage(i) }
            tabs.add(t)
            bar.addView(t, LinearLayout.LayoutParams(0, WRAP, 1f))
        }

        root.addView(head, LinearLayout.LayoutParams(MATCH, WRAP))
        root.addView(content, LinearLayout.LayoutParams(MATCH, 0, 1f))
        root.addView(bar, LinearLayout.LayoutParams(MATCH, WRAP).apply { setMargins(dp(14), dp(6), dp(14), dp(14)) })
        setContentView(root)
        showPage(PG_HOME)
        renderStatus()
        updatePill()
        NowPlaying.onChange = { updateNpUi() }
        NowPlaying.observers.add(musicObs)
        if (ble.state != BleClient.State.IDLE) {   // the background link is already up: show it right away
            onState(ble.state, if (ble.state == BleClient.State.AUTHED) "Connected" else "Connecting...")
            if (ble.state == BleClient.State.AUTHED) ble.command("GET_STATUS")
        }
    }

    override fun onPause() {
        resumed = false
        (application as EchoApp).autoLink.foreground = false
        (application as EchoApp).autoLink.onChange = null
        stopPreview()
        updateMon()                  // telemetry pauses in the background (the pet stops after its lease anyway)
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        val echo = application as EchoApp
        echo.autoLink.foreground = true                       // screen open: retries stay fast (1.5 - 3 s)
        echo.autoLink.onChange = { updatePill() }
        updatePill()
        if (currentPage == PG_GIF) startPreview()
        updateMon()
        updateMusicUi()
        updateNpUi()                 // the user may just have allowed notification access
        updateNmUi()
        if (prefs.getBoolean("bg", true) && hasPermissions()) EchoService.start(this)
        // open the app and it links by itself: no scan, straight to the last pet
        h.postDelayed({ autoConnect() }, 250)
    }

    private fun autoConnect() {
        (application as EchoApp).ensureConnected()
    }

    override fun onDestroy() {
        converter?.cancelled = true
        NowPlaying.onChange = null
        NowPlaying.observers.remove(musicObs)
        (application as EchoApp).mux.remove(this)
        if (!prefs.getBoolean("bg", true)) ble.disconnect()   // with the background link on, ECHO stays connected
        super.onDestroy()
    }

    /** A screen that opens from a tab: a back row on top, the old content below. */
    private fun sub(title: String, parent: Int, inner: View): View {
        val v = vbox()
        val back = label("\u2039  $title", 17f, ACCENT, bold = true)
        back.setPadding(dp(4), dp(8), dp(16), dp(10))
        back.setOnClickListener { showPage(parent) }
        v.addView(back)
        v.addView(inner)
        return v
    }

    private fun tabOf(page: Int): Int = when (page) {
        PG_HOME -> 0
        PG_GIF, PG_STREAM -> 1
        else -> 2
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        when (currentPage) {
            PG_STREAM -> showPage(PG_GIF)
            PG_MORE, PG_STORAGE, PG_UPDATE, PG_CONNECT -> showPage(PG_SET)
            else -> @Suppress("DEPRECATION") super.onBackPressed()
        }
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
        updateMon()
        if (i == PG_GIF) startPreview() else stopPreview()
        if (i == PG_HOME) updateHomeUi()
        if (i == PG_SET) updateSettingsUi()
        if (i == PG_CONNECT && prefs.getString("last", null) == null && hasPermissions() && ble.isBluetoothOn() && ble.state == BleClient.State.IDLE) startScan()
        val activeTab = tabOf(i)
        for ((k, t) in tabs.withIndex()) {
            val on = k == activeTab
            t.setTextColor(if (on) ACCENT else DIM)
            t.background = if (on) glass(20, ACCENT_BG, Color.parseColor("#9900E5FF")) else null
            t.setShadowLayer(if (on) dp(8).toFloat() else 0f, 0f, 0f, ACCENT)
        }
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()

    private fun authed(): Boolean {
        if (ble.state != BleClient.State.AUTHED) {
            toast("ECHO is not connected: tap the status pill at the top")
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
        v.addView(label("Same as the pairing passkey (276403). Android asks for the passkey once, in a system dialog. Pet still on firmware 1.4.0 or older? Type 849273 here to connect and update it.", 12f, DIM))
        secretEdit = edit("App secret", prefs.getString("secret", DEFAULT_SECRET) ?: DEFAULT_SECRET)
        v.addView(secretEdit, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(8) })
        v.addView(section("Device"))
        v.addView(hbox(btn("Scan", ACCENT_BG) { startScan() }, btn("Disconnect") { prefs.edit().putBoolean("auto", false).apply(); ble.disconnect() }))
        v.addView(hbox(
            btn("Reconnect last") { reconnectLast() },
            btn("Forget pairing", DANGER_BG) { forgetLast() }
        ))
        bgBtn = btn("") { toggleBg() }
        updateBgUi()
        v.addView(bgBtn, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(4) })
        v.addView(label("Keeps ECHO linked while the app is closed (one quiet notification). When the pet comes back in range it reconnects by itself and sets its clock.", 12f, DIM))
        deviceBox = vbox()
        v.addView(deviceBox)
        v.addView(section("Log"))
        logText = label("", 11f, DIM, mono = true)
        v.addView(card(logText))
        return v
    }

    private fun updateBgUi() {
        bgBtn.text = if (prefs.getBoolean("bg", true)) "Background link: ON (tap to turn off)" else "Background link: OFF (tap to turn on)"
    }

    private fun toggleBg() {
        val on = !prefs.getBoolean("bg", true)
        prefs.edit().putBoolean("bg", on).apply()
        if (on) {
            if (hasPermissions()) EchoService.start(this) else requestPermissions(permissionsNeeded(), 1)
            autoConnect()
        } else {
            EchoService.stop(this)
        }
        updateBgUi()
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
        if (!(application as EchoApp).autoLink.reconnectNow()) toast("No previous device, scan first")
    }

    private fun forgetLast() {
        if ((application as EchoApp).forgetDevice()) toast("Pairing removed, also remove it in system Bluetooth settings if scan still fails")
        else toast("Could not remove pairing, remove it in system Bluetooth settings")
        updateSettingsUi()
        updatePill()
    }

    // ------------------------------------------------------------------ Status pill
    private fun updatePill() {
        if (!::pill.isInitialized) return
        val echo = application as EchoApp
        val retrying = echo.autoLink.retrying || linkLost
        val p = PillLogic.of(ble.state, retrying, prefs.getString("last", null) != null, ble.authFailed, ble.isBluetoothOn())
        pill.setPill(p)
    }

    /** One tap on the pill: connect right now (skips the waiting), or open pairing when no ECHO is remembered. */
    private fun onPillTap() {
        if (!hasPermissions()) { requestPermissions(permissionsNeeded(), 1); return }
        if (!ble.isBluetoothOn()) { toast("Turn Bluetooth on first"); return }
        when (ble.state) {
            BleClient.State.AUTHED -> toast("Connected to ECHO")
            BleClient.State.BONDING -> toast("Pairing: confirm on the phone if it asks")
            else -> {
                val echo = application as EchoApp
                if (ble.authFailed) { showPage(PG_CONNECT); toast("Wrong PIN: check the app secret (default 276403)"); return }
                if (echo.autoLink.reconnectNow()) toast("Connecting to ECHO...")
                else { showPage(PG_CONNECT); startScan() }
            }
        }
    }

    // ------------------------------------------------------------------ Control (home) tab
    private lateinit var miniOled: OledView
    private lateinit var miniInfo: TextView
    private val emoTiles = LinkedHashMap<String, LinearLayout>()
    private var activeEmo: String? = null
    private var cycleOn = false
    private var cycleIdx = 0
    private lateinit var cycleBtn: Button
    private var emoFrames = ByteArray(0)
    private val idleFrame: ByteArray by lazy { Emotions.idleFrame() }

    private fun loadEmoFrames() {
        if (emoFrames.isNotEmpty()) return
        emoFrames = try { resources.openRawResource(R.raw.emo_previews).use { it.readBytes() } } catch (e: Exception) { ByteArray(0) }
    }

    private fun emoFrame(name: String?): ByteArray? {
        val i = Emotions.indexOf(name)
        return if (i < 0) null else Emotions.frame(emoFrames, i)
    }

    private fun buildHome(): View {
        val v = vbox()
        loadEmoFrames()
        miniOled = OledView(this)
        miniInfo = label("", 12f, DIM, mono = true)
        v.addView(section("ECHO right now"))
        val live = card(miniOled, miniInfo)
        live.glow(ACCENT, 6)
        (miniInfo.layoutParams as LinearLayout.LayoutParams).topMargin = dp(8)
        v.addView(live)
        v.addView(section("Emotions"))
        for (row in Emotions.ALL.chunked(3)) {
            val cells = ArrayList<View>()
            for (e in row) cells.add(emoTile(e))
            while (cells.size < 3) cells.add(View(this))
            v.addView(hbox(*cells.toTypedArray()))
        }
        cycleBtn = btn("Auto cycle: off") { toggleCycle() }
        v.addView(hbox(btn("Normal eyes", ACCENT_BG) { cycleStop(); normalEyes() }, cycleBtn))
        updateHomeUi()
        return v
    }

    private fun emoTile(e: Emotions.Emo): View {
        val icon = label(e.icon, 26f, TXT)
        icon.gravity = Gravity.CENTER
        val name = label(e.name.substring(0, 1) + e.name.substring(1).lowercase(), 11f, TXT, bold = true)
        name.gravity = Gravity.CENTER
        name.maxLines = 1
        val t = LinearLayout(this)
        t.orientation = LinearLayout.VERTICAL
        t.gravity = Gravity.CENTER
        t.setPadding(dp(2), dp(12), dp(2), dp(12))
        t.minimumHeight = dp(86)
        t.addView(icon, LinearLayout.LayoutParams(MATCH, WRAP))
        t.addView(name, LinearLayout.LayoutParams(MATCH, WRAP))
        t.background = glass(16)
        t.pressScale()
        t.setOnClickListener { cycleStop(); sendEmo(e.name) }
        emoTiles[e.name] = t
        return t
    }

    private fun emoOk(): Boolean {
        if (!authed()) return false
        val ver = status?.version ?: ""
        if (ver.isNotEmpty() && !Emotions.supported(ver)) {
            toast("The 15 emotions need firmware 1.6.0: update ECHO (Settings > Firmware update)")
            return false
        }
        return true
    }

    private fun sendEmo(name: String) {
        if (!emoOk()) return
        activeEmo = name
        ble.command(Emotions.command(name))
        updateHomeUi()
    }

    /** Back to the pet's own eyes. MOOD:IDLE works on every firmware version. */
    private fun normalEyes() {
        if (!authed()) return
        activeEmo = null
        ble.command("MOOD:IDLE")
        updateHomeUi()
    }

    private fun toggleCycle() {
        if (cycleOn) { cycleStop(); return }
        if (!emoOk()) return
        cycleOn = true
        cycleBtn.text = "Auto cycle: on"
        h.removeCallbacks(cycleTick)
        h.post(cycleTick)
    }

    private fun cycleStop() {
        cycleOn = false
        h.removeCallbacks(cycleTick)
        if (::cycleBtn.isInitialized) cycleBtn.text = "Auto cycle: off"
    }

    private val cycleTick = object : Runnable {
        override fun run() {
            if (!cycleOn) return
            if (ble.state != BleClient.State.AUTHED) { cycleStop(); return }
            if (!streaming) {
                val e = Emotions.ALL[cycleIdx % Emotions.ALL.size]
                cycleIdx++
                activeEmo = e.name
                ble.command(Emotions.command(e.name))
                updateHomeUi()
            }
            h.postDelayed(this, 3500)
        }
    }

    private fun updateHomeUi() {
        if (!::miniOled.isInitialized) return
        val connected = ble.state == BleClient.State.AUTHED
        miniOled.dimmed = !connected
        miniOled.setFrame(emoFrame(activeEmo) ?: idleFrame)
        val s = status
        miniInfo.text = if (!connected) "Not connected: tap the pill above" else buildString {
            append("showing  ").append(activeEmo ?: (s?.mood?.lowercase() ?: "idle")).append('\n')
            if (s != null) {
                append("battery ").append(if (s.battery >= 0) "${s.battery}%" else "n/a")
                if (rssiNow != 0) append("   signal ").append(rssiNow).append(" dBm")
                append("   FW ").append(s.version)
            }
        }
        for ((n, t) in emoTiles) {
            val on = n == activeEmo && connected
            t.background = if (on) glass(16, ACCENT_BG, ACCENT) else glass(16)
            if (on) t.glow(ACCENT, 8) else t.elevation = 0f
        }
    }

    // ------------------------------------------------------------------ GIF and Emoji tab
    private lateinit var gifPreview: OledView
    private lateinit var gifPreviewInfo: TextView
    private lateinit var gifBar: ProgressBar
    private lateinit var gifStatus: TextView
    private lateinit var gifFpsText: TextView
    private lateinit var gifFpsBar: SeekBar
    private lateinit var brightText: TextView
    private lateinit var brightBar: SeekBar
    private lateinit var gifSendBtn: Button
    private lateinit var gifDitherBtn: Button
    private var previewGif = false                 // true: the preview box plays the converted GIF, false: it shows an emoji
    private var previewRunning = false

    private fun buildGif(): View {
        val v = vbox()
        loadEmoFrames()
        v.addView(section("Preview  (128 x 64 as on ECHO)"))
        gifPreview = OledView(this)
        gifPreviewInfo = label("Tap an emoji or pick a GIF", 12f, DIM, mono = true)
        gifPreview.setFrame(idleFrame)
        val pc = card(gifPreview, gifPreviewInfo)
        pc.glow(ACCENT, 6)
        (gifPreviewInfo.layoutParams as LinearLayout.LayoutParams).topMargin = dp(8)
        v.addView(pc)

        v.addView(section("Emoji gallery"))
        v.addView(label("Tap one: ECHO changes at once. Only a short text command is sent, no picture data.", 12f, DIM))
        for (row in Emotions.ALL.chunked(3)) {
            val cells = ArrayList<View>()
            for (e in row) cells.add(emojiThumb(e))
            while (cells.size < 3) cells.add(View(this))
            v.addView(hbox(*cells.toTypedArray()))
        }

        v.addView(section("GIF"))
        v.addView(label("The GIF is shrunk to 128 x 64, turned into clean black and white (1 bit) on the phone and then sent at a steady 8-12 frames per second.", 12f, DIM))
        gifDitherBtn = btn(if (ditherVideo) "Dither: on" else "Dither: off") { toggleDither() }
        v.addView(hbox(btn("Pick / convert GIF", ACCENT_BG) { pickFile(REQ_GIF, "image/*") }, gifDitherBtn))
        gifBar = progress()
        gifStatus = label("Nothing loaded", 12f, DIM)
        v.addView(gifBar, LinearLayout.LayoutParams(MATCH, dp(10)).apply { topMargin = dp(8) })
        v.addView(gifStatus)

        gifFpsText = label("", 12f, DIM)
        gifFpsBar = SeekBar(this)
        tint(gifFpsBar)
        gifFpsBar.max = 4                          // 8 .. 12 fps
        gifFpsBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                if (!fromUser) return
                playFps = 8 + progress
                fpsBar.progress = playFps - 8
                fpsText.text = "FPS: $playFps"
                syncGifSliders()
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })
        v.addView(gifFpsText, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(10) })
        v.addView(gifFpsBar)

        brightText = label("", 12f, DIM)
        brightBar = SeekBar(this)
        tint(brightBar)
        brightBar.max = 95                         // 5 .. 100 %
        brightBar.progress = prefs.getInt("bright", 100) - 5
        brightBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                brightText.text = "Screen brightness: ${progress + 5}%"
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) { sendBrightness(brightBar.progress + 5) }
        })
        brightText.text = "Screen brightness: ${brightBar.progress + 5}%"
        v.addView(brightText, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(10) })
        v.addView(brightBar)

        gifSendBtn = btn("Send to ECHO", ACCENT_BG) { gifSend() }
        v.addView(gifSendBtn, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(12) })
        v.addView(hbox(btn("STOP") { gifStop() }, btn("CLEAR", DANGER_BG) { gifClear() }))
        v.addView(btn("More: draw pad, video, ZIP, live text  \u203A") { showPage(PG_STREAM) })
        syncGifSliders()
        return v
    }

    private fun emojiThumb(e: Emotions.Emo): View {
        val o = OledView(this)
        o.integerScale = false
        o.setFrame(emoFrame(e.name))
        val n = label(e.name.substring(0, 1) + e.name.substring(1).lowercase(), 10f, TXT, bold = true)
        n.gravity = Gravity.CENTER
        n.maxLines = 1
        val t = LinearLayout(this)
        t.orientation = LinearLayout.VERTICAL
        t.setPadding(dp(5), dp(5), dp(5), dp(5))
        t.background = glass(12)
        t.addView(o, LinearLayout.LayoutParams(MATCH, WRAP))
        t.addView(n, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(3) })
        t.pressScale()
        t.setOnClickListener { selectEmoji(e) }
        return t
    }

    private fun selectEmoji(e: Emotions.Emo) {
        previewGif = false
        gifPreview.setFrame(emoFrame(e.name))
        if (ble.state == BleClient.State.AUTHED) {
            gifPreviewInfo.text = "Emoji  ${e.name}\nsent to ECHO"
            cycleStop()
            sendEmo(e.name)
        } else {
            gifPreviewInfo.text = "Emoji  ${e.name}\npreview only: ECHO is not connected"
        }
    }

    private fun syncGifSliders() {
        if (!::gifFpsBar.isInitialized) return
        gifFpsBar.progress = (playFps - 8).coerceIn(0, 4)
        gifFpsText.text = "Speed: $playFps fps" + if (playFps > 12) "  (more than 12 fps can drop frames over Bluetooth)" else ""
    }

    private fun sendBrightness(pct: Int) {
        prefs.edit().putInt("bright", pct).apply()
        if (ble.state != BleClient.State.AUTHED) { toast("Saved: applied when ECHO connects"); return }
        val ver = status?.version ?: ""
        if (ver.isNotEmpty() && !Emotions.supported(ver)) { toast("Brightness needs firmware 1.6.0"); return }
        ble.command("BRIGHT:$pct")
    }

    /** Conversion progress while a GIF is prepared, then the playback position while it runs on ECHO. */
    private fun updateGifUi() {
        if (!::gifBar.isInitialized) return
        when {
            converter != null -> {
                gifBar.progress = vidBar.progress
                gifStatus.text = vidText.text
            }
            frames.isEmpty() -> {
                gifBar.progress = 0
                gifStatus.text = if (vidText.text.isNotEmpty() && vidText.text != "Nothing loaded") vidText.text else "Nothing loaded"
            }
            streaming && playing && src != Src.PAD -> {
                gifBar.progress = if (frames.size > 1) frameIdx * 100 / (frames.size - 1) else 100
                gifStatus.text = "Playing on ECHO: frame ${frameIdx + 1} / ${frames.size} at $playFps fps"
            }
            else -> {
                gifBar.progress = 100
                gifStatus.text = "$playName: ${frames.size} frames ready"
            }
        }
        gifSendBtn.text = if (streaming && playing && src != Src.PAD) "Send again from the start" else "Send to ECHO"
    }

    private fun gifSend() {
        if (frames.isEmpty()) { toast("Pick a GIF first"); return }
        if (!authed()) return
        cycleStop()
        frameIdx = 0
        if (streaming && playing) { frameDirty = true; lastAdv = System.currentTimeMillis(); updatePlayUi(false); return }
        playing = false
        togglePlay()                                   // starts the stream, playback begins when ECHO confirms
    }

    private fun gifStop() {
        if (streaming) {
            ble.command("STREAM_STOP")
            stopStreamLoop()
        } else {
            stopPlayer()
        }
        updateGifUi()
    }

    /** Stop and forget the loaded GIF; ECHO goes back to its own eyes. */
    private fun gifClear() {
        val wasStreaming = streaming
        gifStop()
        converter?.cancelled = true
        frames = emptyList()
        loadedSrc = Src.PAD
        src = Src.PAD
        playName = ""
        frameIdx = 0
        previewGif = false
        vidBar.progress = 0
        vidText.text = "Nothing loaded"
        activeEmo = null
        gifPreview.setFrame(idleFrame)
        gifPreviewInfo.text = "Cleared"
        if (ble.state == BleClient.State.AUTHED) ble.command("MOOD:IDLE")
        if (wasStreaming) toast("Stopped: ECHO shows its normal eyes again")
        updatePlayUi(true)
        updateGifUi()
        updateHomeUi()
    }

    /** The preview box plays the converted GIF at the chosen speed; while streaming it follows the real frame on ECHO. */
    private val previewTick = object : Runnable {
        override fun run() {
            if (!previewRunning) return
            if (previewGif && frames.isNotEmpty()) {
                if (!streaming) frameIdx = (frameIdx + 1) % frames.size
                val f = frames[frameIdx.coerceIn(0, frames.size - 1)]
                gifPreview.setFrame(if (invertFrames) Anim.invert(f) else f)
                gifPreviewInfo.text = "GIF  $playName\nframe ${frameIdx + 1} / ${frames.size}   $playFps fps"
            }
            h.postDelayed(this, (1000L / playFps.coerceAtLeast(1)).coerceAtLeast(60L))
        }
    }

    private fun startPreview() {
        if (previewRunning) return
        previewRunning = true
        syncGifSliders()
        updateGifUi()
        h.post(previewTick)
    }

    private fun stopPreview() {
        previewRunning = false
        h.removeCallbacks(previewTick)
    }

    // ------------------------------------------------------------------ Settings and sensors tab
    private val dots = LinkedHashMap<String, View>()
    private lateinit var sensorNote: TextView
    private lateinit var autoBtn: Button
    private lateinit var linkInfo: TextView

    private fun sensorDot(key: String, name: String, pin: String): View {
        val d = View(this)
        d.background = oval(SENSOR_OFF)
        val n = label(name, 13f, TXT, bold = true)
        n.gravity = Gravity.CENTER
        val p = label(pin, 10f, DIM)
        p.gravity = Gravity.CENTER
        val col = LinearLayout(this)
        col.orientation = LinearLayout.VERTICAL
        col.gravity = Gravity.CENTER_HORIZONTAL
        col.setPadding(0, dp(6), 0, dp(6))
        col.addView(d, LinearLayout.LayoutParams(dp(26), dp(26)))
        col.addView(n, LinearLayout.LayoutParams(WRAP, WRAP).apply { topMargin = dp(6) })
        col.addView(p)
        dots[key] = d
        return col
    }

    private fun oval(color: Int): android.graphics.drawable.GradientDrawable =
        android.graphics.drawable.GradientDrawable().apply { shape = android.graphics.drawable.GradientDrawable.OVAL; setColor(color) }

    private fun buildSettings(): View {
        val v = vbox()
        v.addView(section("Touch sensors and buttons"))
        val row = LinearLayout(this)
        row.orientation = LinearLayout.HORIZONTAL
        val list = listOf(
            Triple("t1", "1", "Top  GPIO 3"), Triple("t2", "2", "Left  GPIO 4"), Triple("t3", "3", "Right  GPIO 5"),
            Triple("b1", "B1", "Next  GPIO 0"), Triple("b2", "B2", "Select  GPIO 1")
        )
        for ((k, n, p) in list) row.addView(sensorDot(k, n, p), LinearLayout.LayoutParams(0, WRAP, 1f))
        sensorNote = label("", 12f, DIM)
        v.addView(card(row, sensorNote).also { it.glow(ACCENT, 6) })

        v.addView(section("Connection"))
        linkInfo = label("", 13f, TXT, mono = true)
        v.addView(card(linkInfo))
        autoBtn = btn("") { toggleAuto() }
        v.addView(autoBtn, LinearLayout.LayoutParams(MATCH, WRAP))
        v.addView(hbox(
            btn("Pair new device", ACCENT_BG) { showPage(PG_CONNECT); startScan() },
            btn("Forget this ECHO", DANGER_BG) { confirmForget() }
        ))

        v.addView(section("ECHO"))
        v.addView(btn("Replay boot animation") { playBoot() }, LinearLayout.LayoutParams(MATCH, WRAP))

        v.addView(section("More"))
        v.addView(btn("More controls: mood, timer, music, touch mapper, routine  \u203A") { showPage(PG_MORE) }, LinearLayout.LayoutParams(MATCH, WRAP))
        v.addView(btn("Storage and files  \u203A") { showPage(PG_STORAGE) }, LinearLayout.LayoutParams(MATCH, WRAP))
        v.addView(btn("Firmware update  \u203A") { showPage(PG_UPDATE) }, LinearLayout.LayoutParams(MATCH, WRAP))
        v.addView(btn("Pairing, app secret and log  \u203A") { showPage(PG_CONNECT) }, LinearLayout.LayoutParams(MATCH, WRAP))
        updateSettingsUi()
        return v
    }

    private fun toggleAuto() {
        val echo = application as EchoApp
        val on = !prefs.getBoolean("auto", true)
        prefs.edit().putBoolean("auto", on).apply()
        if (on) echo.autoLink.start() else echo.autoLink.stop()
        updateSettingsUi()
        updatePill()
    }

    private fun confirmForget() {
        if (prefs.getString("last", null) == null) { toast("No ECHO is remembered"); return }
        android.app.AlertDialog.Builder(this)
            .setTitle("Forget this ECHO?")
            .setMessage("The app disconnects, removes the pairing and stops looking for it. You can pair it again any time.")
            .setPositiveButton("Forget") { _, _ ->
                val removed = (application as EchoApp).forgetDevice()
                toast(if (removed) "Forgotten. Also remove it in system Bluetooth settings if the scan still fails" else "Forgotten in the app")
                updateSettingsUi()
                updatePill()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun playBoot() {
        if (!authed()) return
        val ver = status?.version ?: ""
        if (ver.isNotEmpty() && !Emotions.supported(ver)) { toast("The boot animation replay needs firmware 1.6.0"); return }
        ble.command(Emotions.BOOT)
        toast("Playing the boot animation on ECHO")
    }

    private fun updateSettingsUi() {
        if (!::autoBtn.isInitialized) return
        val auto = prefs.getBoolean("auto", true)
        autoBtn.text = "Auto-connect: " + if (auto) "ON" else "OFF"
        val last = prefs.getString("last", null)
        linkInfo.text = (if (last != null) "remembered  $last" else "no ECHO remembered yet") + "\n" +
            "app secret  " + (prefs.getString("secret", DEFAULT_SECRET) ?: DEFAULT_SECRET).map { '*' }.joinToString("")
        updateSensors()
    }

    private fun updateSensors() {
        if (dots.isEmpty()) return
        val linked = ble.state == BleClient.State.AUTHED
        val live = linked && tel.gotIo && System.currentTimeMillis() - lastTelAt < 7000
        val bits = listOf("t1" to 1, "t2" to 2, "t3" to 4, "b1" to 8, "b2" to 16)
        for ((k, bit) in bits) {
            val c = when {
                !live -> SENSOR_OFF
                tel.pin(bit) -> ACCENT
                else -> SENSOR_IDLE
            }
            dots[k]?.background = oval(c)
            dots[k]?.let { if (live && tel.pin(bit)) it.glow(ACCENT, 8) else it.elevation = 0f }
        }
        sensorNote.text = when {
            !linked -> "Connect ECHO to see the sensors live."
            monUnsupported -> "Live sensors need firmware 1.3.0 or newer."
            !prefs.getBoolean("mon", true) -> "Live data is paused (More controls > Device monitor)."
            !live -> "Waiting for data..."
            else -> "LIVE: touch a sensor or press a button on ECHO."
        }
    }

    // ------------------------------------------------------------------ More controls (the old Control tab)
    private fun buildControl(): View {
        val v = vbox()
        v.addView(section("Status"))
        statusText = label("Not connected", 13f, TXT, mono = true)
        v.addView(card(statusText).also { it.glow(ACCENT, 6) })

        v.addView(section("Music sync (ECHO equalizer)"))
        v.addView(label("ECHO shows the song and a bouncing equalizer while music plays. The bars move to a beat pattern, they are not the real spectrum of the song. On the pet: NEXT leaves music mode, SELECT plays or pauses the phone.", 12f, DIM))
        musicInfo = label("", 13f, TXT, mono = true)
        v.addView(card(musicInfo))
        musicBtn = btn("Auto-sync: ON", ACCENT_BG) { toggleMusicSync() }
        v.addView(hbox(musicBtn, btn("Notification access") { startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)) }))
        v.addView(hbox(
            btn("Send now") { if ((application as EchoApp).musicSendNow()) updateMusicUi() else toast("Connect to ECHO first") },
            btn("Pause / Resume") { if (!(application as EchoApp).musicPauseResume()) toast("Nothing to pause, or ECHO is not connected") }
        ))
        v.addView(btn("Stop music mode", DANGER_BG) {
            val app = application as EchoApp
            if (app.ble.state == BleClient.State.AUTHED) app.musicStopMode() else toast("Connect to ECHO first")
            updateMusicUi()
        })

        v.addView(section("Touch mapper"))
        v.addView(label("Choose what each touch gesture does on ECHO. A change is saved on the pet at once and survives power-off. On the Pomodoro page Top single tap stays start / pause, on the notes page Left / Right single tap stay scroll.", 12f, DIM))
        for (g in TouchMap.GROUPS) {
            val rows = ArrayList<View>()
            rows.add(label(g.title + "   " + g.gpio, 13f, ACCENT, bold = true))
            for (s in g.slots) {
                val b = btn("...") { pickTouchAction(g, s) }
                tmapBtns[s.id] = b
                rows.add(hbox(label(s.label, 13f, TXT), b))
            }
            v.addView(card(*rows.toTypedArray()))
        }
        tmapInfo = label("", 12f, DIM)
        v.addView(tmapInfo)
        v.addView(hbox(
            btn("Sync from pet") { tmapSync() },
            btn("Reset defaults", DANGER_BG) {
                AlertDialog.Builder(this)
                    .setTitle("Reset the touch actions?")
                    .setMessage("All ten gestures go back to the factory reactions.")
                    .setPositiveButton("Reset") { _, _ -> if (tmapReady()) cmd("TMAP:RESET") }
                    .setNegativeButton("Cancel", null)
                    .show()
            }
        ))
        updateTmapUi()

        v.addView(section("Device monitor"))
        monitor = DeviceMonitor(
            this,
            { c -> cmd(c) },
            { go ->
                AlertDialog.Builder(this)
                    .setTitle("Restart the pet?")
                    .setMessage("ECHO reboots and the Bluetooth link drops for a few seconds. It reconnects by itself.")
                    .setPositiveButton("Restart") { _, _ -> go() }
                    .setNegativeButton("Cancel", null)
                    .show()
            },
            {
                prefs.edit().putBoolean("mon", !prefs.getBoolean("mon", true)).apply()
                updateMon()
            }
        )
        v.addView(monitor.view)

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

        v.addView(section("Routine"))
        v.addView(label("The pet follows this by itself: screen off and asleep at night, happy wake-up in the morning. It needs its clock, which is set on every connect.", 12f, DIM))
        routineInfo = label("", 13f, TXT, mono = true)
        v.addView(card(routineInfo), LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(6) })
        v.addView(hbox(btn("Night sleep time", ACCENT_BG) { pickRoutine(true) }, btn("Morning wake time", ACCENT_BG) { pickRoutine(false) }))
        v.addView(hbox(btn("Sleep off") { setRoutine(true, "") }, btn("Wake off") { setRoutine(false, "") }))
        updateRoutineUi()

        v.addView(section("Notifications to the pet"))
        v.addView(label("Shows who wrote or called as a 5 second banner on the pet. Only the sender name is sent, never the message text. The pet skips banners while its screen is off.", 12f, DIM))
        nmInfo = label("", 12f, TXT)
        v.addView(card(nmInfo), LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(6) })
        val nm = LinkedHashMap<String, TextView>()
        nm["nm"] = btn("") { toggleNm("nm", false) }
        nm["nm_wa"] = btn("") { toggleNm("nm_wa", true) }
        nm["nm_tg"] = btn("") { toggleNm("nm_tg", true) }
        nm["nm_call"] = btn("") { toggleNm("nm_call", true) }
        nm["nm_oth"] = btn("") { toggleNm("nm_oth", false) }
        nmBtns = nm
        v.addView(nm["nm"], LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(4) })
        v.addView(hbox(nm["nm_wa"]!!, nm["nm_tg"]!!))
        v.addView(hbox(nm["nm_call"]!!, nm["nm_oth"]!!))
        v.addView(hbox(btn("Allow notification access", ACCENT_BG) { openListenerSettings() }, btn("Send test banner") { cmd("NOTIF:W:Test sender") }))
        updateNmUi()
        return v
    }

    // ----- routine scheduler (the schedule lives on the pet, the phone only sets it)
    private fun updateRoutineUi() {
        val s = prefs.getString("sch_sleep", "") ?: ""
        val w = prefs.getString("sch_wake", "") ?: ""
        routineInfo.text = "Night sleep   ${if (s.isEmpty()) "off" else s}\nMorning wake  ${if (w.isEmpty()) "off" else w}"
    }

    private fun pickRoutine(isSleep: Boolean) {
        val cur = prefs.getString(if (isSleep) "sch_sleep" else "sch_wake", "") ?: ""
        val def = if (cur.length == 5) cur else if (isSleep) "22:30" else "05:30"
        TimePickerDialog(this, android.R.style.Theme_Material_Dialog_Alert, { _, h, m ->
            setRoutine(isSleep, String.format("%02d:%02d", h, m))
        }, def.substring(0, 2).toInt(), def.substring(3, 5).toInt(), true).show()
    }

    private fun setRoutine(isSleep: Boolean, hhmm: String) {
        prefs.edit().putString(if (isSleep) "sch_sleep" else "sch_wake", hhmm).apply()
        updateRoutineUi()
        if (ble.state == BleClient.State.AUTHED) ble.command("SCHED:${if (isSleep) "SLEEP" else "WAKE"}:${hhmm.ifEmpty { "OFF" }}")
        else toast("Saved. It is sent to the pet the next time you connect.")
    }

    // ----- notification mirroring settings
    private fun toggleNm(key: String, def: Boolean) {
        prefs.edit().putBoolean(key, !prefs.getBoolean(key, def)).apply()
        updateNmUi()
        if (key == "nm" && prefs.getBoolean("nm", false) && !NowPlaying.isEnabled(this)) openListenerSettings()
    }

    private fun updateNmUi() {
        if (!::nmBtns.isInitialized) return
        fun on(k: String, d: Boolean) = if (prefs.getBoolean(k, d)) "on" else "off"
        nmBtns["nm"]?.text = "Mirror notifications: " + on("nm", false)
        nmBtns["nm_wa"]?.text = "WhatsApp: " + on("nm_wa", true)
        nmBtns["nm_tg"]?.text = "Telegram: " + on("nm_tg", true)
        nmBtns["nm_call"]?.text = "Calls: " + on("nm_call", true)
        nmBtns["nm_oth"]?.text = "Other chats: " + on("nm_oth", false)
        nmInfo.text = if (NowPlaying.isEnabled(this)) "Notification access: allowed" else "Notification access: NOT allowed yet. Tap the button below and switch ECHO OS on."
    }

    private fun renderStatus() {
        val s = status
        statusText.text = if (s == null) "Not connected" else s.summary((application as EchoApp).rssi)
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
        v.addView(label("Or a GIF / picture: an animated GIF becomes frames at the speed set below, a still picture becomes one frame.", 12f, DIM))
        v.addView(btn("Choose GIF / picture", ACCENT_BG) { pickFile(REQ_GIF, "image/*") })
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
        fpsBar.max = 17                       // 8 .. 25 fps
        fpsBar.progress = playFps - 8
        fpsBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                playFps = 8 + progress
                fpsText.text = "FPS: $playFps"
                syncGifSliders()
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
        val on = streaming || converter != null || ota?.isRunning == true || uploader?.running == true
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
                if (bytes == null) AnimLoad(name, emptyList(), "Could not open the file") else {
                    val r = Anim.load(name, bytes)
                    if (r.error != null) zipPictures(name, bytes) ?: r else r
                }
            } catch (t: Throwable) {
                AnimLoad(name, emptyList(), "Could not read the file: ${t.message}")
            }
            h.post { applyAnim(res) }
        }.start()
    }

    /** A ZIP of pictures (png, jpg, bmp, webp): every picture becomes one 128x64 1-bit frame, in name order. Null if there are none. */
    private fun zipPictures(name: String, zip: ByteArray): AnimLoad? {
        val pics = Anim.imageEntries(zip)
        if (pics.isEmpty()) return null
        val frames = ArrayList<ByteArray>()
        for ((_, b) in pics) {
            val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
            android.graphics.BitmapFactory.decodeByteArray(b, 0, b.size, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) continue
            var sample = 1
            while (bounds.outWidth / (sample * 2) >= Proto.W * 2 && bounds.outHeight / (sample * 2) >= Proto.H * 2) sample *= 2
            val opts = android.graphics.BitmapFactory.Options().apply { inSampleSize = sample }
            val bmp = android.graphics.BitmapFactory.decodeByteArray(b, 0, b.size, opts) ?: continue
            val scale = minOf(Proto.W.toFloat() / bmp.width, Proto.H.toFloat() / bmp.height)
            val w = maxOf(1, (bmp.width * scale).toInt())
            val h = maxOf(1, (bmp.height * scale).toInt())
            val scaled = android.graphics.Bitmap.createScaledBitmap(bmp, w, h, true)
            frames.add(Frames.bitmapToPages(scaled, ditherVideo))
            if (scaled !== bmp) scaled.recycle()
            bmp.recycle()
        }
        if (frames.isEmpty()) return null
        // these frames are already in the pet's page layout, so the "rows, MSB" switch must not touch them
        return AnimLoad("$name (${frames.size} pictures)", frames, null, pageLayout = true)
    }

    private fun applyAnim(r: AnimLoad) {
        if (r.error != null) {
            animInfo.text = r.error
            toast(r.error)
            return
        }
        rawFrames = r.frames
        pagesNative = r.pageLayout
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
        frames = rawFrames.map { if (rowsMsb && !pagesNative) Anim.rowMsbToPages(it) else it }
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
        if (::gifDitherBtn.isInitialized) gifDitherBtn.text = if (ditherVideo) "Dither: on" else "Dither: off"
        toast("Dither applies to the next file you pick")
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
                updateGifUi()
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
                    fpsBar.progress = fps - 8           // plays at the speed it was converted for
                    vidBar.progress = 100
                    vidText.text = "${fr.size} frames at $fps fps" + (if (note != null) "\n$note" else "")
                    updatePlayUi(true)
                }
            })
        converter = c
        updateKeepOn()
        c.start()
    }

    private fun startGif(uri: Uri) {
        if (converter != null) { toast("A file is already being converted"); return }
        val name = displayName(uri)
        val fps = playFps
        vidBar.progress = 0
        vidText.text = "Opening $name ..."
        val c = GifConverter(this, uri, fps, ditherVideo,
            { done, total ->
                vidBar.progress = if (total > 0) done * 100 / total else 0
                vidText.text = "Converting $done / $total frames"
                updateGifUi()
            },
            { fr, note, err ->
                converter = null
                updateKeepOn()
                if (err != null) {
                    vidText.text = err
                    toast(err)
                    updateGifUi()
                } else {
                    frames = fr
                    loadedSrc = Src.VIDEO
                    src = Src.VIDEO
                    playName = name
                    frameIdx = 0
                    playing = false
                    frameDirty = true
                    previewGif = true
                    fpsBar.progress = fps - 8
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
        updateGifUi()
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
        v.addView(section("Notes for the pet"))
        v.addView(label("Flashcards and formulas as a .txt file (English letters, max 4 KB, about 8 files show up). On the pet press the left button until the NOTES page, the right button scrolls.", 12f, DIM))
        noteName = edit("File name", "note1.txt")
        v.addView(noteName, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(8) })
        noteText = edit("Type or paste your note", "")
        noteText.isSingleLine = false
        noteText.minLines = 5
        noteText.gravity = Gravity.TOP
        noteText.inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE
        v.addView(noteText, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(6) })
        noteBar = progress()
        v.addView(noteBar)
        noteStatus = label("", 12f, DIM)
        v.addView(noteStatus)
        v.addView(btn("Upload note to the pet", ACCENT_BG) { uploadNote() })

        v.addView(section("Boot logo and animation"))
        v.addView(label("The boot logo shows when the pet starts. The animation is a short loop (up to 32 frames) that plays on demand and stops with any touch or button.", 12f, DIM))
        v.addView(btn("Pad drawing as boot logo") { uploadAsset("boot.bin", Proto.packFrame(draw.px)) })
        v.addView(btn("Loaded frames as pet animation") { uploadAnimation() })
        v.addView(hbox(btn("Play animation on pet", ACCENT_BG) { cmd("ANIM:PLAY:$playFps") }, btn("Stop animation") { cmd("ANIM:STOP") }))

        v.addView(section("Old firmware slot"))
        v.addView(label("Erases the standby OTA slot to free flash. After this the pet cannot roll back to the previous firmware until the next update.", 12f, DIM))
        cleanBtn = btn("Clean old OTA slot", DANGER_BG) { confirmClean() }
        v.addView(cleanBtn, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(8) })
        return v
    }

    // ----- uploads to the pet's LittleFS
    private fun uploadNote() {
        if (!authed()) return
        val text = noteText.text.toString()
        if (text.isBlank()) { toast("Write something first"); return }
        val bytes = NoteText.asciiBytes(text)
        if (bytes.size > 4096) { toast("Too long: ${bytes.size} bytes, the limit is 4096"); return }
        startUpload(NoteText.fileName(noteName.text.toString()), bytes)
    }

    private fun uploadAsset(name: String, data: ByteArray) {
        if (!authed()) return
        startUpload(name, data)
    }

    private fun uploadAnimation() {
        if (!authed()) return
        if (frames.isEmpty()) { toast("Load a ZIP, GIF or video in the Stream tab first"); return }
        val n = minOf(frames.size, 32)
        val out = java.io.ByteArrayOutputStream()
        for (i in 0 until n) out.write(if (invertFrames) Anim.invert(frames[i]) else frames[i])
        if (frames.size > n) toast("Only the first 32 frames fit, $n frames are sent")
        startUpload("anim.bin", out.toByteArray())
    }

    private fun startUpload(name: String, data: ByteArray) {
        if (uploader?.running == true) { toast("An upload is already running"); return }
        if (streaming) { toast("Stop the live stream first"); return }
        noteBar.progress = 0
        noteStatus.text = "Uploading $name (${data.size} bytes) ..."
        val u = FileUploader(ble, name, data,
            { sent, total -> noteBar.progress = if (total > 0) sent * 100 / total else 0 },
            { err ->
                uploader = null
                updateKeepOn()
                if (err != null) {
                    noteStatus.text = err
                    toast(err)
                } else {
                    noteBar.progress = 100
                    noteStatus.text = "Saved on the pet: $name (${data.size} bytes)"
                    ble.command("GET_STORAGE")
                }
            })
        uploader = u
        updateKeepOn()
        u.start()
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
        if (requestCode == REQ_GIF) { startGif(picked); return }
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
        barText.text = msg
        barText.setTextColor(if (s == BleClient.State.AUTHED) ACCENT else DIM)
        if (s == BleClient.State.AUTHED) {
            linkLost = false
        } else if (lastState == BleClient.State.AUTHED && !ble.userDisconnected) {
            linkLost = true                                  // dropped by itself: show "Reconnecting..."
        } else if (ble.userDisconnected) {
            linkLost = false
        }
        lastState = s
        if (s != BleClient.State.AUTHED) brightSent = false
        if (s != BleClient.State.AUTHED) { rssiNow = 0; cycleStop() }
        updatePill()
        if (s == BleClient.State.AUTHED) {
            // the clock is set by EchoApp right after login, also when this screen is closed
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
        if (ble.state != BleClient.State.AUTHED) tmapSynced = false
        updateTmapUi()
        updateMon()
        updateMusicUi()
        updateHomeUi()
        updateSettingsUi()
    }

    // ------------------------------------------------------------------ Touch mapper (FW 1.5.0)
    private fun tmapReady(): Boolean {
        if (ble.state != BleClient.State.AUTHED) {
            toast("Connect to ECHO first")
            return false
        }
        if (!TouchMap.supported(status?.version)) {
            toast("The touch mapper needs firmware 1.5.0 (Settings > Firmware update)")
            return false
        }
        return true
    }

    private fun tmapSync() {
        if (tmapReady()) cmd("TMAP:GET")
    }

    private fun pickTouchAction(g: TouchMap.Group, s: TouchMap.Slot) {
        if (!tmapReady()) return
        val ids = TouchMap.ACTIONS.map { it.id }
        val cur = ids.indexOf(tmapState.getOrNull(TouchMap.SLOT_IDS.indexOf(s.id)) ?: "")
        AlertDialog.Builder(this)
            .setTitle(g.title + ": " + s.label)
            .setSingleChoiceItems(TouchMap.ACTIONS.map { it.label }.toTypedArray(), cur) { d, which ->
                d.dismiss()
                val c = TouchMap.setCommand(s.id, ids[which]) ?: return@setSingleChoiceItems
                val next = tmapState.toMutableList()
                val i = TouchMap.SLOT_IDS.indexOf(s.id)
                if (next.size == TouchMap.SLOT_IDS.size) {
                    next[i] = ids[which]
                    tmapState = next
                    updateTmapUi()
                }
                cmd(c)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun updateTmapUi() {
        if (!::tmapInfo.isInitialized) return
        for ((i, id) in TouchMap.SLOT_IDS.withIndex()) {
            val a = tmapState.getOrNull(i)
            tmapBtns[id]?.text = if (a == null) "-" else TouchMap.label(a) + "  \u25BE"
        }
        tmapInfo.text = when {
            ble.state != BleClient.State.AUTHED -> "Connect to ECHO to read and change the touch actions."
            !TouchMap.supported(status?.version) -> "Needs firmware 1.5.0 (Settings > Firmware update)."
            tmapState.isEmpty() -> "Reading from the pet..."
            else -> "Saved on the pet."
        }
    }

    // ------------------------------------------------------------------ Music sync (FW 1.4.0)
    private fun toggleMusicSync() {
        val app = application as EchoApp
        app.setMusicSync(!app.music.enabled)
        updateMusicUi()
    }

    private fun updateMusicUi() {
        if (!::musicInfo.isInitialized) return
        val app = application as EchoApp
        val t = NowPlaying.title
        val a = NowPlaying.artist
        val none = t.isEmpty() && a.isEmpty()
        val state = when {
            none -> "nothing playing"
            NowPlaying.playing -> "playing"
            else -> "paused"
        }
        musicInfo.text = (if (none) "No song detected" else "\u266A " + t + (if (a.isNotEmpty()) "\n" + a else "")) +
            "\n[" + state + "]\n" + app.musicLine()
        musicBtn.text = if (app.music.enabled) "Auto-sync: ON" else "Auto-sync: OFF"
    }

    // ------------------------------------------------------------------ Device monitor (telemetry, FW 1.3.0)
    /** Telemetry runs only while this screen shows the Control tab, the app is in front, the pet is linked and the user did not pause it. */
    private fun updateMon() {
        if (!::monitor.isInitialized) return
        val linked = ble.state == BleClient.State.AUTHED
        val ver = status?.version ?: ""
        if (ver.isNotEmpty()) monUnsupported = !Telemetry.fwAtLeast(ver, 1, 3, 0)
        val enabled = prefs.getBoolean("mon", true)
        monitor.setPaused(!enabled)
        val want = resumed && (currentPage == PG_SET || currentPage == PG_MORE) && linked && enabled && !monUnsupported
        if (want != monWanted) {
            monWanted = want
            h.removeCallbacks(monTick)
            if (want) monTick.run() else if (linked && !monUnsupported) ble.command("MON:OFF")
        }
        refreshMonState()
    }

    private fun refreshMonState() {
        if (!::monitor.isInitialized) return
        val now = System.currentTimeMillis()
        when {
            ble.state != BleClient.State.AUTHED -> monitor.setState("Not connected (tap the status pill)", false)
            monUnsupported -> monitor.setState("Needs firmware 1.3.0 (Settings > Firmware update)", false)
            !prefs.getBoolean("mon", true) -> monitor.setState("Paused by you", false)
            tel.gotIo && tel.asleep -> monitor.setState("Paused: the pet is asleep", false)
            now - lastTelAt > 7000 -> monitor.setState("Waiting for data...", false)
            else -> monitor.setState("LIVE  every 2 s", true)
        }
    }

    override fun onTelemetry(json: String) {
        val n = tel.merge(json) ?: return
        tel = n
        lastTelAt = System.currentTimeMillis()
        monitor.render(n)
        refreshMonState()
        updateSensors()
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

    override fun onRssi(rssi: Int) {
        rssiNow = rssi
        renderStatus()
        updateHomeUi()
    }

    override fun onCmd(text: String) {
        if (text.startsWith("TMAP:")) {   // the pet's touch map
            addLog("< touch map")
            TouchMap.parse(text)?.let {
                tmapState = it
                updateTmapUi()
            }
            return
        }
        if (text == "OK:TMAP:RESET") {
            cmd("TMAP:GET")
            return
        }
        if (!text.startsWith("OK:MON")) addLog("< $text")   // the 5 s keep-alive would flood the log
        Emotions.fromReply(text)?.let { activeEmo = it; updateHomeUi(); return }
        if (text == "OK:EMO:OFF") { activeEmo = null; updateHomeUi(); return }
        if (text == "OK:BOOT" || text.startsWith("OK:BRIGHT")) return
        uploader?.onMessage(text)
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
                wifiInfo.text = "Wi-Fi ON\nNetwork   ECHO-BOT\nPassword  @alok1122\nAddress   192.168.4.1\n" +
                    "Update    POST the .bin to /update\n          header X-OTA-Key: ECHO_OTA_2026"
            text.startsWith("EVT:WIFI_OFF") || text.startsWith("OK:WIFI_OFF") -> wifiInfo.text = "Wi-Fi is off"
            text.startsWith("ERR:") -> {
                val p = text.split(":")
                val what = p.getOrElse(2) { "command" }
                if (what == "TMAP") {
                    toast("Touch map: " + p.getOrElse(1) { "error" })
                    if (ble.state == BleClient.State.AUTHED) cmd("TMAP:GET")   // show what the pet really has
                    return
                }
                if (what == "MUS" || (what == "CMD" && p.getOrNull(1) == "UNKNOWN" && System.currentTimeMillis() - (application as EchoApp).lastMusSent < 3000)) {
                    updateMusicUi()   // handled by the background sync (busy, or an older firmware); no toast for the automatic sends
                    return
                }
                if (what == "MON") {
                    monitor.setState("Link too slow for telemetry (MTU)", false)
                    return
                }
                if (what == "CMD" && p.getOrNull(1) == "UNKNOWN" && System.currentTimeMillis() - lastMonSent < 3000) {
                    monUnsupported = true   // an older firmware does not know MON:
                    updateMon()
                    return
                }
                toast("${p.getOrElse(2) { "command" }} failed: ${p.getOrElse(1) { "error" }}")
            }
        }
    }

    override fun onStatus(json: String) {
        val s = StatusInfo.parse(json) ?: return
        status = s
        activeEmo = Emotions.fromMood(s.mood)
        if (!brightSent && ble.state == BleClient.State.AUTHED && Emotions.supported(s.version)) {
            brightSent = true
            val b = prefs.getInt("bright", 100)
            if (b in 5..99) ble.command("BRIGHT:$b")         // the pet does not remember the brightness, the app does
        }
        updateHomeUi()
        if (s.version.isNotEmpty() && verEdit.text.toString() == "1.0.0") verEdit.setText(s.version)
        renderStatus()
        if (!tmapSynced && ble.state == BleClient.State.AUTHED && TouchMap.supported(s.version)) {
            tmapSynced = true
            cmd("TMAP:GET")
        }
        updateTmapUi()
        updateMon()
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
