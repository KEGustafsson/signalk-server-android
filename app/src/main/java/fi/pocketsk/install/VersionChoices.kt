package fi.pocketsk.install

import fi.pocketsk.bridge.Json
import fi.pocketsk.node.NodeRuntime
import fi.pocketsk.node.Tar
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.URI
import java.net.URISyntaxException

/**
 * The versions the Updates card's "Other versions" and the setup wizard offer (docs/PLAN.md §8.1,
 * §16 15): npm's versions newest first, releases alone unless the owner asks for the beta and test
 * releases too, each with what the owner should know before picking it: the latest release, the
 * one running, the one kept to roll back to, a beta or test release, one the health gate rolled
 * back on this phone. Also the web address of a build (`.tgz`) to install instead.
 *
 * Pure, so the rules are unit-tested.
 */
internal object VersionChoices {

    /** What the list says beside a version. */
    enum class Note {
        /** The newest release npm has: what a boat gets unless someone asks otherwise. */
        LATEST,

        /** The version running now: picking it reinstalls it. */
        INSTALLED,

        /** The version kept on the phone: the Updates card's rollback reaches it without a download. */
        KEPT,

        /** A beta or a test build (`2.36.0-beta.1`, `2.3.0-canboatv2.1`): for trying out. */
        PRERELEASE,

        /** The health gate rolled it back on this phone: installed again only when asked twice. */
        ROLLED_BACK,
    }

    data class Choice(val version: ServerVersion, val notes: Set<Note>)

    /**
     * [available] (any order, prereleases included) as the list shows it, newest first: the
     * releases, and the beta and test releases too with [prereleases].
     */
    fun list(
        available: List<ServerVersion>,
        prereleases: Boolean,
        live: String?,
        kept: String?,
        history: InstallHistory,
    ): List<Choice> {
        val latest = available.filter { it.isStable }.maxOrNull()
        return available.distinct().sortedDescending()
            .filter { prereleases || it.isStable }
            .map { v ->
                Choice(
                    v,
                    buildSet {
                        if (v == latest) add(Note.LATEST)
                        if (v.text == live) add(Note.INSTALLED)
                        if (v.text == kept && kept != live) add(Note.KEPT)
                        if (!v.isStable) add(Note.PRERELEASE)
                        if (history.isBad(v.text)) add(Note.ROLLED_BACK)
                    },
                )
            }
    }

    /** What the list picks until the owner picks another: the latest release, else the newest version. */
    fun default(choices: List<Choice>): Choice? = choices.firstOrNull { Note.LATEST in it.notes } ?: choices.firstOrNull()

    /**
     * [text] as a web address npm can install a package from, or null: `https://` with a host, as
     * a CI build or a release asset is published. Plain `http` is refused, since anyone between
     * the phone and the server could hand npm a package of their own.
     */
    fun webAddress(text: String): String? {
        val t = text.trim()
        if (t.isEmpty() || t.any { it.isWhitespace() }) return null
        val uri = try {
            URI(t)
        } catch (_: URISyntaxException) {
            return null
        }
        if (!uri.scheme.equals("https", ignoreCase = true) || uri.host.isNullOrEmpty()) return null
        return t
    }

    /**
     * The name a picked file called [shown] is kept and given to npm under: nothing that means
     * something in a path or an argument, and an ending npm takes for a package's (a path without
     * one it takes for a directory), which a browser or a file manager may have changed.
     */
    fun fileName(shown: String?): String {
        val name = shown.orEmpty().replace(UNSAFE_NAME, "_").trim('.', '_').ifEmpty { "signalk-server" }
        return if (PACKAGE_NAME.containsMatchIn(name)) name else "$name.tgz"
    }

    /**
     * Copies a picked file, as long as it can be a server's `.tgz`: false, with the rest of it left
     * unread, once it is seen not to begin like one or to be larger than any, or is no longer
     * [wanted]. Any file can be picked, a film of some gigabytes too.
     */
    fun copyPackage(from: InputStream, to: OutputStream, limit: Long = MAX_PACKAGE, wanted: () -> Boolean = { true }): Boolean {
        // An end is -1, no gzip either.
        val head = ByteArray(2) { from.read().toByte() }
        if (head[0] != 0x1f.toByte() || head[1] != 0x8b.toByte()) return false
        to.write(head)
        var size = head.size.toLong()
        val buffer = ByteArray(1 shl 16)
        while (true) {
            val n = from.read(buffer)
            if (n < 0) return true
            size += n
            if (size > limit || !wanted()) return false
            to.write(buffer, 0, n)
        }
    }

