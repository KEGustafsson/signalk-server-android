package fi.pocketsk.node

import java.io.DataInputStream
import java.io.EOFException
import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.GZIPInputStream

/**
 * Unpacks the gzip-compressed tar archives this app ships, npm first of all (`npm pack` output,
 * as published on the registry).
 *
 * Written here rather than taken from a library, because the platform has no tar reader and the
 * format the npm registry serves is small: ustar headers, regular files and directories, with
 * the pax and GNU long-name records some packers emit for paths over 100 bytes. Anything else
 * (links, devices, FIFOs) is refused rather than skipped, so an archive that needs it fails
 * loudly instead of unpacking into something half there. Every path is checked to stay inside
 * the destination, because an entry named `../../shared_prefs/x.xml` would otherwise write over
 * the app's own state.
 *
 * It also looks into a package the owner picked, before anything makes room for it ([look]).
 */
object Tar {

    /** A malformed or unsupported archive; the message names the entry. */
    class TarException(message: String) : IOException(message)

    /**
     * Unpacks the gzip-compressed tar read from [input] into [dest], dropping the first
     * [stripComponents] path segments of every entry (npm's tarballs put everything under
     * `package/`). Entries that are nothing once stripped are skipped. Returns the number of
     * files written. [dest] is created if missing; the caller decides what to do with a partly
     * written [dest] when this throws.
     */
    fun extractTgz(input: InputStream, dest: File, stripComponents: Int = 0): Int =
        extract(GZIPInputStream(input, BUFFER), dest, stripComponents)

    /** As [extractTgz], for an uncompressed tar stream. */
    fun extract(input: InputStream, dest: File, stripComponents: Int = 0): Int {
        require(stripComponents >= 0) { "stripComponents must not be negative" }
        val root = dest.canonicalFile.apply { mkdirs() }
        var files = 0
        entries(DataInputStream(input)) { data, type, name, size, header ->
            if (type != FILE && type != FILE_OLD && type != DIRECTORY) throw TarException("$name: entry type '$type' is not supported")
            val target = resolve(root, name, stripComponents)
            if (type == DIRECTORY) {
                target?.mkdirs()
                skip(data, size)
            } else if (target == null) {
                skip(data, size)
            } else {
                target.parentFile?.mkdirs()
                target.outputStream().use { out -> copy(data, out, size) }
                skipPadding(data, size)
                val mode = octal(header, MODE_OFFSET, MODE_LENGTH, "mode")
                if ((mode and EXEC_BITS) != 0L) target.setExecutable(true)
                files++
            }
        }
        return files
    }

    /**
     * Looks into the package in the gzip-compressed tar read from [input] for the files at [paths]
     * in it: those it holds, with their text, which is left empty for one over a megabyte, and for
     * all without [text], when it only matters that they are there. As npm does, the first part of every name is dropped, whatever it is (`package/` in npm's own). Reads
     * [input] to its end and writes nothing, so an archive that is cut off or damaged throws an
     * [IOException] here, before anyone counts on it, and so does one that unpacks to more than
     * [limit] bytes, which no package does.
     */
    fun look(input: InputStream, paths: Set<String>, text: Boolean = true, limit: Long = MAX_UNPACKED): Map<String, String> {
        val unzipped = Limited(GZIPInputStream(input, BUFFER), limit)
        val found = mutableMapOf<String, String>()
        entries(DataInputStream(unzipped)) { data, type, name, size, _ ->
            val path = name.split('/').drop(1).filter { it.isNotEmpty() && it != "." }.joinToString("/")
            val asked = (type == FILE || type == FILE_OLD) && path in paths
            if (asked && text && size <= MAX_TEXT) {
                found[path] = String(ByteArray(size.toInt()).also { data.readFully(it) }, Charsets.UTF_8)
                skipPadding(data, size)
            } else {
                if (asked) found[path] = ""
                skip(data, size)
            }
        }
        // The checksum of it all comes last.
        val rest = ByteArray(BUFFER)
        do {
            val n = unzipped.read(rest)
        } while (n >= 0)
        return found
    }

    /** [input], which fails once more than [limit] bytes came out of it: a small gzip file can unpack without end. */
    private class Limited(input: InputStream, private val limit: Long) : FilterInputStream(input) {
        private var count = 0L

