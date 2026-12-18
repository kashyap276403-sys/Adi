package com.adi.pet

import org.json.JSONObject

/** Chip temperature band: cyan under 50 C, amber 50 to 65 C, red above 65 C. */
enum class Thermal { COOL, WARM, HOT }

data class TelFile(val name: String, val size: Long)

/**
 * Everything the pet reports in its "TEL:" packets (firmware 1.3.0). The four packet kinds arrive at different
 * rates, so [merge] folds each one into the previous snapshot:
 *  t=1 live (power, chip, heap, radio), t=2 io (pins, screen), t=3 system (flash, LittleFS, MAC), t=4 files.
 */
data class Telemetry(
    val gotLive: Boolean = false,
    val gotIo: Boolean = false,
    val gotSys: Boolean = false,
    // power
    val batMv: Int = 0,
    val batPct: Int = -1,
    val batState: String = "N",       // C charging, D discharging, L low, N no battery
    // chip
    val tempC: Double = 0.0,
    val cpuMhz: Int = 0,
    val upSec: Long = 0,
    // memory (KB)
    val heapTotalKb: Long = 0,
    val heapFreeKb: Long = 0,
    val heapMinKb: Long = 0,
    val heapMaxBlockKb: Long = 0,
    // radio and clock
    val rssi: Int = 0,                // dBm, 0 = unknown
    val mtu: Int = 0,
    val wifi: String = "OFF",
    val clock: String = "--:--:--",
    // io
    val io: Int = 0,                  // bit0 top, bit1 left, bit2 right, bit3 next, bit4 select
    val tapTop: Long = 0,
    val tapLeft: Long = 0,
    val tapRight: Long = 0,
    val screen: String = "",
    val page: String = "",
    val mood: String = "",
    val contrast: Int = 0,
    val asleep: Boolean = false,
    val oledOk: Boolean = true,
    // system
    val fw: String = "",
    val chip: String = "ESP32-C3",
    val resetReason: String = "",
    val bootCount: Long = 0,
    val flashKb: Long = 0,
    val sketchKb: Long = 0,
    val freeOtaKb: Long = 0,
    val partition: String = "",
    val fsTotalKb: Long = 0,
    val fsUsedKb: Long = 0,
    val fsFreeKb: Long = 0,
    val mac: String = "",
    val ip: String = "",
    // files (4 per packet page)
    val filePages: Map<Int, List<TelFile>> = emptyMap(),
    val filePageCount: Int = 1,
    val fileTotal: Int = 0
) {
    val thermal: Thermal get() = thermalOf(tempC)
    val allFiles: List<TelFile> get() = filePages.toSortedMap().values.flatten()
    fun pin(bit: Int): Boolean = io and bit != 0

    /** Folds one JSON packet (the text after "TEL:") into this snapshot. Null if it is not a valid packet. */
    fun merge(json: String): Telemetry? = try {
        val o = JSONObject(json)
        when (o.optInt("t")) {
            1 -> copy(
                gotLive = true,
                batMv = o.optInt("bv"), batPct = o.optInt("bp", -1), batState = o.optString("bs", "N"),
                tempC = o.optDouble("tc", 0.0), cpuMhz = o.optInt("mhz"), upSec = o.optLong("up"),
                heapTotalKb = o.optLong("ht"), heapFreeKb = o.optLong("hp"), heapMinKb = o.optLong("hm"),
                heapMaxBlockKb = o.optLong("hx"),
                rssi = o.optInt("rs"), mtu = o.optInt("mtu"), wifi = o.optString("wf", "OFF"),
                clock = o.optString("clk", "--:--:--")
            )
            2 -> {
                val tn = o.optJSONArray("tn")
                copy(
                    gotIo = true,
                    io = o.optInt("io"),
                    tapTop = tn?.optLong(0) ?: 0, tapLeft = tn?.optLong(1) ?: 0, tapRight = tn?.optLong(2) ?: 0,
                    screen = o.optString("scr"), page = o.optString("pg"), mood = o.optString("md"),
                    contrast = o.optInt("ct"), asleep = o.optInt("sl") == 1, oledOk = o.optInt("ol", 1) == 1
                )
            }
            3 -> copy(
                gotSys = true,
                fw = o.optString("fw"), chip = o.optString("chip", "ESP32-C3"), resetReason = o.optString("rr"),
                bootCount = o.optLong("bc"), flashKb = o.optLong("fl"), sketchKb = o.optLong("sk"),
                freeOtaKb = o.optLong("fo"), partition = o.optString("ap"),
                fsTotalKb = o.optLong("fsT"), fsUsedKb = o.optLong("fsU"), fsFreeKb = o.optLong("fsF"),
                mac = o.optString("mac"), ip = o.optString("ip")
            )
            4 -> {
                val page = o.optInt("p")
                val np = o.optInt("np", 1).coerceAtLeast(1)
                val arr = o.optJSONArray("f")
                val list = ArrayList<TelFile>()
                if (arr != null) for (i in 0 until arr.length()) {
                    val e = arr.optJSONArray(i) ?: continue
                    list.add(TelFile(e.optString(0), e.optLong(1)))
                }
                copy(
                    filePages = (filePages + (page to list)).filterKeys { it < np },
                    filePageCount = np, fileTotal = o.optInt("n")
                )
            }
            else -> null
        }
    } catch (e: Exception) {
        null
    }

    companion object {
        fun thermalOf(c: Double): Thermal = when {
            c > 65.0 -> Thermal.HOT
            c >= 50.0 -> Thermal.WARM
            else -> Thermal.COOL
        }

        /** 0 = unknown, 1 to 4 bars. */
        fun rssiBars(rssi: Int): Int = when {
            rssi == 0 -> 0
            rssi >= -60 -> 4
            rssi >= -70 -> 3
            rssi >= -80 -> 2
            else -> 1
        }

        fun uptime(sec: Long): String {
            val s = if (sec < 0) 0 else sec
            return String.format("%02d:%02d:%02d", s / 3600, (s / 60) % 60, s % 60)
        }

        fun volts(mv: Int): String = String.format("%.2f V", mv / 1000.0)

        fun batteryWord(code: String): String = when (code) {
            "C" -> "charging"
            "L" -> "low"
            "N" -> "no battery"
            else -> "on battery"
        }

        /** True when [version] ("1.3.0") is at least major.minor.patch. Unknown text counts as too old. */
        fun fwAtLeast(version: String, major: Int, minor: Int, patch: Int): Boolean {
            val p = version.trim().split(".").map { it.takeWhile { c -> c.isDigit() }.toIntOrNull() ?: return false }
            if (p.size < 2) return false
            val v = intArrayOf(p[0], p[1], p.getOrElse(2) { 0 })
            val w = intArrayOf(major, minor, patch)
            for (i in 0..2) if (v[i] != w[i]) return v[i] > w[i]
            return true
        }

        /** 0f to 1f, safe for a zero total. */
        fun frac(part: Long, total: Long): Float = if (total <= 0) 0f else (part.toFloat() / total).coerceIn(0f, 1f)
    }
}
