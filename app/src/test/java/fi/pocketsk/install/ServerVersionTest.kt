package fi.pocketsk.install

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Parsing npm's version strings and ordering them the way semver does. */
class ServerVersionTest {
    private fun v(text: String) = requireNotNull(ServerVersion.parse(text)) { text }

    @Test
    fun noPartOfAVersionIsEmpty() {
        for (good in listOf("2.38.2+a.b", "2.38.2-beta.1+a-b.0", "2.38.2-a-b", "2.38.2--", "2.38.2-0.10.0a.00a", "2.38.2+01")) assertEquals(good, ServerVersion.parse(good)?.toString())
        for (bad in listOf("2.38.2+a..b", "2.38.2+", "2.38.2+.a", "2.38.2+a.", "2.38.2-a..b", "2.38.2-", "2.38.2-.a", "2.38.2-a.", "2.38.2-+a", "2.38.2-01", "2.38.2-a.00")) {
            assertNull(bad, ServerVersion.parse(bad))
        }
    }

    @Test
    fun parsesReleasesAndPrereleases() {
        val release = v("2.33.0")
        assertEquals(listOf(2, 33, 0), listOf(release.major, release.minor, release.patch))
        assertTrue(release.isStable)
        val beta = v("2.34.0-beta.1")
        assertEquals(listOf("beta", "1"), beta.prerelease)
        assertFalse(beta.isStable)
        assertEquals("2.34.0-beta.1", beta.toString())
    }

    @Test
    fun refusesWhatNpmWouldNotCallAVersion() {
        for (bad in listOf("", "2", "2.33", "2.33.0.1", "02.1.0", "2.x.0", "2.33.0-", "2.33.0-beta..1", "latest")) {
            assertNull(bad, ServerVersion.parse(bad))
        }
    }

    @Test
    fun ordersNumericallyNotAsText() {
        assertTrue(v("2.10.0") > v("2.9.0"))
        assertTrue(v("10.0.0") > v("9.99.99"))
        assertTrue(v("2.33.1") > v("2.33.0"))
    }

    @Test
    fun aReleaseSortsAfterItsPrereleases() {
        assertTrue(v("2.34.0") > v("2.34.0-rc.1"))
        assertTrue(v("2.34.0-rc.1") > v("2.34.0-beta.11"))
        assertTrue(v("2.34.0-beta.11") > v("2.34.0-beta.2"))
        assertTrue(v("2.34.0-beta.1") > v("2.34.0-beta"))
        // Numeric identifiers sort before alphanumeric ones.
        assertTrue(v("1.0.0-alpha") > v("1.0.0-1"))
    }

    @Test
    fun buildMetadataDoesNotOrder() {
        assertEquals(0, v("1.0.0+build.5").compareTo(v("1.0.0+other")))
    }

    @Test
    fun publishedReadsNpmsListWhateverIsPrintedAroundIt() {
        val list = listOf("0.1.24", "2.38.0", "2.39.0-beta.1")
        assertEquals(list, ServerVersion.published("""["0.1.24","2.38.0","2.39.0-beta.1"]"""))
        val npm = "[\n  \"0.1.24\",\n  \"2.38.0\",\n  \"2.39.0-beta.1\"\n]\n"
        assertEquals(list, ServerVersion.published(npm))
        assertEquals(list, ServerVersion.published("WARNING: linker: libnode.so has [an] unused entry\n$npm(node:1) [DEP0040] DeprecationWarning: \"x\"\n"))
        assertEquals("a line among the versions", list, ServerVersion.published(npm.replace("\"2.38.0\",\n", "\"2.38.0\",\nnpm warn using --force\n")))
        assertEquals("Windows line ends", list, ServerVersion.published("x\n" + npm.replace("\n", "\r\n")))
    }

    @Test
    fun publishedRefusesAListThatIsNotWhole() {
        for (output in listOf("", "\n", "npm warn nothing", "[]", "[\n]", "{}", "\"2.38.0\"", "x\n[\n  \"0.1.24\",\n  \"2.38.0\",\n", "]\n  \"2.38.0\"\n[")) {
            assertNull(output, ServerVersion.published(output))
        }
        // A version lost to a warning printed into its line: the list would be short of it.
        for (broken in listOf("\"2.38.0\"npm warn", "npm warn\"2.38.0\"", "\"2.3\nnpm warn8.0\"", "npm warn", "[\n\"2.38.0\"", "\"2.38.0\",")) {
            val output = "x\n[\n  \"0.1.24\",\n  \"2.37.0\",\n  $broken\n]\n"
            assertNull(output, ServerVersion.published(output))
        }
        assertNull("a comma missing in between", ServerVersion.published("x\n[\n\"2.37.0\"\n\"2.38.0\"\n]"))
        // Entries that are no text, and what is left of a version that lost its quotes.
        for (entry in listOf("null", "5", "2.37.0", "true", "5 ", "[1, 2]", "[ 1 ]")) {
            assertNull(entry, ServerVersion.published("[\"0.1.24\", $entry, \"2.38.0\"]"))
            assertNull(entry, ServerVersion.published("x\n[\n  \"0.1.24\",\n  $entry,\n  \"2.38.0\"\n]"))
            assertNull(entry, ServerVersion.published("x\n[\n  \"0.1.24\",\n  $entry\n]"))
        }
        for (damaged in listOf("2.38\u0001.0", "2.38.", "junk")) {
            assertNull(damaged, ServerVersion.published("x\n[\n  \"0.1.24\",\n  \"$damaged\"\n]"))
        }
        assertNull("what is left of a line", ServerVersion.published("x\n[\n  \"0.1.24\"\n  2.38.0\n]"))
        for (noVersion in listOf("[\"junk\"]", "x\n[\n\"junk\"\n]")) assertNull(noVersion, ServerVersion.published(noVersion))
    }

    @Test
    fun newestFirstLeavesBetasOutUnlessAsked() {
        val published = listOf("2.32.0", "2.34.0-beta.1", "2.33.0", "junk", "2.33.1")
        assertEquals(listOf("2.33.1", "2.33.0", "2.32.0"), ServerVersion.newestFirst(published).map { it.text })
        assertEquals(
            listOf("2.34.0-beta.1", "2.33.1", "2.33.0", "2.32.0"),
            ServerVersion.newestFirst(published, withPrereleases = true).map { it.text },
        )
    }
}
