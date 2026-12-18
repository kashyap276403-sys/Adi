package com.adi.pet

import android.os.Handler
import android.os.Looper

/**
 * Sends a small file to the pet's LittleFS with FILE:BEGIN / FILE:DATA / FILE:END, one command at a time:
 * the next command goes out when the pet answered the last one (its command queue is only 8 deep).
 * Data travels as hex, 48 bytes per command, and the whole file is checked with CRC32 at the end.
 */
class FileUploader(
    private val ble: BleClient,
    private val name: String,
    private val data: ByteArray,
    private val onProgress: (sent: Int, total: Int) -> Unit,
    private val onDone: (error: String?) -> Unit
) {
    private val h = Handler(Looper.getMainLooper())
    private var offset = 0
    private var finished = false
    private var stage = 0   // 0 begin sent, 1 data, 2 end sent
    private val timeout = Runnable { fail("The pet did not answer, upload stopped") }

    val running: Boolean get() = !finished

    fun start() {
        ble.command("FILE:BEGIN:$name:${data.size}")
        arm()
    }

    fun cancel() {
        if (finished) return
        ble.command("FILE:ABORT")
        finish("Cancelled")
    }

    /** Feed every CMD notification into this. */
    fun onMessage(text: String) {
        if (finished) return
        if (text.startsWith("ERR:") && text.contains("FILE")) {
            finish(describeError(text))
            return
        }
        when {
            text.startsWith("OK:FILE_BEGIN") -> {
                stage = 1
                next()
            }
            text.startsWith("OK:FILE_DATA") -> next()
            text.startsWith("OK:FILE_END") -> finish(null)
        }
    }

    private fun next() {
        if (offset >= data.size) {
            stage = 2
            ble.command("FILE:END:" + String.format("%08x", Proto.crc32(data)))
            arm()
            return
        }
        val n = minOf(CHUNK, data.size - offset)
        val sb = StringBuilder("FILE:DATA:")
        for (i in 0 until n) sb.append(String.format("%02x", data[offset + i].toInt() and 0xFF))
        offset += n
        onProgress(offset, data.size)
        ble.command(sb.toString())
        arm()
    }

    private fun arm() {
        h.removeCallbacks(timeout)
        h.postDelayed(timeout, 6000)
    }

    private fun fail(msg: String) {
        if (finished) return
        ble.command("FILE:ABORT")
        finish(msg)
    }

    private fun finish(error: String?) {
        finished = true
        h.removeCallbacks(timeout)
        onDone(error)
    }

    private fun describeError(t: String) = when {
        t.contains("NO_SPACE") -> "Not enough space on the pet (about 120 KB, 6 KB is kept free)"
        t.contains("BUSY_STREAM") -> "Stop the live stream first"
        t.contains("BUSY_OTA") -> "A firmware update is running"
        t.contains("CRC") -> "Transfer error (CRC mismatch), try again"
        t.contains("BAD_ARG") -> "The pet refused this file name or size"
        else -> "The pet refused the upload: $t"
    }

    companion object {
        const val CHUNK = 48
    }
}
