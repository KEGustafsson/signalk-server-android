package fi.pocketsk.bridge

/**
 * Where the alarms stand on the phone's screens, and since when. Once one is silenced or ends, those
 * that still ring move up, their buttons under the same thumb: a tap meant for the one before must
 * not silence an alarm nobody has read. While alarms come and go faster than that, the ones that
 * move take no Silence and the phone rings on, which is the safe side; and one that goes and comes
 * back rings again whatever was silenced. Pure, with the clock passed in, so it is unit-tested.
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
        next.forEachIndexed { i, path ->
            when (order.getOrNull(i)) {
                path -> Unit
                // No button was there for a tap to be meant for.
                null -> moved -= path
                else -> moved[path] = now
            }
        }
        order = next
    }

    /** Whether the alarm at [path] has stood where it is long enough, at [now], for a Silence to mean it. */
    fun isRead(path: String, now: Long): Boolean = moved[path]?.let { now - it >= READ_MS } ?: true

    companion object {
        const val READ_MS = 1_000L
    }
}
