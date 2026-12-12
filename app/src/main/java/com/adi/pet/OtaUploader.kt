package com.adi.pet

/**
 * Drives one BLE OTA transfer (protocol in BLE_API_SPEC.md section 8).
 * All methods must be called on the main thread.
 */
class OtaUploader(
    private val ble: BleClient,
    private val image: ByteArray,
    private val version: String,
    private val onProgress: (Int, String) -> Unit,
    private val onResult: (Boolean, String) -> Unit
) {
    private val crc = Proto.crc32(image)
    private var chunk = 0
    private var window = 16
    private var seq = 0
    private var acked = 0
    private var sending = false
    private var endSent = false
    private var finished = false

    val isRunning: Boolean get() = !finished

    fun start() {
        onProgress(0, "Starting...")
        ble.writeCtrl(Proto.otaBegin(image.size, crc, version))
    }

    fun abort() {
        if (finished) return
        ble.dropPending("ota")
        ble.writeCtrl(byteArrayOf(0x03))
        finish(false, "Aborted")
    }

    fun fail(msg: String) {
        if (!finished) finish(false, msg)
    }

    fun onMessage(m: OtaMsg) {
        if (finished) return
        when (m) {
            is OtaMsg.Ready -> {
                chunk = m.chunk
                window = m.window.coerceAtLeast(1)
                if (chunk <= 0 || image.size.toLong() / chunk >= 65535) {
                    ble.writeCtrl(byteArrayOf(0x03))
                    finish(false, "MTU too small, reconnect and try again")
                    return
                }
                sending = true
                onProgress(0, "Uploading...")
                pump()
            }
            is OtaMsg.Ack -> {
                if (m.nextSeq > acked) acked = m.nextSeq
                val pct = (m.written * 100 / image.size).toInt()
                onProgress(pct, "Uploading $pct%")
                if (m.written >= image.size) {
                    sending = false
                    if (!endSent) {
                        endSent = true
                        onProgress(100, "Verifying...")
                        ble.writeCtrl(byteArrayOf(0x02))
                    }
                } else {
                    pump()
                }
            }
            is OtaMsg.Nak -> {
                ble.dropPending("ota")
                seq = m.expected
                acked = m.expected
                pump()
            }
            is OtaMsg.Done -> finish(true, "Update installed. The device is rebooting, reconnect in a few seconds.")
            is OtaMsg.Aborted -> finish(false, "Device aborted the update")
            is OtaMsg.Error -> finish(false, "Device refused: ${Proto.otaError(m.code)}")
            is OtaMsg.State -> Unit
        }
    }

    /** Called after every write completes and after every ACK. */
    fun pump() {
        if (!sending || finished) return
        val total = image.size
        while (seq.toLong() * chunk < total && seq - acked < window && ble.pending("ota") < 6) {
            val off = seq * chunk
            val len = minOf(chunk, total - off)
            ble.writeNr(Ble.OTA_DATA, Proto.otaData(seq, image, off, len), "ota")
            seq++
        }
    }

    private fun finish(ok: Boolean, msg: String) {
        if (finished) return
        finished = true
        sending = false
        onResult(ok, msg)
    }
}
