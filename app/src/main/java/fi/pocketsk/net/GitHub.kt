package fi.pocketsk.net

import fi.pocketsk.server.WholeFile
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * What the app asks of GitHub: its own releases ([fi.pocketsk.update.AppUpdater]) and
 * signalk-server's notes ([fi.pocketsk.install.ReleaseNotesSource]). Without a token GitHub answers
 * sixty requests an hour from one address, so both keep an answer for a day. Blocking: a worker
 * thread only.
 */
internal object GitHub {
    const val API = "https://api.github.com/"

    private const val TIMEOUT_MS = 30_000
    private const val BUFFER = 64 * 1024
    private const val MAX_TEXT_BYTES = 4 * 1024 * 1024

    /** [url] opened and answered; the caller disconnects it. Anything but a plain yes is a failure. */
    @Throws(IOException::class)
    fun open(url: String): HttpURLConnection {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = TIMEOUT_MS
        c.readTimeout = TIMEOUT_MS
        c.setRequestProperty("User-Agent", "PocketSK")
        if (url.startsWith(API)) {
            c.setRequestProperty("Accept", "application/vnd.github+json")
            c.setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
        }
        try {
            val code = c.responseCode
            if (code != HttpURLConnection.HTTP_OK) throw IOException("GitHub answered $code for $url")
        } catch (e: IOException) {
            c.disconnect()
            throw e
        }
        return c
    }

    /** A small answer as text. */
    @Throws(IOException::class)
    fun get(url: String): String {
        val c = open(url)
        try {
            val out = ByteArrayOutputStream()
            c.inputStream.use { input ->
                val buffer = ByteArray(BUFFER)
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    out.write(buffer, 0, n)
                    if (out.size() > MAX_TEXT_BYTES) throw IOException("GitHub's answer is too long")
                }
            }
            return out.toString(Charsets.UTF_8.name())
        } finally {
            c.disconnect()
        }
    }

    /** Keeps [text] in [cache] for the next look. Only a cache: where it cannot be kept, that look asks again. */
    fun keep(cache: File, text: String) {
        try {
            WholeFile.write(cache, text)
        } catch (_: IOException) {
            // The next look asks GitHub.
        }
    }
}
