package fi.pocketsk.server

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption

class FileTreeTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun aLinkInTheTreeGoesAsALinkAndWhatItPointsAtStays() {
        // The installer's copy of .signalk: cp -a keeps the data folders' links as links.
        val live = tmp.newFolder("live")
        File(live, "charts").mkdirs()
        File(live, "charts/chart.mbtiles").writeText("chart")
        val copy = tmp.newFolder("verify")
        File(copy, "settings.json").writeText("{}")
        File(copy, "node_modules/@pocketsk").mkdirs()
        Files.createSymbolicLink(File(copy, "charts").toPath(), File(live, "charts").toPath())
        Files.createSymbolicLink(File(copy, "node_modules/@pocketsk/android-bridge").toPath(), live.toPath())

        FileTree.delete(copy)

        assertFalse(Files.exists(copy.toPath(), LinkOption.NOFOLLOW_LINKS))
        assertEquals("chart", File(live, "charts/chart.mbtiles").readText())
    }

    @Test
    fun aLinkGivenAsTheRootGoesAloneAndAMissingRootIsNoError() {
        val target = tmp.newFolder("target")
        File(target, "kept").writeText("x")
        val link = File(tmp.root, "link")
        Files.createSymbolicLink(link.toPath(), target.toPath())

        FileTree.delete(link)
        FileTree.delete(File(tmp.root, "absent"))

        assertFalse(Files.exists(link.toPath(), LinkOption.NOFOLLOW_LINKS))
        assertTrue(File(target, "kept").isFile)
    }

    @Test
    fun deleteQuietlySaysWhetherNothingIsLeft() {
        val dir = tmp.newFolder("cache")
        File(dir, "a/b").mkdirs()
        File(dir, "a/b/c").writeText("x")
        assertTrue(FileTree.deleteQuietly(dir))
        assertFalse(dir.exists())
    }
}
