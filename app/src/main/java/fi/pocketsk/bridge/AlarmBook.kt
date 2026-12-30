package fi.pocketsk.bridge

import fi.pocketsk.bridge.BridgeProtocol.Alarm

/**
 * What the phone does about the boat's alarms: which to show, and whether to ring. Pure, so it is
 * unit-tested; [PhoneAlarm] calls it from its own thread and does what it says.
 *
 * The plugin's list is the truth (`alarms` lines, [BridgeProtocol.Incoming.Alarms]): an alarm on
 * it is shown, and rings while the server still wants it heard ([Alarm.sound]). The owner's
 * Silence quiets the phone at once ([silence]), without waiting for the server's answer, and the
 * phone stays quiet for that alarm until it gets worse (an alarm that becomes an emergency, or
 * eased and is one again) or goes and comes back; so a Silence the server could not take (no
 * notification API, an emergency it refused) still quiets the phone, and an escalation is never
 * missed for it.
 */
internal class AlarmBook {
    /**
     * What to show: the [alarms], those that ring before those that are quiet, each the most
     * urgent first, whether to [ring], and the ids of those silenced on the phone ([quiet]), those
     * among them the server has not taken ([untaken]).
     */
    data class View(
        val alarms: List<Alarm>,
        val ring: Boolean,
        val quiet: Set<String> = emptySet(),
        val untaken: Set<String> = emptySet(),
    ) {
        /**
         * The one on the screen, on Home and in the notification: the most urgent that rings, else
         * the most urgent. One silenced hours ago that still stands (a low battery) must not be
         * what a phone shows that rings for the anchor.
         */
        val head: Alarm? get() = alarms.firstOrNull()

        /** Where [alarm] is quiet, so the owner knows whether the boat's other screens still sound. */
        fun hush(alarm: Alarm): Hush = when {
            alarm.sound -> when (alarm.id) {
                in untaken -> Hush.ASKED
                in quiet -> Hush.HERE
                else -> Hush.NONE
            }
            // Quiet on the phone's own server, which says nothing of the boat's main server: that
            // one silences its alarm itself, if it lets this phone, and only its word counts.
            alarm.main == Alarm.Main.SOUNDS -> Hush.MAIN
            // Silent before it was acknowledged, too: that says nothing of whether the server took it.
            alarm.id in untaken -> Hush.UNSEEN
            alarm.id !in quiet -> Hush.SERVER
            alarm.main == Alarm.Main.UNSEEN -> Hush.MAIN_UNSEEN
            alarm.main == Alarm.Main.UNHEARD -> Hush.OWN
            else -> Hush.EVERYWHERE
        }

        companion object {
            val NONE = View(emptyList(), false)
        }
    }

    /**
     * Where an alarm is quiet: nowhere, on this phone alone, here with the server yet to agree,
     * here while the boat's main server still sounds it, here and on the phone's own server with
     * nothing heard of it from the main one, here and there, or by the server's own word. [UNSEEN]
     * is quiet there too, with the server yet to take the owner's Acknowledge, and [MAIN_UNSEEN]
     * with the main server yet to.
     */
    enum class Hush { NONE, HERE, ASKED, MAIN, OWN, EVERYWHERE, SERVER, UNSEEN, MAIN_UNSEEN }

    private var alarms: List<Alarm> = emptyList()

    /** The alarms silenced on the phone, by id, with the least urgent state each has been in since. */
    private val quiet = HashMap<String, Int>()

    /**
     * Those of [quiet] the server has not done what the owner asked for ([Alarm.action]), or not
     * yet: it has offered the same ever since. A Silence is done with too when the server wants no
     * sound; an Acknowledge of an alarm that was silent already is not.
     */
    private val untaken = HashMap<String, String>()

    /** The boat's main server the phone follows ([follow]), if any. */
    private var followed: String? = null

    /** The plugin's list, now. */
    fun update(list: List<Alarm>): View {
        // Stable: alarms as urgent as each other stay in the plugin's order.
        alarms = list.sortedByDescending { it.rank }
        val now = list.associateBy { it.id }
        // Gone, or worse than when it was silenced, or than it had eased to since: it rings again.
        quiet.entries.removeAll { (id, rank) -> now[id]?.let { it.rank > rank } ?: true }
        for (e in quiet) e.setValue(minOf(e.value, now.getValue(e.key).rank))
        untaken.entries.removeAll { (id, action) ->
            id !in quiet || now[id]?.let { it.action == action && (it.sound || action == Alarm.ACKNOWLEDGE) } != true
        }
        return view()
    }

    /**
     * The owner's Silence for [id], shown offering [action]; the alarm silenced, or null when there
     * is no such alarm now. One that offers something else by now changed as the button was pressed
     * (it became an emergency): it is left as it is, for the owner to see and answer.
     */
    fun silence(id: String, action: String?): Alarm? {
        val alarm = alarms.firstOrNull { it.id == id && it.action == action } ?: return null
        quiet[id] = alarm.rank
        if (alarm.action != null) untaken[id] = alarm.action else untaken -= id
        return alarm
    }

    /**
     * The phone follows the boat's main server at [url], or none (null). What another one said goes,
     * and while one is followed, a plugin that says nothing of it has not said that there is none.
     */
    fun follow(url: String?): View {
        if (url != followed) alarms = alarms.map { it.copy(main = Alarm.Main.NONE) }
        followed = url
        return view()
    }

    /**
     * The plugin went, and the word of the boat's main server with it: that an alarm was quiet
     * there says nothing of now, while one that sounded may sound still. The alarms stand.
     */
    fun lost(): View {
        alarms = alarms.map { if (it.main == Alarm.Main.QUIET || it.main == Alarm.Main.UNSEEN) it.copy(main = Alarm.Main.UNHEARD) else it }
        return view()
    }

    /** Every alarm forgotten: the server stopped. */
    fun clear(): View {
        alarms = emptyList()
        quiet.clear()
        untaken.clear()
        return view()
    }

    fun view(): View {
        val told = if (followed != null) alarms.map { if (it.main == Alarm.Main.NONE) it.copy(main = Alarm.Main.UNHEARD) else it } else alarms
        // Stable: the most urgent first among those that ring, and among those that do not.
        val (rings, quietly) = told.partition { it.sound && it.id !in quiet }
        return View(rings + quietly, ring = rings.isNotEmpty(), quiet = quiet.keys.toSet(), untaken = untaken.keys.toSet())
    }

    companion object {
        private val HUMP = Regex("(?<=[a-z0-9])[A-Z]")

        /** What [alarm] says, or what it is about when it says nothing. */
        fun text(alarm: Alarm): String = alarm.message.ifEmpty { subject(alarm.path) }

        /**
         * What a notification's path is about, in words: `notifications.propulsion.port.oilPressure`
         * is "Propulsion, port, oil pressure". The path itself is for whoever reads the server's data.
         */
        fun subject(path: String): String = path.removePrefix("notifications.").split('.')
            .joinToString(", ") { part -> part.replace(HUMP) { " " + it.value.lowercase() } }
            .replaceFirstChar { it.uppercase() }
    }
}
