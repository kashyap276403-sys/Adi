package com.adi.pet

import android.Manifest
import android.app.Application
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Intent
import android.content.IntentFilter
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.util.TimeZone
import java.util.concurrent.CopyOnWriteArrayList

/** The app secret (= BLE pairing passkey) of firmware 1.5.0 and newer. Firmware 1.4.0 and older use 849273: type that in the Connect tab to update them. */
const val DEFAULT_SECRET = "276403"
private const val OLD_SECRET = "849273"

/** Passes every BLE event to all registered listeners (the screen and the background parts). */
class ListenerMux : BleClient.Listener {
    private val all = CopyOnWriteArrayList<BleClient.Listener>()
    fun add(l: BleClient.Listener) { if (!all.contains(l)) all.add(l) }
    fun remove(l: BleClient.Listener) { all.remove(l) }

    override fun onState(s: BleClient.State, msg: String) = all.forEach { it.onState(s, msg) }
    override fun onScanResult(d: BluetoothDevice, rssi: Int) = all.forEach { it.onScanResult(d, rssi) }
    override fun onCmd(text: String) = all.forEach { it.onCmd(text) }
    override fun onStatus(json: String) = all.forEach { it.onStatus(json) }
    override fun onStorage(json: String) = all.forEach { it.onStorage(json) }
    override fun onOta(m: OtaMsg) = all.forEach { it.onOta(m) }
    override fun onWriteDone(tag: String) = all.forEach { it.onWriteDone(tag) }
    override fun onLog(s: String) = all.forEach { it.onLog(s) }
    override fun onRssi(rssi: Int) = all.forEach { it.onRssi(rssi) }
    override fun onTelemetry(json: String) = all.forEach { it.onTelemetry(json) }
}

/**
 * One BLE link for the whole app, so it survives the screen being closed. It also does the jobs that must
 * happen without the screen: set the pet's clock after login, re-send the routine, read the signal strength.
 */
class EchoApp : Application(), BleClient.Listener {
    lateinit var ble: BleClient
        private set
    val mux = ListenerMux()
    lateinit var prefs: SharedPreferences
        private set
    lateinit var autoLink: AutoLink
        private set

    @Volatile var rssi: Int = 0       // dBm, 0 = unknown
    private val h = Handler(Looper.getMainLooper())
    private var rssiRunning = false
    private val rssiTick = object : Runnable {
        override fun run() {
            if (ble.state == BleClient.State.AUTHED) {
                ble.readRssi()
                h.postDelayed(this, 6000)
            } else {
                rssiRunning = false
            }
        }
    }

    // ---- music sync (firmware 1.4.0): what the phone plays becomes MUS: commands, works without the screen ----
    val music = EchoMediaSync()
    @Volatile var lastMusSent = 0L
        private set
    private var musicBlocked = false         // the live stream owns the pet's screen
    private var musicUnsupported = false     // older firmware
    private var musicRetryAt = 0L
    private val musicPollTick = Runnable { musicPoll() }
    private val nowObserver: () -> Unit = {
        music.onTrack(NowPlaying.title, NowPlaying.artist, NowPlaying.playing, SystemClock.elapsedRealtime())
        scheduleMusicPoll(EchoMediaSync.SETTLE_MS + 30)
    }

    private fun scheduleMusicPoll(delay: Long) {
        h.removeCallbacks(musicPollTick)
        h.postDelayed(musicPollTick, delay)
    }

    private fun musicPoll() {
        val now = SystemClock.elapsedRealtime()
        val ready = ble.state == BleClient.State.AUTHED && !musicUnsupported && !musicBlocked && now >= musicRetryAt
        val cmds = music.poll(now, ready)
        for (c in cmds) {
            lastMusSent = System.currentTimeMillis()
            ble.command(c)
        }
        if (cmds.isNotEmpty()) scheduleMusicPoll(1000)   // a second look in case more became due meanwhile
    }

    fun setMusicSync(on: Boolean) {
        prefs.edit().putBoolean("msync", on).apply()
        music.setEnabled(on)
        musicPoll()
        if (on) scheduleMusicPoll(100)
    }

    /** "Send now": the current track goes to the pet again, even if it was sent before. */
    fun musicSendNow(): Boolean {
        if (ble.state != BleClient.State.AUTHED) return false
        musicUnsupported = false
        musicBlocked = false
        musicRetryAt = 0
        music.setEnabled(true)
        music.sendNow()
        musicPoll()
        return true
    }

    fun musicStopMode() {
        music.stopByUser()
        musicPoll()
    }

    /** Pauses or resumes the real player on the phone; the pet follows through the normal sync. Without a media session it only changes the pet. */
    fun musicPauseResume(): Boolean {
        if (NowPlaying.togglePlayPause()) return true
        if (ble.state != BleClient.State.AUTHED) return false
        ble.command(if (music.isPlaying) EchoMediaSync.PAUSE else EchoMediaSync.playCommand(music.trackTitle, music.trackArtist))
        return true
    }

