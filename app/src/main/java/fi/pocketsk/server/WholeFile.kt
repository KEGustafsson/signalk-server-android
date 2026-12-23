package fi.pocketsk.server

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

/**
 * Small files that are never seen half written: beside its name first, then renamed over it, so an
 * app killed in between leaves the old file or the new one. The name used meanwhile is the one
 * [ConfigMirror] and [Backup] pass over, since some of these lie among the server's settings. Two
 * writers of one file at once would share it: where that can happen, the caller lets in one. Among
 * the server's settings the caller holds [DataStore.LOCK] too, since [ConfigMirror] sweeps away
 * files of that name as writes that never finished.
 */
internal object WholeFile {

    @Throws(IOException::class)
    fun write(file: File, text: String) {
        // Not Files.createDirectories: some versions of Java refuse a folder that is a link, as the server's may be.
        file.parentFile?.mkdirs()
        val part = File(file.path + ConfigMirror.PART)
        try {
            part.writeText(text)
            Files.move(part.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (e: IOException) {
            part.delete()
            throw e
        }
    }
}

/** The SHA-256 of what is left to read, in hex, as checksum files and npm write it. */
@Throws(IOException::class)
internal fun InputStream.sha256(): String {
    val digest = MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(64 * 1024)
    while (true) {
        val n = read(buffer)
        if (n < 0) return digest.hex()
        digest.update(buffer, 0, n)
    }
}

/** What this digest was given, in hex. */
internal fun MessageDigest.hex(): String = digest().joinToString("") { "%02x".format(it) }
