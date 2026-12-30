package fi.pocketsk.server

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** The log on the screen goes on whatever happens to the one on disk, which is tried again. */
class ServerLogTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test
    fun aFileThatCouldNotBeWrittenIsTriedAgainAMinuteLater() {
        var now = 0L
        // A file where the folder should be: every write fails, as on a full disk.
        val dir = File(tmp.root, "logs").apply { writeText("in the way") }
        val log = ServerLog(dir) { now }
        log.line("one")
        log.line("two")
        assertEquals("said once", 1, log.lines(10).count { "cannot be written" in it })
        assertTrue(dir.delete())
        now = 59_999
        log.line("three")
        assertFalse(File(dir, "server.log").exists())
        now = 60_000
        log.line("four")
        log.line("five")
        val kept = File(dir, "server.log").readLines()
        assertEquals(3, kept.size)
        assertTrue(kept[0].endsWith("lines are missing here"))
        assertTrue(kept[1].endsWith("four"))
        assertTrue(kept[2].endsWith("five"))
        assertEquals(listOf("one", "two", "three", "four", "five"), log.lines(10).map { it.substringAfterLast("  ") }.filter { it.length < 6 })
    }
}
