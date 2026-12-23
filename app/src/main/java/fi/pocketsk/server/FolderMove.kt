package fi.pocketsk.server

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.DirectoryIteratorException
import java.nio.file.DirectoryNotEmptyException
import java.nio.file.FileSystemException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/**
 * The files of a data folder on the move ([DataStore]; docs/PLAN.md §16 18): copied to the new
 * place ([copy]), and deleted at the old one once their copies stand ([empty]).
 *
 * The phone's battery can run flat and a card be pulled out at any time, so a copy gets its name
 * only once it is written out to the disk or card ([flush]), and nothing is deleted before its
 * copy and that name are. A computer can write into both folders over USB all the while, so a
 * file is deleted at the old place only as it was when it was copied, or when its like is at the
 * new one, and only once nobody has written to it for a while ([Inbox.SETTLE_MS]): a transfer that
 * pauses goes on into a file that is deleted, and is told to the computer as done. What was added
 * or changed since is brought along; what is still being written, has no room or cannot be read
 * stays where it is for the next start, and stops nothing else.
 *
 * Where both places have a file of one name with other contents, the newer keeps the name and the
 * other is kept beside it as `<name>.older`. An SQLite database and its journals are one file in
 * several ([JOURNALS]) and are copied, compared, named and deleted together: a journal beside
 * another database is played into it, and ruins it.
 *
 * Plain java.nio, so it is unit-tested on the host's file system. Blocking, and long: gigabytes of
 * charts, or hundreds of thousands of small tiles.
 */
