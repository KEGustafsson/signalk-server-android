package fi.pocketsk.server

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption

/** The server's data folders on a card, linked from `.signalk`, and back. */
class DataStoreTest {
    @get:Rule val tmp = TemporaryFolder()

    private lateinit var config: File
    private lateinit var cardA: File
    private lateinit var cardB: File
    private lateinit var phone: File
    private val notes = mutableListOf<String>()
    private var clock = System.currentTimeMillis()

    /** How many times the server has been started; and what happens while a move waits for the files written last. */
    private var starts = 0
    private var meanwhile: () -> Unit = {}
    private val waits = mutableListOf<Long>()

    @Before
    fun setUp() {
        config = tmp.newFolder("home", ".signalk")
        cardA = File(tmp.newFolder("cardA", "Android", "data", "fi.pocketsk", "files"), DataStore.CARD_DIR)
        cardB = File(tmp.newFolder("cardB", "Android", "data", "fi.pocketsk", "files"), DataStore.CARD_DIR)
        phone = File(tmp.newFolder("phone", "Android", "data", "fi.pocketsk", "files"), DataStore.CARD_DIR)
    }

    private fun store(free: Long = Long.MAX_VALUE / 2, flush: (List<File>) -> Unit = {}) =
        DataStore(config, { notes += it }, { free }, { clock }, { files -> flush(files.toList()) }, starts, { waits += it; clock += it; meanwhile() })

    /** [at]: when it was written, in seconds from [clock]; an hour ago unless said. */
    private fun write(f: File, text: String, at: Long = -3600) {
        f.parentFile.mkdirs()
        f.writeText(text)
        f.setLastModified(clock + at * 1000)
    }

    private fun isLink(f: File) = Files.isSymbolicLink(f.toPath())

    private fun linkOf(f: File) = Files.readSymbolicLink(f.toPath()).toFile()

    /** A server's `.signalk` with a bit of everything. */
    private fun server() {
        write(File(config, "settings.json"), "{}")
        write(File(config, "security.json"), "secret")
        write(File(config, "node_modules/some-plugin/index.js"), "code")
        write(File(config, "plugin-config-data/some-plugin.json"), "password")
        write(File(config, "plugin-config-data/some-plugin/history.db"), "rows")
        write(File(config, "charts/bay.mbtiles"), "tiles")
        write(File(config, "serverstate/course/settings.json"), "course")
    }

    @Test
    fun aServerWithoutChartsGetsTheFolderOnTheCard() {
        write(File(config, "settings.json"), "{}")
        store().place(cardA)
        assertTrue(isLink(File(config, "charts")))
        assertEquals(File(cardA, "charts").absolutePath, linkOf(File(config, "charts")).absolutePath)
        assertTrue(File(cardA, "charts").isDirectory)
    }

    @Test
    fun aChartsFolderTheCardCannotHoldIsAnError() {
        write(File(cardA, "charts"), "a file where the folder goes")
        try {
            store().place(cardA)
            fail("placed without charts on the card")
        } catch (e: IOException) {
            assertTrue(e.message!!.startsWith("cannot make"))
        }
        assertFalse(File(config, "charts").exists())
    }

    @Test
    fun aLinkedFolderTheCardCannotHoldIsAnError() {
        server()
        store().place(cardA)
        File(cardA, "charts").deleteRecursively()
        write(File(cardA, "charts"), "a file where the folder goes")
        try {
            store().place(cardA)
            fail("placed with charts unusable on the card")
        } catch (_: IOException) {
        }
    }

    @Test
    fun theDataFoldersGoToTheCardAndTheRestStays() {
        server()
        val moved = mutableListOf<String>()
        store().place(cardA) { moved += it }
        assertEquals(listOf("charts", "plugin-config-data/some-plugin", "serverstate"), moved)
        for (rel in moved) {
            assertTrue(rel, isLink(File(config, rel)))
            assertEquals(File(cardA, rel), linkOf(File(config, rel)))
        }
        assertEquals("tiles", File(config, "charts/bay.mbtiles").readText())
        assertEquals("tiles", File(cardA, "charts/bay.mbtiles").readText())
        assertEquals("rows", File(cardA, "plugin-config-data/some-plugin/history.db").readText())
        assertEquals("course", File(cardA, "serverstate/course/settings.json").readText())
        // What stays on the phone, for real: the secrets, the plugins and their settings.
        for (rel in listOf("settings.json", "security.json", "plugin-config-data/some-plugin.json")) {
            assertTrue(rel, Files.isRegularFile(File(config, rel).toPath()))
            assertFalse(rel, File(cardA, rel).exists())
        }
        assertFalse(isLink(File(config, "node_modules")))
        assertFalse(isLink(File(config, "plugin-config-data")))
        assertFalse(File(cardA, "node_modules").exists())
        assertTrue(config.list()!!.none { it.endsWith(".moved") || it.endsWith(".partial") })
    }

    @Test
    fun aLinkToASecretIsNotCopiedToTheCard() {
        server()
        Files.createSymbolicLink(File(config, "charts/key").toPath(), File(config, "security.json").toPath())
        Files.createSymbolicLink(File(config, "charts/config").toPath(), File(config, "plugin-config-data/some-plugin.json").toPath())
        write(File(config, "elsewhere/notes.txt"), "notes")
        Files.createSymbolicLink(File(config, "charts/notes").toPath(), File(config, "elsewhere/notes.txt").toPath())
        store().place(cardA)
        assertFalse(File(cardA, "charts/key").exists())
        assertFalse(File(cardA, "charts/config").exists())
        assertEquals("notes", File(cardA, "charts/notes").readText())
        assertTrue(notes.any { it.contains("a link to a file that stays on the phone") })
    }

    @Test
    fun placingAgainChangesNothing() {
        server()
        store().place(cardA)
        val moved = mutableListOf<String>()
        store().place(cardA) { moved += it }
        assertEquals(emptyList<String>(), moved)
        assertEquals("tiles", File(config, "charts/bay.mbtiles").readText())
    }

    @Test
    fun aFolderMadeDuringARunFollowsOnTheNext() {
        server()
        store().place(cardA)
        write(File(config, "applicationData/users/x.json"), "app")
        store().place(cardA)
        assertTrue(isLink(File(config, "applicationData")))
        assertEquals("app", File(cardA, "applicationData/users/x.json").readText())
    }

