package fi.pocketsk.server

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions

/**
 * The files that stay in `.signalk` on the phone, shown in the folder a computer sees over USB
 * (docs/PLAN.md §16 9.5.11): `settings.json`, `security.json`, the SSL key and certificate,
 * `package.json` and every other file directly in `.signalk`, and the plugins' settings files in
 * `plugin-config-data`, kept as copies in [root], the folder where [DataStore] keeps the data
 * folders themselves. So that folder holds all of `.signalk` but `node_modules`, as
 * `/home/node/.signalk` does on a Linux box.
 *
 * Copies, not the files and not links to them: the server saves its settings by writing a new
 * file and renaming it over the old, which would put a file of its own in place of a link, and
 * it refuses to start with an SSL key or keeps failing to save `security.json` where it cannot
 * make them readable by its own user alone, which shared storage and a card cannot do. The live
 * files stay in the app's private storage with their modes; only the copies are out here.
 *
 * Both ways, by one rule. A copy changed, added or deleted on the computer goes into `.signalk`
 * at the next start ([sync] with `running` false), before the server reads it; while the server
 * runs, that copy is left as the computer made it and the server's own changes to the file wait
 * behind it. Every other copy follows the phone's file. Deleting a copy deletes the file, as on a
 * Linux box: that is how a forgotten password is reset (`security.json`). What was last copied
 * either way is recorded in [list]: a copy that differs from it is the computer's. Without one (a
 * place new to this phone), and where every copy is gone (a card formatted, the folder thrown
 * away), nothing is deleted, and a copy found there counts as the computer's.
 *
 * The record is in the app's own storage, not beside the copies as it was at first ([MANIFEST]): an
 * owner who keeps the folder on a computer and later copies it back brought the record of that day
 * along, by which nothing had changed, and the settings they wanted back were overwritten.
 *
 * Plain java.nio, unit-tested on the host's file system. Blocking: the supervisor's threads only,
 * under [DataStore.LOCK].
 */
