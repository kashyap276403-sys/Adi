package com.adi.pet

import android.Manifest
import android.app.Application
import android.bluetooth.BluetoothDevice
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import java.util.TimeZone
import java.util.concurrent.CopyOnWriteArrayList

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

    override fun onCreate() {
        super.onCreate()
        instance = this
        prefs = getSharedPreferences("adi", MODE_PRIVATE)
        ble = BleClient(this)
        ble.listener = mux
        mux.add(this)
    }

    override fun onState(s: BleClient.State, msg: String) {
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
        val addr = prefs.getString("last", null) ?: return
        val d = ble.deviceFor(addr) ?: return
        ble.connectBackground(d, prefs.getString("secret", "849273") ?: "849273")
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
