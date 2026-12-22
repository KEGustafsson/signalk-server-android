package fi.pocketsk.server

import java.io.File
import java.io.IOException
import java.io.InputStream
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
 * Every move is a copy into a staging folder (`.partial`) and a rename, and the source is renamed
 * aside (`.moved`) before it is deleted, so a process killed at any point leaves the data whole in
 * one place, and the next [place] carries on from what it finds. A card that already holds a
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
    /** Told a folder's path once its copy is made, before the old one goes: for tests alone. */
    private val copied: (String) -> Unit = {},
) {
    /**
     * Brings `.signalk` in line with [root], the folder on a card (null: the phone): folders on the
     * phone go there, links to another card's or a vanished card's folder come back first, and a
     * folder only the card has is linked. [moving] is told the folder's path under `.signalk` before
     * each copy. Throws [IOException] when a folder cannot be moved, with the data left whole where
     * it was; a folder whose card is gone comes back to the phone empty, said in [note], since its
     * data cannot be fetched and the server must still start.
     */
    @Throws(IOException::class)
    fun place(root: File?, moving: (String) -> Unit = {}): Unit = synchronized(LOCK) {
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
        for (rel in folders(root)) {
            val here = File(configDir, rel)
            val there = root?.let { File(it, rel) }
            val linked = linkTarget(here, rel)
            when {
                linked != null && there != null && linked.absolutePath == there.absolutePath -> {
                    // Ours already. A card emptied on a PC gets the folder back, empty.
                    Files.createDirectories(there.toPath())
                }
                linked != null && there != null -> {
                    moving(rel)
                    relink(here, linked, there, rel)
                }
                linked != null -> {
                    moving(rel)
                    back(here, linked, rel)
                }
                there == null -> Unit
                isDir(here) -> {
                    moving(rel)
                    toCard(here, there, rel)
                }
                !exists(here) && isDir(there) -> {
                    here.parentFile?.let { Files.createDirectories(it.toPath()) }
                    Files.createSymbolicLink(here.toPath(), there.toPath())
                }
            }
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
                if (name in keep || name.startsWith(".") || name.endsWith(PARTIAL) || name.endsWith(MOVED) || KEPT_NAME.containsMatchIn(name)) continue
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
        var seen = emptyMap<String, Signature>()
        if (from != null) {
            seen = copyTree(from, partial, rel, "the phone")
        } else {
            note("$rel was on a card that is not there; it starts again empty")
            Files.createDirectories(partial.toPath())
        }
        Files.delete(link.toPath())
        Files.move(partial.toPath(), link.toPath())
        if (from != null) {
            retire(from, File(src.path + MOVED), File(src.path + CHANGED), seen, rel)
        }
    }

    /**
     * The folder [here] links to, [linked] on one card or the phone's shared storage, goes to
     * [there] on another: copied straight across (merged with one there), the link moved over to
     * it in one rename, and the old copy deleted ([retire]: kept, should a computer have changed
     * it meanwhile). Never by way of the phone's own storage, which would need the whole folder's
     * size free there too.
     */
    private fun relink(here: File, linked: File, there: File, rel: String) {
        there.parentFile?.let { Files.createDirectories(it.toPath()) }
        // A move interrupted after the old copy was renamed aside: that is the data.
        val from = if (isDir(linked)) linked else File(linked.path + MOVED).takeIf { isDir(it) }
        var seen = emptyMap<String, Signature>()
        if (from != null) {
            val staging = File(there.path + PARTIAL)
            FileTree.delete(staging)
            seen = copyTree(from, staging, rel, "the card")
            if (!exists(there)) Files.move(staging.toPath(), there.toPath()) else merge(staging, there)
        } else {
            note("$rel was on a card that is not there; it starts again empty")
            Files.createDirectories(there.toPath())
        }
        val next = File(here.path + PARTIAL)
        FileTree.delete(next)
        Files.createSymbolicLink(next.toPath(), there.toPath())
        Files.move(next.toPath(), here.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        if (from != null) {
            retire(from, File(linked.path + MOVED), File(linked.path + CHANGED), seen, rel)
        }
    }

    /** The folder [here] goes to [there] on the card: copied (merged with one there), then linked. */
    private fun toCard(here: File, there: File, rel: String) {
        there.parentFile?.let { Files.createDirectories(it.toPath()) }
        val staging = File(there.path + PARTIAL)
        FileTree.delete(staging)
        copyTree(here, staging, rel, "the card")
        if (!exists(there)) Files.move(staging.toPath(), there.toPath()) else merge(staging, there)
        val moved = File(here.path + MOVED)
        Files.move(here.toPath(), moved.toPath())
        Files.createSymbolicLink(here.toPath(), there.toPath())
        FileTree.delete(moved)
    }

    /**
     * [staging]'s entries into [dest], which has some already: folders of one name are merged, a
     * file already there whole (the same size, time and bytes: a move interrupted after its copy
     * landed, now done again) is not copied twice, and any other name taken there gets
     * `.from-phone`. The bytes are compared because size and time alone could match two
     * different files, and the one discarded would be the owner's only copy.
     */
    private fun merge(staging: File, dest: File) {
        for (f in staging.listFiles().orEmpty()) {
            val same = File(dest, f.name)
            when {
                isDir(f) && isDir(same) -> {
                    merge(f, same)
                    continue
                }
                isFile(f) && isFile(same) && f.length() == same.length() && f.lastModified() == same.lastModified() && sameBytes(f, same) -> {
                    Files.delete(f.toPath())
                    continue
                }
            }
            var target = same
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

    /** Whether [a] and [b] hold the same bytes, read side by side; their lengths already match. */
    private fun sameBytes(a: File, b: File): Boolean {
        a.inputStream().use { x ->
            b.inputStream().use { y ->
                val bx = ByteArray(COMPARE_BUFFER)
                val by = ByteArray(COMPARE_BUFFER)
                while (true) {
                    val n = fill(x, bx)
                    if (fill(y, by) != n) return false
                    if (n == 0) return true
                    for (i in 0 until n) if (bx[i] != by[i]) return false
                }
            }
        }
    }

    /** Reads into [buf] until it is full or the stream ends; how many bytes it holds. */
    private fun fill(input: InputStream, buf: ByteArray): Int {
        var n = 0
        while (n < buf.size) {
            val r = input.read(buf, n, buf.size - n)
            if (r < 0) break
            n += r
        }
        return n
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
     * Returns each copied file's [signature] by its path under [from], for [retire].
     */
    private fun copyTree(from: File, to: File, rel: String, where: String): Map<String, Signature> {
        val size = treeSize(from)
        val room = free(to.parentFile ?: to)
        if (room < size + MARGIN) {
            throw IOException("$rel needs ${size / MB} MB, and $where has ${room / MB} MB free")
        }
        val src = from.toPath()
        val dst = to.toPath()
        val seen = HashMap<String, Signature>()
        Files.walkFileTree(src, object : SimpleFileVisitor<Path>() {
            override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                Files.createDirectories(dst.resolve(src.relativize(dir).toString()))
                return FileVisitResult.CONTINUE
            }

            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                val out = dst.resolve(src.relativize(file).toString())
                when {
                    attrs.isRegularFile -> {
                        seen[src.relativize(file).toString()] = signature(attrs)
                        copyFile(file, out)
                    }
                    attrs.isSymbolicLink && Files.isRegularFile(file) && phoneOnly(file) ->
                        note("$rel: left out $file, a link to a file that stays on the phone")
                    attrs.isSymbolicLink && Files.isRegularFile(file) -> copyFile(file, out)
                    else -> note("$rel: left out $file, which is not a file")
                }
                return FileVisitResult.CONTINUE
            }
        })
        copied(rel)
        return seen
    }

    /**
     * A file's size and time as [copyTree] saw them, for [changedSince] to compare. The two are
     * kept apart: a sum of them could match for two different files.
     */
    private data class Signature(val size: Long, val modified: Long)

    private fun signature(attrs: BasicFileAttributes) = Signature(attrs.size(), attrs.lastModifiedTime().toMillis())

    /**
     * The old copy [old] of [rel], once the link has left it: deleted, unless a computer changed it
     * while it was copied (a file added, or one whose size or time differs from what [seen]
     * recorded). Such a copy is a folder the computer can see over USB, and deleting it would
     * lose that change, so it is kept as [kept] (with a number when that is taken) for the owner
     * to take what they need from, and said in [note]. Checked before it is renamed [moved] on its
     * way out: a `.moved` folder is one the next start deletes unseen ([sweep], [recover]), so a
     * changed copy must never wear that name, even for a moment the app might not outlive.
     */
    private fun retire(old: File, moved: File, kept: File, seen: Map<String, Signature>, rel: String) {
        if (!changedSince(old, seen)) {
            val gone = if (old.name.endsWith(MOVED)) old else moved.also { Files.move(old.toPath(), it.toPath()) }
            FileTree.delete(gone)
            return
        }
        var target = kept
        var n = 2
        while (exists(target)) target = File(kept.path + "-" + n++)
        Files.move(old.toPath(), target.toPath())
        note("$rel changed while it was being moved; the copy it was moved from is kept as ${target.name}")
    }

    /** Whether [dir] holds a file [seen] does not, or one changed since; links are not followed. */
    private fun changedSince(dir: File, seen: Map<String, Signature>): Boolean {
        val root = dir.toPath()
        var changed = false
        Files.walkFileTree(root, object : SimpleFileVisitor<Path>() {
            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                if (attrs.isRegularFile && seen[root.relativize(file).toString()] != signature(attrs)) {
                    changed = true
                    return FileVisitResult.TERMINATE
                }
                return FileVisitResult.CONTINUE
            }
        })
        return changed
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

    private fun isDir(f: File) = Files.isDirectory(f.toPath(), LinkOption.NOFOLLOW_LINKS)

    private fun isFile(f: File) = Files.isRegularFile(f.toPath(), LinkOption.NOFOLLOW_LINKS)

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
        private const val CHANGED = ".changed"

        /** A copy [retire] kept: `<name>.changed`, or `.changed-2` and on when that was taken. */
        private val KEPT_NAME = Regex("""\.changed(-\d+)?$""")
        private const val FROM_PHONE = ".from-phone"
        private const val COMPARE_BUFFER = 64 * 1024

        private const val MB = 1024L * 1024
        /** Room kept free on the volume a folder is copied to, for the server's own writes after it. */
        private const val MARGIN = 64 * MB
    }
}