    /** One line for the card: what the pet is doing with the music. */
    fun musicLine(): String = when {
        !NowPlaying.isEnabled(this) -> "Notification access is off: allow it so ECHO OS can see the song"
        !music.enabled -> "Auto-sync is off"
        ble.state != BleClient.State.AUTHED -> "ECHO is not connected"
        musicUnsupported -> "ECHO needs firmware 1.4.0 (Settings > Firmware update)"
        musicBlocked -> "The live stream is using the pet's screen"
        music.hasSomething && music.isPlaying -> "Showing on ECHO"
        music.hasSomething -> "Paused on ECHO"
        else -> "Waiting for a song"
    }

    override fun onStatus(json: String) {
        val v = StatusInfo.parse(json)?.version ?: return
        if (v.isNotEmpty()) musicUnsupported = !Telemetry.fwAtLeast(v, 1, 4, 0)
    }

    override fun onCmd(text: String) {
        val now = SystemClock.elapsedRealtime()
        if (text.startsWith("ERR:") && text.contains("AUTH")) autoLink.stop()   // wrong PIN: do not hammer the pet
        when {
            text == "EVT:MUS_TOGGLE" -> NowPlaying.togglePlayPause()   // SELECT on the pet = play/pause on the phone
            text == "EVT:MUS_EXIT" -> music.petExited()
            text.startsWith("EVT:STREAM_STOP") -> {
                musicBlocked = false
                music.reset()
                scheduleMusicPoll(500)
            }
            text == "OK:MUS:SKIP" -> {   // the pet's screen was off: try again later
                music.forgetSent()
                musicRetryAt = now + 20000
                scheduleMusicPoll(20500)
            }
            text == "ERR:BUSY_STREAM:MUS" -> {
                musicBlocked = true
                music.forgetSent()
            }
            text == "ERR:BUSY_OTA:MUS" -> {
                music.forgetSent()
                musicRetryAt = now + 30000
                scheduleMusicPoll(30500)
            }
            text == "ERR:UNKNOWN:CMD" && System.currentTimeMillis() - lastMusSent < 3000 -> musicUnsupported = true
        }
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        prefs = getSharedPreferences("adi", MODE_PRIVATE)
        ble = BleClient(this)
        ble.listener = mux
        mux.add(this)
        autoLink = AutoLink(this, ble, prefs)
        // Bluetooth switched on while the app is open or in the background: look for ECHO again
        registerReceiver(object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                if (i.getIntExtra(BluetoothAdapter.EXTRA_STATE, -1) == BluetoothAdapter.STATE_ON) autoLink.start()
            }
        }, IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED))
        // the saved secret is still the old default on an updated install: move it to the new PIN once
        if (!prefs.getBoolean("pin_276403", false)) {
            val cur = prefs.getString("secret", null)
            if (cur == null || cur == OLD_SECRET) prefs.edit().putString("secret", DEFAULT_SECRET).apply()
            prefs.edit().putBoolean("pin_276403", true).apply()
        }
        music.setEnabled(prefs.getBoolean("msync", true))
        NowPlaying.observers.add(nowObserver)
    }

    override fun onState(s: BleClient.State, msg: String) {
        autoLink.onBleState(s)
        music.reset()                    // a new link: the pet knows nothing about the song yet
        musicBlocked = false
        musicRetryAt = 0
        if (s == BleClient.State.AUTHED) scheduleMusicPoll(1500)
        if (s == BleClient.State.AUTHED) {
            // the pet shows --:-- until it knows the time: send it right after login, no Wi-Fi needed
            val now = System.currentTimeMillis()
            ble.command("TIME:${now / 1000}:${TimeZone.getDefault().getOffset(now) / 60000}")
            for ((key, cmd) in listOf("sch_sleep" to "SCHED:SLEEP:", "sch_wake" to "SCHED:WAKE:")) {
                val v = prefs.getString(key, "") ?: ""
                if (v.isNotEmpty()) ble.command(cmd + v)
            }
            if (!rssiRunning) {
                rssiRunning = true
                h.postDelayed(rssiTick, 1500)
            }
        } else {
            rssi = 0
        }
    }

    override fun onRssi(rssi: Int) {
        this.rssi = rssi
    }

    /** Silent reconnect to the last pet, used by the background service and when the app opens. */
    fun ensureConnected() {
        if (ble.state != BleClient.State.IDLE) return
        if (!hasBtPermissions(this) || !ble.isBluetoothOn()) return
        if (!prefs.getBoolean("auto", true)) return
        autoLink.start()      // scans for the saved ECHO and connects the moment it is seen, retries with a short back-off
    }

    /** "Forget this ECHO": removes the pairing and the saved address, the app stops looking for it. */
    fun forgetDevice(): Boolean {
        val addr = prefs.getString("last", null)
        val d = if (addr != null) ble.deviceFor(addr) else null
        autoLink.stop()
        ble.disconnect()
        val removed = d != null && ble.forgetBond(d)
        prefs.edit().remove("last").apply()
        return removed
    }

    /** Sends a command only if the pet is logged in (used by the notification mirror). */
    fun sendIfReady(cmd: String): Boolean {
        if (ble.state != BleClient.State.AUTHED) return false
        ble.command(cmd)
        return true
    }

    companion object {
        lateinit var instance: EchoApp
            private set

        fun hasBtPermissions(ctx: Context): Boolean {
            val need = if (Build.VERSION.SDK_INT >= 31)
                arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
            else arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
            return need.all { ctx.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }
        }
    }
}
