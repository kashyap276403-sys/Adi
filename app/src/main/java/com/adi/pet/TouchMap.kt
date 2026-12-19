package com.adi.pet

import org.json.JSONObject

/**
 * The touch mapper of firmware 1.5.0: 10 slots (Top, Left, Right x single / double / hold, plus Left+Right together),
 * each running one action. The ids are exactly the strings of the TMAP: commands.
 */
object TouchMap {
    const val MIN_FW_MAJOR = 1
    const val MIN_FW_MINOR = 5

    class Slot(val id: String, val label: String)
    class Group(val title: String, val gpio: String, val slots: List<Slot>)
    class Action(val id: String, val label: String)

    val GROUPS: List<Group> = listOf(
        Group("TOP", "GPIO 3", listOf(Slot("TOP_SINGLE", "Single tap"), Slot("TOP_DOUBLE", "Double tap"), Slot("TOP_HOLD", "Hold 2 s"))),
        Group("LEFT", "GPIO 4", listOf(Slot("LEFT_SINGLE", "Single tap"), Slot("LEFT_DOUBLE", "Double tap"), Slot("LEFT_HOLD", "Hold 2 s"))),
        Group("RIGHT", "GPIO 5", listOf(Slot("RIGHT_SINGLE", "Single tap"), Slot("RIGHT_DOUBLE", "Double tap"), Slot("RIGHT_HOLD", "Hold 2 s"))),
        Group("COMBO", "Left + Right together", listOf(Slot("COMBO", "Both at once")))
    )

    /** Slot order of the firmware's "s" array. */
    val SLOT_IDS: List<String> = GROUPS.flatMap { g -> g.slots.map { it.id } }

    val ACTIONS: List<Action> = listOf(
        Action("NONE", "Nothing"),
        Action("NEXT_PAGE", "Next page"),
        Action("PREV_PAGE", "Previous page"),
        Action("MOOD_HAPPY", "Happy"),
        Action("MOOD_WINK", "Wink"),
        Action("MOOD_ANGRY", "Angry"),
        Action("MOOD_DIZZY", "Dizzy"),
        Action("MOOD_TICKLE", "Tickle"),
        Action("MOOD_RANDOM", "Random mood"),
        Action("TIMER_TOGGLE", "Timer start / pause"),
        Action("SLEEP_TOGGLE", "Sleep"),
        Action("MUSIC_TOGGLE", "Music play / pause"),
        Action("MUTE_TOGGLE", "Mute on / off"),
        Action("SHOW_CLOCK", "Show clock"),
        Action("MOOD_SURPRISED", "Surprised"),
        Action("MOOD_LOOK_LEFT", "Look left"),
        Action("MOOD_LOOK_RIGHT", "Look right"),
        Action("MOOD_WHISTLE", "Whistle"),
        Action("MOOD_PURR", "Purr")
    )

    fun label(actionId: String): String = ACTIONS.firstOrNull { it.id == actionId }?.label ?: "?"

    fun setCommand(slotId: String, actionId: String): String? =
        if (SLOT_IDS.contains(slotId) && ACTIONS.any { it.id == actionId }) "TMAP:SET:$slotId:$actionId" else null

    /** `TMAP:{"v":1,"s":[...10 action ids...]}` from the pet, or null if it is not that. Unknown action ids are kept as they are. */
    fun parse(line: String): List<String>? {
        if (!line.startsWith("TMAP:{")) return null
        return try {
            val a = JSONObject(line.substring(5)).optJSONArray("s") ?: return null
            if (a.length() != SLOT_IDS.size) return null
            List(a.length()) { a.optString(it) }
        } catch (e: Exception) {
            null
        }
    }

    fun supported(version: String?): Boolean =
        !version.isNullOrEmpty() && Telemetry.fwAtLeast(version, MIN_FW_MAJOR, MIN_FW_MINOR, 0)
}