        override fun read(): Int = super.read().also { if (it >= 0) counted(1) }

        override fun read(b: ByteArray, off: Int, len: Int): Int = super.read(b, off, len).also { if (it > 0) counted(it) }

        private fun counted(n: Int) {
            count += n
            if (count > limit) throw TarException("archive unpacks to more than $limit bytes")
        }
    }

    /**
     * Goes through the archive in [data], handing [onEntry] each entry's type, its whole name, its
     * size and its header, with [data] at its contents, which it reads or skips, padding included.
     * The records that carry a long name, or the size again, are read here.
     */
    private fun entries(data: DataInputStream, onEntry: (DataInputStream, Char, String, Long, ByteArray) -> Unit) {
        val header = ByteArray(BLOCK)
        var longName: String? = null
        var longSize: Long? = null
        while (true) {
            if (!readBlock(data, header)) throw TarException("archive ends without an end-of-archive block")
            if (header.all { it == 0.toByte() }) return
            verifyChecksum(header)
            val type = header[TYPE_OFFSET].toInt().toChar()
            val size = octal(header, SIZE_OFFSET, SIZE_LENGTH, "size")
            val headerName = nameOf(header)
            when (type) {
                PAX, GNU_LONG_NAME -> {
                    if (size > MAX_METADATA) throw TarException("$headerName: a ${size}-byte name record is not a name")
                    val body = ByteArray(size.toInt()).also { data.readFully(it) }
                    skipPadding(data, size)
                    if (type == PAX) {
                        val records = pax(body)
                        records["path"]?.let { longName = it }
                        records["size"]?.let { longSize = it.toLongOrNull()?.takeIf { n -> n >= 0 } ?: throw TarException("$headerName: size '$it' is no size") }
                    } else {
                        longName = cString(body, 0, body.size)
                    }
                }
                PAX_GLOBAL -> skip(data, size)
                else -> {
                    val name = longName ?: headerName
                    val realSize = longSize ?: size
                    longName = null
                    longSize = null
                    onEntry(data, type, name, realSize, header)
                }
            }
        }
    }

    /**
     * Where [name] goes under [root] once [strip] leading segments are dropped, or null when
     * nothing is left of it. Throws for any name that would land outside [root].
     */
    internal fun resolve(root: File, name: String, strip: Int): File? {
        if (name.startsWith("/") || name.contains('\u0000')) throw TarException("$name: absolute or malformed path")
        val parts = name.split('/').filter { it.isNotEmpty() && it != "." }
        if (parts.any { it == ".." }) throw TarException("$name: path leaves the destination")
        if (parts.size <= strip) return null
        val target = File(root, parts.drop(strip).joinToString("/")).canonicalFile
        if (!target.path.startsWith(root.path + File.separator)) throw TarException("$name: path leaves the destination")
        return target
    }

    /** The ustar name: `prefix/name` when the archive uses the prefix field, as POSIX defines it. */
    private fun nameOf(header: ByteArray): String {
        val name = cString(header, 0, NAME_LENGTH)
        val ustar = String(header, MAGIC_OFFSET, 5, Charsets.US_ASCII) == "ustar"
        val prefix = if (ustar) cString(header, PREFIX_OFFSET, PREFIX_LENGTH) else ""
        return if (prefix.isEmpty()) name else "$prefix/$name"
    }

    /**
     * The records of a pax extended header (`<len> <key>=<value>\n` each), the last of a key
     * counting. npm's packer writes the size among them with every name too long for the header. A
     * record that is not one is damage: passed over, the entry would go by another name than its
     * own.
     */
    internal fun pax(body: ByteArray): Map<String, String> {
        val records = mutableMapOf<String, String>()
        var i = 0
        while (i < body.size) {
            val space = (i until body.size).firstOrNull { body[it] == ' '.code.toByte() } ?: body.size
            val len = String(body, i, space - i, Charsets.US_ASCII).toIntOrNull()
            // It counts the whole record, itself included, so it reaches past the space, and not past the body.
            if (len == null || len <= space - i || len > body.size - i) throw TarException("a name record is damaged")
            val record = String(body, space + 1, i + len - space - 1, Charsets.UTF_8)
            val eq = record.indexOf('=')
            if (eq <= 0 || !record.endsWith('\n')) throw TarException("a name record is damaged")
            records[record.substring(0, eq)] = record.substring(eq + 1).removeSuffix("\n")
            i += len
        }
        return records
    }

