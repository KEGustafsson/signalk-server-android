package fi.pocketsk.server

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

/**
 * Where the server's data lives (docs/PLAN.md §16 9.5.9, 9.5.11, 18): in the app's own folder on
 * the phone's shared storage or on a card the owner chose in the Dock, which Android gives without
 * a permission, a computer sees over USB, and Android removes with the app.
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
 * A move goes in this order, and may be cut short anywhere, by the process killed, the battery
 * flat or a card pulled out, with the data whole in one place and the next [place] carrying on:
 *
 * 1. the folder is copied beside its new place, as [PARTIAL], and written out ([FolderMove.copy]);
 * 2. a link to the new place is made under a name of its own, [PARTIAL] too, and the copy gets
 *    its name there, or is merged with the folder there already: from here on it is the data;
 * 3. the old folder is renamed aside, to [MOVED], and the link put in its place;
 * 4. the old folder is emptied, each file deleted once its copy stands ([FolderMove.empty]).
 *
 * This class sees to the folders and their links, and [FolderMove] to the files in them. Plain
 * java.nio, so it is unit-tested on the host's file system; it never follows a link into what it
 * deletes. Blocking, and a large folder takes minutes to copy: the supervisor's thread only, and
 * under [LOCK], which [Inbox] takes too, so a file the Dock takes in while a folder is being moved
 * waits for the move rather than landing in the copy left behind.
 */
