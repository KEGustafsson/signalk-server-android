package fi.pocketsk.bridge

/**
 * A line that says how something stands now ([read]), sent ([send]) when it changes and when the
 * plugin connects, from different threads. One [tell] at a time reads and sends: a change made in
 * the middle of one may still see the older line sent, but whoever made the change tells after it,
 * and that line, read anew, is the last. So every change must be followed by a [tell]. Pure, so it
 * is unit-tested.
 */
internal class CurrentLine(private val read: () -> String, private val send: (String) -> Unit) {
    @Synchronized
    fun tell() = send(read())
}
