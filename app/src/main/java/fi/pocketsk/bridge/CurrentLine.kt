package fi.pocketsk.bridge

/**
 * A line that says how something stands now ([read]), sent ([send]) when it changes and when the
 * plugin connects, from different threads: reading and sending are one step, so what was read
 * before a change is never sent after it, and the last line the plugin has is the truth. Pure, so
 * it is unit-tested.
 */
internal class CurrentLine(private val read: () -> String, private val send: (String) -> Unit) {
    @Synchronized
    fun tell() = send(read())
}
