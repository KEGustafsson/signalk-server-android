package fi.pocketsk.server

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions

/** The copies of `.signalk`'s files in the folder a computer sees over USB, and the computer's changes coming back. */
class ConfigMirrorTest {
    @get:Rule val tmp = TemporaryFolder()

    private lateinit var config: File
    private lateinit var shown: File
    private lateinit var list: File
    private val notes = mutableListOf<String>()

    @Before
    fun setUp() {
        config = tmp.newFolder("home", ".signalk")
        shown = File(tmp.newFolder("Android", "data", "fi.pocketsk", "files"), DataStore.CARD_DIR)
        list = ConfigMirror.listFor(config.parentFile, shown)
    }

    private fun mirror() = ConfigMirror(config, shown, list, "what this folder is\n") { notes += it }

    private fun write(f: File, text: String) {
        f.parentFile.mkdirs()
        f.writeText(text)
    }

    @Test
    fun theFilesInSignalkAndThePluginsSettingsAreCopiedOutButNotTheFolders() {
        write(File(config, "settings.json"), "{\"port\":3000}")
        write(File(config, "security.json"), "{\"users\":[]}")
        write(File(config, "settings.json.tmp"), "half a save")
        write(File(config, "plugin-config-data/anchoralarm.json"), "{\"enabled\":true}")
        write(File(config, "node_modules/kip/package.json"), "{}")
        write(File(config, "serverstate/course/settings.json"), "{}")
        val result = mirror().sync(running = true)
        assertEquals(ConfigMirror.Result(emptyList(), emptyList()), result)
        assertEquals("{\"port\":3000}", File(shown, "settings.json").readText())
        assertEquals("{\"users\":[]}", File(shown, "security.json").readText())
        assertEquals("{\"enabled\":true}", File(shown, "plugin-config-data/anchoralarm.json").readText())
        assertFalse(File(shown, "settings.json.tmp").exists())
        assertFalse(File(shown, "node_modules").exists())
        assertFalse(File(shown, "serverstate").exists())
        assertEquals("what this folder is\n", File(shown, ConfigMirror.README).readText())
    }

    @Test
    fun theServersOwnChangesFollowWhileItRuns() {
        write(File(config, "settings.json"), "one")
        mirror().sync(running = true)
        write(File(config, "settings.json"), "two")
        mirror().sync(running = true)
        assertEquals("two", File(shown, "settings.json").readText())
        File(config, "settings.json").delete()
        mirror().sync(running = true)
        assertFalse(File(shown, "settings.json").exists())
    }

    @Test
    fun anEditOnTheComputerWaitsWhileTheServerRunsAndGoesInAtTheNextStart() {
        write(File(config, "settings.json"), "the server's")
        mirror().sync(running = true)
        write(File(shown, "settings.json"), "the owner's")
        // The server saves meanwhile: the owner's copy is not overwritten.
        write(File(config, "settings.json"), "the server's, later")
        assertEquals(ConfigMirror.Result(emptyList(), listOf("settings.json")), mirror().sync(running = true))
        assertEquals("the owner's", File(shown, "settings.json").readText())
        assertEquals(ConfigMirror.Result(listOf("settings.json"), emptyList()), mirror().sync(running = false))
        assertEquals("the owner's", File(config, "settings.json").readText())
        // Taken in, it is the phone's file again, and the server's next save follows out.
        write(File(config, "settings.json"), "saved again")
        mirror().sync(running = true)
        assertEquals("saved again", File(shown, "settings.json").readText())
    }

    @Test
    fun aFileAddedOnTheComputerWhileTheServerRunsGoesInAtTheNextStart() {
        mirror().sync(running = true)
        write(File(shown, "baseDeltas.json"), "the owner's")
        // No manifest line for it yet: one with the owner's digest would read as already taken in,
        // and the next start would delete the copy as a file the server had dropped.
        repeat(2) { assertEquals(listOf("baseDeltas.json"), mirror().sync(running = true).waiting) }
        assertEquals(listOf("baseDeltas.json"), mirror().sync(running = false).taken)
        assertEquals("the owner's", File(config, "baseDeltas.json").readText())
    }