internal class FolderMove(
    private val note: (String) -> Unit,
    /** The bytes free on the volume of a folder. */
    private val free: (File) -> Long,
    private val now: () -> Long,
    /** Has these files, and the names given on their volumes so far, on the disk or card itself when it returns; throws when one could not be written. */
    private val flush: (Sequence<File>) -> Unit,
    /** How many times the server has been started with its data in place, so far. */
    private val starts: Int,
    private val pause: (Long) -> Unit,
    /** Whether a link leads to a file that stays on the phone, for nobody to find on a card. */
    private val staysHere: (Path) -> Boolean,
) {
    /** A file or folder that cannot be read: it alone, on a worn card, or its card is going. */
    class Unreadable(what: File, cause: IOException?) :
        IOException("$what cannot be read: ${(cause as? FileSystemException)?.reason ?: cause?.message}", cause)

    class NoRoom(what: String) : IOException(what)

    /** What a file was like when it was looked at, so a later look says whether anyone has written to it since. */
    data class Look(val size: Long, val modified: Long, val changed: Long)

    /** A file, or an SQLite database with those of its [JOURNALS] it has, by its path under the folder. */
    class Item(val key: String, val journals: List<String>)

    /** An [Item] as it was, its journals in the order of [JOURNALS]. */
    data class State(val file: Look, val journals: List<Look?>) {
        val bytes: Long get() = file.size + journals.sumOf { it?.size ?: 0 }

        /**
         * Whether nobody has written to it by a [later] look, going by its size and time alone, to
         * [step] ms: a card taken out and put back may round its times, and forgets when a file
         * changed. A journal gone since is what a deletion cut short leaves ([deleteItem]).
         */
        fun like(later: State, step: Long = TIME_STEP_MS): Boolean = (journals + file).zip(later.journals + later.file).all { (a, b) ->
            b == null || (a != null && a.size == b.size && abs(a.modified - b.modified) <= TimeUnit.MILLISECONDS.toNanos(step))
        }
    }

    /** A file with a copy: as it was just before, the copy's path where that is another than its own, and whether this move [made] it. */
    class Copied(val state: State, val name: String?, val made: Boolean)

    private val buffer = ByteArray(BUFFER)
    private val other = ByteArray(BUFFER)

    /**
     * [from]'s files, folder [rel] of the server's data, copied to [to]. A file [to] already has,
     * byte for byte, is not copied again, so a move that was cut short after its copy needs neither
     * the time nor the room twice. Files only, their times kept where the file system can: a card's
     * has no owners or modes to copy, and a link inside a data folder is copied as the file it
     * leads to (a FAT card cannot hold one). [written] is called once the copy is whole and written
     * out, just before it gets its name. Returns what stands at [to] of [from], by its path, once
     * its names there are written out too, and leaves a list of it in [from] ([copiedFrom]).
     *
     * Throws [IOException] with [from] untouched: where there is no room ([NoRoom]), before
     * anything is written; when a file cannot be written; and when one cannot be read
     * ([Unreadable]), unless [lenient], for a second try: then it is left out, for [empty] to find
     * it without a copy.
     */
    @Throws(IOException::class)
    fun copy(from: File, to: File, rel: String, lenient: Boolean, written: () -> Unit): Map<String, Copied> {
        if (to.isThere && !to.isRealDirectory) throw IOException("cannot make $to")
        // An earlier move's list, which came to nothing, says what is not so.
        FileTree.deleteQuietly(File(from, COPIED_LIST))
        val copied = HashMap<String, Copied>()
        val folders = mutableListOf<String>()
        val wanted = mutableListOf<Item>()
        val beside = Beside()
        var size = 0L
        fun unread(e: IOException) {
            if (!lenient || !from.isRealDirectory) throw e
            note("$rel: left in $from: ${e.message}")
        }
        walk(from, folder = { folders += it }, unread = ::unread) { item, file, attrs ->
            when {
                copies(file, attrs) -> try {
                    val state = state(file, item)
                    val twin = twin(file, state, File(to, item.key), beside)
                    if (twin != null) {
                        copied[item.key] = Copied(state, nameIn(to, twin, item.key), made = false)
                    } else {
                        wanted += item
                        size += state.bytes
                    }
                } catch (e: NoSuchFileException) {
                    // Deleted by a computer since it was listed; or its card went.
                    if (!from.isRealDirectory) throw e
                } catch (e: IOException) {
                    unread(e)
                }
                attrs.isSymbolicLink && file.isFile -> note("$rel: left out $file, a link to a file that stays on the phone")
                else -> note("$rel: left out $file, which is not a file")
            }
        }
        if (wanted.isNotEmpty()) lack(to, size)?.let { throw NoRoom("$rel needs $it") }
        // One written to meanwhile is left to [empty] too.
        val staging = stage(from, to, wanted, folders, copied) { _, e -> if (e is Unreadable) unread(e) else if (e != null) throw e }
        written()
        val kept = mutableListOf<String>()
        // Deleted by a computer meanwhile, the copy or the folder it goes to: that one is made again. Or the card went.
        land(staging, to, wanted, folders, copied, kept, beside) { _, e -> if (e !is NoSuchFileException || !to.isRealDirectory) throw e }
        flushNames(to, copied)
        sayKept(rel, kept)
        // A computer sees the copy too, and may have thought it no use: one that is gone is made again.
        copied.entries.removeAll { (key, c) -> !stands(c.state, at(to, key, c)) }
        remember(from, to, copied)
        return copied
    }

    /**
     * Empties [old], what the server no longer uses of its folder [rel], whose files are at [dest]
     * now: a file is deleted when it is as it was when it was [copied], or its like is at [dest].
     * Any other was written since, or never copied, and is taken along first; by its name alone
     * where both are on the [sameVolume]. [old] has its name aside already ([DataStore.MOVED]), so
     * nothing finds its way into it any more but a write that was under way. What cannot be taken
     * along now stays there, each file for itself.
     *
     * [shared] when a computer can write to [old], over USB: then a file written in the last half
     * minute may still be, and stays. [fresh] in the move that made the copies, before the server
     * has had a hand on them: then the list of them, and the link the server finds them by, which
     * [DataStore] has just put in place, are written out before the first file is deleted; and
     * those written just before the move, as the server stopped, are waited for.
     */
    @Throws(IOException::class)
    fun empty(old: File, dest: File, rel: String, copied: Map<String, Copied>, fresh: Boolean, shared: Boolean, sameVolume: Boolean = false) {
        if (fresh) flush(sequenceOf(File(old, COPIED_LIST)))
        val settled = lookThrough(old, dest, rel, copied, fresh, shared, sameVolume, waits = fresh)
        if (settled == 0L) return
        pause(settled)
        lookThrough(old, dest, rel, copied, fresh, shared, sameVolume, waits = false)
    }

    /** Looks through [old] once for [empty]. Returns the ms until the last file written lately has settled, 0 when none is waited for ([waits]). */
    private fun lookThrough(old: File, dest: File, rel: String, copied: Map<String, Copied>, fresh: Boolean, shared: Boolean, sameVolume: Boolean, waits: Boolean): Long {
        val renamed = mutableListOf<Item>()
        val wanted = mutableListOf<Item>()
        val doubles = mutableListOf<Item>()
        val good = HashMap<String, Copied>()
        val beside = Beside()
        // Of a card that takes no writes nothing can be deleted: what is not at the new place, by
        // its name and size, is fetched, and the rest not read through at every start.
        val writable = Files.isWritable(old.toPath())
        var settled = 0L
        var size = 0L
        var left = 0
        var why: String? = null
        fun leave(files: Int, reason: String) {
            left += files
            if (why == null) why = reason
        }
        fun leave(item: Item, e: IOException) = leave(1, "${item.key}: ${e.message ?: e}")
        walk(old, folder = {}, unread = { e -> leave(1, e.message ?: "$e") }) { item, file, attrs ->
            try {
                // Left out of the copy, and said so then.
                if (!copies(file, attrs)) return@walk Files.delete(file.toPath())
                val state = state(file, item)
                val age = abs(now() - writtenAt(file, item.journals))
                if (shared && age < Inbox.SETTLE_MS) {
                    if (waits) settled = maxOf(settled, Inbox.SETTLE_MS - age) else leave(1, "${item.key} may still be being written")
                    return@walk
                }
                val ours = copied[item.key]
                if (ours != null && (if (fresh) ours.state == state else ours.state.like(state))) return@walk deleteItem(file, item.journals)
                val twin = twin(file, state, File(dest, item.key), beside, bytes = writable)
                when {
                    twin != null && !writable -> leave(1, "it takes no writes")
                    twin != null -> {
                        doubles += item
                        good[item.key] = Copied(state, nameIn(dest, twin, item.key), made = false)
                    }
                    // A database is copied even so: it and its journal cannot be renamed in one step.
                    sameVolume && item.journals.isEmpty() && attrs.isRegularFile -> renamed += item
                    else -> {
                        wanted += item
                        size += state.bytes
                    }
                }
            } catch (e: IOException) {
                leave(item, e)
            }
        }
        val kept = mutableListOf<String>()
        val brought = mutableListOf<String>()
        for (item in renamed) {
            try {
                put(File(old, item.key), item.journals, dest, item.key, kept, beside)
                brought += item.key
            } catch (e: IOException) {
                leave(item, e)
            }
        }
        val lack = if (wanted.isEmpty()) null else lack(dest, size)
        if (lack != null) {
            // All of it or nothing: a folder in halves, and the phone full, help nobody.
            leave(wanted.size, "it needs $lack")
            wanted.clear()
        }
        if (wanted.isNotEmpty()) {
            val made = HashMap<String, Copied>()
            val staging = stage(old, dest, wanted, emptyList(), made) { item, e -> if (e == null) leave(1, "${item.key} may still be being written") else leave(item, e) }
            // A copy made of one before it was written to, and not touched since: of no use beside the new one.
            for (key in made.keys) copied[key]?.takeIf { asMade(it, at(dest, key, it)) }?.let { deleteItem(at(dest, key, it), JOURNALS) }
            land(staging, dest, wanted, emptyList(), made, kept, beside, ::leave)
            brought += made.keys
            good += made
        }
        if (good.isNotEmpty()) {
            flushNames(dest, good)
            for (item in doubles + wanted) {
                val c = good[item.key] ?: continue
                val file = File(old, item.key)
                try {
                    if (stands(c.state, at(dest, item.key, c)) && c.state == stateNow(file, item)) deleteItem(file, item.journals) else leave(1, "${item.key} changed meanwhile")
                } catch (e: IOException) {
                    leave(item, e)
                }
            }
        }
        if (left == 0 && settled == 0L) forget(old)
        prune(old)
        say("$rel: brought along from $old", brought)
        sayKept(rel, kept)
        if (left > 0) note("$rel: $left files stay in $old until the next start: $why")
        return settled
    }

    /**
     * Writes what was [copied] from [old] to [dest] into [old], once it all stands there. Were the
     * emptying of [old] cut short, and the server run before the rest is looked through, what is
     * left would else be taken for files it has not got, and those deleted there since come back.
     */
    private fun remember(old: File, dest: File, copied: Map<String, Copied>) {
        val list = File(old, COPIED_LIST)
        try {
            DataOutputStream(list.outputStream().buffered()).use { out ->
                out.writeUTF(dest.canonicalPath)
                out.writeInt(starts)
                for ((key, c) in copied) {
                    out.writeUTF(key)
                    out.writeUTF(c.name.orEmpty())
                    for (l in listOf(c.state.file) + c.state.journals) {
                        out.writeBoolean(l != null)
                        if (l != null) for (n in listOf(l.size, l.modified, l.changed)) out.writeLong(n)
                    }
                }
                out.writeUTF("")
            }
        } catch (_: IOException) {
            // A full card, or one giving up, which is what many a move is for: it is emptied all the
            // same, and without the list what is left of it is compared.
            FileTree.deleteQuietly(list)
        }
    }

    /**
     * What an earlier move copied from [old], when its copies are at [dest], where the server's
     * folder is now: a list of copies on a card that is out of reach, or wiped since, says nothing
     * of the files here, which may be the last there are. Nothing either where the list did not
     * come to its end. A copy that is not there any more was deleted by the server, or its owner,
     * when the server has been started since; else something else became of it, and it is made again.
     */
    fun copiedFrom(old: File, dest: File): Map<String, Copied> = try {
        DataInputStream(File(old, COPIED_LIST).inputStream().buffered()).use { input ->
            val copied = HashMap<String, Copied>()
            fun look() = if (input.readBoolean()) Look(input.readLong(), input.readLong(), input.readLong()) else null
            if (input.readUTF() != dest.canonicalPath) return@use emptyMap()
            val used = starts > input.readInt()
            while (true) {
                val key = input.readUTF()
                if (key.isEmpty()) break
                val name = input.readUTF().ifEmpty { null }
                val file = look() ?: throw IOException("no file for $key")
                copied[key] = Copied(State(file, JOURNALS.map { look() }.takeIf { l -> l.any { it != null } } ?: NO_JOURNALS), name, made = false)
            }
            if (!used) copied.entries.removeAll { (key, c) -> !stands(c.state, at(dest, key, c)) }
            val one = copied.entries.firstOrNull { (key, c) -> at(dest, key, c).isRealFile } ?: return@use emptyMap()
            // The move may have been cut short before the server's link to them was written out.
            flush(sequenceOf(at(dest, one.key, one.value)))
            copied
        }
    } catch (_: IOException) {
        emptyMap()
    }

    /** Whether [old] has a list of what was copied from it: then every copy has had its name, written out. */
    fun listed(old: File): Boolean = File(old, COPIED_LIST).isRealFile

    /** [old] is no folder moved from any more: the list of what was copied from it goes. */
    fun forget(old: File) {
        Files.deleteIfExists(File(old, COPIED_LIST).toPath())
    }

    /** Whether [file] is copied: one of its own, or a link as the file it leads to, unless that stays on the phone. */
    private fun copies(file: File, attrs: BasicFileAttributes): Boolean =
        attrs.isRegularFile || (attrs.isSymbolicLink && file.isFile && !staysHere(file.toPath()))

    /**
     * [items] of [from] copied into a folder beside [to] ([DataStore.PARTIAL]) with its [folders],
     * and written out; in [copied] as each was just before. What to do about one that cannot be
     * copied is for [failed] to say, told without an exception of one written to meanwhile.
     */
    private fun stage(from: File, to: File, items: List<Item>, folders: List<String>, copied: MutableMap<String, Copied>, failed: (Item, IOException?) -> Unit): File {
        val dir = File(to.path + DataStore.PARTIAL)
        FileTree.delete(dir)
        try {
            Files.createDirectories(dir.toPath())
            for (key in folders) Files.createDirectories(File(dir, key).toPath())
            for (item in items) {
                val file = File(from, item.key)
                // On a card that takes `Bay` and `bay` for one name, the second is there already.
                val part = File(dir, item.key).let { if (it.isThere) unused(it, OLDER) else it }
                try {
                    if (folders.isEmpty()) Files.createDirectories(part.parentFile!!.toPath())
                    val state = state(file, item)
                    copyItem(file, item.journals, part)
                    if (state.like(state(file, item), step = 0)) {
                        copied[item.key] = Copied(state, nameIn(dir, part, item.key), made = true)
                    } else {
                        // Half of the old and half of the new.
                        deleteItem(part, JOURNALS)
                        failed(item, null)
                    }
                } catch (e: IOException) {
                    // Half a file must not be taken for a whole one.
                    deleteItem(part, JOURNALS)
                    // Deleted by a computer since it was listed: nothing to take along. Or its card went.
                    if (e !is NoSuchFileException) failed(item, e) else if (!from.isRealDirectory || !dir.isRealDirectory) throw e
                }
            }
            flush(items.asSequence().flatMap { item -> copied[item.key]?.let { filesOf(dir, item.key, it) }.orEmpty() })
        } catch (e: IOException) {
            // Half a copy would only take room, from the server too.
            FileTree.deleteQuietly(dir)
            throw e
        }
        return dir
    }

    /**
     * The files [stage]d in [dir] put in place in [to], or [dir] made it whole; [copied] follows a
     * file that gets another name, told in [kept], and forgets one that [failed] to get any.
     */
    private fun land(dir: File, to: File, items: List<Item>, folders: List<String>, copied: MutableMap<String, Copied>, kept: MutableList<String>, beside: Beside, failed: (Item, IOException) -> Unit) {
        if (to.isRealDirectory && to.list()?.isEmpty() == true) {
            try {
                Files.delete(to.toPath())
            } catch (_: DirectoryNotEmptyException) {
                // A computer has just put something there.
            }
        }
        if (!to.isThere) {
            Files.move(dir.toPath(), to.toPath())
            return
        }
        for (key in folders) folderIn(to, key)
        for (item in items) {
            val c = copied[item.key] ?: continue
            copied -= item.key
            try {
                val name = nameIn(to, put(at(dir, item.key, c), item.journals, to, c.name ?: item.key, kept, beside), item.key)
                copied[item.key] = Copied(c.state, name, made = true)
            } catch (e: IOException) {
                failed(item, e)
            }
        }
        FileTree.delete(dir)
    }

    /**
     * [part], a file with its [journals], put at [key] in [dest], or beside it: of two files of one
     * name the newer keeps it, since that is the one the server or the owner wrote last, and the
     * other is kept as [OLDER], told in [kept]. Returns where [part] is.
     */
    private fun put(part: File, journals: List<String>, dest: File, key: String, kept: MutableList<String>, beside: Beside): File {
        val target = File(folderIn(dest, key.substringBeforeLast('/', "")), key.substringAfterLast('/'))
        // A journal without its database is what a rename cut short left: never beside another one.
        if (!target.isThere) for (j in JOURNALS) File(target.path + j).let { if (it.isRealFile) rename(it, unused(it, OLDER)) }
        // Nor one alone where there is a database of its name.
        val alone = JOURNALS.any { target.name.endsWith(it) && File(target.path.removeSuffix(it)).isRealFile }
        if (!target.isThere && !alone) {
            moveItem(part, journals, target)
            return target
        }
        val other = unused(target, OLDER)
        kept += other.relativeTo(dest).path
        beside.add(other)
        // An empty one is what a cut leaves of a file, and never the one to keep the name.
        val newer = if ((part.length() == 0L) != (target.length() == 0L)) target.length() == 0L else writtenAt(part, journals) > writtenAt(target, JOURNALS) + TIME_STEP_MS
        if (!alone && target.isRealFile && newer) {
            moveItem(target, JOURNALS, other)
            moveItem(part, journals, target)
            return target
        }
        moveItem(part, journals, other)
        return other
    }

    /** The folder [path] in [dest], made if need be; where a file has the name of one on the way, beside it. */
    private fun folderIn(dest: File, path: String): File {
        var dir = dest
        for (name in path.split('/')) {
            if (name.isEmpty()) continue
            val f = File(dir, name)
            dir = when {
                !f.isThere || f.isRealDirectory -> f
                File(f.path + OLDER).isRealDirectory -> File(f.path + OLDER)
                else -> unused(f, OLDER)
            }
            if (!dir.isRealDirectory) Files.createDirectory(dir.toPath())
        }
        return dir
    }

    /**
     * The file at [target], or kept beside it, that holds what [file] does, byte for byte, and
     * whose journals hold what its do; null for none. An empty journal says nothing, and `-shm` is
     * made again from the others. One that cannot be read is no like of any other. By their sizes
     * alone without [bytes].
     */
    private fun twin(file: File, state: State, target: File, beside: Beside, bytes: Boolean = true): File? {
        fun same(f: File, look: Look, other: File) = other.isRealFile && other.length() == look.size && (!bytes || sameBytes(f.toPath(), other.toPath()))
        fun like(other: File) = same(file, state.file, other) && JOURNALS.indices.all { i ->
            val look = state.journals[i]
            look == null || look.size == 0L || JOURNALS[i] == SHM || same(File(file.path + JOURNALS[i]), look, File(other.path + JOURNALS[i]))
        }
        return if (like(target)) target else beside.of(target).firstOrNull(::like)
    }

    /**
     * The files kept beside others ([OLDER], or as earlier versions named them) in the folder
     * looked at last, by the name of the one each is beside: a folder of thousands is listed once,
     * not once for each of its files.
     */
    private class Beside {
        private var dir: File? = null
        private val names = HashMap<String, MutableList<String>>()

        fun of(target: File): List<File> {
            val parent = target.parentFile ?: return emptyList()
            if (parent != dir) {
                dir = parent
                names.clear()
                parent.list().orEmpty().forEach(::add)
            }
            return names[target.name].orEmpty().map { File(parent, it) }
        }

        fun add(file: File) {
            if (file.parentFile == dir) add(file.name)
        }

        private fun add(name: String) {
            val at = maxOf(name.lastIndexOf(OLDER), name.lastIndexOf(FROM_PHONE))
            if (at > 0 && JOURNALS.none { name.endsWith(it) }) names.getOrPut(name.substring(0, at)) { mutableListOf() } += name
        }
    }

    private fun sameBytes(a: Path, b: Path): Boolean = try {
        Files.newInputStream(a).use { x ->
            Files.newInputStream(b).use { y ->
                var same: Boolean
                var n: Int
                do {
                    n = fill(x, buffer)
                    same = fill(y, other) == n && buffer.contentEquals(other)
                } while (same && n == BUFFER)
                same
            }
        }
    } catch (_: IOException) {
        false
    }

    /** Reads into [buf] until it is full or [input] ends, the rest of it zeros then; how many bytes it got. */
    private fun fill(input: InputStream, buf: ByteArray): Int {
        var n = 0
        while (n < buf.size) {
            val r = input.read(buf, n, buf.size - n)
            if (r < 0) break
            n += r
        }
        buf.fill(0, n)
        return n
    }

    private fun state(file: File, item: Item) = reading(file) {
        State(
            look(file.toPath()),
            if (item.journals.isEmpty()) NO_JOURNALS else JOURNALS.map { if (it in item.journals) look(File(file.path + it).toPath()) else null },
        )
    }

    /** [state], or null for a file that is gone. */
    private fun stateNow(file: File, item: Item): State? = try {
        state(file, item)
    } catch (_: NoSuchFileException) {
        null
    }

    /**
     * [file] as it is now: its size, when it was written, and when anything about it changed,
     * which no program can set back as it can the time it was written. The last is not on every
     * file system, and one that tells it wrongly costs a comparison of the files, not a file.
     */
    private fun look(file: Path): Look = try {
        val a = Files.readAttributes(file, "unix:size,lastModifiedTime,ctime")
        Look(a["size"] as Long, nanos(a["lastModifiedTime"]), nanos(a["ctime"]))
    } catch (_: UnsupportedOperationException) {
        plainLook(file)
    } catch (_: IllegalArgumentException) {
        plainLook(file)
    }

    private fun plainLook(file: Path): Look = Files.readAttributes(file, BasicFileAttributes::class.java).let { Look(it.size(), nanos(it.lastModifiedTime()), 0) }

    private fun nanos(time: Any?): Long = (time as FileTime).to(TimeUnit.NANOSECONDS)

    /** When [file] or one of its [journals] was last written: a database's own file waits for its journal. Reading one touches `-shm`. */
    private fun writtenAt(file: File, journals: List<String>): Long =
        maxOf(file.lastModified(), journals.filter { it != SHM }.maxOfOrNull { File(file.path + it).lastModified() } ?: 0)

    /** Whether [copy] is there, as long as what it was made from. */
    private fun stands(state: State, copy: File): Boolean = copy.isRealFile && copy.length() == state.file.size &&
        JOURNALS.indices.all { i -> state.journals[i].let { it == null || it.size == 0L || JOURNALS[i] == SHM || File(copy.path + JOURNALS[i]).length() == it.size } }

    /** Whether [copy] is as this move made it, by its size and time. */
    private fun asMade(c: Copied, copy: File): Boolean = copy.isRealFile &&
        c.state.file.let { it.size == copy.length() && abs(TimeUnit.NANOSECONDS.toMillis(it.modified) - copy.lastModified()) <= TIME_STEP_MS }

    private fun at(folder: File, key: String, c: Copied) = File(folder, c.name ?: key)

    /** The copy [c] of [key] in [folder], and its journals. */
    private fun filesOf(folder: File, key: String, c: Copied): Sequence<File> {
        val file = at(folder, key, c)
        return sequenceOf(file) + JOURNALS.indices.asSequence().filter { c.state.journals[it] != null }.map { File(file.path + JOURNALS[it]) }
    }

    /**
     * Has the names the files [copied] got in [folder] written out, for which any one of them will
     * do, and those that were there before, which nobody has written out for us: the old ones are
     * let go of for them.
     */
    private fun flushNames(folder: File, copied: Map<String, Copied>) {
        val (made, there) = copied.asSequence().partition { it.value.made }
        flush((there.asSequence() + made.asSequence().take(1)).flatMap { (key, c) -> filesOf(folder, key, c) })
    }

    /** [file]'s path in [folder], for [Copied.name]: null where it is [key]. */
    private fun nameIn(folder: File, file: File, key: String): String? = file.path.substring(folder.path.length + 1).takeIf { it != key }

    /** What [size] bytes lack of room on [to]'s volume, in words; null when there is enough. */
    private fun lack(to: File, size: Long): String? {
        val room = free(to.parentFile ?: to)
        return if (room < size + MARGIN) "${size / MB} MB, and there are ${room / MB} MB free where it goes" else null
    }

    /**
     * Every folder in [top] and every file, by its path under it, a database once for itself and
     * its journals; links are visited as links. A folder's own files come before the folders in
     * it. One that cannot be read is never an empty one: [unread] says what to do about it, and
     * [top] itself, whose card may be going, is an error. What is deleted meanwhile is passed over.
     */
    private fun walk(top: File, path: String = "", folder: (String) -> Unit, unread: (IOException) -> Unit, visit: (Item, File, BasicFileAttributes) -> Unit) {
        val dir = if (path.isEmpty()) top else File(top, path)
        val names = try {
            Files.newDirectoryStream(dir.toPath()).use { d -> d.mapTo(ArrayList()) { it.fileName.toString() } }
        } catch (e: NoSuchFileException) {
            if (path.isEmpty() || !top.isRealDirectory) throw e
            return
        } catch (e: IOException) {
            return cannotRead(dir, e, top, unread)
        } catch (e: DirectoryIteratorException) {
            return cannotRead(dir, e.cause, top, unread)
        }
        names.sort()
        folder(path)
        val journals = names.filterTo(HashSet()) { n -> JOURNALS.any { n.endsWith(it) } && File(dir, n).isRealFile }
        val folders = mutableListOf<String>()
        for (name in names) {
            if (path.isEmpty() && name == COPIED_LIST) continue
            val file = File(dir, name)
            val attrs = try {
                Files.readAttributes(file.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
            } catch (_: NoSuchFileException) {
                if ('\uFFFD' in name) note("left out $file, whose name cannot be read")
                continue
            } catch (e: IOException) {
                cannotRead(file, e, top, unread)
                continue
            }
            val key = if (path.isEmpty()) name else "$path/$name"
            when {
                attrs.isDirectory -> folders += key
                name !in journals -> visit(Item(key, if (journals.isEmpty()) emptyList() else JOURNALS.filter { name + it in journals }), file, attrs)
                // With its database, unless that is gone, or is a journal itself by its name.
                JOURNALS.none { name.endsWith(it) && name.removeSuffix(it).let { n -> n !in journals && File(dir, n).isRealFile } } -> visit(Item(key, emptyList()), file, attrs)
            }
        }
        for (key in folders) walk(top, key, folder, unread, visit)
    }

    private fun cannotRead(what: File, e: IOException?, top: File, unread: (IOException) -> Unit) {
        val error = Unreadable(what, e)
        if (what == top || !top.isRealDirectory) throw error
        unread(error)
    }

    /** Deletes the folders in [dir] that are empty, itself among them. */
    private fun prune(dir: File) {
        for (f in dir.listFiles().orEmpty()) if (f.isRealDirectory) prune(f)
        try {
            Files.deleteIfExists(dir.toPath())
        } catch (_: IOException) {
            // What is left in it, or came in since it was listed; or it cannot be deleted.
        }
    }

    private fun copyItem(file: File, journals: List<String>, to: File) {
        for (j in listOf("") + journals) {
            val out = File(to.path + j)
            copyFile(File(file.path + j), out)
            // A FAT card keeps times to two seconds and may refuse some: the copy stands without.
            out.setLastModified(File(file.path + j).lastModified())
        }
    }

    /** By hand, to tell a file that cannot be read ([Unreadable]) from a card that takes no more. */
    private fun copyFile(from: File, to: File) {
        reading(from) { Files.newInputStream(from.toPath()) }.use { input ->
            Files.newOutputStream(to.toPath(), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE).use { out ->
                while (true) {
                    val n = reading(from) { input.read(buffer) }
                    if (n < 0) break
                    out.write(buffer, 0, n)
                }
            }
        }
    }

    private inline fun <T> reading(file: File, read: () -> T): T = try {
        read()
    } catch (e: NoSuchFileException) {
        throw e
    } catch (e: IOException) {
        throw Unreadable(file, e)
    }

    /** The journals first: a database is never seen without them, and a journal left alone is put aside ([put]). */
    private fun moveItem(file: File, journals: List<String>, to: File) {
        for (j in journals) File(file.path + j).let { if (it.isRealFile) rename(it, File(to.path + j)) }
        rename(file, to)
    }

    private fun rename(from: File, to: File) {
        Files.move(from.toPath(), to.toPath())
    }

    /** The database last, so what a deletion cut short leaves is one, and not a journal of none. */
    private fun deleteItem(file: File, journals: List<String>) {
        for (j in journals + "") Files.deleteIfExists(File(file.path + j).toPath())
    }

    private fun sayKept(rel: String, names: List<String>) = say("$rel had files of the same name in both places; the newer ones are used, the others are", names)

    /** [what] and the first of [names], in one line, however many there are; nothing for none. */
    private fun say(what: String, names: List<String>) {
        if (names.isNotEmpty()) note("$what: " + names.take(NAMES_SAID).joinToString() + if (names.size > NAMES_SAID) " and ${names.size - NAMES_SAID} more" else "")
    }

    companion object {
        /** In a folder moved away from: what was copied from it ([remember]). */
        private const val COPIED_LIST = ".pocketsk-copied"

        /** Of two files of one name, the one written earlier; and what the versions before this called the phone's. */
        private const val OLDER = ".older"
        private const val FROM_PHONE = ".from-phone"

        private const val SHM = "-shm"

        /** What SQLite writes beside a database: of no use without it, and the ruin of another one. */
        val JOURNALS = listOf("-journal", "-wal", SHM)
        private val NO_JOURNALS: List<Look?> = JOURNALS.map { null }

        private const val BUFFER = 64 * 1024
        private const val NAMES_SAID = 5

        /** What a FAT card's times are rounded to: closer than this, neither file is the newer. */
        private const val TIME_STEP_MS = 2_000L
        private const val MB = 1024L * 1024

        /** Room kept free on the volume a folder is copied to, for the server's own writes after it. */
        private const val MARGIN = 64 * MB

        /** The longest name a file system takes, less what a journal's or a number adds to it. */
        private const val MAX_NAME = 255 - 16

        /**
         * The first name free for [f] with [suffix], for a database's journals too: `charts.moved`,
         * `charts.moved-2`. Of a name as long as they get, only as much as leaves room for it, and
         * never half an emoji, which no file can be called.
         */
        fun unused(f: File, suffix: String): File {
            var name = f.name
            while (name.toByteArray().size + suffix.length > MAX_NAME) name = name.substring(0, name.offsetByCodePoints(name.length, -1))
            var n = 1
            while (true) {
                val free = File(f.parentFile, name + suffix + if (n == 1) "" else "-$n")
                if (!free.isThere && JOURNALS.none { File(free.path + it).isThere }) return free
                n++
            }
        }
    }
}