    @Test
    fun theDataComesBackToThePhone() {
        server()
        store().place(cardA)
        store().place(phone)
        for (rel in listOf("charts", "plugin-config-data/some-plugin", "serverstate")) {
            assertEquals(File(phone, rel), linkOf(File(config, rel)))
            assertFalse(rel, File(cardA, rel).exists())
            assertFalse(rel, File(cardA, "$rel.moved").exists())
        }
        assertEquals("tiles", File(config, "charts/bay.mbtiles").readText())
        assertEquals("rows", File(config, "plugin-config-data/some-plugin/history.db").readText())
    }

    @Test
    fun aFolderOnlyTheCardHasIsLinked() {
        // Charts copied onto the card with a PC, the phone never having had any.
        write(File(cardA, "charts/coast.mbtiles"), "coast")
        store().place(cardA)
        assertTrue(isLink(File(config, "charts")))
        assertEquals("coast", File(config, "charts/coast.mbtiles").readText())
    }

    @Test
    fun aFolderOnBothIsMergedAndTheNewerFileKeepsTheName() {
        write(File(cardA, "charts/coast.mbtiles"), "card's coast", at = -100)
        write(File(config, "charts/coast.mbtiles"), "phone's coast", at = -50)
        write(File(cardA, "charts/north/a.mbtiles"), "card's north", at = -50)
        write(File(config, "charts/north/a.mbtiles"), "phone's north", at = -100)
        write(File(config, "charts/bay.mbtiles"), "bay")
        store().place(cardA)
        assertEquals("phone's coast", File(config, "charts/coast.mbtiles").readText())
        assertEquals("card's coast", File(config, "charts/coast.mbtiles.older").readText())
        assertEquals("card's north", File(config, "charts/north/a.mbtiles").readText())
        assertEquals("phone's north", File(config, "charts/north/a.mbtiles.older").readText())
        assertEquals("bay", File(config, "charts/bay.mbtiles").readText())
        assertTrue(notes.any { it.contains("coast.mbtiles.older") })
    }

    @Test
    fun aFileBothHaveIsNotKeptTwiceWhateverItsTime() {
        write(File(cardA, "charts/coast.mbtiles"), "coast", at = -100)
        write(File(config, "charts/coast.mbtiles"), "coast", at = -50)
        // Of the same size and time, but another file.
        write(File(cardA, "charts/bay.mbtiles"), "bay 1", at = -70)
        write(File(config, "charts/bay.mbtiles"), "bay 2", at = -70)
        store().place(cardA)
        assertEquals(setOf("coast.mbtiles", "bay.mbtiles", "bay.mbtiles.older"), File(cardA, "charts").list()!!.toSet())
        assertEquals("bay 1", File(config, "charts/bay.mbtiles").readText())
        assertEquals("bay 2", File(config, "charts/bay.mbtiles.older").readText())
    }

    @Test
    fun aDatabaseIsKeptAsideWithItsJournals() {
        val card = File(cardA, "plugin-config-data/some-plugin")
        write(File(card, "history.db"), "card's rows", at = -100)
        write(File(card, "history.db-wal"), "card's journal", at = -100)
        val here = File(config, "plugin-config-data/some-plugin")
        write(File(here, "history.db"), "phone's rows", at = -50)
        write(File(here, "track.db"), "phone's track", at = -100)
        write(File(here, "track.db-wal"), "phone's track journal", at = -100)
        write(File(card, "track.db"), "card's track", at = -50)
        store().place(cardA)
        // The newer database without a journal of the other's, which would be played into it.
        assertEquals("phone's rows", File(here, "history.db").readText())
        assertFalse(File(here, "history.db-wal").exists())
        assertEquals("card's journal", File(here, "history.db.older-wal").readText())
        assertEquals("card's track", File(here, "track.db").readText())
        assertFalse(File(here, "track.db-wal").exists())
        assertEquals("phone's track journal", File(here, "track.db.older-wal").readText())
    }

    @Test
    fun aFileWithTheNameOfAFolderIsKeptBesideIt() {
        write(File(cardA, "charts/north/a.mbtiles"), "a")
        write(File(config, "charts/north"), "a file")
        store().place(cardA)
        assertEquals("a", File(config, "charts/north/a.mbtiles").readText())
        assertEquals("a file", File(config, "charts/north.older").readText())
    }

    @Test
    fun aMoveFromOneCardToAnotherCarriesTheData() {
        server()
        store().place(cardA)
        store().place(cardB)
        assertEquals(File(cardB, "charts"), linkOf(File(config, "charts")))
        assertEquals("tiles", File(cardB, "charts/bay.mbtiles").readText())
        assertEquals(emptyList<String>(), cardA.walkBottomUp().filter { it.isFile }.map { it.path }.toList())
        assertEquals(emptyList<String>(), cardA.list()!!.filter { it != "plugin-config-data" })
        assertTrue(config.list()!!.none { it.endsWith(".moved") || it.endsWith(".partial") })
    }

    @Test
    fun aMoveFromCardToCardNeedsNoRoomInTheServersOwnFolder() {
        server()
        store().place(cardA)
        DataStore(config, { notes += it }, { if (it.path.startsWith(config.path)) 0 else Long.MAX_VALUE / 2 }, { clock }).place(cardB)
        assertEquals("tiles", File(cardB, "charts/bay.mbtiles").readText())
    }

    /** What a computer does to the old copy over USB while its folder is copied: [change], as the move of charts begins. */
    private fun changedMeanwhile(change: () -> Unit) {
        server()
        write(File(config, "charts/coast.mbtiles"), "coast")
        store().place(cardA)
        // The room is asked for once the files have been listed and looked at: a time in between.
        var asked = false
        DataStore(config, { notes += it }, {
            if (!asked && it.path.startsWith(cardB.path)) {
                asked = true
                change()
            }
            Long.MAX_VALUE / 2
        }, { clock }).place(cardB, listOf(cardA))
    }

    @Test
    fun aFileAddedToTheOldCopyMeanwhileIsBroughtAlong() {
        changedMeanwhile { write(File(cardA, "charts/north/new.mbtiles"), "new", at = -60) }
        assertEquals("new", File(config, "charts/north/new.mbtiles").readText())
        assertEquals("tiles", File(config, "charts/bay.mbtiles").readText())
        assertFalse(File(cardA, "charts.moved").exists())
        assertFalse(File(cardB, "charts.partial").exists())
        assertTrue(notes.any { it == "charts: brought along from ${File(cardA, "charts.moved")}: north/new.mbtiles" })
    }

