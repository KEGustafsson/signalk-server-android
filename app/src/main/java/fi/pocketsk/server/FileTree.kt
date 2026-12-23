package fi.pocketsk.server

import java.io.File
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes

/**
 * Deleting a tree that may hold links, without ever following one. Kotlin's
 * `File.deleteRecursively` follows a link to a folder and empties what it points at: run on the
 * installer's copy of `.signalk`, made with `cp -a`, it emptied the bridge plugin and, when the
 * copy stopped before its data folders were unlinked, the boat's charts on the phone's shared
 * storage or the card. Every tree the app deletes goes through here instead.
 */
internal object FileTree {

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
}

/** A folder itself, and not a link to one. */
internal val File.isRealDirectory: Boolean get() = Files.isDirectory(toPath(), LinkOption.NOFOLLOW_LINKS)

/** A file itself, and not a link to one. */
internal val File.isRealFile: Boolean get() = Files.isRegularFile(toPath(), LinkOption.NOFOLLOW_LINKS)

/** Something has this name, a link that leads nowhere included. */
internal val File.isThere: Boolean get() = Files.exists(toPath(), LinkOption.NOFOLLOW_LINKS)
