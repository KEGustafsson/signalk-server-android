package fi.pocketsk.node

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.zip.GZIPOutputStream

/** Unpacking npm-style tarballs, and refusing the archives that would write outside the destination. */
class TarTest {
    @get:Rule val tmp = TemporaryFolder()

    /** Builds a tar the way packers do: one header per entry, contents padded to 512, two zero blocks. */
    private class TarBuilder {
        private val out = ByteArrayOutputStream()

        fun entry(name: String, body: ByteArray = ByteArray(0), type: Char = '0', mode: Int = 420, prefix: String = "", size: String = "%011o".format(body.size)) = apply {
            val h = ByteArray(512)
            name.toByteArray().copyInto(h, 0)
            "%07o\u0000".format(mode).toByteArray().copyInto(h, 100)
            "%07o\u0000".format(0).toByteArray().copyInto(h, 108)
            "%07o\u0000".format(0).toByteArray().copyInto(h, 116)
            "$size\u0000".toByteArray().copyInto(h, 124)
            "%011o\u0000".format(0).toByteArray().copyInto(h, 136)
            h[156] = type.code.toByte()
            "ustar\u000000".toByteArray().copyInto(h, 257)
            prefix.toByteArray().copyInto(h, 345)
            for (i in 148 until 156) h[i] = ' '.code.toByte()
            val sum = h.sumOf { it.toInt() and 0xff }
            "%06o\u0000 ".format(sum).toByteArray().copyInto(h, 148)
            out.write(h)
            out.write(body)
            out.write(ByteArray((512 - body.size % 512) % 512))
        }

        fun file(name: String, text: String, mode: Int = 420) = entry(name, text.toByteArray(), mode = mode)

        fun pax(path: String) = apply {
            val record = { len: Int -> "$len path=$path\n" }
            var len = record(0).length
            while (record(len).length != len) len = record(len).length
            entry("PaxHeader", record(len).toByteArray(), type = 'x')
        }

        fun tar(): ByteArray = out.toByteArray() + ByteArray(1024)

        fun tgz(): ByteArray = ByteArrayOutputStream().also { b -> GZIPOutputStream(b).use { it.write(tar()) } }.toByteArray()
    }

    private fun extract(bytes: ByteArray, strip: Int = 0, dest: File = tmp.newFolder("out")) =
        dest to Tar.extract(ByteArrayInputStream(bytes), dest, strip)

    @Test
    fun unpacksFilesWithTheirContentAndExecutableBit() {
        val (dest, count) = extract(
            TarBuilder()
                .file("package/bin/npm-cli.js", "#!/usr/bin/env node\n", mode = 493)
                .file("package/lib/npm.js", "module.exports = {}\n")
                .tar(),
            strip = 1,
        )
        assertEquals(2, count)
        assertEquals("#!/usr/bin/env node\n", File(dest, "bin/npm-cli.js").readText())
        assertTrue(File(dest, "bin/npm-cli.js").canExecute())
        assertFalse(File(dest, "lib/npm.js").canExecute())
    }

    @Test
    fun readsTheGzippedTarballNpmPublishes() {
        val dest = tmp.newFolder("gz")
        val n = Tar.extractTgz(ByteArrayInputStream(TarBuilder().file("package/package.json", "{}").tgz()), dest, 1)
        assertEquals(1, n)
        assertEquals("{}", File(dest, "package.json").readText())
    }

    @Test
    fun anEntryNothingIsLeftOfOnceStrippedIsSkipped() {
        val (dest, count) = extract(TarBuilder().file("package", "stray").file("package/a", "x").tar(), strip = 1)
        assertEquals(1, count)
        assertEquals(listOf("a"), dest.list()!!.toList())
    }

    @Test
    fun theUstarPrefixIsPartOfTheName() {
        val (dest, _) = extract(TarBuilder().entry("leaf.js", "x".toByteArray(), prefix = "package/deep/dir").tar(), strip = 1)
        assertEquals("x", File(dest, "deep/dir/leaf.js").readText())
    }

    @Test
    fun aPaxPathRecordNamesTheNextEntry() {
        val long = "package/" + "d".repeat(120) + "/file.js"
        val (dest, _) = extract(TarBuilder().pax(long).file("truncated-name", "x").tar(), strip = 1)
        assertEquals("x", File(dest, long.removePrefix("package/")).readText())
    }

    @Test
    fun aGnuLongNameRecordNamesTheNextEntry() {
        val long = "package/" + "g".repeat(150)
        val (dest, _) = extract(TarBuilder().entry("././@LongLink", long.toByteArray(), type = 'L').file("cut", "y").tar(), strip = 1)
        assertEquals("y", File(dest, "g".repeat(150)).readText())
    }