    @Test
    fun aFileStillBeingWrittenWaitsForTheNextStart() {
        changedMeanwhile { write(File(cardA, "charts/new.mbtiles"), "ne", at = -5) }
        assertFalse(File(config, "charts/new.mbtiles").exists())
        assertEquals(setOf("new.mbtiles", ".pocketsk-copied"), File(cardA, "charts.moved").list()!!.toSet())
        // Whole by the next start, and still: brought to where the folder is.
        write(File(cardA, "charts.moved/new.mbtiles"), "new", at = 60)
        clock += 3_600_000
        store().place(cardB, listOf(cardA))
        assertEquals("new", File(config, "charts/new.mbtiles").readText())
        assertFalse(File(cardA, "charts.moved").exists())
    }

    @Test
    fun aFileDeletedFromTheOldCopyMeanwhileStopsNothing() {
        changedMeanwhile { File(cardA, "charts/coast.mbtiles").delete() }
        assertEquals("tiles", File(config, "charts/bay.mbtiles").readText())
        assertFalse(File(cardA, "charts.moved").exists())
    }

    @Test
    fun anotherMoveFromTheSamePlaceDoesNotTouchWhatTheFirstLeft() {
        write(File(cardA, "charts.moved/new.mbtiles"), "ne", at = -5)
        server()
        store().place(cardA)
        store().place(cardB, listOf(cardA))
        assertEquals("ne", File(cardA, "charts.moved/new.mbtiles").readText())
        assertFalse(File(cardA, "charts.moved-2").exists())
        // Neither name is a data folder's.
        store().place(cardA)
        assertFalse(File(config, "charts.moved").exists())
        assertTrue(DataStore.reserved("charts.moved-2"))
        assertFalse(DataStore.reserved("charts.moved-on"))
    }

    @Test
    fun whatIsLeftAndTheServerHasAlreadyIsLetGo() {
        server()
        store().place(cardB)
        // Killed while the old copy on the other card was being emptied.
        write(File(cardA, "charts.moved/bay.mbtiles"), "tiles", at = -9000)
        write(File(cardA, "plugin-config-data/some-plugin.moved/history.db"), "rows")
        store().place(cardB, listOf(cardA))
        assertFalse(File(cardA, "charts.moved").exists())
        assertFalse(File(cardA, "plugin-config-data/some-plugin.moved").exists())
        assertEquals(listOf("bay.mbtiles"), File(cardB, "charts").list()!!.toList())
        // One whose folder the server does not have is nobody's to delete.
        write(File(cardA, "gone.moved/x"), "x")
        store().place(cardB, listOf(cardA))
        assertEquals("x", File(cardA, "gone.moved/x").readText())
    }

    @Test
    fun aFolderWhoseCardIsGoneStartsEmpty() {
        server()
        store().place(cardA)
        cardA.deleteRecursively()
        store().place(phone)
        assertEquals(File(phone, "charts"), linkOf(File(config, "charts")))
        assertEquals(0, File(config, "charts").list()!!.size)
        assertTrue(notes.any { it.startsWith("charts was on a card that is not there") })
    }

    @Test
    fun aCopyForTheSmokeTestGetsEmptyFoldersForTheLinks() {
        server()
        store().place(cardA)
        val copy = tmp.newFolder("verify")
        // What `cp -a` makes: the links copied as links.
        Files.createSymbolicLink(File(copy, "charts").toPath(), File(cardA, "charts").toPath())
        write(File(copy, "settings.json"), "{}")
        DataStore(copy, { notes += it }, { Long.MAX_VALUE / 2 }).detach()
        assertFalse(isLink(File(copy, "charts")))
        assertTrue(File(copy, "charts").isDirectory)
        assertEquals(0, File(copy, "charts").list()!!.size)
        assertEquals("tiles", File(cardA, "charts/bay.mbtiles").readText())
        assertEquals("{}", File(copy, "settings.json").readText())
    }

    @Test
    fun aLinkOfSomeoneElseIsLeftAlone() {
        val elsewhere = tmp.newFolder("elsewhere")
        Files.createSymbolicLink(File(config, "mine").toPath(), elsewhere.toPath())
        store().place(cardA)
        assertEquals(elsewhere, linkOf(File(config, "mine")))
        assertFalse(File(cardA, "mine").exists())
        store().place(phone)
        assertEquals(elsewhere, linkOf(File(config, "mine")))
    }

    @Test
    fun aPlaceWithoutRoomIsRefusedBeforeAnythingIsWritten() {
        server()
        store().place(cardA)
        try {
            store(free = 0).place(cardB, listOf(cardA))
            fail("placed on a full card")
        } catch (e: IOException) {
            assertTrue(e.message!!, e.message!!.startsWith("charts needs"))
        }
        assertEquals("tiles", File(config, "charts/bay.mbtiles").readText())
        assertFalse(File(cardB, "charts").exists())
        assertFalse(File(cardB, "charts.partial").exists())
    }

    @Test
    fun aNewFolderThatCannotBeMovedStaysWhereTheServerFindsIt() {
        store().place(cardA)
        write(File(config, "plugin-config-data/new-plugin/state.json"), "{}")
        // No room for it; and then the card refuses it, the name of a file in it say.
        store(free = 0).place(cardA)
        store { throw IOException("Invalid argument") }.place(cardA)
        val folder = File(config, "plugin-config-data/new-plugin")
        assertFalse(isLink(folder))
        assertEquals("{}", File(folder, "state.json").readText())
        assertEquals(2, notes.count { it.startsWith("plugin-config-data/new-plugin stays in the app's own storage until a later start: ") })
        assertEquals(emptyList<String>(), File(config, "plugin-config-data").list()!!.filter { it.contains(".partial") || it.contains(".moved") })
        store().place(cardA)
        assertTrue(isLink(folder))
        assertEquals("{}", File(folder, "state.json").readText())
    }

    @Test
    fun aCopyCutShortIsDoneAgain() {
        server()
        // Killed while copying charts to the card: half a staging folder there.
        write(File(cardA, "charts.partial/bay.mbtiles"), "ti")
        store().place(cardA)
        assertEquals("tiles", File(cardA, "charts/bay.mbtiles").readText())
        assertFalse(File(cardA, "charts.partial").exists())
    }

    @Test
    fun aMoveKilledAfterItsCopyEndsWhereItStopped() {
        // Killed after charts was renamed aside on the phone, before it was linked.
        write(File(cardA, "charts/bay.mbtiles"), "tiles")
        write(File(config, "charts.moved/bay.mbtiles"), "tiles")
        store().place(cardA)
        assertTrue(isLink(File(config, "charts")))
        assertFalse(File(config, "charts.moved").exists())
        assertEquals("tiles", File(config, "charts/bay.mbtiles").readText())
        assertEquals(listOf("bay.mbtiles"), File(cardA, "charts").list()!!.toList())
    }

