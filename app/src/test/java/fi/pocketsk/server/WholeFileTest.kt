package fi.pocketsk.server

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.nio.file.Files

class WholeFileTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test
    fun writesOverTheOldFileAndMakesTheFolder() {
        val file = File(tmp.root, "a/b/settings.json")
        WholeFile.write(file, "one")
        WholeFile.write(file, "two")
        assertEquals("two", file.readText())
        assertEquals("nothing left beside it", listOf("settings.json"), file.parentFile!!.list()!!.toList())
    }

    @Test
    fun aFolderThatIsALinkIsWrittenThrough() {
        val real = tmp.newFolder("card")
        val link = File(tmp.root, "linked")
        Files.createSymbolicLink(link.toPath(), real.toPath())
        WholeFile.write(File(link, "settings.json"), "one")
        assertEquals("one", File(real, "settings.json").readText())
        assertTrue(Files.isSymbolicLink(link.toPath()))
    }

    @Test
    fun aWriteThatFailsLeavesWhatWasThere() {
        // A folder with something in it cannot be renamed over.
        val taken = tmp.newFolder("taken")
        File(taken, "kept").writeText("kept")
        assertThrows(IOException::class.java) { WholeFile.write(taken, "text") }
        assertEquals("kept", File(taken, "kept").readText())
        assertEquals(listOf("taken"), tmp.root.list()!!.toList())
    }

    @Test
    fun aChecksumIsWrittenAsOthersWriteIt() {
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", "abc".byteInputStream().sha256())
        assertEquals("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855", "".byteInputStream().sha256())
    }
}
