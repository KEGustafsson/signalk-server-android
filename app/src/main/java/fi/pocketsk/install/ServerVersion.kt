package fi.pocketsk.install

import fi.pocketsk.bridge.Json

/**
 * A signalk-server version as npm publishes it, `MAJOR.MINOR.PATCH[-PRERELEASE][+BUILD]`, ordered
 * the way semver orders it, so the installer can offer the newest stable release first and keep
 * betas out of the default (docs/PLAN.md §5.2, §5.3). Pure, so the order is unit-tested.
 *
 * Only the parts signalk-server's own versions use are handled: numeric cores, and prerelease
 * identifiers compared numerically when both are numbers and as text otherwise, a shorter
 * prerelease sorting first when it is a prefix of the other. Build metadata is kept for display
 * and ignored in the order, as semver says.
 */
internal data class ServerVersion(
    val major: Int,
    val minor: Int,
    val patch: Int,
    val prerelease: List<String> = emptyList(),
    val text: String,
) : Comparable<ServerVersion> {

    /** A release, not a beta or release candidate: what a boat gets unless someone asks otherwise. */
    val isStable: Boolean get() = prerelease.isEmpty()

    override fun compareTo(other: ServerVersion): Int {
        compareValuesBy(this, other, { it.major }, { it.minor }, { it.patch }).let { if (it != 0) return it }
        // A release sorts after every prerelease of itself.
        if (prerelease.isEmpty() != other.prerelease.isEmpty()) return if (prerelease.isEmpty()) 1 else -1
        for (i in 0 until minOf(prerelease.size, other.prerelease.size)) {
            val c = compareIdentifier(prerelease[i], other.prerelease[i])
            if (c != 0) return c
        }
        return prerelease.size.compareTo(other.prerelease.size)
    }

    override fun toString(): String = text

    companion object {
        /** A part of what a prerelease adds to the numbers: a number, as strict as theirs, or a word. */
        private const val PRE = """(?:0|[1-9]\d*|\d*[A-Za-z-][0-9A-Za-z-]*)"""

        private val PATTERN = Regex("""^v?(0|[1-9]\d*)\.(0|[1-9]\d*)\.(0|[1-9]\d*)(?:-($PRE(?:\.$PRE)*))?(?:\+[0-9A-Za-z-]+(?:\.[0-9A-Za-z-]+)*)?$""")

        /** Null for anything npm would not call a version. */
        fun parse(text: String): ServerVersion? {
            val m = PATTERN.matchEntire(text.trim()) ?: return null
            val (major, minor, patch, pre) = m.destructured
            val ids = if (pre.isEmpty()) emptyList() else pre.split('.')
            return ServerVersion(
                major.toIntOrNull() ?: return null,
                minor.toIntOrNull() ?: return null,
                patch.toIntOrNull() ?: return null,
                ids,
                text.trim(),
            )
        }

        /**
         * The versions in [output], all that `npm view signalk-server versions --json` printed, or
         * null when it holds no whole list, or none with a version in it. Warnings are printed
         * among it (npm's own, Node's, Android's linker's), and one line of those must not cost the
         * owner the list ([listed]).
         */
        fun published(output: String): List<String>? {
            val whole = try {
                Json.parse(output)
            } catch (_: Json.ParseException) {
                null
            }
            val versions = if (whole is List<*>) whole.map { it as? String ?: return null } else listed(output.lines().map { it.trim() })
            return versions?.takeIf { list -> list.any { parse(it) != null } }
        }

        /**
         * npm's array out of the [lines] of its output, or null unless every line of it is there
         * and whole: npm writes it with a version on each line, a comma after all but the last. A line among
         * them that is not one is passed over only when nothing of the array can be in it: a
         * warning is a sentence, while an entry of any kind has a comma at its end (all but the
         * last, without which the one before it has one too many), and one word alone may be what is
         * left of a version. A list short of a version would be kept as the newest news, and say
         * that an old server is up to date.
         */
        private fun listed(lines: List<String>): List<String>? {
            val first = lines.indexOf("[")
            val last = lines.lastIndexOf("]")
            if (first < 0 || last < first) return null
            val (own, others) = lines.subList(first + 1, last).partition { LISTED.matches(it) }
            if (others.any { '"' in it || ENTRY.matches(it) }) return null
            val inOrder = own.indices.all { own[it].endsWith(',') == (it < own.lastIndex) }
            return own.map { it.removeSuffix(",").trim('"') }.takeIf { list -> inOrder && list.all { parse(it) != null } }
        }

        /** What may be an entry of an array, or what is left of one. */
        private val ENTRY = Regex("\\S+|.*,")

        /** A version on a line of its own in npm's array. */
        private val LISTED = Regex("\"[^\"\\\\]+\",?")

        /**
         * What `npm view signalk-server versions --json` lists, parsed, newest first; betas only
         * when [withPrereleases]. Anything unparseable is dropped rather than failing the list.
         */
        fun newestFirst(texts: List<String>, withPrereleases: Boolean = false): List<ServerVersion> =
            texts.mapNotNull(::parse).filter { withPrereleases || it.isStable }.distinct().sortedDescending()

        private fun compareIdentifier(a: String, b: String): Int {
            val x = a.toLongOrNull()
            val y = b.toLongOrNull()
            return when {
                x != null && y != null -> x.compareTo(y)
                // Numeric identifiers sort before alphanumeric ones.
                x != null -> -1
                y != null -> 1
                else -> a.compareTo(b)
            }
        }
    }
}