    @Test
    fun aMoveKilledBeforeTheLinkWasPutInPlaceIsEnded() {
        // The folder renamed aside, its link still under the name it was made with.
        write(File(cardA, "charts/bay.mbtiles"), "tiles")
        write(File(config, "charts.moved/bay.mbtiles"), "tiles")
        Files.createSymbolicLink(File(config, "charts.partial").toPath(), File(cardA, "charts").toPath())
        store().place(cardA)
        assertEquals(File(cardA, "charts"), linkOf(File(config, "charts")))
        assertEquals("tiles", File(config, "charts/bay.mbtiles").readText())
        assertTrue(config.list()!!.none { it.endsWith(".moved") || it.endsWith(".partial") })
    }

    @Test
    fun aMoveKilledAfterItsCopyNeedsNeitherTheRoomNorTheTimeTwice() {
        server()
        for (f in listOf("charts/bay.mbtiles" to "tiles", "serverstate/course/settings.json" to "course", "plugin-config-data/some-plugin/history.db" to "rows")) {
            write(File(cardA, f.first), f.second, at = -10)
        }
        store(free = 0).place(cardA)
        assertTrue(isLink(File(config, "charts")))
        assertEquals("tiles", File(config, "charts/bay.mbtiles").readText())
        assertEquals(listOf("bay.mbtiles"), File(cardA, "charts").list()!!.toList())
    }

    /** A plugin's folder, wherever it is. */
    private fun plugin(root: File) = File(root, "plugin-config-data/some-plugin")

    @Test
    fun aJournalLeftBehindIsNeverPutBesideAnotherDatabase() {
        server()
        store().place(cardA)
        // An earlier move away from card B, cut short: what is left there is older than what the server has.
        write(File(plugin(cardB).path + ".moved", "history.db"), "old rows", at = -9000)
        write(File(plugin(cardB).path + ".moved", "history.db-wal"), "old journal", at = -9000)
        store().place(cardA, listOf(cardB))
        assertEquals("rows", File(plugin(cardA), "history.db").readText())
        assertFalse(File(plugin(cardA), "history.db-wal").exists())
        assertEquals("old rows", File(plugin(cardA), "history.db.older").readText())
        assertEquals("old journal", File(plugin(cardA), "history.db.older-wal").readText())
        assertFalse(File(plugin(cardB).path + ".moved").exists())
        // The journal alone, its database gone from there already.
        write(File(plugin(cardB).path + ".moved", "history.db-wal"), "a journal of none", at = -9000)
        store().place(cardA, listOf(cardB))
        assertFalse(File(plugin(cardA), "history.db-wal").exists())
        assertEquals("a journal of none", File(plugin(cardA), "history.db-wal.older").readText())
        assertFalse(File(plugin(cardB).path + ".moved").exists())
    }

    @Test
    fun aMergeOfDatabasesCutShortIsEndedWithoutMixingThem() {
        val here = plugin(config)
        write(File(here, "history.db"), "phone's rows", at = -900)
        write(File(here, "history.db-wal"), "phone's journal", at = -900)
        write(File(plugin(cardA), "history.db"), "card's rows", at = -50)
        // Killed once the phone's was put beside the card's, before the link was made.
        write(File(plugin(cardA), "history.db.older"), "phone's rows", at = -900)
        write(File(plugin(cardA), "history.db.older-wal"), "phone's journal", at = -900)
        store().place(cardA)
        assertEquals(setOf("history.db", "history.db.older", "history.db.older-wal"), plugin(cardA).list()!!.toSet())
        assertEquals("card's rows", File(here, "history.db").readText())
    }

    @Test
    fun aJournalWhoseDatabaseWasRenamedIsPutAside() {
        // Killed between the journal and its database, the other way round than they are renamed.
        write(File(plugin(cardA), "history.db-wal"), "card's journal")
        write(File(plugin(config), "history.db"), "phone's rows")
        store().place(cardA)
        assertEquals("phone's rows", File(plugin(config), "history.db").readText())
        assertFalse(File(plugin(config), "history.db-wal").exists())
        assertEquals("card's journal", File(plugin(config), "history.db-wal.older").readText())
    }

    @Test
    fun aCopyAComputerDeletedIsMadeAgainBeforeTheOldOneGoes() {
        server()
        store().place(cardA)
        var once = true
        DataStore(config, { notes += it }, { Long.MAX_VALUE / 2 }, { clock }, {
            if (once && File(cardB, "charts/bay.mbtiles").delete()) once = false
        }).place(cardB)
        assertFalse(once)
        assertEquals("tiles", File(config, "charts/bay.mbtiles").readText())
        assertFalse(File(cardA, "charts.moved").exists())
    }

    @Test
    fun aCardPulledOutWhileItIsCopiedFromIsNotAnEmptyOne() {
        server()
        store().place(cardA)
        val out = File(cardA.parentFile, "out")
        try {
            DataStore(config, { notes += it }, {
                cardA.renameTo(out)
                Long.MAX_VALUE / 2
            }, { clock }).place(cardB)
            fail("moved from a card that is out")
        } catch (_: IOException) {
        }
        assertEquals(File(cardA, "charts"), linkOf(File(config, "charts")))
        assertFalse(File(cardB, "charts.partial").exists())
        out.renameTo(cardA)
        store().place(cardB)
        assertEquals("tiles", File(config, "charts/bay.mbtiles").readText())
    }

    @Test
    fun aFolderWhoseCardWasOutIsFetchedWhenItIsBack() {
        server()
        store().place(cardA)
        val out = File(cardA.parentFile, "out")
        cardA.renameTo(out)
        store().place(cardB)
        assertEquals(0, File(config, "charts").list()!!.size)
        // Still out: nothing is given up, and nothing is asked for twice.
        store().place(cardB)
        write(File(cardB, "charts/new.mbtiles"), "new")
        out.renameTo(cardA)
        store().place(cardB, listOf(cardA))
        assertEquals("tiles", File(config, "charts/bay.mbtiles").readText())
        assertEquals("new", File(config, "charts/new.mbtiles").readText())
        assertEquals("rows", File(plugin(config), "history.db").readText())
        assertFalse(File(cardA, "charts").exists())
        assertFalse(File(cardA, "charts.moved").exists())
        assertTrue(config.list()!!.none { it.contains(".moved") })
    }

