package com.adi.pet

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import java.util.ArrayDeque
import java.util.UUID

/**
 * Thin GATT wrapper for the ADI Desk Pet.
 * - every callback is hopped to the main thread, all state lives there
 * - Android allows one GATT operation at a time, so everything goes through a serial queue
 * - the listener is always called on the main thread
 */
@SuppressLint("MissingPermission")
@Suppress("DEPRECATION")
class BleClient(private val ctx: Context) {

    enum class State { IDLE, SCANNING, BONDING, CONNECTING, READY, AUTHED }

    interface Listener {
        fun onState(s: State, msg: String) {}
        fun onScanResult(d: BluetoothDevice, rssi: Int) {}
        fun onCmd(text: String) {}
        fun onStatus(json: String) {}
        fun onStorage(json: String) {}
        fun onOta(m: OtaMsg) {}
        fun onWriteDone(tag: String) {}
        fun onLog(s: String) {}
        fun onRssi(rssi: Int) {}
        /** One telemetry packet from firmware 1.3.0 (the JSON after the "TEL:" prefix). */
        fun onTelemetry(json: String) {}
    }

    var listener: Listener? = null
    var state: State = State.IDLE
        private set
    var mtu: Int = 23
        private set

    private val h = Handler(Looper.getMainLooper())
    private val manager = ctx.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
    private val adapter: BluetoothAdapter? get() = manager.adapter
    private var gatt: BluetoothGatt? = null
    private val chars = HashMap<UUID, BluetoothGattCharacteristic>()
    private var secret = ""
    private var bondTarget: BluetoothDevice? = null
    private var bondRxRegistered = false

    // fast reconnect: remember the target and retry quietly if the link drops by itself
    private var lastDev: BluetoothDevice? = null
    private var userDisc = true
    private var noRetry = false
    private var retry = 0
    private val retryRun = Runnable { lastDev?.let { if (!userDisc) openGatt(it) } }

    // ---- serial operation queue ----
    private class Op(val tag: String, val run: () -> Boolean)

    private val queue = ArrayDeque<Op>()
    private var busy = false
    private var curTag = ""
    private val opTimeout = Runnable {
        log("operation timed out ($curTag)")
        opDone()
    }

    private fun enqueue(tag: String, run: () -> Boolean) {
        queue.add(Op(tag, run))
        pump()
    }

    private fun pump() {
        if (busy) return
        val op = queue.poll() ?: return
        busy = true
        curTag = op.tag
        h.removeCallbacks(opTimeout)
        h.postDelayed(opTimeout, 6000)
        val ok = try {
            op.run()
        } catch (e: Exception) {
            log("op error: ${e.message}")
            false
        }
        if (!ok) opDone()
    }

    private fun opDone() {
        h.removeCallbacks(opTimeout)
        busy = false
        h.post { pump() }
    }

    fun pending(tag: String): Int {
        var n = 0
        for (op in queue) if (op.tag == tag) n++
        if (busy && curTag == tag) n++
        return n
    }

    fun dropPending(tag: String) {
        queue.removeIf { it.tag == tag }
    }