    @Test
    fun directoriesAreCreated() {
        val (dest, count) = extract(TarBuilder().entry("package/empty/", type = '5', mode = 493).tar(), strip = 1)
        assertEquals(0, count)
        assertTrue(File(dest, "empty").isDirectory)
    }

    @Test
    fun aPathThatClimbsOutIsRefused() {
        val dest = tmp.newFolder("climb")
        assertThrows(Tar.TarException::class.java) { extract(TarBuilder().file("package/../../evil", "x").tar(), 1, dest) }
        assertFalse(File(dest.parentFile, "evil").exists())
    }

    @Test
    fun anAbsolutePathIsRefused() {
        assertThrows(Tar.TarException::class.java) { extract(TarBuilder().file("/etc/passwd", "x").tar()) }
    }

    @Test
    fun linksAreRefusedNotSkipped() {
        assertThrows(Tar.TarException::class.java) { extract(TarBuilder().entry("package/link", type = '2').tar()) }
        assertThrows(Tar.TarException::class.java) { extract(TarBuilder().entry("package/hard", type = '1').tar(), dest = tmp.newFolder("h")) }
    }

    @Test
    fun aDamagedHeaderIsRefused() {
        val bytes = TarBuilder().file("package/a", "x").tar()
        bytes[10] = 'Z'.code.toByte()   // inside the name, so the checksum no longer adds up
        assertThrows(Tar.TarException::class.java) { extract(bytes) }
    }

    @Test
    fun anArchiveCutShortIsRefused() {
        val whole = TarBuilder().file("package/a", "x".repeat(2000)).tar()
        assertThrows(Tar.TarException::class.java) { extract(whole.copyOf(512 + 1000)) }
        assertThrows(Tar.TarException::class.java) { extract(whole.copyOf(512 + 2048), dest = tmp.newFolder("noend")) }
    }

    @Test
    fun resolveKeepsEveryPathInsideTheRoot() {
        val root = tmp.newFolder("root").canonicalFile
        assertEquals(File(root, "a/b"), Tar.resolve(root, "package/./a//b", 1))
        assertNull(Tar.resolve(root, "package/", 1))
        assertThrows(Tar.TarException::class.java) { Tar.resolve(root, "a/../../b", 0) }
    }

    @Test
    fun unpacksTheNpmTheApkCarries() {
        // The tarball the build fetched and checked (node-runtime/build.gradle.kts hands its path over).
        val tarball = File(System.getProperty("pocketsk.npmTarball") ?: error("run through Gradle: pocketsk.npmTarball is not set"))
        val dest = tmp.newFolder("npm")
        val files = tarball.inputStream().use { Tar.extractTgz(it, dest, stripComponents = 1) }
        assertTrue("only $files files", files > 1000)
        assertTrue(File(dest, "bin/npm-cli.js").isFile)
        assertTrue(File(dest, "package.json").readText().contains("\"name\": \"npm\""))
        assertTrue(File(dest, "node_modules/semver/package.json").isFile)   // the bundled dependencies came along
    }

    private fun pax(body: String) = Tar.pax(body.toByteArray())

    @Test
    fun paxRecordsAreReadTheLastOfAKeyCounting() {
        assertEquals(mapOf("mtime" to "1700000000", "path" to "a/b/c.js"), pax("20 mtime=1700000000\n17 path=a/b/c.js\n"))
        assertEquals(mapOf("path" to "b=c"), pax("10 path=a\n12 path=b=c\n"))
        assertEquals(emptyMap<String, String>(), pax(""))
    }

    @Test
    fun aPaxRecordThatIsNotOneIsDamage() {
        assertEquals(mapOf("path" to "a"), pax("10 path=a\n"))
        val damaged = listOf("1", "0", "-5", "11", "99", "${Int.MAX_VALUE}", "x", "").map { "$it path=a\n" } +
            listOf("9", "10 pathxa\n", "10 =path=\n", "9 path=a", "3 \n")
        for (record in damaged) {
            for (before in listOf("", "20 mtime=1700000000\n", "10 path=a\n")) {
                assertThrows("$before$record", Tar.TarException::class.java) { pax(before + record) }
            }
        }
        // Not by the name in the entry's own header, which would do.
        val tgz = TarBuilder().entry("PaxHeader", "1 path=bad\n".toByteArray(), type = 'x').file("package/package.json", "own").tgz()
        assertThrows(Tar.TarException::class.java) { packageJson(tgz) }
    }