    @Test
    fun aFolderWhoseCardIsChosenAgainIsTheOneInUse() {
        server()
        store().place(cardA)
        val out = File(cardA.parentFile, "out")
        cardA.renameTo(out)
        store().place(cardB)
        write(File(cardB, "charts/new.mbtiles"), "new")
        out.renameTo(cardA)
        store().place(cardA, listOf(cardB))
        assertEquals(File(cardA, "charts"), linkOf(File(config, "charts")))
        assertEquals("tiles", File(config, "charts/bay.mbtiles").readText())
        assertEquals("new", File(config, "charts/new.mbtiles").readText())
        assertTrue(config.list()!!.none { it.contains(".moved") })
    }

    @Test
    fun aMoveKilledWithItsLinkWaitingIsEnded() {
        // From one card to another, the copy whole, the old folder still under its name.
        write(File(cardA, "charts/bay.mbtiles"), "tiles")
        write(File(cardA, "charts/late.mbtiles"), "added meanwhile")
        write(File(cardB, "charts/bay.mbtiles"), "tiles")
        Files.createSymbolicLink(File(config, "charts").toPath(), File(cardA, "charts").toPath())
        Files.createSymbolicLink(File(config, "charts.partial").toPath(), File(cardB, "charts").toPath())
        store().place(cardB, listOf(cardA))
        assertEquals(File(cardB, "charts"), linkOf(File(config, "charts")))
        assertEquals("added meanwhile", File(config, "charts/late.mbtiles").readText())
        assertFalse(File(cardA, "charts").exists())
        assertFalse(File(cardA, "charts.moved").exists())
    }

    @Test
    fun aFileDeletedOnTheServerDoesNotComeBackFromAnOldCopy() {
        movedButNotEmptied()
        File(cardB, "charts/coast.mbtiles").delete()
        starts++
        store().place(cardB, listOf(cardA))
        assertFalse(File(config, "charts/coast.mbtiles").exists())
        assertEquals("tiles", File(config, "charts/bay.mbtiles").readText())
        assertFalse(File(cardA, "charts.moved").exists())
    }

    @Test
    fun aMoveKilledBeforeACopyGotItsNameDoesNotTakeAnotherFileForIt() {
        // Two files of one name and one size, and the copy of card A's still in the staging.
        write(File(cardA, "charts/coast.mbtiles"), "coast A")
        write(File(cardB, "charts/coast.mbtiles"), "coast B", at = -60)
        write(File(cardB, "charts.partial/coast.mbtiles"), "coast A")
        Files.createSymbolicLink(File(config, "charts").toPath(), File(cardA, "charts").toPath())
        Files.createSymbolicLink(File(config, "charts.partial").toPath(), File(cardB, "charts").toPath())
        store().place(cardB, listOf(cardA))
        assertEquals("coast B", File(config, "charts/coast.mbtiles").readText())
        assertEquals("coast A", File(config, "charts/coast.mbtiles.older").readText())
        assertFalse(File(cardA, "charts").exists())
        assertFalse(File(cardA, "charts.moved").exists())
    }

    @Test
    fun aDatabaseHalfDeletedIsNoOtherOne() {
        val db = "plugin-config-data/logger/history.db"
        write(File(config, db), "rows")
        write(File(config, "$db-wal"), "last rows")
        store().place(cardA)
        moveAndKill("plugin-config-data/logger")
        // Killed after the journal went, and the server wrote to its own since.
        assertTrue(File(cardA, "plugin-config-data/logger.moved/history.db-wal").delete())
        write(File(cardB, db), "more rows", at = -60)
        starts++
        store().place(cardB, listOf(cardA))
        assertEquals(setOf("history.db", "history.db-wal"), File(cardB, "plugin-config-data/logger").list()!!.toSet())
        assertEquals("more rows", File(config, db).readText())
        assertFalse(File(cardA, "plugin-config-data/logger.moved").exists())
    }

    @Test
    fun aCardBackIsRememberedUntilItsFolderHasItsNameAside() {
        server()
        store().place(cardA)
        val out = File(cardA.parentFile, "out")
        cardA.renameTo(out)
        store().place(phone)
        out.renameTo(cardA)
        val link = File(config, "charts.moved").toPath()
        val linked = mutableListOf<Boolean>()
        store { files -> if (files.any { it.path == File(cardA, "charts.moved").path }) linked += Files.isSymbolicLink(link) }.place(phone, listOf(cardA))
        assertEquals(listOf(true), linked)
        assertFalse(Files.exists(link, LinkOption.NOFOLLOW_LINKS))
        assertEquals("tiles", File(config, "charts/bay.mbtiles").readText())
    }

    @Test
    fun theListOfAMoveCalledOffIsForgotten() {
        movedButNotEmptied()
        assertTrue(File(cardA, "charts.moved").renameTo(File(cardA, "charts")))
        File(config, "charts").delete()
        Files.createSymbolicLink(File(config, "charts").toPath(), File(cardA, "charts").toPath())
        Files.createSymbolicLink(File(config, "charts.partial").toPath(), File(cardB, "charts").toPath())
        store().place(cardA, listOf(cardB))
        assertEquals(setOf("bay.mbtiles", "coast.mbtiles"), File(cardA, "charts").list()!!.toSet())
    }

    @Test
    fun whatIsWrongWithAnOldCopyDoesNotStopTheServer() {
        server()
        store().place(cardA)
        write(File(cardA, "charts/north"), "a file")
        write(File(cardA, "charts.moved/north/a.mbtiles"), "a")
        write(File(cardA, "charts.moved/z.mbtiles"), "z")
        store().place(cardA)
        assertEquals("a file", File(config, "charts/north").readText())
        assertEquals("a", File(config, "charts/north.older/a.mbtiles").readText())
        assertEquals("z", File(config, "charts/z.mbtiles").readText())
    }

    @Test
    fun aCopyIsWrittenOutBeforeItGetsItsNameAndItsNameBeforeAnythingIsDeleted() {
        write(File(config, "charts/bay.mbtiles"), "tiles")
        write(File(config, "charts/coast.mbtiles"), "coast")
        store().place(cardA)
        write(File(cardB, "charts/coast.mbtiles"), "coast")
        val seen = mutableListOf<String>()
        store { files ->
            val old = listOf("charts", "charts.moved").map { File(cardA, it) }.first { it.exists() }
            assertEquals(setOf("bay.mbtiles", "coast.mbtiles"), old.list()!!.filter { !it.startsWith(".") }.toSet())
            // The list vouches for the copies, so not before they all have their names, written out.
            assertEquals(seen.size == 2, File(old, ".pocketsk-copied").exists())
            seen += files.joinToString { it.relativeTo(it.path.let { p -> if (p.startsWith(cardB.path)) cardB else cardA }).path }
        }.place(cardB, listOf(cardA))
        // The copy; the names given, with the file that was there; the list, and with it the server's link.
        assertEquals(listOf("charts.partial/bay.mbtiles", "charts/coast.mbtiles, charts/bay.mbtiles", "charts.moved/.pocketsk-copied"), seen)
        assertFalse(File(cardA, "charts.moved").exists())
    }

