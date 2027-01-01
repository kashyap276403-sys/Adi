package com.adi.pet

import android.bluetooth.BluetoothDevice
import android.content.Context
import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper

/**
 * Retry timing for the automatic connection. With the app open the pause between two tries is 1.5 s and grows by a
 * quarter each time up to 3 s, so an ECHO that is switched on AFTER the app was opened is found within seconds.
 * In the background (screen closed) the first tries are just as fast, then it slows down to save battery.
 */
object Backoff {
    const val MIN_MS = 1500L
    const val MAX_MS = 3000L
    const val BG_FAST_TRIES = 6
    const val BG_MAX_MS = 20000L

    fun delayMs(attempt: Int, foreground: Boolean): Long {
        val a = attempt.coerceAtLeast(0)
        var d = MIN_MS.toDouble()
        repeat(minOf(a, 12)) { d *= 1.25 }
        val fast = minOf(d.toLong(), MAX_MS)
        if (foreground || a < BG_FAST_TRIES) return fast
        var s = MAX_MS.toDouble()
        repeat(minOf(a - BG_FAST_TRIES, 10)) { s *= 1.5 }
        return minOf(s.toLong(), BG_MAX_MS)
    }
}

/** What the connection pill in the header shows. */
enum class Pill(val text: String, val pulse: Boolean) {
    SCANNING("Scanning...", true),
    CONNECTING("Connecting...", true),
    CONNECTED("Connected", false),
    RECONNECTING("Reconnecting...", true),
    DISCONNECTED("Disconnected", false),
    WRONG_PIN("Wrong PIN", false),
    BT_OFF("Bluetooth off", false),
    NO_DEVICE("Pair ECHO", false)
}

object PillLogic {
    /**
     * [retrying]: the automatic connection is active (a retry is waiting or a scan is open) or the link was just lost.
     * [hasSaved]: an ECHO was connected before and is remembered.
     */
    fun of(state: BleClient.State, retrying: Boolean, hasSaved: Boolean, authFailed: Boolean, btOn: Boolean): Pill = when {
        state == BleClient.State.AUTHED -> Pill.CONNECTED
        authFailed -> Pill.WRONG_PIN
        state == BleClient.State.SCANNING -> Pill.SCANNING
        state == BleClient.State.BONDING || state == BleClient.State.CONNECTING || state == BleClient.State.READY ->
            if (retrying) Pill.RECONNECTING else Pill.CONNECTING
        !btOn -> Pill.BT_OFF
        !hasSaved -> Pill.NO_DEVICE
        retrying -> Pill.RECONNECTING
        else -> Pill.DISCONNECTED
    }
}

/**
 * Keeps looking for the remembered ECHO and connects by itself: on app launch, when the screen opens, after the link
 * is lost, and when ECHO is switched on later. Each try is one short scan window for the saved address (the moment
 * ECHO advertises it is found and the connection starts at once); between two tries it waits as [Backoff] says.
 * It stays quiet after "Disconnect" and after a wrong PIN, until the user connects again.
 */
class AutoLink(private val ctx: Context, private val ble: BleClient, private val prefs: SharedPreferences) {
    private val h = Handler(Looper.getMainLooper())
    private val tick = Runnable { attempt() }

    /** True while the app screen is open: retries stay fast. */
    @Volatile var foreground = false
    var attempts = 0
        private set
    private var stopped = false

    /** Called when the retry state changed (the pill listens). */
    var onChange: (() -> Unit)? = null

    val savedAddress: String? get() = prefs.getString("last", null)
    val enabled: Boolean get() = prefs.getBoolean("auto", true)
    private fun secret() = prefs.getString("secret", DEFAULT_SECRET) ?: DEFAULT_SECRET

    /** A retry is planned or a scan window is open. */
    val retrying: Boolean
        get() = !stopped && enabled && savedAddress != null &&
            (ble.state == BleClient.State.SCANNING || ble.state == BleClient.State.IDLE && scheduled)
    private var scheduled = false

    private fun canRun(): Boolean =
        !stopped && enabled && savedAddress != null && EchoApp.hasBtPermissions(ctx) && ble.isBluetoothOn()

    /** Start (or restart) looking: app opened, Bluetooth switched on, service started. Safe to call any time. */
    fun start() {
        stopped = false
        if (ble.state != BleClient.State.IDLE) return           // already linked, linking or scanning
        h.removeCallbacks(tick)
        attempts = 0
        scheduled = true
        h.post(tick)
        onChange?.invoke()
    }

    /** User chose "Disconnect", or the PIN is wrong: stay quiet. */
    fun stop() {
        stopped = true
        scheduled = false
        h.removeCallbacks(tick)
        ble.stopAutoScan()
        onChange?.invoke()
    }

    /** The pill was tapped: skip the waiting and connect right now. False when no ECHO is remembered. */
    fun reconnectNow(): Boolean {
        val addr = savedAddress ?: return false
        val dev = ble.deviceFor(addr) ?: return false
        stopped = false
        scheduled = false
        attempts = 0
        h.removeCallbacks(tick)
        ble.stopAutoScan()
        prefs.edit().putBoolean("auto", true).apply()
        ble.connect(dev, secret())
        onChange?.invoke()
        return true
    }

    /** Called with every BLE state change. */
    fun onBleState(s: BleClient.State) {
        when (s) {
            BleClient.State.AUTHED -> {
                stopped = false
                scheduled = false
                attempts = 0
                h.removeCallbacks(tick)
            }
            BleClient.State.IDLE -> {
                if (ble.authFailed) { stop(); return }
                if (stopped || ble.userDisconnected) { onChange?.invoke(); return }   // the user pressed Disconnect
                if (canRun()) scheduleNext()
            }
            else -> {}
        }
        onChange?.invoke()
    }

    private fun scheduleNext() {
        h.removeCallbacks(tick)
        val d = Backoff.delayMs(attempts, foreground)
        attempts++
        scheduled = true
        h.postDelayed(tick, d)
    }

    private fun attempt() {
        scheduled = false
        if (!canRun()) { onChange?.invoke(); return }
        if (ble.state != BleClient.State.IDLE) return            // somebody else (the user) is already connecting
        val addr = savedAddress ?: return
        ble.scanForDevice(addr, SCAN_WINDOW_MS) { dev: BluetoothDevice ->
            attempts = 0
            ble.connect(dev, secret())
        }
        onChange?.invoke()
    }

    companion object {
        /** One scan window. Android allows 5 scan starts per 30 s, with 8 s windows and 1.5 s+ pauses we stay below that. */
        const val SCAN_WINDOW_MS = 8000L
    }
}