    @Test
    fun aFileAddedAndRemovedOnTheComputerWhileTheServerMadeItsOwnLeavesTheServers() {
        mirror().sync(running = true)
        write(File(shown, "baseDeltas.json"), "the owner's")
        mirror().sync(running = true)
        write(File(config, "baseDeltas.json"), "the server's")
        File(shown, "baseDeltas.json").delete()
        // The owner's addition never went in, so its removal deletes nothing of the server's.
        assertEquals(ConfigMirror.Result(emptyList(), emptyList()), mirror().sync(running = false))
        assertEquals("the server's", File(config, "baseDeltas.json").readText())
        assertEquals("the server's", File(shown, "baseDeltas.json").readText())
    }

    @Test
    fun aFileAddedOnTheComputerGoesInReadableByTheAppAlone() {
        mirror().sync(running = false)
        write(File(shown, "ssl-key.pem"), "KEY")
        write(File(shown, "plugin-config-data/signalk-to-nmea0183.json"), "{}")
        write(File(shown, ".DS_Store"), "Finder")
        write(File(shown, "._ssl-key.pem"), "Finder")
        val result = mirror().sync(running = false)
        assertEquals(listOf("plugin-config-data/signalk-to-nmea0183.json", "ssl-key.pem"), result.taken)
        val key = File(config, "ssl-key.pem")
        assertEquals("KEY", key.readText())
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(key.toPath())))
        assertFalse(File(config, ".DS_Store").exists())
        assertFalse(File(config, "._ssl-key.pem").exists())
        assertFalse(File(config, ConfigMirror.README).exists())
    }

    @Test
    fun deletingACopyOnTheComputerDeletesTheFileAtTheNextStart() {
        write(File(config, "security.json"), "{\"users\":[{\"username\":\"admin\"}]}")
        mirror().sync(running = true)
        File(shown, "security.json").delete()
        assertEquals(listOf("security.json"), mirror().sync(running = true).waiting)
        assertTrue(File(config, "security.json").exists())
        assertEquals(listOf("security.json"), mirror().sync(running = false).taken)
        assertFalse(File(config, "security.json").exists())
        assertEquals(ConfigMirror.Result(emptyList(), emptyList()), mirror().sync(running = false))
    }

    @Test
    fun aRestoredFileIsThePhonesWhateverTheComputerDidToItsCopy() {
        write(File(config, "security.json"), "{\"users\":[\"old\"]}")
        write(File(config, "settings.json"), "{\"port\":3000}")
        mirror().sync(running = false)
        File(shown, "security.json").delete()
        File(shown, "settings.json").writeText("{\"port\":80}")
        // A backup restored over both: its files must not be undone at the next start.
        File(config, "security.json").writeText("{\"users\":[\"restored\"]}")
        File(config, "settings.json").writeText("{\"port\":3001}")
        val r = mirror().sync(running = false, ours = setOf("security.json", "settings.json"))
        assertEquals(emptyList<String>(), r.taken)
        assertEquals("{\"users\":[\"restored\"]}", File(config, "security.json").readText())
        assertEquals("{\"users\":[\"restored\"]}", File(shown, "security.json").readText())
        assertEquals("{\"port\":3001}", File(shown, "settings.json").readText())
        assertEquals(ConfigMirror.Result(emptyList(), emptyList()), mirror().sync(running = false))
    }

    @Test
    fun aFolderEmptiedOnTheComputerDeletesNothingAndIsFilledAgain() {
        write(File(config, "settings.json"), "kept")
        write(File(config, "security.json"), "kept too")
        mirror().sync(running = true)
        shown.deleteRecursively()
        assertEquals(ConfigMirror.Result(emptyList(), emptyList()), mirror().sync(running = false))
        assertEquals("kept", File(config, "settings.json").readText())
        assertEquals("kept", File(shown, "settings.json").readText())
        assertEquals("kept too", File(shown, "security.json").readText())
    }

    @Test
    fun aFolderOrLinkOfTheSameNameIsLeftAlone() {
        write(File(config, "charts"), "a file on the phone")
        Files.createDirectories(File(shown, "charts").toPath())
        write(File(shown, "logs"), "a file on the computer")
        Files.createDirectories(File(config, "real-logs").toPath())
        Files.createSymbolicLink(File(config, "logs").toPath(), File(config, "real-logs").toPath())
        assertEquals(ConfigMirror.Result(emptyList(), emptyList()), mirror().sync(running = false))
        assertEquals("a file on the phone", File(config, "charts").readText())
        assertTrue(File(shown, "charts").isDirectory)
        assertTrue(Files.isSymbolicLink(File(config, "logs").toPath()))
        assertEquals("a file on the computer", File(shown, "logs").readText())
    }

    @Test
    fun halfACopyLeftByAKilledProcessIsSweptAway() {
        write(File(config, "settings.json"), "whole")
        write(File(shown, "settings.json.pocketsk-part"), "half")
        write(File(config, "security.json.pocketsk-part"), "half")
        mirror().sync(running = false)
        assertFalse(File(shown, "settings.json.pocketsk-part").exists())
        assertFalse(File(config, "security.json.pocketsk-part").exists())
        assertFalse(File(config, "settings.json.pocketsk-part").exists())
        assertEquals("whole", File(shown, "settings.json").readText())
    }

    @Test
    fun aManifestLineThatLeavesSignalkIsIgnored() {
        val outside = File(tmp.root, "home/files-secret.txt").apply { writeText("kept") }
        val sum = "0".repeat(64)
        write(File(shown, ConfigMirror.MANIFEST), "$sum\t../files-secret.txt\n$sum\t../../home/files-secret.txt\n$sum\tplugin-config-data/../../x\n")
        write(File(shown, "../files-secret.txt"), "the computer's")
        assertEquals(ConfigMirror.Result(emptyList(), emptyList()), mirror().sync(running = false))
        assertEquals("kept", outside.readText())
        assertFalse(list.readText().contains(".."))
    }

    /** The record as an earlier version of the app left it beside the copies. */
    private fun recordInTheFolder() {
        write(File(shown, ConfigMirror.MANIFEST), list.readText())
        list.delete()
    }

    @Test
    fun theRecordOfAnEarlierVersionIsReadOnceAndLeavesTheFolder() {
        write(File(config, "settings.json"), "settings")
        write(File(config, "security.json"), "users")
        mirror().sync(running = true)
        recordInTheFolder()
        // The owner forgot the password: the record says that this one was there.
        File(shown, "security.json").delete()
        assertEquals(listOf("security.json"), mirror().sync(running = false).taken)
        assertFalse(File(config, "security.json").exists())
        assertFalse(File(shown, ConfigMirror.MANIFEST).exists())
        assertTrue(list.readText().contains("settings.json"))
    }

    @Test
    fun aFolderKeptOnAComputerAndCopiedBackIsTakenIn() {
        write(File(config, "settings.json"), "the good settings")
        write(File(config, "security.json"), "the users")
        write(File(config, "plugin-config-data/anchoralarm.json"), "alarm")
        mirror().sync(running = true)
        // The whole folder on the computer, the record of an earlier version among it.
        val kept = tmp.newFolder("computer")
        shown.copyRecursively(kept, overwrite = true)
        File(kept, ConfigMirror.MANIFEST).writeText(list.readText())
        // A new phone, or one whose settings went wrong since.
        write(File(config, "settings.json"), "spoilt")
        File(config, "security.json").delete()
        File(config, "plugin-config-data/anchoralarm.json").delete()
        mirror().sync(running = true)
        kept.copyRecursively(shown, overwrite = true)
        assertEquals(
            listOf("plugin-config-data/anchoralarm.json", "security.json", "settings.json"),
            mirror().sync(running = false).taken,
        )
        assertEquals("the good settings", File(config, "settings.json").readText())
        assertEquals("the users", File(config, "security.json").readText())
        assertEquals("alarm", File(config, "plugin-config-data/anchoralarm.json").readText())
        assertFalse(File(shown, ConfigMirror.MANIFEST).exists())
        // From here on it is as if it had always been so.
        assertEquals(ConfigMirror.Result(emptyList(), emptyList()), mirror().sync(running = false))
        assertEquals("the users", File(shown, "security.json").readText())
    }

    @Test
    fun aPlaceTheDataHasLeftKeepsNoPasswords() {
        write(File(config, "settings.json"), "settings")
        write(File(config, "security.json"), "users")
        write(File(config, "plugin-config-data/mqtt.json"), "password")
        mirror().sync(running = true)
        write(File(shown, "settings.json"), "changed on the computer")
        write(File(shown, "charts/bay.mbtiles"), "tiles")
        mirror().leave()
        assertFalse(File(shown, "security.json").exists())
        assertFalse(File(shown, "plugin-config-data/mqtt.json").exists())
        assertFalse(File(shown, ConfigMirror.README).exists())
        assertEquals("the owner's edit stays", "changed on the computer", File(shown, "settings.json").readText())
        assertEquals("tiles", File(shown, "charts/bay.mbtiles").readText())
        // The phone's own files are untouched, then and when the place is chosen again.
        File(shown, "settings.json").delete()
        assertEquals(ConfigMirror.Result(emptyList(), emptyList()), mirror().sync(running = false))
        assertEquals("users", File(config, "security.json").readText())
        assertEquals("users", File(shown, "security.json").readText())
        assertEquals("settings", File(config, "settings.json").readText())
    }

    /** [shown] with its copies, and their record as a [ConfigMirror.leave] cut short has it. */
    private fun leavingHalfDone() {
        write(File(config, "security.json"), "users")
        write(File(config, "plugin-config-data/mqtt.json"), "password")
        mirror().sync(running = true)
        assertTrue(list.renameTo(File(list.path + ".leaving")))
        File(shown, "plugin-config-data/mqtt.json").delete()
    }

    @Test
    fun whatALeavingLeftIsDeletedTheNextTime() {
        leavingHalfDone()
        mirror().leave()
        assertFalse(File(shown, "security.json").exists())
        assertFalse(File(shown, ConfigMirror.README).exists())
        assertEquals("no record is left", emptyList<File>(), list.parentFile.listFiles().orEmpty().toList())
        assertEquals("users", File(config, "security.json").readText())
    }

    @Test
    fun aPlaceChosenAgainGivesNoOldPasswordsBack() {
        leavingHalfDone()
        write(File(config, "security.json"), "new users")
        assertEquals(ConfigMirror.Result(emptyList(), emptyList()), mirror().sync(running = false))
        assertEquals("new users", File(config, "security.json").readText())
        assertEquals("new users", File(shown, "security.json").readText())
        assertEquals("password", File(config, "plugin-config-data/mqtt.json").readText())
    }

    @Test
    fun aCardPulledOutMeanwhileIsLeftOnceItIsBack() {
        write(File(config, "security.json"), "users")
        mirror().sync(running = true)
        val card = shown.parentFile
        val out = File(card.path + "-out")
        assertTrue(card.renameTo(out))
        assertThrows(IOException::class.java) { mirror().leave() }
        assertTrue(out.renameTo(card))
        mirror().leave()
        assertFalse(File(shown, "security.json").exists())
        assertEquals("users", File(config, "security.json").readText())
        assertFalse(list.exists())
    }

    @Test
    fun aFolderThrownAwayHasNothingLeftToLeave() {
        write(File(config, "security.json"), "users")
        mirror().sync(running = true)
        shown.deleteRecursively()
        mirror().leave()
        assertEquals("and no record", emptyList<File>(), list.parentFile.listFiles().orEmpty().toList())
    }

    @Test
    fun onThePhoneItselfTheRecordOfAnEarlierVersionCounts() {
        write(File(shown, "security.json"), "users")
        write(File(shown, "settings.json"), "changed on the computer")
        val sum = "users".byteInputStream().sha256()
        write(File(shown, ConfigMirror.MANIFEST), "$sum\tsecurity.json\n$sum\tsettings.json\n")
        mirror().leave(mine = true)
        assertFalse(File(shown, "security.json").exists())
        assertFalse(File(shown, ConfigMirror.MANIFEST).exists())
        assertEquals("changed on the computer", File(shown, "settings.json").readText())
    }

    /** [shown] left with one copy of its two edited on a computer, and a file of the owner's own. */
    private fun leftWithAnEdit() {
        write(File(config, "security.json"), "users")
        write(File(config, "plugin-config-data/mqtt.json"), "password")
        mirror().sync(running = true)
        write(File(shown, "security.json"), "edited on a computer")
        write(File(shown, "notes.txt"), "the owner's own")
        mirror().leave()
        mirror().leave()
        assertEquals("edited on a computer", File(shown, "security.json").readText())
        assertFalse(File(shown, "plugin-config-data/mqtt.json").exists())
    }

    @Test
    fun aResetTakesTheEditedCopiesAsWellAndNothingElse() {
        leftWithAnEdit()
        ConfigMirror.forget(config.parentFile, now = null, phone = null)
        // Cut short here, the next start does the rest.
        mirror().leave()
        assertFalse(File(shown, "security.json").exists())
        assertEquals("the owner's own", File(shown, "notes.txt").readText())
        assertEquals("no record is left", emptyList<File>(), list.parentFile.listFiles().orEmpty().toList())
    }

    @Test
    fun whatIsPutThereAfterAResetIsTheOwnersAgain() {
        leftWithAnEdit()
        ConfigMirror.forget(config.parentFile, now = null, phone = null)
        mirror().leave()
        // Even the very file the phone copied last.
        write(File(shown, "security.json"), "users")
        write(File(config, "security.json"), "new users")
        mirror().leave()
        assertEquals("users", File(shown, "security.json").readText())
        assertEquals("users", File(config, "security.json").run { mirror().sync(running = false); readText() })
    }

    @Test
    fun aResetTakesTheEditsInAPlaceNotLeftYetToo() {
        write(File(config, "security.json"), "users")
        mirror().sync(running = true)
        write(File(shown, "security.json"), "edited on a computer")
        // The place in use is the reset's own to empty.
        val before = list.readText()
        ConfigMirror.forget(config.parentFile, now = shown, phone = null)
        assertEquals(before, list.readText())
        ConfigMirror.forget(config.parentFile, now = File(tmp.root, "the phone"), phone = null)
        mirror().leave()
        assertFalse(File(shown, "security.json").exists())
    }

    @Test
    fun aResetKnowsTheRecordOfAnEarlierVersionToo() {
        write(File(shown, "security.json"), "edited on a computer")
        write(File(shown, ConfigMirror.MANIFEST), "${"users".byteInputStream().sha256()}\tsecurity.json\n")
        // Not while the data is there: that is the reset's own to empty.
        ConfigMirror.forget(config.parentFile, now = shown, phone = shown)
        assertTrue(File(shown, ConfigMirror.MANIFEST).isFile)
        ConfigMirror.forget(config.parentFile, now = null, phone = shown)
        mirror().leave(mine = true)
        assertEquals("nothing is left there", emptyList<String>(), shown.walk().filter { it.isFile }.map { it.name }.toList())
    }

    @Test
    fun onlyWhatCouldNotBeDeletedStaysOnRecord() {
        write(File(config, "security.json"), "users")
        write(File(config, "plugin-config-data/mqtt.json"), "password")
        mirror().sync(running = true)
        ConfigMirror.forget(config.parentFile, now = null, phone = null)
        val plugins = File(shown, "plugin-config-data")
        assumeTrue("not as root, who may do anything", plugins.setWritable(false) && !Files.isWritable(plugins.toPath()))
        assertThrows(IOException::class.java) { mirror().leave() }
        assertTrue(plugins.setWritable(true))
        // The owner's own, put there since, stays; what the reset could not delete goes now.
        write(File(shown, "security.json"), "saved users")
        mirror().leave()
        assertEquals("saved users", File(shown, "security.json").readText())
        assertFalse(File(plugins, "mqtt.json").exists())
    }

    @Test
    fun aCardThatWasOutDuringAResetGivesNoneBack() {
        leftWithAnEdit()
        val card = shown.parentFile
        val out = File(card.path + "-out")
        assertTrue(card.renameTo(out))
        ConfigMirror.forget(config.parentFile, now = null, phone = null)
        write(File(config, "security.json"), "new users")
        assertTrue(out.renameTo(card))
        // Chosen again: the owner's own file is taken in, the old users are not.
        assertEquals(listOf("notes.txt"), mirror().sync(running = false).taken)
        assertEquals("new users", File(config, "security.json").readText())
        assertEquals("new users", File(shown, "security.json").readText())
    }

    @Test
    fun anEditThatStayedIsTakenInOnceThePlaceIsChosenAgain() {
        leftWithAnEdit()
        assertEquals(listOf("notes.txt", "security.json"), mirror().sync(running = false).taken)
        assertEquals("edited on a computer", File(config, "security.json").readText())
        assertEquals("one record, of a place in use", listOf(list), list.parentFile.listFiles().orEmpty().toList())
        // A copy like any other from now on: deleted on the computer, it goes from the phone.
        File(shown, "security.json").delete()
        assertEquals(listOf("security.json"), mirror().sync(running = false).taken)
        assertFalse(File(config, "security.json").exists())
    }

    @Test
    fun anEditThatThePhoneHasTooDoesNotStay() {
        write(File(config, "security.json"), "users")
        mirror().sync(running = true)
        write(File(shown, "security.json"), "edited on a computer")
        // Taken in, and the app killed before the record said so.
        write(File(config, "security.json"), "edited on a computer")
        mirror().leave()
        assertFalse(File(shown, "security.json").exists())
        assertEquals("edited on a computer", File(config, "security.json").readText())
    }

    @Test
    fun aCopyHalfWrittenWhenTheAppWasKilledGoesToo() {
        // The very first one, with no copy made yet.
        write(File(config, "security.json"), "users")
        write(File(shown, "security.json/in the way"), "")
        write(File(config, "settings.json"), "settings")
        val inTheWay = File(shown, "settings.json.pocketsk-part")
        write(File(inTheWay, "x"), "")
        assertThrows(IOException::class.java) { mirror().sync(running = true) }
        inTheWay.deleteRecursively()
        write(inTheWay, "sett")
        write(File(shown, "plugin-config-data/mqtt.json.pocketsk-part"), "pass")
        mirror().leave()
        assertEquals(listOf("in the way"), shown.walk().filter { it.isFile }.map { it.name }.toList())
        assertEquals("no record is left", emptyList<File>(), list.parentFile.listFiles().orEmpty().toList())
    }

    /** A first sync to [shown] that ends after the copy of `security.json`, as when the app is killed. */
    private fun syncCutShort() {
        write(File(config, "security.json"), "users")
        write(File(config, "settings.json"), "settings")
        val inTheWay = File(shown, "settings.json.pocketsk-part")
        write(File(inTheWay, "x"), "")
        assertThrows(IOException::class.java) { mirror().sync(running = true) }
        assertEquals("users", File(shown, "security.json").readText())
        inTheWay.deleteRecursively()
    }

    @Test
    fun aCopyOfASyncCutShortIsNotTheComputers() {
        syncCutShort()
        write(File(config, "security.json"), "new users")
        assertEquals(ConfigMirror.Result(emptyList(), emptyList()), mirror().sync(running = false))
        assertEquals("new users", File(config, "security.json").readText())
        assertEquals("new users", File(shown, "security.json").readText())
        assertEquals("settings", File(shown, "settings.json").readText())
    }

    @Test
    fun aCopyOfASyncCutShortGoesWhenTheDataDoes() {
        syncCutShort()
        mirror().leave()
        assertFalse(File(shown, "security.json").exists())
        assertEquals("no record is left", emptyList<File>(), list.parentFile.listFiles().orEmpty().toList())
    }

    @Test
    fun aCopyThatWasNeverMadeIsNoFileDeletedOnTheComputer() {
        write(File(config, "security.json"), "users")
        write(File(config, "settings.json"), "settings")
        mirror().sync(running = true)
        // The app was killed when the copy of a new file was on record and not there yet.
        write(File(config, "ssl-key.pem"), "key")
        list.appendText("-\tssl-key.pem\n${"key".byteInputStream().sha256()}\tssl-key.pem\n")
        assertEquals(ConfigMirror.Result(emptyList(), emptyList()), mirror().sync(running = false))
        assertEquals("key", File(config, "ssl-key.pem").readText())
        assertEquals("key", File(shown, "ssl-key.pem").readText())
        // From then on it is a copy like any other.
        File(shown, "ssl-key.pem").delete()
        assertEquals(listOf("ssl-key.pem"), mirror().sync(running = false).taken)
        // So is one that was made after all, and changed on the computer before the record said so.
        write(File(config, "ssl-key.pem"), "key")
        write(File(shown, "ssl-key.pem"), "changed on the computer")
        list.appendText("-\tssl-key.pem\n${"key".byteInputStream().sha256()}\tssl-key.pem\n")
        assertEquals(listOf("ssl-key.pem"), mirror().sync(running = true).waiting)
        File(shown, "ssl-key.pem").delete()
        assertEquals(listOf("ssl-key.pem"), mirror().sync(running = false).taken)
        assertFalse(File(config, "ssl-key.pem").exists())
    }

    @Test
    fun aPlaceThisPhoneKnowsNothingOfIsLeftAlone() {
        // A card of another phone, with that phone's copies and record.
        write(File(shown, "security.json"), "their users")
        write(File(shown, ConfigMirror.MANIFEST), "${"0".repeat(64)}\tsecurity.json\n")
        mirror().leave()
        assertEquals("their users", File(shown, "security.json").readText())
        assertTrue(File(shown, ConfigMirror.MANIFEST).exists())
    }

    @Test
    fun eachPlaceHasARecordOfItsOwn() {
        val home = config.parentFile
        val phone = ConfigMirror.listFor(home, File("/storage/emulated/0/Android/data/fi.pocketsk/files/signalk"))
        val card = ConfigMirror.listFor(home, File("/storage/1234-5678/Android/data/fi.pocketsk/files/signalk"))
        assertTrue(phone.path != card.path)
        assertEquals(phone.parentFile, card.parentFile)
        assertEquals(home, phone.parentFile.parentFile)
    }

    @Test
    fun aFileThatGrewPastTheLimitIsLeftAloneAndNotedOnce() {
        write(File(config, "settings.json"), "small")
        mirror().sync(running = true)
        File(config, "settings.json").writeBytes(ByteArray(16 * 1024 * 1024 + 1))
        mirror().sync(running = true)
        mirror().sync(running = false)
        assertEquals("small", File(shown, "settings.json").readText())
        assertEquals(16L * 1024 * 1024 + 1, File(config, "settings.json").length())
        assertTrue(list.readText().contains("settings.json"))
    }
}