    @Test
    fun aCardThatCannotBeWrittenToLeavesTheDataWhereItWas() {
        server()
        store().place(cardA)
        try {
            store { throw IOException("Input/output error") }.place(cardB)
            fail("moved to a card that takes no writes")
        } catch (e: IOException) {
            assertEquals("Input/output error", e.message)
        }
        assertEquals(File(cardA, "charts"), linkOf(File(config, "charts")))
        assertEquals("tiles", File(config, "charts/bay.mbtiles").readText())
        assertFalse(File(cardB, "charts").exists())
        assertFalse(File(cardB, "charts.partial").exists())
        assertFalse(File(config, "charts.partial").exists())
    }

    /** charts moved from card A to card B, and killed just before the first file of the old folder was deleted. */
    private fun movedButNotEmptied() {
        write(File(config, "charts/bay.mbtiles"), "tiles")
        write(File(config, "charts/coast.mbtiles"), "coast")
        store().place(cardA)
        moveAndKill("charts")
    }

    /** Moves the server's data from card A to card B, with its folder [rel] left on card A as it was before its first file was deleted. */
    private fun moveAndKill(rel: String) {
        val kept = File(cardA, "kept")
        // The last thing written out before the deleting begins is the list, in the old folder.
        store { files -> files.lastOrNull()?.takeIf { it.path == File(cardA, "$rel.moved/.pocketsk-copied").path }?.let { it.parentFile!!.copyRecursively(kept) } }
            .place(cardB, listOf(cardA))
        val aside = File(cardA, "$rel.moved")
        assertTrue(kept.renameTo(aside))
        for (f in aside.listFiles()!!) File(cardB, "$rel/${f.name}").takeIf { it.exists() }?.let { f.setLastModified(it.lastModified()) }
    }

    @Test
    fun whatWasCopiedToACardThatNeverComesBackIsNotLetGoOf() {
        movedButNotEmptied()
        cardB.deleteRecursively()
        store().place(cardA)
        assertEquals("tiles", File(config, "charts/bay.mbtiles").readText())
        assertEquals("coast", File(config, "charts/coast.mbtiles").readText())
        assertFalse(File(cardA, "charts.moved").exists())
    }

    @Test
    fun whatWasCopiedToACardWipedSinceIsNotLetGoOf() {
        movedButNotEmptied()
        File(cardB, "charts").listFiles()!!.forEach { it.delete() }
        store().place(cardB, listOf(cardA))
        assertEquals("tiles", File(config, "charts/bay.mbtiles").readText())
        assertFalse(File(cardA, "charts.moved").exists())
    }

    @Test
    fun whatIsLeftComesWholeOrNotAtAll() {
        server()
        store().place(phone)
        write(File(cardA, "charts.moved/one.mbtiles"), "one")
        write(File(cardA, "charts.moved/two.mbtiles"), "two")
        val mb = 1024L * 1024
        fun roomFor(bytes: Long) = DataStore(config, { notes += it }, { 64 * mb + bytes }, { clock })
        roomFor(5).place(phone, listOf(cardA))
        assertEquals(setOf("one.mbtiles", "two.mbtiles"), File(cardA, "charts.moved").list()!!.toSet())
        assertEquals(listOf("bay.mbtiles"), File(phone, "charts").list()!!.toList())
        assertTrue(notes.last(), notes.last().startsWith("charts: 2 files stay in"))
        roomFor(6).place(phone, listOf(cardA))
        assertEquals("two", File(config, "charts/two.mbtiles").readText())
        assertFalse(File(cardA, "charts.moved").exists())
    }

    @Test
    fun whatIsLeftOnTheSameCardNeedsNoRoomAndNoCopy() {
        server()
        store().place(cardA)
        write(File(cardA, "charts.moved/north/big.mbtiles"), "big")
        store(free = 0).place(cardA)
        assertEquals("big", File(config, "charts/north/big.mbtiles").readText())
        assertFalse(File(cardA, "charts.moved").exists())
        assertEquals(notes.toString(), 1, notes.size)
    }

    @Test
    fun aMoveKilledWithItsLinkWaitingIsCalledOffWhenTheOldPlaceIsChosenAgain() {
        write(File(cardA, "charts/bay.mbtiles"), "tiles")
        write(File(cardB, "charts/bay.mbtiles"), "tiles")
        write(File(cardB, "charts/its-own.mbtiles"), "card B's own")
        // With the old folder where it was, and with its name aside already.
        for (aside in listOf(false, true)) {
            if (aside) assertTrue(File(cardA, "charts").renameTo(File(cardA, "charts.moved")))
            File(config, "charts").delete()
            Files.createSymbolicLink(File(config, "charts").toPath(), File(cardA, "charts").toPath())
            Files.createSymbolicLink(File(config, "charts.partial").toPath(), File(cardB, "charts").toPath())
            // No room for a second copy on it: none is made. And what is on card B is card B's.
            store(free = 0).place(cardA, listOf(cardB))
            assertEquals(File(cardA, "charts"), linkOf(File(config, "charts")))
            assertEquals(listOf("bay.mbtiles"), File(config, "charts").list()!!.toList())
            assertEquals(setOf("bay.mbtiles", "its-own.mbtiles"), File(cardB, "charts").list()!!.toSet())
            assertFalse(Files.exists(File(config, "charts.partial").toPath(), LinkOption.NOFOLLOW_LINKS))
        }
    }

    @Test
    fun aFolderNamedLikeAJournalIsAFolder() {
        write(File(config, "charts/trip"), "a file")
        write(File(config, "charts/trip-journal/day1"), "one")
        write(File(config, "charts/log-wal"), "no database's")
        store().place(cardA)
        assertEquals("one", File(config, "charts/trip-journal/day1").readText())
        assertEquals("no database's", File(config, "charts/log-wal").readText())
        assertFalse(File(config, "charts.moved").exists())
    }

