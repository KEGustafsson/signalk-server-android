package fi.pocketsk.server

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.nio.file.Files

/** Files copied over USB into the inbox, taken into the server's data folders. */
class InboxTest {
    @get:Rule val tmp = TemporaryFolder()

    private lateinit var inbox: File
    private lateinit var config: File
    private val notes = mutableListOf<String>()
    private var clock = 1_000_000_000L

    @Before
    fun setUp() {
        inbox = tmp.newFolder("shared", "Android", "data", "fi.pocketsk", "files", Inbox.DIR)
        config = tmp.newFolder("home", ".signalk")
    }

    private fun box(free: Long = Long.MAX_VALUE / 2) = Inbox(inbox, config, { notes += it }, { free }, { clock }) {}

    private fun drop(rel: String, text: String, age: Long = Inbox.SETTLE_MS + 1): File {
        val f = File(inbox, rel)
        f.parentFile.mkdirs()
        f.writeText(text)
        f.setLastModified(clock - age)
        return f
    }

    @Test
    fun theInboxIsMadeWithItsChartsFolder() {
        inbox.deleteRecursively()
        assertTrue(box().prepare())
        assertTrue(File(inbox, "charts").isDirectory)
    }

    @Test
    fun aSettledFileGoesIntoItsDataFolder() {
        val f = drop("charts/bay.mbtiles", "tiles")
        assertEquals(listOf("charts/bay.mbtiles"), box().take())
        assertEquals("tiles", File(config, "charts/bay.mbtiles").readText())
        assertFalse(f.exists())
        assertEquals(Inbox.Waiting(0, 0), box().waiting())
    }

    @Test
    fun aFileStillBeingCopiedWaits() {
        drop("charts/bay.mbtiles", "til", age = 1_000)
        assertEquals(emptyList<String>(), box().take())
        assertEquals(Inbox.Waiting(1, 3), box().waiting())
        clock += Inbox.SETTLE_MS
        assertEquals(listOf("charts/bay.mbtiles"), box().take())
    }

    @Test
    fun aFileDatedAheadOfThePhonesClockIsTaken() {
        // Copied from a computer three time zones to the east.
        drop("charts/bay.mbtiles", "tiles", age = -3 * 3_600_000L)
        assertEquals(listOf("charts/bay.mbtiles"), box().take())
    }

    @Test
    fun aFileStaysUntilItsCopyIsWrittenOut() {
        val f = drop("charts/bay.mbtiles", "tiles")
        val gone = Inbox(inbox, config, { notes += it }, { Long.MAX_VALUE / 2 }, { clock }) { throw IOException("the card is gone") }
        assertEquals(emptyList<String>(), gone.take())
        assertEquals("charts/bay.mbtiles stays in the inbox: the card is gone", notes.last())
        assertFalse(File(config, "charts/bay.mbtiles").exists())
        assertEquals("tiles", f.readText())
        assertEquals(listOf("charts/bay.mbtiles"), box().take())
    }

    @Test
    fun aFolderOnACardIsFilledThroughItsLinkAndStagedThere() {
        val card = tmp.newFolder("card", "signalk", "charts")
        Files.createSymbolicLink(File(config, "charts").toPath(), card.toPath())
        drop("charts/bay.mbtiles", "tiles")
        box().take()
        assertEquals("tiles", File(card, "bay.mbtiles").readText())
        assertTrue(File(card.parentFile, ".pocketsk-uploads/charts").isDirectory)
        assertEquals(0, File(card.parentFile, ".pocketsk-uploads/charts").list()!!.size)
    }

    @Test
    fun aFolderNewToTheServerIsMadeOnTheCardAndLinked() {
        val card = tmp.newFolder("card", "signalk")
        drop("charts/bay.mbtiles", "tiles")
        val inbox = Inbox(inbox, config, { notes += it }, { Long.MAX_VALUE / 2 }, { clock }, card = card) {}
        assertEquals(listOf("charts/bay.mbtiles"), inbox.take())
        assertTrue(Files.isSymbolicLink(File(config, "charts").toPath()))
        assertEquals("tiles", File(card, "charts/bay.mbtiles").readText())
    }

    @Test
    fun aTakeThatFailsLeavesNoHalfCopyAndKeepsTheFile() {
        // A folder in the way of the file: the rename into place fails.
        File(config, "charts/bay.mbtiles/inside").mkdirs()
        File(config, "charts/bay.mbtiles/inside/x").writeText("x")
        val f = drop("charts/bay.mbtiles", "tiles")
        assertEquals(emptyList<String>(), box().take())
        assertTrue(f.exists())
        assertEquals(0, File(config, ".pocketsk-uploads/charts").list()!!.size)
        assertTrue(notes.any { it.startsWith("charts/bay.mbtiles stays in the inbox") })
    }

    @Test
    fun aFileOfTheSameNameIsReplaced() {
        File(config, "charts").mkdirs()
        File(config, "charts/bay.mbtiles").writeText("old")
        drop("charts/bay.mbtiles", "new")
        box().take()
        assertEquals("new", File(config, "charts/bay.mbtiles").readText())
    }

    @Test
    fun theFoldersAreTheServersDataFoldersOnly() {
        drop("applicationData/x.json", "app")
        drop("node_modules/evil.js", "code")
        drop("plugin-config-data/some-plugin.json", "config")
        drop(".hidden/x", "x")
        drop("charts/.thumbs", "x")
        drop("loose.mbtiles", "x")
        assertEquals(listOf("applicationData/x.json"), box().take())
        assertFalse(File(config, "node_modules").exists())
        assertFalse(File(config, "plugin-config-data").exists())
        assertTrue(File(inbox, "node_modules/evil.js").exists())
    }

    @Test
    fun aFileWithoutRoomStaysAndTheOthersGo() {
        drop("charts/big.mbtiles", "x".repeat(100))
        val inbox = Inbox(inbox, config, { notes += it }, { 64L * 1024 * 1024 + 50 }, { clock }) {}
        drop("applicationData/small.json", "x")
        assertEquals(listOf("applicationData/small.json"), inbox.take())
        assertTrue(File(this.inbox, "charts/big.mbtiles").exists())
        assertTrue(notes.any { it.startsWith("charts/big.mbtiles stays in the inbox") })
    }
}
