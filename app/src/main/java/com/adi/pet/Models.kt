package com.adi.pet

import org.json.JSONObject

data class StatusInfo(
    val version: String,
    val mode: String,
    val mood: String,
    val screenOn: Boolean,
    val battery: Int,
    val millivolts: Int,
    val wifi: String,
    val ip: String,
    val streaming: Boolean,
    val ota: String,
    val heap: Long,
    val uptime: Long,
    val mute: Boolean,
    val keyLock: Boolean,
    val timerSec: Long,
    val timerRunning: Boolean,
    val clock: String,
    val authed: Boolean
) {
    fun summary(rssi: Int = 0): String {
        val bat = if (battery >= 0) "$battery%" + (if (millivolts > 0) " (" + String.format("%.2f", millivolts / 1000.0) + "V)" else "") else "n/a"
        val tmr = String.format("%02d:%02d", timerSec / 60, timerSec % 60)
        return "screen $mode   mood $mood\n" +
            "battery $bat   clock $clock" + (if (rssi != 0) "   signal $rssi dBm" else "") + "\n" +
            "timer $tmr ${if (timerRunning) "running" else "idle"}   mute ${if (mute) "on" else "off"}   lock ${if (keyLock) "on" else "off"}\n" +
            "display ${if (screenOn) "on" else "off"}   Wi-Fi $wifi${if (ip.isNotEmpty()) " $ip" else ""}\n" +
            "FW $version   up ${uptime}s"
    }

    companion object {
        fun parse(json: String): StatusInfo? = try {
            val o = JSONObject(json)
            StatusInfo(
                o.optString("v"), o.optString("mode"), o.optString("mood"), o.optInt("scr") == 1,
                o.optInt("bat", -1), o.optInt("mv"), o.optString("wifi"), o.optString("ip"),
                o.optInt("strm") == 1, o.optString("ota"), o.optLong("heap"), o.optLong("up"),
                o.optInt("mute") == 1, o.optInt("lock") == 1, o.optLong("tmr"), o.optInt("run") == 1,
                o.optString("clk"), o.optInt("auth") == 1
            )
        } catch (e: Exception) {
            null
        }
    }
}

data class FsFile(val path: String, val size: Long)

data class StorageInfo(
    val flashChip: Long,
    val slotSize: Long,
    val sketch: Long,
    val sketchFree: Long,
    val heapFree: Long,
    val active: String,
    val standby: String,
    val standbyUsed: Boolean,
    val state: String,
    val confirmed: Boolean,
    val canClean: Boolean,
    val fsOk: Boolean,
    val fsTotal: Long,
    val fsUsed: Long,
    val fsFree: Long,
    val files: List<FsFile>,
    val moreFiles: Boolean
) {
    companion object {
        fun parse(json: String): StorageInfo? = try {
            val o = JSONObject(json)
            val fl = o.getJSONObject("flash")
            val hp = o.getJSONObject("heap")
            val ot = o.getJSONObject("ota")
            val fs = o.getJSONObject("fs")
            val arr = fs.optJSONArray("files")
            val files = ArrayList<FsFile>()
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val f = arr.getJSONObject(i)
                    files.add(FsFile(f.optString("p"), f.optLong("s")))
                }
            }
            StorageInfo(
                fl.optLong("chip"), fl.optLong("slot"), fl.optLong("sketch"), fl.optLong("sketchFree"),
                hp.optLong("free"),
                ot.optString("active"), ot.optString("standby"), ot.optBoolean("standbyUsed"),
                ot.optString("state"), ot.optBoolean("confirmed"), ot.optBoolean("canClean"),
                fs.optBoolean("ok"), fs.optLong("total"), fs.optLong("used"), fs.optLong("free"),
                files, fs.optBoolean("more")
            )
        } catch (e: Exception) {
            null
        }
    }
}