    @Test
    fun aListLeftByAMoveThatCameToNothingIsNotBelievedLater() {
        movedButNotEmptied()
        // Killed before anything got its name: card A has the list, card B nothing, and no link waits.
        assertTrue(File(cardA, "charts.moved").renameTo(File(cardA, "charts")))
        File(config, "charts").delete()
        Files.createSymbolicLink(File(config, "charts").toPath(), File(cardA, "charts").toPath())
        File(cardB, "charts").deleteRecursively()
        val out = File(cardA.parentFile, "out")
        cardA.renameTo(out)
        // The card out at the next start, the server makes a file of a name it has too.
        store().place(cardB)
        write(File(config, "charts/coast.mbtiles"), "the server's", at = -60)
        out.renameTo(cardA)
        store().place(cardB, listOf(cardA))
        assertEquals("tiles", File(config, "charts/bay.mbtiles").readText())
        assertEquals("the server's", File(config, "charts/coast.mbtiles").readText())
        assertEquals("coast", File(config, "charts/coast.mbtiles.older").readText())
    }

    @Test
    fun aCardThatGoesAsAStartBeginsIsStillFetchedLater() {
        server()
        store().place(cardA)
        // The whole card, and not the server's folder on it alone.
        val card = generateSequence(cardA) { it.parentFile }.first { it.name == "cardA" }
        val out = File(card.parentFile, "out")
        assertTrue(card.renameTo(out))
        store().place(phone)
        // Listed as in the phone, and gone again before its turn came.
        store().place(phone, listOf(cardA))
        assertTrue(out.renameTo(card))
        store().place(phone, listOf(cardA))
        assertEquals("tiles", File(config, "charts/bay.mbtiles").readText())
        assertFalse(File(cardA, "charts").exists())
        assertFalse(File(cardA, "charts.moved").exists())
        assertFalse(Files.exists(File(config, "charts.moved").toPath(), LinkOption.NOFOLLOW_LINKS))
    }

    @Test
    fun aCardWipedMeanwhileIsNotFetchedFromForEver() {
        server()
        store().place(cardA)
        val out = File(cardA.parentFile, "out")
        cardA.renameTo(out)
        store().place(phone)
        val link = File(config, "charts.moved").toPath()
        assertTrue(Files.exists(link, LinkOption.NOFOLLOW_LINKS))
        // Back in the phone, with the server's folder deleted from it on a computer.
        store().place(phone, listOf(cardA))
        assertFalse(Files.exists(link, LinkOption.NOFOLLOW_LINKS))
    }

    @Test
    fun aFileWrittenJustBeforeTheMoveIsDeletedOnceItHasSettled() {
        write(File(cardA, "charts/bay.mbtiles"), "tiles")
        write(File(cardA, "serverstate/course.json"), "as the server stopped", at = -5)
        store().place(cardA)
        assertEquals(emptyList<Long>(), waits)
        store().place(cardB, listOf(cardA))
        // The rest of the half minute, once for all of them.
        assertEquals(1, waits.size)
        assertTrue("${waits[0]}", waits[0] in 20_000..25_000)
        assertEquals("as the server stopped", File(config, "serverstate/course.json").readText())
        assertEquals(emptyList<String>(), cardA.list()!!.filter { it != "plugin-config-data" })
        assertEquals(emptyList<String>(), notes)
    }

    @Test
    fun aTransferThatPausesDuringTheMoveIsNotCutShort() {
        val chart = File(cardA, "charts/bay.mbtiles")
        write(chart, "the first ha", at = -2)
        Files.createSymbolicLink(File(config, "charts").toPath(), chart.parentFile!!.toPath())
        // It goes on while the move waits, into the folder's new name.
        meanwhile = {
            File(cardA, "charts.moved/bay.mbtiles").let {
                it.appendText("lf, and the")
                it.setLastModified(clock)
            }
        }
        store().place(cardB, listOf(cardA))
        val old = File(cardA, "charts.moved/bay.mbtiles")
        assertEquals("the first half, and the", old.readText())
        assertTrue(notes.last(), notes.last().endsWith("bay.mbtiles may still be being written"))
        // Done, and dated as on the computer: older than the half that was copied.
        write(old, "the first half, and the rest", at = -90 * 24 * 3600L)
        starts++
        meanwhile = {}
        store().place(cardB, listOf(cardA))
        assertEquals("the first half, and the rest", File(config, "charts/bay.mbtiles").readText())
        assertEquals(listOf("bay.mbtiles"), File(config, "charts").list()!!.toList())
        assertFalse(old.exists())
    }

    @Test
    fun theServersOwnStorageNobodyElseWritesToIsNotWaitedFor() {
        write(File(config, "charts/bay.mbtiles"), "tiles", at = -1)
        store().place(cardA)
        assertEquals(emptyList<Long>(), waits)
        assertFalse(File(config, "charts.moved").exists())
        assertEquals("tiles", File(config, "charts/bay.mbtiles").readText())
    }

    @Test
    fun whatWasCopiedToACardRepairedBeforeTheServerRanIsMadeAgain() {
        movedButNotEmptied()
        // One copy is there, so the list of them is of this card; the other went before any start.
        File(cardB, "charts/coast.mbtiles").delete()
        store().place(cardB, listOf(cardA))
        assertEquals("coast", File(config, "charts/coast.mbtiles").readText())
        assertEquals("tiles", File(config, "charts/bay.mbtiles").readText())
        assertFalse(File(cardA, "charts.moved").exists())
    }

    @Test
    fun aMoveKilledWhileItsCopiesGotTheirNamesIsDoneAgain() {
        write(File(cardA, "charts/bay.mbtiles"), "tiles")
        write(File(cardA, "charts/history.db"), "the last rows", at = -5)
        write(File(cardB, "charts/bay.mbtiles"), "tiles")
        write(File(cardB, "charts/history.db"), "card B's rows", at = -7200)
        Files.createSymbolicLink(File(config, "charts").toPath(), File(cardA, "charts").toPath())
        Files.createSymbolicLink(File(config, "charts.partial").toPath(), File(cardB, "charts").toPath())
        store().place(cardB, listOf(cardA))
        // The server's newest is there for this start, not only for the next.
        assertEquals("the last rows", File(config, "charts/history.db").readText())
        assertEquals("card B's rows", File(config, "charts/history.db.older").readText())
        assertFalse(File(cardA, "charts.moved").exists())
    }

    /** A file that is there and cannot be read, for root either: a page of this process's memory it has not got. */
    private fun unreadable(at: File) {
        val memory = File("/proc/self/mem")
        assumeTrue(memory.isFile)
        at.parentFile!!.mkdirs()
        Files.createSymbolicLink(at.toPath(), memory.toPath())
    }