    /** The header checksum: the byte sum with the checksum field counted as spaces. */
    private fun verifyChecksum(header: ByteArray) {
        val stored = octal(header, CHECKSUM_OFFSET, CHECKSUM_LENGTH, "checksum")
        var sum = 0L
        for (i in header.indices) {
            sum += if (i in CHECKSUM_OFFSET until CHECKSUM_OFFSET + CHECKSUM_LENGTH) ' '.code else header[i].toInt() and 0xff
        }
        if (sum != stored) throw TarException("${nameOf(header)}: header checksum $stored, computed $sum")
    }

    /** An octal number field, NUL- or space-terminated. Base-256 sizes (over 8 GB) are refused. */
    private fun octal(header: ByteArray, offset: Int, length: Int, field: String): Long {
        val text = cString(header, offset, length).trim()
        if (text.isEmpty()) return 0
        // A sign is a digit to Kotlin, and none here: a size below nothing is no size.
        return text.toLongOrNull(8)?.takeIf { it >= 0 } ?: throw TarException("${cString(header, 0, NAME_LENGTH)}: $field '$text' is not octal")
    }

    private fun cString(bytes: ByteArray, offset: Int, length: Int): String {
        var end = offset
        while (end < offset + length && bytes[end] != 0.toByte()) end++
        return String(bytes, offset, end - offset, Charsets.UTF_8)
    }

    /** Reads one block; false on a clean end of stream, an exception on a block cut short. */
    private fun readBlock(input: DataInputStream, block: ByteArray): Boolean {
        val first = input.read(block, 0, BLOCK)
        if (first < 0) return false
        try {
            input.readFully(block, first, BLOCK - first)
        } catch (_: EOFException) {
            throw TarException("archive ends inside a header")
        }
        return true
    }

    /** Copies [size] bytes to [out], or reads and drops them when [out] is null. */
    private fun copy(input: DataInputStream, out: OutputStream?, size: Long) {
        val buf = ByteArray(BUFFER)
        var left = size
        while (left > 0) {
            val n = input.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
            if (n < 0) throw TarException("archive ends inside a file")
            out?.write(buf, 0, n)
            left -= n
        }
    }

    private fun skip(input: DataInputStream, size: Long) {
        copy(input, null, size)
        skipPadding(input, size)
    }

    private fun skipPadding(input: DataInputStream, size: Long) {
        val pad = ((BLOCK - size % BLOCK) % BLOCK).toInt()
        if (pad > 0) {
            try {
                input.readFully(ByteArray(pad))
            } catch (_: EOFException) {
                throw TarException("archive ends inside a block")
            }
        }
    }

    private const val BLOCK = 512
    private const val BUFFER = 1 shl 16
    /** Larger than any path a pax or GNU name record would hold; anything bigger is not one. */
    private const val MAX_METADATA = 1L shl 16
    /** Far larger than any file whose text is asked for: signalk-server's package.json is 8 KB. */
    private const val MAX_TEXT = 1L shl 20
    /** Signalk-server unpacks to 24 MB; one with all its dependencies in it to some hundreds. */
    private const val MAX_UNPACKED = 1L shl 30
    private const val EXEC_BITS = 0b001_001_001L
    private const val NAME_LENGTH = 100
    private const val MODE_OFFSET = 100
    private const val MODE_LENGTH = 8
    private const val SIZE_OFFSET = 124
    private const val SIZE_LENGTH = 12
    private const val CHECKSUM_OFFSET = 148
    private const val CHECKSUM_LENGTH = 8
    private const val TYPE_OFFSET = 156
    private const val MAGIC_OFFSET = 257
    private const val PREFIX_OFFSET = 345
    private const val PREFIX_LENGTH = 155
    private const val FILE = '0'
    private const val FILE_OLD = '\u0000'
    private const val DIRECTORY = '5'
    private const val PAX = 'x'
    private const val PAX_GLOBAL = 'g'
    private const val GNU_LONG_NAME = 'L'
}
