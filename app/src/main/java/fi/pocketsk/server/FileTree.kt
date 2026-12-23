package fi.pocketsk.server

import java.io.File
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.TimeUnit

/**
 * Deleting a tree that may hold links, without ever following one. Kotlin's
 * `File.deleteRecursively` follows a link to a folder and empties what it points at: run on the
 * installer's copy of `.signalk`, made with `cp -a`, it emptied the bridge plugin and, when the
 * copy stopped before its data folders were unlinked, the boat's charts on the phone's shared
 * storage or the card. Every tree the app deletes goes through here instead.
 */
internal object FileTree {
    private const val SYNC_MINUTES = 20L

    /** [root] and what is under it, links removed as links and never followed; quiet when absent. */
    @Throws(IOException::class)
    fun delete(root: Path) {
        if (!Files.exists(root, LinkOption.NOFOLLOW_LINKS)) return
        if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) {
            Files.delete(root)
            return
        }
        // walkFileTree follows no link unless asked to: a link to a folder is visited as a file.
        Files.walkFileTree(
            root,
            object : SimpleFileVisitor<Path>() {
                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    Files.delete(file)
                    return FileVisitResult.CONTINUE
                }

                override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult {
                    if (exc != null) throw exc
                    Files.delete(dir)
                    return FileVisitResult.CONTINUE
                }
            },
        )
    }

    /** [delete] for a [File]. */
    @Throws(IOException::class)
    fun delete(root: File) = delete(root.toPath())

    /**
     * [delete] where a failure is no reason to stop: a cache or a staging folder the next run
     * clears again. Says whether nothing is left.
     */
    fun deleteQuietly(root: File): Boolean = try {
        delete(root)
        true
    } catch (_: IOException) {
        !Files.exists(root.toPath(), LinkOption.NOFOLLOW_LINKS)
    }

    /**
     * Has the files of [root], a folder or one file, and their names on the disk or card itself
     * when it returns: the phone keeps what is written in memory for up to half a minute, and a
     * card pulled out or a battery gone flat meanwhile takes it along. The system's `sync` writes
     * all of it at once, where file by file a folder of small chart tiles would take many minutes,
     * but tells nobody of a write that failed (a card giving up): so each file is asked after,
     * which is quick by then. Throws [IOException] for one that was not written, or is not there.
     */
    @Throws(IOException::class)
    fun flush(root: File) {
        val sync = try {
            ProcessBuilder("/system/bin/sync").redirectErrorStream(true).start()
        } catch (_: IOException) {
            // Not on this phone: file by file alone, then.
            null
        }
        if (sync != null && !sync.waitFor(SYNC_MINUTES, TimeUnit.MINUTES)) {
            sync.destroy()
            throw IOException("${root.name} could not be written out in $SYNC_MINUTES minutes")
        }
        Files.walkFileTree(
            root.toPath(),
            object : SimpleFileVisitor<Path>() {
                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    if (attrs.isRegularFile) FileChannel.open(file, StandardOpenOption.READ).use { it.force(true) }
                    return FileVisitResult.CONTINUE
                }
            },
        )
    }
}
