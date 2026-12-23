package fi.pocketsk.bridge

import fi.pocketsk.bridge.BridgeProtocol.Alarm

/**
 * What the phone does about the boat's alarms: which to show, and whether to ring. Pure, so it is
 * unit-tested; [PhoneAlarm] calls it from its own thread and does what it says.
 *
 * The plugin's list is the truth (`alarms` lines, [BridgeProtocol.Incoming.Alarms]): an alarm on
 * it is shown, and rings while the server still wants it heard ([Alarm.sound]). The owner's
 * Silence quiets the phone at once ([silence]), without waiting for the server's answer, and the
 * phone stays quiet for that alarm until it gets worse (an alarm that becomes an emergency) or
 * goes and comes back; so a Silence the server could not take (no notification API, an emergency
 * it refused) still quiets the phone, and an escalation is never missed for it.
 */
internal class AlarmBook {
    /**
     * What to show: the [alarms], the most urgent first, whether to [ring], and the ids of those
     * silenced on the phone ([quiet]), those among them the server has not taken ([untaken]).
     */
    data class View(
        val alarms: List<Alarm>,
        val ring: Boolean,
        val quiet: Set<String> = emptySet(),
        val untaken: Set<String> = emptySet(),
    ) {
        /** The one on the screen and in the notification: the most urgent. */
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
            alarm.main == Alarm.Main.UNHEARD || alarm.main == Alarm.Main.UNTOLD -> Hush.OWN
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

    /** The alarms silenced on the phone, by id, with the state each was silenced in. */
    private val quiet = HashMap<String, Int>()

    /**
     * Those of [quiet] the server has not done what the owner asked for ([Alarm.action]), or not
     * yet: it has offered the same ever since. A Silence is done with too when the server wants no
     * sound; an Acknowledge of an alarm that was silent already is not.
     */
    private val untaken = HashMap<String, String>()

    /** The plugin connected anew since [again] last had anything to say to it. */
    private var reconnected = false

    /** The plugin's list, now. */
    fun update(list: List<Alarm>): View {
        // Stable: alarms as urgent as each other stay in the plugin's order.
        alarms = list.sortedByDescending { it.rank }
        val now = list.associateBy { it.id }
        // Gone, or worse than when it was silenced: it rings again.
        quiet.entries.removeAll { (id, rank) -> now[id]?.let { it.rank > rank } ?: true }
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
     * The alarms silenced here that the server has never shown as silenced: to be said again to a
     * plugin that connects anew, since the Silence may have gone with the last connection. One the
     * server did take is not among them, so an alarm a restarted server raises again keeps
     * sounding on the boat's other screens; nor is one that offers something else by now than what
     * the owner asked for.
     */
    fun untaken(): List<Alarm> = alarms.filter { it.id in untaken }

    /** The plugin connected, perhaps before its last connection was seen to end: what it may not have heard is said again ([again]). */
    fun connected() {
        reconnected = true
    }

    /**
     * What to say again to the plugin, given its first list since it [connected]: the [untaken].
     * Not while it does not say how they stand on the main server the phone follows
     * ([Alarm.Main.UNTOLD]): it will, once it has been told of that one, or it is an older one,
     * which would pass them on to a main server that may have other alarms by now
     * ([BridgeProtocol.silence]).
     */
    fun again(): List<Alarm> {
        if (!reconnected || alarms.any { it.main == Alarm.Main.UNTOLD }) return emptyList()
        reconnected = false
        return untaken()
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

    fun view(): View = View(alarms, alarms.any { it.sound && it.id !in quiet }, quiet.keys.toSet(), untaken.keys.toSet())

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
