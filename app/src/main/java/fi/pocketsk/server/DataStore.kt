package fi.pocketsk.server

import java.io.File
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes

/**
 * Where the server's data lives (docs/PLAN.md §16 9.5.9, 9.5.11): in the app's own folder on the
 * phone's shared storage or on a card the owner chose in the Dock, which Android gives without a
 * permission, a computer sees over USB, and Android removes with the app; or, given no [place]
 * root, in `.signalk` itself, as Signal K keeps it.
 *
 * `.signalk` itself stays on the phone, and with it every file directly in it (`settings.json`,
 * `security.json`, the SSL key, `package.json`), `node_modules` and the plugins' settings files in
 * `plugin-config-data`: the server's passwords and the plugins' credentials stay in the phone's
 * encrypted storage, and an SD card's FAT32 or exFAT has no symbolic links, which npm and the
 * bridge's plugin need in `node_modules`. What goes to the card is every folder beside those,
 * charts, server state, application data, logs, and each plugin's data folder in
 * `plugin-config-data`: copied there, and replaced on the phone by a symbolic link to the copy, so
 * the server and its plugins find it where they always did. [place] does it before every start,
 * so a folder a plugin made during the last run follows on the next one.
 *
 * A folder npm works in, Node-RED's `red` with its palette, stays in `.signalk` too: npm needs the
 * links, and native parts run from the phone's own storage alone.
 *
 * Every move is a copy into a staging folder (`.partial`) and a rename, and the source is renamed
 * aside (`.moved`) before it is deleted, so a process killed at any point leaves the data whole in
 * one place, and the next [place] carries on from what it finds. It is deleted only once the copy
 * is on the disk or card itself ([flush]). A card that already holds a
 * folder (charts copied onto it with a PC) is merged with, the phone's copy of a name taken there
 * kept as `<name>.from-phone`.
 *
 * Plain java.nio, so it is unit-tested on the host's file system; it never follows a link into
 * what it deletes. Blocking, and a large folder takes minutes to copy: the supervisor's thread only,
 * and under [LOCK], which [Inbox] takes too, so a file the Dock takes in while a folder is being
 * moved waits for the move rather than landing in the copy left behind and deleted with it.
 */
