package fi.pocketsk.install

import fi.pocketsk.install.InstallHistory.Entry
import fi.pocketsk.install.InstallHistory.Outcome
import fi.pocketsk.install.VersionChoices.Note
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.GZIPOutputStream

/** The versions the Updates card and the wizard list, and what each says. */
class VersionChoicesTest {
    @get:Rule val tmp = TemporaryFolder()

    private val available = listOf("2.33.0", "2.35.1", "2.36.0-beta.1", "2.34.0", "2.3.0-canboatv2.1")
        .mapNotNull(ServerVersion::parse)
    private val none = InstallHistory()

    private fun texts(choices: List<VersionChoices.Choice>) = choices.map { it.version.text }

    @Test
    fun releasesAloneNewestFirstUnlessAskedForTheRest() {
        assertEquals(listOf("2.35.1", "2.34.0", "2.33.0"), texts(VersionChoices.list(available, false, null, null, none)))
        assertEquals(
            listOf("2.36.0-beta.1", "2.35.1", "2.34.0", "2.33.0", "2.3.0-canboatv2.1"),
            texts(VersionChoices.list(available, true, null, null, none)),
        )
    }

    @Test
    fun eachSaysWhatTheOwnerShouldKnow() {
        val history = none + Entry(1, "2.33.0", "B", "rollback", Outcome.BAD)
        val list = VersionChoices.list(available, true, live = "2.34.0", kept = "2.33.0", history = history).associate { it.version.text to it.notes }
        assertEquals(setOf(Note.PRERELEASE), list["2.36.0-beta.1"])
        assertEquals(setOf(Note.LATEST), list["2.35.1"])
        assertEquals(setOf(Note.INSTALLED), list["2.34.0"])
        assertEquals(setOf(Note.KEPT, Note.ROLLED_BACK), list["2.33.0"])
        assertEquals(setOf(Note.PRERELEASE), list["2.3.0-canboatv2.1"])
    }

    @Test
    fun theSameVersionInBothSlotsIsTheOneInstalled() {
        val list = VersionChoices.list(available, false, live = "2.34.0", kept = "2.34.0", history = none)
        assertEquals(setOf(Note.INSTALLED), list.first { it.version.text == "2.34.0" }.notes)
    }

    @Test
    fun theLatestReleaseIsPickedFirstEvenWithABetaAbove() {
        assertEquals("2.35.1", VersionChoices.default(VersionChoices.list(available, true, null, null, none))?.version?.text)
        val betasOnly = listOf("2.36.0-beta.1", "2.36.0-beta.2").mapNotNull(ServerVersion::parse)
        assertEquals("2.36.0-beta.2", VersionChoices.default(VersionChoices.list(betasOnly, true, null, null, none))?.version?.text)
        assertNull(VersionChoices.default(emptyList()))
    }

    @Test
    fun aWebAddressIsHttpsWithAHost() {
        val url = "https://github.com/SignalK/signalk-server/releases/download/v2.36.0/signalk-server-2.36.0.tgz"
        assertEquals(url, VersionChoices.webAddress("  $url "))
        assertEquals("HTTPS://example.org/a.tgz", VersionChoices.webAddress("HTTPS://example.org/a.tgz"))
        assertNull(VersionChoices.webAddress("http://example.org/a.tgz"))
        assertNull(VersionChoices.webAddress("https:///a.tgz"))
        assertNull(VersionChoices.webAddress("example.org/a.tgz"))
        assertNull(VersionChoices.webAddress("https://example.org/a b.tgz"))
        assertNull(VersionChoices.webAddress(""))
        assertNull(VersionChoices.webAddress("file:///sdcard/a.tgz"))
    }

    @Test
    fun theLogKeepsNoCredentialFromTheAddress() {
        assertEquals(
            "https://ci.example.org/builds/signalk-server-2.36.0.tgz",
            VersionChoices.forLog("https://user:secret@ci.example.org/builds/signalk-server-2.36.0.tgz?X-Amz-Signature=abc#top"),
        )
        assertEquals("https://example.org:8443/a.tgz", VersionChoices.forLog("https://example.org:8443/a.tgz"))
        assertEquals("a web address", VersionChoices.forLog("not a url at all %"))
    }