    @Test
    fun aPaxSizeCountsOverTheHeadersOwn() {
        fun packed(record: String) = TarBuilder().entry("PaxHeader", record.toByteArray(), type = 'x')
            .entry("package/package.json", "own".toByteArray(), size = "00000000000").file("package/next", "x").tgz()
        assertEquals("own", packageJson(packed("10 size=3\n")))
        for (size in listOf("11 size=-3\n", "10 size=x\n", "9 size=\n")) {
            assertThrows(size, Tar.TarException::class.java) { packageJson(packed(size)) }
        }
    }

    @Test
    fun aSizeBelowNothingIsRefusedLikeAnyDamage() {
        for (type in listOf('0', '5', 'x', 'g', 'L')) {
            val tgz = TarBuilder().entry("package/package.json", type = type, size = "-0000000001").tgz()
            assertThrows("$type", Tar.TarException::class.java) { packageJson(tgz) }
        }
    }

    private fun packageJson(bytes: ByteArray) = Tar.look(ByteArrayInputStream(bytes), setOf("package.json"))["package.json"]

    @Test
    fun findsThePackagesOwnPackageJsonWhateverItsDirectoryIsCalled() {
        val long = "package/" + "d/".repeat(60) + "package.json"
        val npm = TarBuilder()
            .file("package/examples/one/package.json", "example")
            .pax(long).file("cut", "long")
            .entry("package/link", type = '2')
            .file("package/package.json", "own")
            .file("package/test/package.json", "test")
        assertEquals("own", packageJson(npm.tgz()))
        assertEquals("built", packageJson(TarBuilder().file("signalk-server-abc123/package.json", "built").tgz()))
        assertNull(packageJson(TarBuilder().file("package.json", "bare").file("package/index.js", "x").tgz()))
        // Packed as `tar czf x.tgz .` does: npm drops the first part of a name, here the dot.
        assertEquals("dotted", packageJson(TarBuilder().file("./package.json", "dotted").tgz()))
        assertNull(packageJson(TarBuilder().file("./package/package.json", "too deep").tgz()))
        assertNull(packageJson(TarBuilder().tgz()))
    }

    @Test
    fun tellsWhichOfTheFilesAskedAboutThePackageHolds() {
        val tgz = TarBuilder()
            .file("package/bin/run", "go").file("package/other", "x").entry("package/lib", type = '5')
            .file("package/large.js", "x".repeat((1 shl 20) + 1))
            .entry("package/link", type = '2').file("package/deep/dist/index.js", "x").file("package/package.json", "own")
            .tgz()
        val found = Tar.look(ByteArrayInputStream(tgz), setOf("bin/run", "large.js", "lib", "link", "dist/index.js", "package.json"))
        assertEquals(mapOf("bin/run" to "go", "large.js" to "", "package.json" to "own"), found)
        assertEquals(mapOf("bin/run" to "", "large.js" to ""), Tar.look(ByteArrayInputStream(tgz), setOf("bin/run", "large.js", "gone"), text = false))
    }

    @Test
    fun aPackageThatUnpacksToMoreThanAnyDoesIsRefusedBeforeItsEnd() {
        val tar = TarBuilder().file("package/package.json", "own").file("package/zeros", "0".repeat(100_000))
        val size = tar.tar().size.toLong()
        assertEquals(emptyMap<String, String>(), Tar.look(ByteArrayInputStream(tar.tgz()), emptySet(), limit = size))
        assertThrows(Tar.TarException::class.java) { Tar.look(ByteArrayInputStream(tar.tgz()), emptySet(), limit = size - 1) }
        // One that never ends, too: what follows the archive counts.
        val endless = tar.tar() + ByteArray(1 shl 20)
        val tgz = ByteArrayOutputStream().also { b -> GZIPOutputStream(b).use { it.write(endless) } }.toByteArray()
        assertThrows(Tar.TarException::class.java) { Tar.look(ByteArrayInputStream(tgz), emptySet(), limit = size + 1000) }
    }

    @Test
    fun aPackageCutOffOrDamagedIsNoPackage() {
        val whole = TarBuilder().file("package/package.json", "own").file("package/data", "0123456789".repeat(2000)).tgz()
        for (length in listOf(2, 40, whole.size / 2, whole.size - 9, whole.size - 1)) {
            assertThrows("$length of ${whole.size}", IOException::class.java) { packageJson(whole.copyOf(length)) }
        }
        // Its checksum, eight bytes from the end, no longer fits what is in it.
        val damaged = whole.copyOf().also { it[whole.size - 8] = (it[whole.size - 8] + 1).toByte() }
        assertThrows(IOException::class.java) { packageJson(damaged) }
        assertThrows("gzip, but no tar", IOException::class.java) {
            packageJson(ByteArrayOutputStream().also { b -> GZIPOutputStream(b).use { it.write("a letter, not a package".toByteArray()) } }.toByteArray())
        }
    }
}