internal class ConfigMirror(
    private val configDir: File,
    private val root: File,
    /** What was last copied either way between the two: the file [listFor] names. */
    private val list: File,
    /** The text of [README] in [root]: what the folder is, for whoever opens it on a computer. */
    private val readme: String,
    private val note: (String) -> Unit,
) {
    /** The record of copies that have to go ([leave]), until the last has gone. */
    private val leaving = File(list.path + LEAVING)

    /**
     * What one [sync] did: [taken] the files that went into `.signalk` from the computer (or were
     * deleted there because their copy was), [waiting] the computer's changes left for the next
     * start because the server runs.
     */
    data class Result(val taken: List<String>, val waiting: List<String>)

    /**
     * Brings [root]'s copies and `.signalk`'s files in line, the computer's changes going in only
     * when not [running]. The files named in [ours] follow the phone's whatever the computer did to
     * their copies: a backup just restored ([Backup.restore]), which an older edit or deletion on
     * the computer must not undo, and the files a reset removed ([ServerReset]), whose copies go
     * however the computer changed them, so a card that was out during the reset gives none back.
     */
    @Throws(IOException::class)
    fun sync(running: Boolean, ours: Set<String> = emptySet()): Result {
        // Chosen again before its old copies had gone: they are not the computer's edits. What is
        // left then is, and is taken in below.
        if (leaving.isFile) {
            leave()
            Files.deleteIfExists(leaving.toPath())
        }
        Files.createDirectories(root.toPath())
        Files.createDirectories(File(root, DataStore.PLUGIN_DATA).toPath())
        for (half in halves(configDir) + halves(root)) Files.delete(half.toPath())
        // A copy gone is a file deleted; all of them gone, and the README with them, is a folder emptied.
        val known = read(if (list.isFile) list else File(root, MANIFEST)).takeIf { all -> File(root, README).isFile || all.keys.any { File(root, it).isFile } }.orEmpty()
        // A place on record from the first write on, half a copy included ([leave]).
        if (!list.isFile) write(list, known)
        val next = sortedMapOf<String, Set<String>>()
        val taken = mutableListOf<String>()
        val waiting = mutableListOf<String>()
        val names = sortedSetOf<String>().apply {
            addAll(files(configDir, phone = true))
            addAll(files(root, phone = false))
            addAll(known.keys)
        }
        for (rel in names) {
            val here = File(configDir, rel)
            val there = File(root, rel)
            // A folder or a link on either side is not a settings file: DataStore's, or the owner's.
            if (other(here) || other(there)) continue
            // One that grew past the limit since it was last copied is left as it is on both
            // sides, and its manifest line kept, so it is neither copied nor read as deleted.
            if (tooBig(here) || tooBig(there)) {
                known[rel]?.let { next[rel] = it }
                continue
            }
            val mine = digest(here)
            val theirs = digest(there)
            val last = known[rel]
            // A file of [ours] the phone has not (a reset removed it) takes its copy with it below.
            val restored = rel in ours
            val edited = !restored && theirs != null && theirs !in last.orEmpty() && theirs != mine
            val deleted = !restored && theirs == null && last != null && NONE !in last && mine != null
            when {
                edited && running -> {
                    waiting += rel
                    // It was there, so without it from now on it is deleted.
                    last?.let { next[rel] = it - NONE }
                }
                edited -> {
                    copyIn(there, here)
                    next[rel] = setOf(theirs!!)
                    taken += rel
                }
                deleted && running -> {
                    waiting += rel
                    next[rel] = last!!
                }
                deleted -> {
                    Files.delete(here.toPath())
                    taken += rel
                }
                // The server deleted its file: the copy goes too, unless the computer changed it.
                mine == null -> if (theirs != null) Files.delete(there.toPath())
                mine == theirs -> next[rel] = setOf(mine)
                // On record before it is there: cut short, the next sync would take it for the computer's.
                else -> next[rel] = setOf(copyOut(here, there) { write(list, known + next + (rel to setOf(theirs ?: NONE, it))) })
            }
        }
        write(list, next)
        // An earlier version's, or one that came back from a computer with the rest of the folder.
        Files.deleteIfExists(File(root, MANIFEST).toPath())
        writeReadme()
        return Result(taken, waiting)
    }

    /**
     * The data has gone from [root] to another place, and the copies go too: a card given away must
     * not take the server's users and the plugins' passwords along. A copy the computer changed is
     * the owner's and stays, until a reset ([forget]), unless the phone has the same: taken in, and
     * the app killed before the record said so. What no record names is not ours and stays
     * whatever happens: the owner's own files, and a card of another phone's. In a place that is
     * [mine] alone, the phone's shared storage, the record of an earlier version of the app
     * ([MANIFEST]) counts too.
     *
     * The record is set aside first ([leaving]): in its place and without the copies, the next sync
     * here would take them for files deleted on the computer, and delete the phone's. It goes with
     * the last copy, so what a card pulled out, a kill or one file cut short is finished the next
     * time, and a reset knows of the edited ones that stayed.
     */
    @Throws(IOException::class)
    fun leave(mine: Boolean = false) {
        val going = read(record(mine) ?: return)
        write(leaving, going)
        Files.deleteIfExists(list.toPath())
        if (mine) Files.deleteIfExists(File(root, MANIFEST).toPath())
        var failed: IOException? = null
        // One that cannot be deleted does not keep the others.
        fun delete(f: File, ours: (File) -> Boolean) {
            try {
                if (ours(f)) Files.delete(f.toPath())
            } catch (e: IOException) {
                failed = failed ?: e
            }
        }
        for ((rel, sums) in going) {
            val f = File(root, rel)
            if (ANY in sums && isFile(f)) note("$f is from before the reset and is deleted")
            delete(f) { if (ANY in sums) isFile(it) else digest(it)?.let { sum -> sum in sums || sum == digest(File(configDir, rel)) } == true }
        }
        for (half in halves(root)) delete(half) { true }
        delete(File(root, README)) { it.isFile && it.readText() == readme }
        // The card is out, and the copies on it with it; a folder thrown away has none left.
        if (root.parentFile?.isDirectory != true) throw failed ?: IOException("$root is not there any more")
        val stay = going.filterKeys { isFile(File(root, it)) }
        if (stay.isEmpty() && failed == null) Files.delete(leaving.toPath()) else write(leaving, stay)
        failed?.let { throw it }
    }

    /** What is known of the copies in a place the data has left, or is about to. */
    private fun record(mine: Boolean): File? =
        listOfNotNull(leaving, list, File(root, MANIFEST).takeIf { mine }).firstOrNull { it.isFile }

    /**
     * The settings files directly in [dir] and in its `plugin-config-data`, by their path under
     * it; on the computer's side ([phone] false) without the files a computer leaves (`.DS_Store`)
     * and this class's own.
     */
    private fun files(dir: File, phone: Boolean): List<String> = buildList {
        fun scan(d: File, prefix: String) {
            for (f in d.listFiles().orEmpty()) {
                val name = f.name
                if (!isFile(f) || !mirrored(name, phone)) continue
                if (tooBig(f)) {
                    note("${prefix + name} is over ${MAX_BYTES / MB} MB and is not copied to the USB folder")
                    continue
                }
                add(prefix + name)
            }
        }
        scan(dir, "")
        scan(File(dir, DataStore.PLUGIN_DATA), "${DataStore.PLUGIN_DATA}/")
    }

    /** Whether a file named [name] is copied: not a server's half-written save, nor ours, nor a computer's litter. */
    private fun mirrored(name: String, phone: Boolean): Boolean {
        if (name.endsWith(".tmp") || name.endsWith(PART)) return false
        if (phone) return true
        return name != MANIFEST && name != README && !name.startsWith("._") && name !in LITTER
    }

    /** A copy from the computer into `.signalk`, readable by the app's user alone, as the server keeps its own. */
    private fun copyIn(from: File, to: File) {
        to.parentFile?.let { Files.createDirectories(it.toPath()) }
        val part = File(to.path + PART)
        Files.copy(from.toPath(), part.toPath(), StandardCopyOption.REPLACE_EXISTING)
        try {
            Files.setPosixFilePermissions(part.toPath(), OWNER_ONLY)
        } catch (_: UnsupportedOperationException) {
            // Not a POSIX file system: there is no one else to keep out.
        }
        Files.move(part.toPath(), to.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    }

    /**
     * A copy of the phone's file for the computer, written whole and renamed over the last one once
     * [record] has its digest, which is returned: of the copy, since the server may save the file
     * again while it is looked at.
     */
    private fun copyOut(from: File, to: File, record: (String) -> Unit): String {
        val part = File(to.path + PART)
        Files.copy(from.toPath(), part.toPath(), StandardCopyOption.REPLACE_EXISTING)
        part.setLastModified(from.lastModified())
        val sum = part.inputStream().use { it.sha256() }
        record(sum)
        Files.move(part.toPath(), to.toPath(), StandardCopyOption.REPLACE_EXISTING)
        return sum
    }

    /** The copies in [dir] left half written by a process killed in [copyIn] or [copyOut]. */
    private fun halves(dir: File): List<File> =
        listOf(dir, File(dir, DataStore.PLUGIN_DATA)).flatMap { it.listFiles().orEmpty().filter { f -> f.name.endsWith(PART) && isFile(f) } }

    private fun tooBig(f: File): Boolean = f.isFile && f.length() > MAX_BYTES

    /**
     * Whether [rel], a path read from the record, is one this class could have written there: a
     * file directly in `.signalk` or in its `plugin-config-data`, with a name [mirrored] accepts.
     * A record of an earlier version is in the folder a computer writes, so a line naming `../`
     * must not take the copy, or the deletion, anywhere else in the app's storage.
     */
    private fun safe(rel: String): Boolean {
        val parts = rel.split('/')
        val placed = parts.size == 1 || (parts.size == 2 && parts[0] == DataStore.PLUGIN_DATA)
        val name = parts.last()
        return placed && name.isNotEmpty() && name != "." && name != ".." && '\\' !in name &&
            '\u0000' !in name && mirrored(name, phone = false)
    }

    private fun isFile(f: File): Boolean = Files.isRegularFile(f.toPath(), LinkOption.NOFOLLOW_LINKS)

    private fun other(f: File): Boolean = Files.exists(f.toPath(), LinkOption.NOFOLLOW_LINKS) && !isFile(f)

    /** [f]'s SHA-256 in hex, or null when it is not there. */
    private fun digest(f: File): String? {
        if (!isFile(f)) return null
        return f.inputStream().use { it.sha256() }
    }

    /**
     * The record in [f]: by a copy's path, what it may be without the computer's doing. A line for
     * each, a digest, a tab and the path: one, or two while a sync makes the copy, [NONE] the first
     * where there was no copy before.
     */
    private fun read(f: File): Map<String, Set<String>> {
        if (!f.isFile) return emptyMap()
        return f.readLines().filter { it.indexOf('\t') > 0 && safe(it.substringAfter('\t')) }
            .groupBy({ it.substringAfter('\t') }, { it.substringBefore('\t') }).mapValues { it.value.toSet() }
    }

    private fun write(f: File, entries: Map<String, Set<String>>) {
        val text = entries.entries.joinToString("") { (rel, sums) -> sums.joinToString("") { "$it\t$rel\n" } }
        if (!f.isFile || f.readText() != text) WholeFile.write(f, text)
    }

    private fun writeReadme() {
        val f = File(root, README)
        if (f.isFile && f.readText() == readme) return
        f.writeText(readme)
    }

    companion object {
        /** Where earlier versions of the app kept the record, in [root]. */
        const val MANIFEST = ".pocketsk-copies"

        /** The records' folder, beside `.signalk`: kept out of backups with it. */
        private const val LISTS = ".pocketsk-copies"
        private const val LEAVING = ".leaving"

        /** In place of a digest: no copy. */
        private const val NONE = "-"

        /** In place of a digest: whatever is in it ([forget]). */
        private const val ANY = "*"

        /**
         * In a reset every copy on record in the app's [home] is to go, changed on a computer or
         * not, or an old `security.json` would bring the old users back once its place is chosen
         * again. [leave] deletes them: at once, or once the card that is out is back. Not those of
         * the place in use, [now], which the reset empties itself. An earlier version's record is in
         * the [phone]'s own folder.
         */
        @Throws(IOException::class)
        fun forget(home: File, now: File?, phone: File?) {
            val records = File(home, LISTS).listFiles().orEmpty().filterNot { it.name.endsWith(PART) }.associateWith { File(it.path.removeSuffix(LEAVING)) } +
                listOfNotNull(phone).associate { File(it, MANIFEST) to listFor(home, it) }.filterKeys { it.isFile }
            for ((record, list) in records) {
                if (now != null && list == listFor(home, now)) continue
                val leaving = File(list.path + LEAVING)
                WholeFile.write(leaving, record.readLines().joinToString("") { "$ANY\t${it.substringAfter('\t')}\n" })
                if (record != leaving) Files.delete(record.toPath())
            }
        }

        /** The record of [root]'s copies, a file of its own for each place, in the app's [home]. A card's path has its UUID. */
        fun listFor(home: File, root: File): File = File(File(home, LISTS), root.path.trim('/').replace('/', '_'))

        /** What the folder is, for whoever opens it on a computer. */
        const val README = "README.txt"

        internal const val PART = ".pocketsk-part"

        /** What a computer's file manager leaves behind in a folder it showed. */
        private val LITTER = setOf(".DS_Store", "Thumbs.db", "desktop.ini")

        private val OWNER_ONLY = PosixFilePermissions.fromString("rw-------")

        private const val MB = 1024L * 1024

        /** A file bigger than this directly in `.signalk` is no settings file, and is not copied every 30 s. */
        internal const val MAX_BYTES = 16 * MB

    }
}