    @Test
    fun npmsLinesLoseEveryAddressesCredentialHoweverNpmWroteIt() {
        // npm lowercases the scheme it was given, and names a redirect's target, not the address typed.
        assertEquals(
            "npm error 403 Forbidden - GET https://example.org/a.tgz",
            VersionChoices.redact("npm error 403 Forbidden - GET https://example.org/a.tgz?signature=secret"),
        )
        assertEquals(
            // The quote that closed the second address went with its query: a character, not a credential.
            "npm error fetch https://cdn.example.org/b.tgz failed, reason: 'https://cdn.example.org/b.tgz",
            VersionChoices.redact("npm error fetch https://u:p@cdn.example.org/b.tgz#x failed, reason: 'https://cdn.example.org/b.tgz?X-Amz-Signature=1'"),
        )
        assertEquals("added 758 packages in 3m", VersionChoices.redact("added 758 packages in 3m"))
        // An apostrophe is allowed in a path, and kept there.
        assertEquals(
            "npm error 404 Not Found - GET https://example.org/o'brien.tgz",
            VersionChoices.redact("npm error 404 Not Found - GET https://example.org/o'brien.tgz?signature=secret"),
        )
        // Addresses side by side, as a script prints a list: each loses its own credential, and
        // what follows a query in the same word goes with it.
        assertEquals(
            "['https://one.example/a.tgz','https://two.example/b.tgz']",
            VersionChoices.redact("['https://one.example/a.tgz','https://user:secret@two.example/b.tgz']"),
        )
        assertEquals(
            "['https://one.example/a.tgz",
            VersionChoices.redact("['https://one.example/a.tgz?s=1','https://user:secret@two.example/b.tgz']"),
        )
        // Run together, the second address is in the first's query, and goes with it.
        assertEquals(
            "https://one.example/a",
            VersionChoices.redact("https://one.example/a?sig=1https://user:secret@two.example/b?t=2"),
        )
        // Straight after a path, the second address is its own and loses its own credential.
        assertEquals(
            "https://one.example/ahttps://two.example/b",
            VersionChoices.redact("https://one.example/ahttps://user:secret@two.example/b?t=2"),
        )
        // An address inside a query, an apostrophe in its path or not, does not end it.
        assertEquals(
            "npm error GET https://ci.example/a failed",
            VersionChoices.redact("npm error GET https://ci.example/a?next=https://cdn.example/o'brien.tgz?token=secret failed"),
        )
        // An address inside a query does not end it: what follows it in the query goes too.
        assertEquals(
            "npm error GET https://ci.example/a.tgz failed",
            VersionChoices.redact("npm error GET https://ci.example/a.tgz?next=https://cdn.example/file&token=secret failed"),
        )
        // A user and password go whatever they hold: an apostrophe, a quote, an `@` of their own.
        assertEquals(
            "npm error GET https://example.org/a.tgz failed",
            VersionChoices.redact("npm error GET https://o'brien:secret@example.org/a.tgz failed"),
        )
        assertEquals(
            "npm error GET https://example.org/a.tgz failed",
            VersionChoices.redact("npm error GET https://u\"s:p@ss@example.org/a.tgz failed"),
        )
        assertEquals(
            "fetch failed: \"https://example.org:8443/a.tgz (redirected)",
            VersionChoices.redact("fetch failed: \"https://example.org:8443/a.tgz#frag\" (redirected)"),
        )
    }

    @Test
    fun aPickedFileKeepsItsNameAndEndsAsNpmExpects() {
        assertEquals("signalk-server-2.38.0.tgz", VersionChoices.fileName("signalk-server-2.38.0.tgz"))
        assertEquals("signalk-server.TAR.GZ", VersionChoices.fileName("signalk-server.TAR.GZ"))
        assertEquals("signalk-server-2.38.0__1.tgz", VersionChoices.fileName("signalk-server-2.38.0 (1.tgz"))
        assertEquals("signalk-server-2.38.0.tgz.bin.tgz", VersionChoices.fileName("signalk-server-2.38.0.tgz.bin"))
        assertEquals("etc_passwd.tgz", VersionChoices.fileName("../etc/passwd"))
        for (nameless in listOf(null, "", "..", "___")) assertEquals("signalk-server.tgz", VersionChoices.fileName(nameless))
    }

    private fun copied(picked: ByteArray, limit: Long = 1000): ByteArray? {
        val out = ByteArrayOutputStream()
        return if (VersionChoices.copyPackage(ByteArrayInputStream(picked), out, limit)) out.toByteArray() else null
    }

    @Test
    fun aPickedFileIsCopiedOnlyWhileItCanBeAPackage() {
        val tgz = byteArrayOf(0x1f, 0x8b.toByte()) + ByteArray(200_000) { it.toByte() }
        assertArrayEquals(tgz, copied(tgz, limit = tgz.size.toLong()))
        assertNull("larger than any", copied(tgz, limit = tgz.size - 1L))
        for (other in listOf("PK and the rest of a zip".toByteArray(), ByteArray(2), byteArrayOf(0x1f), ByteArray(0))) {
            assertNull(copied(other))
        }
        val film = ByteArrayInputStream(ByteArray(1000))
        assertFalse(VersionChoices.copyPackage(film, ByteArrayOutputStream()))
        assertEquals("the rest of it is not read", 998, film.available())
        var asked = 0
        val replaced = ByteArrayInputStream(tgz)
        assertFalse(VersionChoices.copyPackage(replaced, ByteArrayOutputStream()) { ++asked < 2 })
        assertTrue("nor that of one no longer wanted", replaced.available() > 0)
    }

