package fi.pocketsk.bridge

/**
 * Where the alarms stand on the phone's screens, and since when. Once one is silenced those that
 * still ring move up, their buttons under the same thumb: a second tap, meant for the first, must
 * not silence an alarm nobody has read. One that is back where it stood a moment ago has been read:
 * a depth at its limit comes and goes with every reading, and could never be silenced, nor could
 * those that make way for it. Pure, with the clock passed in, so it is unit-tested.
 */
internal class AlarmPlaces {
    /** The alarms in their order, by path: the server may give the same one another id. */
    private var order: List<String> = emptyList()

    /** Since when an alarm has stood in the place of another one. */
    private val moved = HashMap<String, Long>()

    /** Until when an alarm stood in a place it has left. */
    private val stood = HashMap<Pair<String, Int>, Long>()

    /** [view] is what the screens show from [now] on. */
    fun shown(view: AlarmBook.View, now: Long) {
        order.forEachIndexed { i, path -> stood[path to i] = now }
        stood.values.removeAll { now - it > AGO_MS }
        val next = view.alarms.map { it.path }
        moved.keys.retainAll(next.toSet())
        next.forEachIndexed { i, path ->
            if (i < order.size && order[i] != path && (path to i) !in stood) moved[path] = now
        }
        order = next
    }

    /** The owner has silenced one: what comes into its place is new there, however lately it stood there. */
    fun silenced() = stood.clear()

    /** Whether the alarm at [path] has stood where it is long enough, at [now], for a Silence to mean it. */
    fun isRead(path: String, now: Long): Boolean = moved[path]?.let { now - it >= READ_MS } ?: true

    companion object {
        const val READ_MS = 1_000L
        const val AGO_MS = 10_000L
    }
}