internal class DataStore(
    private val configDir: File,
    private val note: (String) -> Unit,
    /** The bytes free on the volume of a folder ([DataVolumes.free] on the phone). */
    private val free: (File) -> Long,
    /** Has a copy on its disk or card itself, or throws ([FileTree.flush]). */
    private val flush: (File) -> Unit = FileTree::flush,
) {
    /**
     * Brings `.signalk` in line with [root], the folder on a card (null: the phone): folders on the
     * phone go there, links to another card's or a vanished card's folder come back first, and a
     * folder only the card has is linked. [moving] is told the folder's path under `.signalk` before
     * each copy. Throws [IOException] when a folder cannot be moved, with the data left whole where
     * it was. But the server must still start: once it has data at [root], a folder it has made since
     * then that cannot be moved there (a full card) stays on the phone, and a folder whose card is
     * gone comes back to the phone empty, since its data cannot be fetched. [note] says so of both.
     * [where] names the place in what is said of it.
     */
    @Throws(IOException::class)
    fun place(root: File?, where: String = "the card", moving: (String) -> Unit = {}): Unit = synchronized(LOCK) {
        if (root != null) {
            if (!root.isDirectory && !root.mkdirs()) throw IOException("cannot make $root")
            sweep(root)
            sweep(File(root, PLUGIN_DATA))
            // The charts folder is there from the start, so the first chart uploaded or taken in
            // goes to the card through its link rather than to a folder made on the phone.
            val charts = File(root, CHARTS)
            if (!exists(File(configDir, CHARTS)) && !isDir(charts) && !charts.mkdirs()) throw IOException("cannot make $charts")
        }
        recover(configDir)
        recover(File(configDir, PLUGIN_DATA))
        // One an earlier version of the app moved comes back.
        for (rel in folders(null)) {
            val here = File(configDir, rel)
            linkTarget(here, rel)?.takeIf(::npms)?.let { home(here, it, rel, moving) }
        }
        val inUse = root != null && folders(null).any { linkTarget(File(configDir, it), it)?.absolutePath == File(root, it).absolutePath }
        for (rel in folders(root)) {
            val here = File(configDir, rel)
            val there = root?.let { File(it, rel) }
            val linked = linkTarget(here, rel)
            when {
                linked == null && npms(here) -> Unit
                linked != null && there != null && linked.absolutePath == there.absolutePath -> {
                    // Ours already. A card emptied on a PC gets the folder back, empty.
                    Files.createDirectories(there.toPath())
                }
                linked != null -> {
                    moving(rel)
                    if (there != null) across(here, linked, there, rel, where) else back(here, linked, rel)
                }
                there == null -> Unit
                isDir(here) -> {
                    moving(rel)
                    try {
                        toCard(here, there, rel, where)
                    } catch (e: IOException) {
                        if (!inUse || !isDir(here)) throw e
                        FileTree.deleteQuietly(File(there.path + PARTIAL))
                        note("$rel stays on the phone for now: ${e.message ?: e}")
                    }
                }
                !exists(here) && isDir(there) -> {
                    here.parentFile?.let { Files.createDirectories(it.toPath()) }
                    Files.createSymbolicLink(here.toPath(), there.toPath())
                    if (npms(there)) home(here, there, rel, moving)
                }
            }
        }
    }

    /**
     * The folder at [link], one npm works in, comes to the phone from [src], where npm cannot. On a
     * full phone it stays, as before: the server runs with it there.
     */
    private fun home(link: File, src: File, rel: String, moving: (String) -> Unit) {
        moving(rel)
        try {
            back(link, src, rel)
        } catch (e: IOException) {
            // Its half-written copy must not keep the phone full while the server runs.
            if (linkTarget(link, rel) != null) FileTree.deleteQuietly(File(link.path + PARTIAL))
            note("$rel stays in ${src.path}, where nothing can be installed into it: ${e.message}")
        }
    }

    /**
     * For a store made on a copy of `.signalk` (the installer's smoke test, made with `cp -a`,
     * which keeps links as links): this store's links become empty folders, so a server run on the
     * copy writes none of the live data on the card, which the live server may be writing then.
     */
    @Throws(IOException::class)
    fun detach() {
        for (rel in folders(null)) {
            val f = File(configDir, rel)
            if (linkTarget(f, rel) != null) {
                Files.delete(f.toPath())
                Files.createDirectories(f.toPath())
            }
        }
    }

    /**
     * The data folders, by their path under `.signalk`: those on the phone (real folders and this
     * store's links) and, given a [root], those only the card has. Sorted, so the moves come in a
     * stable order.
     */
    fun folders(root: File?): List<String> {
        val found = sortedSetOf<String>()
        fun scan(dir: File, prefix: String, keep: Set<String>, card: Boolean) {
            for (f in dir.listFiles().orEmpty()) {
                val name = f.name
                if (name in keep || name.startsWith(".") || name.endsWith(PARTIAL) || name.endsWith(MOVED)) continue
                val rel = prefix + name
                if (isDir(f) || (!card && linkTarget(f, rel) != null)) found += rel
            }
        }
        scan(configDir, "", KEEP, card = false)
        scan(File(configDir, PLUGIN_DATA), "$PLUGIN_DATA/", emptySet(), card = false)
        if (root != null) {
            scan(root, "", KEEP, card = true)
            scan(File(root, PLUGIN_DATA), "$PLUGIN_DATA/", emptySet(), card = true)
        }
        return found.toList()
    }

    /** Where [here] links to, when it is one of this store's links: one ending in `signalk/<rel>`. */
    private fun linkTarget(here: File, rel: String): File? {
        if (!Files.isSymbolicLink(here.toPath())) return null
        val target = try {
            Files.readSymbolicLink(here.toPath())
        } catch (_: IOException) {
            return null
        }
        val file = (if (target.isAbsolute) target else here.toPath().resolveSibling(target)).toFile()
        return file.takeIf { it.path.endsWith("/$CARD_DIR/$rel") }
    }

    /** The folder at [link] comes back to the phone from [src]: copied, the link replaced, the card's copy deleted. */
    private fun back(link: File, src: File, rel: String) {
        val partial = File(link.path + PARTIAL)
        FileTree.delete(partial)
        // A move interrupted after the card's copy was renamed aside: that is the data.
        val from = if (isDir(src)) src else File(src.path + MOVED).takeIf { isDir(it) }
        if (from != null) {
            copyTree(from, partial, rel, "the phone")
            flush(partial)
        } else {
            note("$rel was on a card that is not there; it starts again empty")
            Files.createDirectories(partial.toPath())
        }
        Files.delete(link.toPath())
        try {
            Files.move(partial.toPath(), link.toPath())
        } catch (e: IOException) {
            // The server runs with it where it was.
            Files.createSymbolicLink(link.toPath(), src.toPath())
            throw e
        }
        if (from != null) {
            flushName(link) {
                // One set aside is deleted when its card is chosen again, so the copy of it stays.
                if (from == src) {
                    FileTree.delete(link)
                    Files.createSymbolicLink(link.toPath(), src.toPath())
                }
            }
            val moved = if (from == src) File(src.path + MOVED).also { Files.move(src.toPath(), it.toPath()) } else from
            FileTree.delete(moved)
        }
    }

    /**
     * The folder [link] stands for goes from one place, [src], straight to another, [there]: it
     * need not fit in the phone's own storage on the way, which is what a card is chosen for. The
     * link is changed in one step, so it always names a whole folder.
     */
    private fun across(link: File, src: File, there: File, rel: String, where: String) {
        // A move interrupted after the old place's copy was renamed aside: that is the data.
        val from = if (isDir(src)) src else File(src.path + MOVED).takeIf { isDir(it) }
        if (from != null) {
            copyTo(from, there, rel, where)
        } else {
            note("$rel was on a card that is not there; it starts again empty")
            Files.createDirectories(there.toPath())
        }
        val next = File(link.path + PARTIAL)
        FileTree.delete(next)
        Files.createSymbolicLink(next.toPath(), there.toPath())
        Files.move(next.toPath(), link.toPath(), StandardCopyOption.ATOMIC_MOVE)
        if (from == null) return
        val moved = if (from == src) File(src.path + MOVED).also { Files.move(src.toPath(), it.toPath()) } else from
        FileTree.delete(moved)
    }

    /** [from]'s tree to [there], merged with a folder that is there already, and on the disk or card itself when this returns. */
    private fun copyTo(from: File, there: File, rel: String, where: String) {
        there.parentFile?.let { Files.createDirectories(it.toPath()) }
        val staging = File(there.path + PARTIAL)
        FileTree.delete(staging)
        // An earlier move was cut short at its very end: copied again, every file would be there twice.
        if (isDir(there) && holds(there, from)) return flush(there)
        copyTree(from, staging, rel, where)
        flush(staging)
        val fresh = !exists(there)
        if (fresh) Files.move(staging.toPath(), there.toPath()) else merge(staging, there)
        flushName(there) { if (fresh) FileTree.deleteQuietly(there) }
    }

    /** The folder [here] goes to [there] on the card: copied (merged with one there), then linked. */
    private fun toCard(here: File, there: File, rel: String, where: String) {
        copyTo(here, there, rel, where)
        val moved = File(here.path + MOVED)
        Files.move(here.toPath(), moved.toPath())
        Files.createSymbolicLink(here.toPath(), there.toPath())
        FileTree.delete(moved)
    }

    /** [flush]es [dir] once more, now that it has its name, or has [undo] take that back: the next start then finds it all as it was. */
    private fun flushName(dir: File, undo: () -> Unit) = try {
        flush(dir)
    } catch (e: IOException) {
        undo()
        throw e
    }

    /** [staging]'s entries into [dest], which has some already: a name taken there gets `.from-phone`. */
    private fun merge(staging: File, dest: File) {
        for (f in staging.listFiles().orEmpty()) {
            var target = File(dest, f.name)
            if (exists(target) && holds(target, f)) continue
            var n = 1
            while (exists(target)) {
                target = File(dest, f.name + FROM_PHONE + if (n == 1) "" else "-$n")
                n++
            }
            if (target.name != f.name) note("${dest.name}/${f.name} is on the card already; the phone's copy is ${target.name}")
            Files.move(f.toPath(), target.toPath())
        }
        FileTree.delete(staging)
    }

    /** Whether [there] has all of [from] already, the same: a file, or a folder with what is under it. */
    private fun holds(there: File, from: File): Boolean {
        var all = true
        val src = from.toPath()
        fun has(it: Path, same: (File) -> Boolean): FileVisitResult {
            all = same(there.toPath().resolve(src.relativize(it).toString()).toFile())
            return if (all) FileVisitResult.CONTINUE else FileVisitResult.TERMINATE
        }
        Files.walkFileTree(src, object : SimpleFileVisitor<Path>() {
            override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes) = has(dir, ::isDir)

            override fun visitFile(file: Path, attrs: BasicFileAttributes) = has(file) {
                !Files.isRegularFile(file) || (attrs.isSymbolicLink && phoneOnly(file)) || same(file.toFile(), it)
            }
        })
        return all
    }

    /** One that cannot be read, on a card that gives up, is not the same: the other is kept beside it. */
    private fun same(a: File, b: File): Boolean = try {
        b.isFile && a.length() == b.length() && a.inputStream().use { it.sha256() } == b.inputStream().use { it.sha256() }
    } catch (_: IOException) {
        false
    }

    /**
     * What an interrupted [place] left on the phone in [dir]: a `.partial` whose folder is gone is
     * one whose link was removed after the copy ended, so it is put in place; any other `.partial`
     * is half a copy, and a `.moved` is what was already copied: both are deleted.
     */
    private fun recover(dir: File) {
        for (f in dir.listFiles().orEmpty()) {
            when {
                f.name.endsWith(PARTIAL) -> {
                    val whole = File(dir, f.name.removeSuffix(PARTIAL))
                    if (!exists(whole)) Files.move(f.toPath(), whole.toPath()) else FileTree.delete(f)
                }
                f.name.endsWith(MOVED) -> FileTree.delete(f)
            }
        }
    }

    /** On a card: a `.partial` is half a copy and a `.moved` a source already copied. */
    private fun sweep(dir: File) {
        for (f in dir.listFiles().orEmpty()) {
            if (f.name.endsWith(PARTIAL) || f.name.endsWith(MOVED)) FileTree.delete(f)
        }
    }

    /**
     * [from]'s tree into [to], which does not exist yet. Files only, their times kept where the
     * file system can: a card's has no owners or modes to copy, and a link inside a data folder is
     * copied as the file it names (a FAT card cannot hold one). Checks the room on [to]'s volume
     * first, so a card that cannot take the folder refuses it before anything is written.
     */
    private fun copyTree(from: File, to: File, rel: String, where: String) {
        val size = treeSize(from)
        val room = free(to.parentFile ?: to)
        if (room < size + MARGIN) {
            throw IOException("$rel needs ${size / MB} MB, and $where has ${room / MB} MB free")
        }
        val src = from.toPath()
        val dst = to.toPath()
        Files.walkFileTree(src, object : SimpleFileVisitor<Path>() {
            override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                Files.createDirectories(dst.resolve(src.relativize(dir).toString()))
                return FileVisitResult.CONTINUE
            }

            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                val out = dst.resolve(src.relativize(file).toString())
                when {
                    attrs.isRegularFile -> copyFile(file, out)
                    attrs.isSymbolicLink && Files.isRegularFile(file) && phoneOnly(file) ->
                        note("$rel: left out $file, a link to a file that stays on the phone")
                    attrs.isSymbolicLink && Files.isRegularFile(file) -> copyFile(file, out)
                    else -> note("$rel: left out $file, which is not a file")
                }
                return FileVisitResult.CONTINUE
            }
        })
    }

    /**
     * Whether the link [link] reaches a file that stays on the phone: one directly in `.signalk`
     * (`security.json`, the SSL key), in `node_modules`, or a plugin's settings file. Copied, its
     * secret would be on the card for anyone who takes it out.
     */
    private fun phoneOnly(link: Path): Boolean {
        val home = try {
            configDir.toPath().toRealPath()
        } catch (_: IOException) {
            return false
        }
        val target = try {
            link.toRealPath()
        } catch (_: IOException) {
            return false
        }
        return target.startsWith(home) &&
            (target.parent == home || target.startsWith(home.resolve("node_modules")) || target.parent == home.resolve(PLUGIN_DATA))
    }

    private fun copyFile(file: Path, out: Path) {
        Files.copy(file, out, StandardCopyOption.REPLACE_EXISTING)
        // A FAT card keeps times to two seconds and may refuse some: the copy stands without.
        out.toFile().setLastModified(file.toFile().lastModified())
    }

    private fun treeSize(dir: File): Long {
        var total = 0L
        Files.walkFileTree(dir.toPath(), object : SimpleFileVisitor<Path>() {
            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                total += if (attrs.isSymbolicLink) file.toFile().length() else attrs.size()
                return FileVisitResult.CONTINUE
            }
        })
        return total
    }

    /** Whether npm works in the folder [dir]: it has a package of its own, or packages installed. */
    private fun npms(dir: File) = File(dir, "package.json").isFile || File(dir, "node_modules").isDirectory

    private fun isDir(f: File) = Files.isDirectory(f.toPath(), LinkOption.NOFOLLOW_LINKS)

    private fun exists(f: File) = Files.exists(f.toPath(), LinkOption.NOFOLLOW_LINKS)

    companion object {
        /** The data's folder in the app's own folder on a card. */
        const val CARD_DIR = "signalk"

        /** The charts plugin's folder, the one the upload page and the USB inbox offer from the start. */
        const val CHARTS = "charts"

        /** Where Signal K keeps the plugins' settings files and, beside them, their data folders. */
        const val PLUGIN_DATA = "plugin-config-data"

        /** One writer of the data folders' places at a time in the process: [place] and [Inbox.take]. */
        val LOCK = Any()

        /** What stays in `.signalk` on the phone whatever is chosen: the plugins, and the plugins' settings. */
        private val KEEP = setOf("node_modules", PLUGIN_DATA)

        private const val PARTIAL = ".partial"
        private const val MOVED = ".moved"
        private const val FROM_PHONE = ".from-phone"

        private const val MB = 1024L * 1024
        /** Room kept free on the volume a folder is copied to, for the server's own writes after it. */
        private const val MARGIN = 64 * MB
    }
}