    /** A `.tgz` with [files], a name in the archive to its text each. */
    private fun tgz(vararg files: Pair<String, String>): ByteArray {
        val out = ByteArrayOutputStream()
        GZIPOutputStream(out).use { gz ->
            for ((name, text) in files) {
                val body = text.toByteArray()
                val header = ByteArray(512)
                name.toByteArray().copyInto(header, 0)
                "%011o".format(body.size).toByteArray().copyInto(header, 124)
                header[156] = '0'.code.toByte()
                // The checksum counts its own eight bytes as spaces.
                "%06o".format(header.sumOf { it.toInt() and 0xff } + 8 * ' '.code).toByteArray().copyInto(header, 148)
                gz.write(header)
                gz.write(body.copyOf((body.size + 511) / 512 * 512))
            }
            gz.write(ByteArray(1024))
        }
        return out.toByteArray()
    }

    private fun isServer(bytes: ByteArray) = VersionChoices.isServer(tmp.newFile().apply { writeBytes(bytes) })

    @Test
    fun onlyAWholeSignalkServerThatWasBuiltIsTaken() {
        val json = "package/package.json" to """{ "name": "signalk-server", "version": "2.38.2", "dependencies": { "a": "1" } }"""
        val start = "package/bin/signalk-server" to "#!/usr/bin/env node\nconst Server = require('../dist')\nnew Server().start()\n"
        val built = "package/dist/index.js" to "x"
        assertTrue(isServer(tgz(json, start, built)))
        val older = "package/bin/signalk-server" to "const Server = require('../lib')"
        assertTrue("built as versions before `dist` are", isServer(tgz(json, older, "package/lib/index.js" to "x")))
        assertFalse("another version's build", isServer(tgz(json, start, "package/lib/index.js" to "x")))
        assertTrue("a test build's own place", isServer(tgz(json, "package/bin/signalk-server" to "require(\"./../out/main\")", "package/out/main.js" to "x")))
        assertFalse("loads nothing", isServer(tgz(json, "package/bin/signalk-server" to "require('http')", built)))
        assertFalse("does not say what", isServer(tgz(json, "package/bin/signalk-server" to "require(path.join(root, 'dist'))", built)))
        assertFalse("its name alone", isServer(tgz(json)))
        assertFalse("packed before it was built", isServer(tgz(json, start, "package/src/index.ts" to "x")))
        assertFalse("nothing to start", isServer(tgz(json, built)))
        assertFalse("an empty start script", isServer(tgz(json, "package/bin/signalk-server" to " \n", built)))
        assertFalse("one too large to be one", isServer(tgz(json, "package/bin/signalk-server" to "//" + "x".repeat(1 shl 20), built)))
        assertFalse("a package.json alone", isServer(tgz(json, start, "package/dist/package.json" to """{"main":"server.js"}""")))
        assertFalse("no package.json", isServer(tgz(start, built)))
        for (
            other in listOf(
                "", "{", "[]", "{}", """{"name":"signalk-charts","version":"2.38.2"}""", """{"name":["signalk-server"],"version":"2.38.2"}""",
                """{"name":"signalk-server"}""", """{"name":"signalk-server","version":""}""", """{"name":"signalk-server","version":2}""",
            )
        ) {
            assertFalse(other, isServer(tgz("package/package.json" to other, start, built)))
        }
        val whole = tgz(json, start, built)
        assertFalse("cut off", isServer(whole.copyOf(whole.size - 1)))
        assertFalse("no archive", isServer("a letter".toByteArray()))
        assertFalse("gone since it was picked", VersionChoices.isServer(File(tmp.root, "gone.tgz")))
    }

    /** A script may be a megabyte: a pattern with two ways through the same spaces would take an hour. */
    @Test(timeout = 10_000)
    fun aStartScriptOfSpacesIsReadAtOnce() {
        assertEquals(emptyList<List<String>>(), VersionChoices.loadedBy("require" + " ".repeat(1 shl 20)))
        assertEquals(1, VersionChoices.loadedBy("require" + "\n".repeat(1 shl 19) + "(" + " ".repeat(1 shl 19) + "'../dist')").size)
    }

    @Test
    fun aStartScriptSaysWhatItLoads() {
        fun first(script: String) = VersionChoices.loadedBy(script).map { it.first() }
        assertEquals(listOf("dist"), first("const Server = require('../dist')"))
        assertEquals(listOf("dist/index.js", "bin/env"), first("import Server from \"../dist/index.js\"\nawait import( './env' )"))
        assertEquals(listOf("a", "b"), first("require('../a'); require('../b/')"))
        assertEquals("over more than a line", listOf("dist"), first("require(\n  // built\n  '../dist'\n)"))
        assertEquals(emptyList<String>(), first("require('http')\n  // require('../lib')\nconst from = '../x'"))
        assertEquals(listOf("dist", "dist.js", "dist.json", "dist/index.js"), VersionChoices.loadedBy("require('../dist')").single())
    }
}