    /**
     * Whether [tgz] is there and is a whole signalk-server that can start: no other package can run
     * here, nor one packed from its sources before they were built, and npm installs none without a
     * version.
     */
    fun isServer(tgz: File): Boolean = try {
        fun look(paths: Set<String>, text: Boolean) = tgz.inputStream().use { Tar.look(it, paths, text) }
        val own = look(setOf(PACKAGE_JSON, NodeRuntime.SERVER_MAIN), text = true)
        val json = own[PACKAGE_JSON]?.let(Json::parse) as? Map<*, *>
        val loaded = own[NodeRuntime.SERVER_MAIN]?.let(::loadedBy)
        json?.get("name") == InstallManager.PACKAGE &&
            (json["version"] as? String)?.let(ServerVersion::parse) != null &&
            !loaded.isNullOrEmpty() && look(loaded.flatten().toSet(), text = false).keys.let { there -> loaded.all { places -> places.any(there::contains) } }
    } catch (_: IOException) {
        false
    } catch (_: Json.ParseException) {
        false
    }

    /**
     * What signalk-server's start script, [script], loads of its own package, which is what building
     * it makes: `../dist`, `../lib` in older versions. For each, the places Node looks for it. The
     * script is asked, not the version, since a test build may keep it elsewhere. Every version's
     * loads something: a script that does not is no start script, or not one that can be told.
     */
    internal fun loadedBy(script: String): List<List<String>> {
        val code = script.lines().filterNot { it.trimStart().startsWith("//") }.joinToString("\n")
        return LOADS.findAll(code).toList().map { load ->
            val path = File(NodeRuntime.SERVER_MAIN).resolveSibling(load.groupValues[1]).normalize().invariantSeparatorsPath
            listOf(path, "$path.js", "$path.json", "$path/index.js")
        }
    }

    private const val PACKAGE_JSON = "package.json"

    /** A file of the package's own that a script loads: `require('../dist')`, or `from '../dist/index.js'`. */
    private val LOADS = Regex("""\b(?:require|import|from)\s*(?:\(\s*)?['"](\.\.?/[^'"]+)['"]""")

    /** Signalk-server is 8 MB; one packed with all its dependencies in it is some tens. */
    private const val MAX_PACKAGE = 256L shl 20

    /** What a picked file's name may not carry into a path or an npm argument. */
    private val UNSAFE_NAME = Regex("[^A-Za-z0-9._-]")
    private val PACKAGE_NAME = Regex("""(?i)\.(tgz|tar\.gz)$""")

    /**
     * [url] as the install history and the install log may keep it: scheme, host and path, without
     * a user, a password, a query or a fragment, which a signed link to a CI build carries as its
     * credential and the diagnostics bundle would then share. npm is given the whole address.
     */
    fun forLog(url: String): String = try {
        val u = URI(url.trim())
        if (u.scheme == null || u.host.isNullOrEmpty()) WEB_ADDRESS else "${u.scheme}://${u.host}${if (u.port >= 0) ":${u.port}" else ""}${u.rawPath.orEmpty()}"
    } catch (_: URISyntaxException) {
        WEB_ADDRESS
    }

    /**
     * [line] of npm's output with every web address in it cut to scheme, host and path, as
     * [forLog] cuts the typed one: npm prints the address it fetched as it understood it (the
     * scheme lowercased, a redirect's target), not as the owner typed it, so the addresses are
     * found by their form rather than matched exactly. A path may hold an apostrophe
     * (`o'brien.tgz`), which Node's URL leaves unencoded there.
     */
    fun redact(line: String): String = URL_IN_TEXT.replace(line) { "${it.groupValues[1]}://${it.groupValues[2]}" }

    private const val WEB_ADDRESS = "a web address"

    /**
     * Scheme; a user and password (dropped); host, port and path; a query or fragment (dropped).
     * The user and password are everything up to the last `@` before the first `/`, `?`, `#` or
     * whitespace, whatever they hold (`o'brien:secret@`, `u:p@ss@`): a character set for them
     * would leave in the log the one it lacks; text that is not an address but has an `@` in the
     * same word costs the log that text, not a credential. The path stops where another address begins (`'https://a/x','https://u:p@b/y'`, a list a
     * script printed), so each address is matched, and its credential dropped, on its own, even
     * one straight after another (no `\b`: `1https` has none). A query or fragment goes to the
     * next whitespace, which no address holds unencoded, whatever is in it: another address, an
     * apostrophe, a quote (`?next=https://b/o'brien.tgz?token=…`). Nothing after a `?` is kept, so
     * nothing in it can be; a quote or bracket closing the address goes with it, which costs the
     * log a character, not a credential.
     */
    private val URL_IN_TEXT = Regex(
        """(?i)(https?)://(?:[^\s/?#]*@)?((?:(?!https?://)[^\s?#"<>])*)(?:[?#]\S*)?""",
    )
}