    @Test
    fun aFileThatCannotBeReadStopsAMoveOnceAndIsThenLeftWhereItIs() {
        write(File(cardA, "charts/bay.mbtiles"), "tiles")
        unreadable(File(cardA, "charts/worn.mbtiles"))
        write(File(cardA, "charts/zebra.mbtiles"), "stripes")
        Files.createSymbolicLink(File(config, "charts").toPath(), File(cardA, "charts").toPath())
        try {
            store().place(cardB, listOf(cardA))
            fail("moved what cannot be read")
        } catch (e: FolderMove.Unreadable) {
            assertTrue(e.message!!, e.message!!.contains("charts/worn.mbtiles cannot be read: "))
        }
        assertEquals(File(cardA, "charts"), linkOf(File(config, "charts")))
        assertEquals(3, File(cardA, "charts").list()!!.size)
        assertFalse(File(cardB, "charts").exists())
        store().place(cardB, listOf(cardA), lenient = true)
        assertEquals(setOf("bay.mbtiles", "zebra.mbtiles"), File(config, "charts").list()!!.toSet())
        assertEquals(listOf("worn.mbtiles"), File(cardA, "charts.moved").list()!!.filter { !it.startsWith(".") })
        assertTrue(notes.last(), notes.last().startsWith("charts: 1 files stay in"))
        // Nor does it hold up what is found beside it at a later start.
        write(File(cardA, "charts.moved/zoo.mbtiles"), "animals")
        starts++
        store().place(cardB, listOf(cardA))
        assertEquals("animals", File(config, "charts/zoo.mbtiles").readText())
    }

    @Test
    fun aNameTooLongForAnotherIsCutShort() {
        val name = "n".repeat(243) + ".mbtiles"
        write(File(config, "charts/$name"), "the phone's")
        write(File(cardA, "charts/$name"), "the card's", at = -7200)
        store().place(cardA)
        assertEquals("the phone's", File(config, "charts/$name").readText())
        val other = File(config, "charts").list()!!.single { it != name }
        assertTrue(other, other.endsWith(".older"))
        assertEquals("the card's", File(config, "charts/$other").readText())
    }

    @Test
    fun aLongNameIsNotCutInTheMiddleOfAnEmoji() {
        val name = "\uD83D\uDE42".repeat(60) + ".mbtiles"
        // Only where the host's file names are UTF-8, as the phone's are.
        assumeTrue(runCatching { File(name).toPath() }.isSuccess)
        write(File(config, "charts/$name"), "the phone's")
        write(File(cardA, "charts/$name"), "the card's", at = -7200)
        store().place(cardA)
        assertEquals("the phone's", File(config, "charts/$name").readText())
        val other = File(config, "charts").list()!!.single { it != name }
        assertEquals("\uD83D\uDE42".repeat(58) + ".older", other)
    }

    @Test
    fun aFileCalledAsAHalfMadeCopyIsLeftAlone() {
        val files = listOf(File(cardA, "notes.partial"), File(cardA, "plugin-config-data/notes.partial"), File(config, "notes.partial"), File(config, "plugin-config-data/notes.partial"))
        for (f in files) write(f, f.path)
        write(File(cardA, "charts.partial/half.mbtiles"), "ti")
        store().place(cardA)
        store().place(phone, listOf(cardA))
        for (f in files) assertEquals(f.path, f.readText())
        assertFalse(File(cardA, "charts.partial").exists())
    }

    @Test
    fun aDatabaseLeftOnTheSameCardIsNotPartedFromItsJournal() {
        val rel = "plugin-config-data/logger"
        write(File(cardA, "$rel/other"), "x")
        Files.createDirectories(File(config, "plugin-config-data").toPath())
        Files.createSymbolicLink(File(config, rel).toPath(), File(cardA, rel).toPath())
        for (n in listOf("history.db", "history.db-wal")) write(File(cardA, "$rel.moved/$n"), n)
        // Killed as its copy got its name, the journal first: the database is still whole where it was.
        write(File(cardA, "$rel/history.db-wal"), "history.db-wal")
        // It takes room for the copy, unlike a file by itself.
        store(free = 0).place(cardA)
        assertTrue(File(cardA, "$rel.moved/history.db").exists())
        store().place(cardA)
        assertEquals("history.db", File(config, "$rel/history.db").readText())
        assertEquals("history.db-wal", File(config, "$rel/history.db-wal").readText())
        assertFalse(File(cardA, "$rel.moved").exists())
    }

    @Test
    fun goingBackToACardNotEmptiedYetNeedsNoRoomForWhatIsStillThere() {
        movedButNotEmptied()
        write(File(cardB, "charts/new.mbtiles"), "new", at = -60)
        val mb = 1024L * 1024
        // Room for the new one alone.
        store(free = 64 * mb + 3).place(cardA, listOf(cardB))
        assertEquals(File(cardA, "charts"), linkOf(File(config, "charts")))
        assertEquals(setOf("bay.mbtiles", "coast.mbtiles", "new.mbtiles"), File(config, "charts").list()!!.toSet())
        assertFalse(File(cardA, "charts.moved").exists())
        assertFalse(File(cardB, "charts").exists())
    }

    @Test
    fun anEmptyFileKeepsNoNameFromAWholeOne() {
        // What a power cut left on a card under an earlier version: the name, the time, and nothing in it.
        write(File(cardA, "charts/bay.mbtiles"), "", at = -60)
        write(File(config, "charts/bay.mbtiles"), "tiles")
        write(File(cardA, "charts/coast.mbtiles"), "coast")
        write(File(config, "charts/coast.mbtiles"), "", at = -60)
        store().place(cardA)
        assertEquals("tiles", File(config, "charts/bay.mbtiles").readText())
        assertEquals("coast", File(config, "charts/coast.mbtiles").readText())
    }

    @Test
    fun aCopyThereAlreadyIsKnownForOneAfterOthersWereCopied() {
        // The longer file is read first, and must leave nothing behind for the comparison.
        write(File(config, "applicationData/long.json"), "x".repeat(1000))
        for (root in listOf(config, cardA)) {
            write(File(root, "charts/bay.mbtiles"), "tiles")
            write(File(root, "charts/coast.mbtiles"), "coast")
        }
        store().place(cardA)
        assertEquals(setOf("bay.mbtiles", "coast.mbtiles"), File(config, "charts").list()!!.toSet())
        assertEquals(emptyList<String>(), notes)
    }
}
