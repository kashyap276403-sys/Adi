package com.adi.pet

import java.util.UUID
import java.util.zip.CRC32

/** GATT identifiers, must match BLE_API_SPEC.md and the firmware. */
object Ble {
    val SERVICE: UUID = UUID.fromString("a1d1c0de-0001-4e7b-9a30-5d3b0c9e1a00")
    val CMD: UUID = UUID.fromString("a1d1c0de-0002-4e7b-9a30-5d3b0c9e1a00")
    val STATUS: UUID = UUID.fromString("a1d1c0de-0003-4e7b-9a30-5d3b0c9e1a00")
    val STORAGE: UUID = UUID.fromString("a1d1c0de-0004-4e7b-9a30-5d3b0c9e1a00")
    val STREAM: UUID = UUID.fromString("a1d1c0de-0005-4e7b-9a30-5d3b0c9e1a00")
    val OTA_CTRL: UUID = UUID.fromString("a1d1c0de-0006-4e7b-9a30-5d3b0c9e1a00")
    val OTA_DATA: UUID = UUID.fromString("a1d1c0de-0007-4e7b-9a30-5d3b0c9e1a00")
    val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
    const val WANT_MTU = 247
}

/** Notifications on the OTA_CTRL characteristic. */
sealed class OtaMsg {
    data class Ready(val chunk: Int, val window: Int) : OtaMsg()
    data class Ack(val nextSeq: Int, val written: Long) : OtaMsg()
    object Done : OtaMsg()
    object Aborted : OtaMsg()
    data class State(val state: Int) : OtaMsg()
    data class Error(val code: Int) : OtaMsg()
    data class Nak(val expected: Int) : OtaMsg()
}

/** Pure packet builders and parsers (no Android dependencies, unit tested on the JVM). */
object Proto {
    const val W = 128
    const val H = 64
    const val FRAME_BYTES = 1024
    const val STREAM_HDR = 4

    /** pixels: row-major, index y*128+x, true = lit. Returns the native SSD1306 page layout. */
    fun packFrame(on: BooleanArray): ByteArray {
        require(on.size == W * H) { "need ${W * H} pixels" }
        val out = ByteArray(FRAME_BYTES)
        for (y in 0 until H) {
            for (x in 0 until W) {
                if (on[y * W + x]) {
                    val i = x + (y / 8) * W
                    out[i] = (out[i].toInt() or (1 shl (y % 8))).toByte()
                }
            }
        }
        return out
    }

    /** Splits one frame into STREAM packets: [seq u8][offset u16 LE][flags u8][payload]. */
    fun streamPackets(frame: ByteArray, seq: Int, reset: Boolean, mtu: Int): List<ByteArray> {
        require(frame.size == FRAME_BYTES) { "frame must be $FRAME_BYTES bytes" }
        val maxPayload = (mtu - 3 - STREAM_HDR).coerceIn(16, 240)
        val out = ArrayList<ByteArray>()
        var off = 0
        while (off < frame.size) {
            val n = minOf(maxPayload, frame.size - off)
            val p = ByteArray(STREAM_HDR + n)
            p[0] = (seq and 0xFF).toByte()
            p[1] = (off and 0xFF).toByte()
            p[2] = ((off shr 8) and 0xFF).toByte()
            p[3] = if (reset && off == 0) 1 else 0
            System.arraycopy(frame, off, p, STREAM_HDR, n)
            out.add(p)
            off += n
        }
        return out
    }

    fun crc32(data: ByteArray): Long {
        val c = CRC32()
        c.update(data, 0, data.size)
        return c.value
    }

    private fun putLe32(b: ByteArray, off: Int, v: Long) {
        for (i in 0..3) b[off + i] = ((v shr (8 * i)) and 0xFF).toByte()
    }

    /** OTA BEGIN: [0x01]["ADIO"][proto=1][size u32][crc32 u32][version char[16]], 30 bytes. */
    fun otaBegin(size: Int, crc: Long, version: String): ByteArray {
        val b = ByteArray(30)
        b[0] = 0x01
        val magic = "ADIO".toByteArray(Charsets.US_ASCII)
        System.arraycopy(magic, 0, b, 1, 4)
        b[5] = 1
        putLe32(b, 6, size.toLong())
        putLe32(b, 10, crc)
        val v = version.toByteArray(Charsets.US_ASCII)
        System.arraycopy(v, 0, b, 14, minOf(v.size, 16))
        return b
    }

    /** OTA_DATA packet: [seq u16 LE][payload]. */
    fun otaData(seq: Int, src: ByteArray, off: Int, len: Int): ByteArray {
        val p = ByteArray(2 + len)
        p[0] = (seq and 0xFF).toByte()
        p[1] = ((seq shr 8) and 0xFF).toByte()
        System.arraycopy(src, off, p, 2, len)
        return p
    }

    fun parseOta(b: ByteArray): OtaMsg? {
        if (b.isEmpty()) return null
        fun u8(i: Int): Int = b[i].toInt() and 0xFF
        return when (u8(0)) {
            0x80 -> if (b.size >= 4) OtaMsg.Ready(u8(1) or (u8(2) shl 8), u8(3)) else null
            0x81 -> if (b.size >= 7) {
                val w = u8(3).toLong() or (u8(4).toLong() shl 8) or (u8(5).toLong() shl 16) or (u8(6).toLong() shl 24)
                OtaMsg.Ack(u8(1) or (u8(2) shl 8), w)
            } else null
            0x82 -> OtaMsg.Done
            0x83 -> OtaMsg.Aborted
            0x84 -> OtaMsg.State(if (b.size > 1) u8(1) else 0)
            0x8E -> OtaMsg.Error(if (b.size > 1) u8(1) else 0)
            0x8F -> if (b.size >= 3) OtaMsg.Nak(u8(1) or (u8(2) shl 8)) else null
            else -> null
        }
    }

    private val OTA_ERRORS = mapOf(
        1 to "battery too low", 2 to "live stream is running", 3 to "not a valid firmware header",
        4 to "bad size", 5 to "device busy", 6 to "not authenticated", 7 to "flash write error",
        8 to "CRC mismatch", 9 to "timeout", 10 to "Wi-Fi update running", 11 to "version rejected (older?)",
        12 to "not ADI firmware", 13 to "sent too fast", 14 to "incomplete image",
        15 to "unknown command", 16 to "battery dropped during update"
    )

    fun otaError(code: Int): String = OTA_ERRORS[code] ?: "error $code"
}
