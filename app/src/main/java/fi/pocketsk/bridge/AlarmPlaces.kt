package fi.pocketsk.bridge

/**
 * Where the alarms stand on the phone's screens, and since when. Once one is silenced those that
 * still ring move up, their buttons under the same thumb: a second tap, meant for the first, must
 * not silence an alarm nobody has read. Pure, with the clock passed in, so it is unit-tested.
 */
internal class AlarmPlaces {
    /** The alarms in their order, by path: the server may give the same one another id. */
    private var order: List<String> = emptyList()

    /** Since when an alarm has stood in the place of another one. */
    private val moved = HashMap<String, Long>()

    /** [view] is what the screens show from [now] on. */
    fun shown(view: AlarmBook.View, now: Long) {
        val next = view.alarms.map { it.path }
        moved.keys.retainAll(next.toSet())
        next.forEachIndexed { i, path -> if (i < order.size && order[i] != path) moved[path] = now }
        order = next
    }

    /** Whether the alarm at [path] has stood where it is long enough, at [now], for a Silence to mean it. */
    fun isRead(path: String, now: Long): Boolean = moved[path]?.let { now - it >= READ_MS } ?: true

    companion object {
        const val READ_MS = 1_000L
    }
}