    // ---- scanning ----
    private val scanCb = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            listener?.onScanResult(result.device, result.rssi)
        }

        override fun onScanFailed(errorCode: Int) {
            log("scan failed ($errorCode)")
            setState(State.IDLE, "Scan failed")
        }
    }

    fun isBluetoothOn(): Boolean = adapter?.isEnabled == true

    fun startScan() {
        val scanner = adapter?.bluetoothLeScanner
        if (scanner == null) {
            setState(State.IDLE, "Bluetooth is off")
            return
        }
        val filter = ScanFilter.Builder().setServiceUuid(ParcelUuid(Ble.SERVICE)).build()
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
        scanner.startScan(listOf(filter), settings, scanCb)
        setState(State.SCANNING, "Scanning...")
        h.postDelayed({ if (state == State.SCANNING) stopScan() }, 12000)
    }

    // ---- automatic search for one known ECHO (AutoLink) ----
    private var autoScanCb: ScanCallback? = null
    private val autoScanEnd = Runnable {
        if (autoScanCb != null) {
            stopAutoScan()
            if (state == State.SCANNING) setState(State.IDLE, "ECHO not in range")
        }
    }

    /** True once the pet refused the app secret: automatic retries must stop (the pet locks out after 3 wrong tries). */
    val authFailed: Boolean get() = noRetry

    /**
     * One scan window for the device with [address]. [found] runs the moment its advertisement is seen. When the window
     * ends without a hit the state goes back to IDLE, which is the signal for AutoLink to wait and try again.
     */
    fun scanForDevice(address: String, windowMs: Long, found: (BluetoothDevice) -> Unit) {
        val scanner = adapter?.bluetoothLeScanner
        if (scanner == null) {
            setState(State.IDLE, "Bluetooth is off")
            return
        }
        stopAutoScan()
        userDisc = false                       // automatic mode: a lost link may be retried
        val filter = ScanFilter.Builder().setDeviceAddress(address).build()
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
        val cb = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                if (autoScanCb !== this) return
                stopAutoScan()
                found(result.device)
            }

            override fun onScanFailed(errorCode: Int) {
                if (autoScanCb !== this) return
                log("auto scan failed ($errorCode)")
                stopAutoScan()
                setState(State.IDLE, "Scan failed")
            }
        }
        autoScanCb = cb
        try {
            scanner.startScan(listOf(filter), settings, cb)
        } catch (e: Exception) {
            autoScanCb = null
            setState(State.IDLE, "Scan failed")
            return
        }
        setState(State.SCANNING, "Scanning...")
        h.removeCallbacks(autoScanEnd)
        h.postDelayed(autoScanEnd, windowMs)
    }

    fun stopAutoScan() {
        h.removeCallbacks(autoScanEnd)
        val cb = autoScanCb ?: return
        autoScanCb = null
        try {
            adapter?.bluetoothLeScanner?.stopScan(cb)
        } catch (e: Exception) {
            // ignore
        }
    }

    fun stopScan() {
        try {
            adapter?.bluetoothLeScanner?.stopScan(scanCb)
        } catch (e: Exception) {
            // ignore
        }
        if (state == State.SCANNING) setState(State.IDLE, "Scan finished")
    }

    fun deviceFor(address: String): BluetoothDevice? = try {
        adapter?.getRemoteDevice(address)
    } catch (e: Exception) {
        null
    }

    // ---- connecting ----
    private val bondRx = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            val dev = i.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE) ?: return
            if (dev.address != bondTarget?.address) return
            when (i.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.ERROR)) {
                BluetoothDevice.BOND_BONDED -> {
                    unregisterBondRx()
                    log("paired")
                    openGatt(dev)
                }
                BluetoothDevice.BOND_NONE -> {
                    unregisterBondRx()
                    setState(State.IDLE, "Pairing failed (wrong passkey?)")
                }
            }
        }
    }

    private fun unregisterBondRx() {
        if (bondRxRegistered) {
            try {
                ctx.unregisterReceiver(bondRx)
            } catch (e: Exception) {
                // ignore
            }
            bondRxRegistered = false
        }
    }

    fun connect(dev: BluetoothDevice, appSecret: String) {
        secret = appSecret
        lastDev = dev
        userDisc = false
        noRetry = false
        retry = 0
        h.removeCallbacks(retryRun)
        stopScan()
        close()
        if (dev.bondState == BluetoothDevice.BOND_BONDED) {
            openGatt(dev)
        } else {
            setState(State.BONDING, "Pairing: enter the 6-digit passkey")
            bondTarget = dev
            ctx.registerReceiver(bondRx, IntentFilter(BluetoothDevice.ACTION_BOND_STATE_CHANGED))
            bondRxRegistered = true
            if (!dev.createBond()) {
                unregisterBondRx()
                openGatt(dev)
            }
        }
    }

    /** Removes the system pairing (needed after the device lost its bond). Uses a hidden API. */
    fun forgetBond(dev: BluetoothDevice): Boolean = try {
        dev.javaClass.getMethod("removeBond").invoke(dev) as Boolean
    } catch (e: Exception) {
        false
    }

    /**
     * auto = true asks Android to keep a pending connection and link up the moment ECHO is in range
     * (low power, no scanning from the app). Only for devices that are already paired.
     */
    private fun openGatt(dev: BluetoothDevice, auto: Boolean = false) {
        setState(State.CONNECTING, if (auto) "Waiting for ECHO (in range)..." else "Connecting...")
        gatt = dev.connectGatt(ctx, auto, cb, BluetoothDevice.TRANSPORT_LE)
    }

    /** Silent reconnect to a known, paired device. */
    fun connectBackground(dev: BluetoothDevice, appSecret: String) {
        if (dev.bondState != BluetoothDevice.BOND_BONDED) {
            connect(dev, appSecret)
            return
        }
        secret = appSecret
        lastDev = dev
        userDisc = false
        noRetry = false
        retry = 0
        h.removeCallbacks(retryRun)
        close()
        openGatt(dev, true)
    }

    val userDisconnected: Boolean get() = userDisc

    fun readRssi() {
        enqueue("rssi") { gatt?.readRemoteRssi() ?: false }
    }

    fun disconnect() {
        userDisc = true
        h.removeCallbacks(retryRun)
        unregisterBondRx()
        close()
        setState(State.IDLE, "Disconnected")
    }

    private fun close() {
        h.removeCallbacks(opTimeout)
        try {
            gatt?.disconnect()
        } catch (e: Exception) {
            // ignore
        }
        try {
            gatt?.close()
        } catch (e: Exception) {
            // ignore
        }
        gatt = null
        chars.clear()
        queue.clear()
        busy = false
        mtu = 23
    }

    private fun setState(s: State, msg: String) {
        state = s
        listener?.onState(s, msg)
    }

    private fun log(s: String) {
        listener?.onLog(s)
    }

    // ---- GATT callbacks (all hop to main) ----
    private val cb = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            h.post {
                if (g != gatt) return@post
                if (newState == BluetoothProfile.STATE_CONNECTED) {
                    log("connected, discovering services")
                    // no 500 ms wait: the bond already exists at this point, discovery can start at once
                    h.postDelayed({ gatt?.discoverServices() }, 60)
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    log("disconnected (status $status)")
                    close()
                    if (!userDisc && !noRetry && retry < 5 && lastDev != null) {
                        retry++
                        setState(State.CONNECTING, "Link lost, reconnecting ($retry/5)...")
                        h.removeCallbacks(retryRun)
                        h.postDelayed(retryRun, if (retry == 1) 150L else 600L * retry)
                    } else if (!userDisc && !noRetry && lastDev != null && lastDev?.bondState == BluetoothDevice.BOND_BONDED) {
                        // out of range for a while: let Android wait for ECHO and connect on its own
                        setState(State.CONNECTING, "Waiting for ECHO (in range)...")
                        h.removeCallbacks(retryRun)
                        h.postDelayed({ lastDev?.let { if (!userDisc) openGatt(it, true) } }, 1500)
                    } else {
                        setState(State.IDLE, "Disconnected")
                    }
                }
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            h.post {
                if (g != gatt) return@post
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    log("service discovery failed ($status)")
                    disconnect()
                    return@post
                }
                setup(g)
            }
        }

        override fun onReadRemoteRssi(g: BluetoothGatt, rssi: Int, status: Int) {
            h.post {
                if (g == gatt && status == BluetoothGatt.GATT_SUCCESS) listener?.onRssi(rssi)
                opDone()
            }
        }

        override fun onMtuChanged(g: BluetoothGatt, newMtu: Int, status: Int) {
            h.post {
                if (status == BluetoothGatt.GATT_SUCCESS) mtu = newMtu
                log("MTU $mtu")
                opDone()
            }
        }

        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) {
            h.post {
                if (status != BluetoothGatt.GATT_SUCCESS) log("CCCD write failed ($status)")
                opDone()
            }
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
            h.post {
                val tag = curTag
                if (status != BluetoothGatt.GATT_SUCCESS) log("write failed ($status)")
                opDone()
                listener?.onWriteDone(tag)
            }
        }

        // Android 13+ delivers the value as a parameter, older versions via characteristic.value.
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            val v = c.value?.copyOf() ?: return
            h.post { handleNotify(c.uuid, v) }
        }

        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray) {
            val v = value.copyOf()
            h.post { handleNotify(c.uuid, v) }
        }

        override fun onCharacteristicRead(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
            val v = c.value?.copyOf() ?: ByteArray(0)
            h.post { handleRead(c.uuid, v, status) }
        }

        override fun onCharacteristicRead(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray, status: Int) {
            val v = value.copyOf()
            h.post { handleRead(c.uuid, v, status) }
        }
    }

    private fun setup(g: BluetoothGatt) {
        val svc = g.getService(Ble.SERVICE)
        if (svc == null) {
            log("ADI service not found")
            disconnect()
            return
        }
        for (u in listOf(Ble.CMD, Ble.STATUS, Ble.STORAGE, Ble.STREAM, Ble.OTA_CTRL, Ble.OTA_DATA)) {
            svc.getCharacteristic(u)?.let { chars[u] = it }
        }
        // fastest link first: short connection interval, 2M PHY, then the big MTU
        enqueue("prio") {
            g.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH)
            h.post { opDone() }
            true
        }
        enqueue("phy") {
            try {
                g.setPreferredPhy(
                    BluetoothDevice.PHY_LE_2M_MASK or BluetoothDevice.PHY_LE_1M_MASK,
                    BluetoothDevice.PHY_LE_2M_MASK or BluetoothDevice.PHY_LE_1M_MASK,
                    BluetoothDevice.PHY_OPTION_NO_PREFERRED
                )
            } catch (e: Exception) {
                log("2M PHY not available")
            }
            h.postDelayed({ opDone() }, 120)
            true
        }
        enqueue("mtu") { g.requestMtu(Ble.WANT_MTU) }
        for (u in listOf(Ble.CMD, Ble.STATUS, Ble.OTA_CTRL)) {
            enqueue("cccd") { enableNotify(g, u) }
        }
        enqueue("ready") {
            setState(State.READY, "Linked, authenticating...")
            h.post { opDone() }
            true
        }
        command("HELLO")
        command("AUTH:$secret")
    }

    private fun enableNotify(g: BluetoothGatt, u: UUID): Boolean {
        val c = chars[u] ?: return false
        g.setCharacteristicNotification(c, true)
        val d = c.getDescriptor(Ble.CCCD) ?: return false
        d.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
        return g.writeDescriptor(d)
    }

    private fun handleNotify(u: UUID, v: ByteArray) {
        when (u) {
            Ble.CMD -> {
                val text = String(v, Charsets.UTF_8)
                if (text.startsWith("TEL:")) {   // telemetry shares the CMD notifications, keep it away from the command handlers
                    listener?.onTelemetry(text.substring(4))
                    return
                }
                if (text.startsWith("OK:AUTH")) {
                    retry = 0
                    setState(State.AUTHED, "Connected")
                }
                // wrong secret: do not hammer the pet, it locks out after 3 tries
                if (text.startsWith("ERR:") && text.contains("AUTH")) noRetry = true
                listener?.onCmd(text)
            }
            Ble.STATUS -> listener?.onStatus(String(v, Charsets.UTF_8))
            Ble.OTA_CTRL -> Proto.parseOta(v)?.let { listener?.onOta(it) }
        }
    }

    private fun handleRead(u: UUID, v: ByteArray, status: Int) {
        opDone()
        if (status != BluetoothGatt.GATT_SUCCESS) {
            log("read failed ($status)")
            return
        }
        if (u == Ble.STORAGE) listener?.onStorage(String(v, Charsets.UTF_8))
        if (u == Ble.STATUS) listener?.onStatus(String(v, Charsets.UTF_8))
    }

    // ---- public I/O ----
    private fun write(u: UUID, data: ByteArray, noResponse: Boolean): Boolean {
        val g = gatt ?: return false
        val c = chars[u] ?: return false
        c.writeType = if (noResponse) BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
        else BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        c.value = data
        return g.writeCharacteristic(c)
    }

    fun command(text: String) {
        enqueue("cmd") { write(Ble.CMD, text.toByteArray(Charsets.UTF_8), false) }
    }

    fun writeCtrl(data: ByteArray) {
        enqueue("ctrl") { write(Ble.OTA_CTRL, data, false) }
    }

    fun writeNr(u: UUID, data: ByteArray, tag: String) {
        enqueue(tag) { write(u, data, true) }
    }

    fun readStorage() {
        enqueue("read") { gatt?.let { g -> chars[Ble.STORAGE]?.let { g.readCharacteristic(it) } } ?: false }
    }
}
