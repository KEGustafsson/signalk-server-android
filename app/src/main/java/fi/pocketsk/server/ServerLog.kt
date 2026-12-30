package fi.pocketsk.server

import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Everything the server prints, and the supervisor's own lines among it (marked `[pocketsk]`),
 * each stamped with the time it arrived: in memory ([LogRing]) for the screens, and on disk
 * ([LogFiles], `files/logs/server.log`) for after the process. One per process ([ServerStatus]),
 * since the screens read it while no service exists, after the server gave up.
 *
 * The app writes no secret here: the admin token is never printed by the app, and `files/logs`
 * is kept out of backups and device transfer like the rest (data_extraction_rules.xml). What a
 * plugin chooses to print is its own business, as on any Signal K server.
 */
internal class ServerLog(dir: File, private val now: () -> Long = { System.nanoTime() / 1_000_000 }) {
    private val ring = LogRing()
    private val files = LogFiles(dir)
    private val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.ROOT)

    /** When a write to disk last failed (a full disk), monotonic; null while the file takes the lines. */
    private var filesFailed: Long? = null

    /** Told after every line, on the thread that added it. */
    @Volatile var listener: (() -> Unit)? = null

    /** A line of the server's own output. */
    fun line(text: String) = add(text)

    /** A line from the supervisor. */
    fun note(text: String) = add("[pocketsk] $text")

    /** The last [count] lines, oldest first, one string. */
    fun tail(count: Int): String = ring.tail(count).joinToString("\n")

    /** The last [count] lines, oldest first, for a filter to choose from ([LogFilter]). */
    fun lines(count: Int): List<String> = ring.tail(count)

    private fun add(text: String) {
        synchronized(this) {
            val line = "${stamp.format(Date())}  $text"
            ring.add(line)
            // After a failure the file is left alone for a while, then tried again: room may have been made.
            val failed = filesFailed
            if (failed == null || now() - failed >= RETRY_MS) {
                try {
                    if (failed != null) files.append("${stamp.format(Date())}  [pocketsk] the log file could not be written for a while: lines are missing here")
                    files.append(line)
                    filesFailed = null
                } catch (e: IOException) {
                    // Said when it begins, not at every try.
                    if (failed == null) ring.add("${stamp.format(Date())}  [pocketsk] the log file cannot be written now, only the log on the screen: $e")
                    filesFailed = now()
                    files.close()
                }
            }
        }
        listener?.invoke()
    }

    private companion object {
        /** How long the file is left alone after a write to it failed. */
        const val RETRY_MS = 60_000L
    }
}