internal class DataStore(
    private val configDir: File,
    private val note: (String) -> Unit,
    /** The bytes free on the volume of a folder ([DataVolumes.free] on the phone). */
    free: (File) -> Long,
    now: () -> Long = System::currentTimeMillis,
    /** Has what was written to these files, and every name given so far, on the disk or card itself when it returns ([DataVolumes.flush]). */
    private val flush: (Sequence<File>) -> Unit = {},
    /**
     * How many times the server has been started with its data in place, so far: a copy an earlier
     * start made that is gone since was deleted by the server, or by its owner.
     */
    starts: Int = 0,
    pause: (Long) -> Unit = Thread::sleep,
) {
    private val files = FolderMove(note, free, now, flush, starts, pause, ::staysHere)

    /**
     * Brings `.signalk` in line with [root], the data's folder on the phone's shared storage or a
     * card: folders in `.signalk` go there, links to another place are moved over straight from
     * it, and a folder only [root] has is linked. [elsewhere] is the data's folder on the other
     * volumes in the phone now, looked through for what an earlier move left. [moving] is told the
     * folder's path under `.signalk` before its files are copied or looked through.
     *
     * Throws [IOException] when a folder cannot be moved from another place, with the data left
     * whole where it was: when there is no room, a file cannot be written, or one cannot be read,
     * which may be its card losing contact for a moment. [lenient], for a second try, leaves such
     * a file where it is. A folder still in `.signalk` that cannot be moved stays there, where the
     * server finds it too. One whose card is gone starts again empty, said in [note], since the
     * server must still start; its data is fetched by the first [place] that finds the card back.
     */
    @Throws(IOException::class)
    fun place(root: File, elsewhere: List<File> = emptyList(), lenient: Boolean = false, moving: (String) -> Unit = {}): Unit = synchronized(LOCK) {
        if (!root.isDirectory && !root.mkdirs()) throw IOException("cannot make $root")
        for (dir in withPlugins(configDir)) recover(dir, root)
        // On a volume, a folder called `.partial` is half a copy. One that cannot be deleted is only
        // in the way of its own folder, and a file of such a name is not ours to delete.
        for (dir in (elsewhere + root).flatMap(::withPlugins)) for (f in list(dir)) if (f.name.endsWith(PARTIAL) && f.isRealDirectory) FileTree.deleteQuietly(f)
        // The charts folder is there from the start, so the first chart uploaded or taken in goes
        // to its place through the link rather than to a folder made in `.signalk`. Under its own
        // name, whatever a computer called it on a card that takes `Charts` for the same.
        if (!File(configDir, CHARTS).isThere) {
            val charts = File(root, CHARTS)
            if (!charts.isRealDirectory && !charts.mkdirs()) throw IOException("cannot make $charts")
            link(CHARTS, charts)
        }
        val emptied = mutableSetOf<File>()
        for (rel in folders(root)) {
            val here = File(configDir, rel)
            val there = File(root, rel)
            val linked = linkTarget(here, rel)
            when {
                // Ours already. A card emptied on a PC gets the folder back, empty; and a move from
                // here that came to nothing leaves no word of it for a later one.
                linked?.absolutePath == there.absolutePath -> {
                    Files.createDirectories(there.toPath())
                    orNote(there) { files.forget(there) }
                }
                linked != null || here.isRealDirectory -> {
                    moving(rel)
                    try {
                        move(here, linked ?: here, there, rel, lenient)?.let { emptied += it }
                    } catch (e: IOException) {
                        // A folder a plugin has just made must not stop a server that has run for
                        // months, whose card has no room for it or refuses the name of a file in it.
                        if (linked != null || !here.isRealDirectory) throw e
                        note("$rel stays in the app's own storage until a later start: ${e.message ?: e}")
                    }
                }
                !here.isThere && there.isRealDirectory -> link(rel, there)
            }
        }
        // The server's data is in place: whatever is wrong with an old copy is no reason not to start.
        for (dir in withPlugins(configDir)) fetchAwaited(dir, elsewhere + root, moving)
        for (dir in (listOf(configDir, root) + elsewhere).flatMap(::withPlugins)) takeLeft(dir, emptied, moving)
    }

    /** The folder [rel], which `.signalk` has not got, is [there]. */
    private fun link(rel: String, there: File) {
        val here = File(configDir, rel)
        Files.createDirectories(here.parentFile!!.toPath())
        Files.createSymbolicLink(here.toPath(), there.toPath())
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
                if (name in keep || name.startsWith(".") || reserved(name)) continue
                val rel = prefix + name
                // A card may take `Charts`, as a computer made it, and the server's `charts` for one.
                if (card && found.any { it.equals(rel, ignoreCase = true) && sameFolder(File(root, it), f) }) continue
                if (f.isRealDirectory || (!card && linkTarget(f, rel) != null)) found += rel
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

    private fun sameFolder(a: File, b: File): Boolean = try {
        Files.isSameFile(a.toPath(), b.toPath())
    } catch (_: IOException) {
        false
    }

    /** Where [here] links to, when it is one of this store's links: one ending in `signalk/<rel>`. */
    private fun linkTarget(here: File, rel: String): File? = linkOf(here)?.takeIf { it.path.endsWith("/$CARD_DIR/$rel") }

    /**
     * The folder [rel], which `.signalk` has at [here] and whose files are in [from] ([here]
     * itself, or where it links to), goes to [there]. Returns the old folder's name aside, gone
     * unless something is left in it; null where there was none.
     */
    private fun move(here: File, from: File, there: File, rel: String, lenient: Boolean): File? {
        // Renamed aside, and the link never put in place, its new copy being out of reach now.
        if (!from.isThere) orNote(from) { undo(File(from.path + MOVED), from) }
        if (!from.isRealDirectory) {
            note("$rel was on a card that is not there; it starts again empty, and is fetched when the card is back")
            Files.createDirectories(there.toPath())
            takeOver(here, linkFor(here, there))
            return null
        }
        var next: File? = null
        val copied = try {
            files.copy(from, there, rel, lenient) { next = linkFor(here, there) }
        } catch (e: FolderMove.NoRoom) {
            // Back to where it was moved from, and not all deleted there yet: what is left there
            // needs no room twice.
            val left = File(there.path + MOVED)
            if (there.isThere || !left.isRealDirectory) throw e
            undo(left, there)
            files.copy(from, there, rel, lenient) { next = linkFor(here, there) }
        }
        val aside = takeOver(here, next!!) ?: return null
        orNote(aside) { files.empty(aside, there, rel, copied, fresh = true, shared = volumeOf(aside) != null) }
        return aside
    }

    /** Step 2: a link to [there], where the copy of [here] is whole, under a name of its own. */
    private fun linkFor(here: File, there: File): File {
        val next = File(here.path + PARTIAL)
        FileTree.delete(next)
        Files.createSymbolicLink(next.toPath(), there.toPath())
        return next
    }

    /** Step 3: the folder at [here], or where it links to, renamed aside, and [next], the link made for it, put in its place. The name aside, or null when there is none. */
    private fun takeOver(here: File, next: File): File? {
        val from = if (here.isRealDirectory) here else linkOf(here)
        if (from != null && from.absolutePath == linkOf(next)?.absolutePath) {
            Files.delete(next.toPath())
            return null
        }
        var aside = from?.takeIf { it.isRealDirectory }?.let { FolderMove.unused(it, MOVED) }
        if (aside != null) {
            try {
                Files.move(from!!.toPath(), aside.toPath())
            } catch (e: IOException) {
                // Its card just went, or takes no writes and keeps what it has: the copy is whole, so
                // the server can use it.
                if (from == here) throw e
                aside = null
            }
        }
        if (aside == null && from != null && from != here && !from.isRealDirectory) await(here, from)
        Files.move(next.toPath(), here.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        return aside
    }

    /** Remembers that [from], out of reach now, has files of the folder [here]: a link to it, by the name an old copy has. */
    private fun await(here: File, from: File) {
        val known = list(here.parentFile!!).any { MOVED_NAME.matches(it.name) && linkOf(it)?.absolutePath == from.absolutePath }
        if (!known) Files.createSymbolicLink(FolderMove.unused(here, MOVED).toPath(), from.toPath())
    }

    /** The old copies [await]ed in [dir] of `.signalk` that are on one of [volumes]: renamed aside there, for [takeLeft]. */
    private fun fetchAwaited(dir: File, volumes: List<File>, moving: (String) -> Unit) {
        for (f in list(dir)) {
            val name = MOVED_NAME.matchEntire(f.name)?.groupValues?.get(1) ?: continue
            val from = linkOf(f)?.takeIf { volumeOf(it) in volumes } ?: continue
            orNote(from) {
                val there = from.isRealDirectory
                // Its card may have gone again since the volumes were listed: still to be fetched. With
                // the card in, whose folder for the app Android makes, it was deleted there.
                if (!there && volumeOf(from)?.parentFile?.isDirectory != true) return@orNote
                // Not where the server's own link leads by now: chosen again since, it is in use.
                if (there && linkOf(File(dir, name))?.absolutePath != from.absolutePath) {
                    val aside = FolderMove.unused(from, MOVED)
                    try {
                        // Nothing was copied from it, whatever an earlier move that came to nothing says.
                        files.forget(from)
                        Files.move(from.toPath(), aside.toPath())
                        // The name has to be on the card before the link that tells of the folder goes.
                        flush(sequenceOf(aside))
                    } catch (e: IOException) {
                        val live = File(dir, name)
                        if (!from.isRealDirectory || !live.isDirectory) throw e
                        // A card that takes no writes: copied from where it is, and left there.
                        val rel = relOf(dir, name)
                        moving(rel)
                        files.copy(from, live.canonicalFile, rel, lenient = true) {}
                    }
                }
                Files.delete(f.toPath())
            }
        }
    }

    /**
     * What earlier moves left in [dir], by its name aside: brought to where the folder is now, and
     * the rest of it emptied. Those in [seen], this start's own, had their turn. One whose folder
     * the server no longer has is left alone.
     */
    private fun takeLeft(dir: File, seen: Set<File>, moving: (String) -> Unit) {
        for (f in list(dir)) {
            val name = MOVED_NAME.matchEntire(f.name)?.groupValues?.get(1) ?: continue
            if (f in seen || !f.isRealDirectory) continue
            val rel = relOf(dir, name)
            val live = File(configDir, rel)
            if (!live.isDirectory) continue
            moving(rel)
            orNote(f) {
                val dest = live.canonicalFile
                val volume = volumeOf(f.canonicalFile)
                files.empty(f, dest, rel, files.copiedFrom(f, dest), fresh = false, shared = volume != null, sameVolume = volume != null && volume == volumeOf(dest))
            }
        }
    }

    /**
     * What an interrupted [place] left in [dir] of `.signalk`. A link waiting as `.partial` was made
     * once its copy was whole and written out. When the copy is in reach and has all its names too
     * ([FolderMove.listed]), or the old folder is aside already, the move is ended here. Else it is
     * made again, which costs little, what is there needing no second copy; or it is called off,
     * [root], chosen since, being where the folder comes from, and the copy is left where it is.
     *
     * Any other `.partial` is a folder of an earlier version, which came back to the phone: put in
     * place when it only waited for that, else half a copy, and deleted. A `.moved` whose folder is
     * gone even so was renamed aside before its link was put in place: the move is undone, and
     * done again.
     */
    private fun recover(dir: File, root: File) {
        for (f in list(dir)) {
            if (!f.name.endsWith(PARTIAL) || f.isRealFile) continue
            val name = f.name.removeSuffix(PARTIAL)
            val whole = File(dir, name)
            val target = linkOf(f)
            val from = if (whole.isRealDirectory) whole else linkOf(whole)
            val back = from != null && from.absolutePath == File(root, relOf(dir, name)).absolutePath
            if (back && !from.isThere) orNote(from) { undo(File(from.path + MOVED), from) }
            val aside = if (from == null) !whole.isThere else !from.isRealDirectory
            when {
                target == null && !whole.isThere -> Files.move(f.toPath(), whole.toPath())
                target != null && target.isRealDirectory && (aside || (from != null && !back && files.listed(from))) -> takeOver(whole, f)
                else -> FileTree.delete(f)
            }
        }
        for (f in list(dir)) {
            if (!f.name.endsWith(MOVED)) continue
            val whole = File(dir, f.name.removeSuffix(MOVED))
            if (!whole.isThere) undo(f, whole)
        }
    }

    /** [aside], a folder renamed in a move that was not ended, gets its name [whole] back. */
    private fun undo(aside: File, whole: File) {
        if (!aside.isRealDirectory) return
        files.forget(aside)
        Files.move(aside.toPath(), whole.toPath())
    }

    /** Runs [what], about the old copy or folder [of]; a failure is said, and stops nothing. */
    private fun orNote(of: File, what: () -> Unit) {
        try {
            what()
        } catch (e: IOException) {
            note("what an earlier move left in $of is looked through again at the next start: ${e.message ?: e}")
        }
    }

    /** A data folder's two levels: the folders directly in it, and the plugins' beside their settings files. */
    private fun withPlugins(dir: File) = listOf(dir, File(dir, PLUGIN_DATA))

    /** The path under `.signalk` of the folder [name] in [dir], one of the two levels of any place. */
    private fun relOf(dir: File, name: String) = if (dir.name == PLUGIN_DATA) "$PLUGIN_DATA/$name" else name

    private fun list(dir: File): List<File> = dir.listFiles().orEmpty().sortedBy { it.name }

    /** The data's folder on the volume [f] is on; null for one in `.signalk`. */
    private fun volumeOf(f: File): File? = generateSequence(f.parentFile) { it.parentFile }.firstOrNull { it.name == CARD_DIR }

    /** Where [f] links to, when it is a link; null for anything else. */
    private fun linkOf(f: File): File? {
        if (!Files.isSymbolicLink(f.toPath())) return null
        return try {
            f.toPath().resolveSibling(Files.readSymbolicLink(f.toPath())).toFile()
        } catch (_: IOException) {
            null
        }
    }

    /**
     * Whether the link [link] reaches a file that stays on the phone: one directly in `.signalk`
     * (`security.json`, the SSL key), in `node_modules`, or a plugin's settings file. Copied, its
     * secret would be on the card for anyone who takes it out.
     */
    private fun staysHere(link: Path): Boolean {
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

    companion object {
        /** The data's folder in the app's own folder on a volume. */
        const val CARD_DIR = "signalk"

        /** The charts plugin's folder, the one the upload page and the USB inbox offer from the start. */
        const val CHARTS = "charts"

        /** Where Signal K keeps the plugins' settings files and, beside them, their data folders. */
        const val PLUGIN_DATA = "plugin-config-data"

        /** One writer of the data folders' places at a time in the process: [place] and [Inbox.take]. */
        val LOCK = Any()

        /** What stays in `.signalk` on the phone whatever is chosen: the plugins, and the plugins' settings. */
        private val KEEP = setOf("node_modules", PLUGIN_DATA)

        /** On a volume, a copy being made; in `.signalk`, a link to one that is whole. */
        const val PARTIAL = ".partial"

        /** A folder moved away from here, until its last file is known to be at the new place; in `.signalk`, also a link to one on a card that is out. */
        const val MOVED = ".moved"
        private val MOVED_NAME = Regex("""(.+)\.moved(-\d+)?""")

        /** Whether [name] is one of this store's own for a folder on the move, and so no data folder's. */
        fun reserved(name: String): Boolean = name.endsWith(PARTIAL) || MOVED_NAME.matches(name)
    }
}
