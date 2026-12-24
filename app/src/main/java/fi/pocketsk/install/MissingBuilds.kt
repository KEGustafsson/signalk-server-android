package fi.pocketsk.install

import fi.pocketsk.bridge.Json
import java.io.File
import java.io.IOException
import java.net.URLEncoder

/**
 * The native addons installed without an Android build (docs/PLAN.md §16 12.4), for the Dock to
 * name and offer to request. npm's launcher records them when an install leaves one without its
 * addon (runtime-tools/npm/prebuilds.js), one file for each tree an install went into, in [DIR] in
 * [fi.pocketsk.node.NodeRuntime.prebuilds]: the App Store's log says so too, but it is gone once
 * the install is over, and the plugin that needs the addon only fails when the server loads it.
 *
 * The record says what an install found; the Dock shows what is still so. A package removed since,
 * installed again in another version, or that built an addon of its own is no longer missing
 * ([stillMissing]); one whose build a later install placed, now that the Release has it, drops
 * out because that install rewrites its tree's record. One that nothing on a phone needs
 * ([NOT_NEEDED]) is not recorded, and is passed over in a record made before it was known.
 *
 * [parse] and [requestUrl] are pure and tested; [read] looks at the files.
 */
internal object MissingBuilds {

    /** A package without an Android build: its name and version, and where it is installed. */
    data class Missing(val name: String, val version: String, val dir: String)

    /**
     * One tree's record's packages, in the order recorded: `{"format":1,"root":...,"missing":[...]}`.
     * A record of another format, or no record at all, has none; an entry that is not a package is
     * skipped.
     */
    fun parse(json: String): List<Missing> {
        val parsed = try {
            Json.parse(json)
        } catch (_: Json.ParseException) {
            return emptyList()
        }
        if (parsed !is Map<*, *> || parsed["format"] != FORMAT) return emptyList()
        val missing = parsed["missing"] as? List<*> ?: return emptyList()
        return missing.mapNotNull { e ->
            val m = e as? Map<*, *> ?: return@mapNotNull null
            val name = m["name"] as? String ?: return@mapNotNull null
            val version = m["version"] as? String ?: return@mapNotNull null
            val dir = m["dir"] as? String ?: return@mapNotNull null
            if (name.isBlank() || version.isBlank() || dir.isBlank()) null else Missing(name, version, dir)
        }
    }

    /**
     * Whether the package recorded as [m] is installed in [m]'s directory still, in that version,
     * without an addon of its own: none in `build/Release`, which the package's own build fills,
     * nor in `prebuilds/android-arm64`, where node-gyp-build looks too. A build the launcher put
     * in `build/Release` ([MARKER] beside it) does not count: the launcher records a package only
     * after it has looked for its build, so a marked build still there is one for another runtime
     * (a nodejs-mobile update changed the C++ API ABI), and a fresh one placed since rewrites the
     * record without the package anyway. Nor does one of the package's own where the app loads no
     * such addon ([ownAddons] false: the Play Store's version, own-addons.js).
     */
    fun stillMissing(m: Missing, ownAddons: Boolean = true): Boolean {
        val dir = File(m.dir)
        val version = try {
            (Json.parse(File(dir, "package.json").readText()) as? Map<*, *>)?.get("version")
        } catch (_: IOException) {
            null
        } catch (_: Json.ParseException) {
            null
        }
        if (version != m.version) return false
        if (!ownAddons) return true
        fun hasAddon(d: File) = d.listFiles()?.any { it.isFile && it.name.endsWith(".node") } == true
        val release = File(dir, "build/Release")
        val ownBuild = hasAddon(release) && !File(release, MARKER).exists()
        return !ownBuild && !hasAddon(File(dir, "prebuilds/android-arm64"))
    }

    /**
     * The packages the records in [dir] name that are still without a build, each name and
     * version once (one package can sit in several trees), the trees in their files' order; none
     * when there are no records. A file being written is staged under a dot name, which is
     * skipped. Reads files: off the main thread.
     */
    fun read(dir: File, ownAddons: Boolean = true): List<Missing> {
        val files = dir.listFiles { f -> f.isFile && f.name.endsWith(".json") && !f.name.startsWith(".") }.orEmpty()
        return files.sortedBy { it.name }.flatMap { f ->
            try {
                parse(f.readText())
            } catch (_: IOException) {
                emptyList()
            }
        }.filter { it.name !in NOT_NEEDED && stillMissing(it, ownAddons) }.distinctBy { it.name to it.version }
    }

    /**
     * A new issue on this repository asking for [m]'s Android build, its title and text filled in:
     * the prebuilds are built from `prebuilds/packages.json` here, and a line there is what adds a
     * package. [appVersion] and [runtime] (nodejs-mobile's version, which fixes the Node C++ API
     * ABI a build must load under) say which build would load.
     */
    fun requestUrl(m: Missing, appVersion: String, runtime: String): String {
        val title = "Android build for ${m.name}@${m.version}"
        val body = """
            |The App Store installed `${m.name}` ${m.version}, a native addon, and the `prebuilds` Release has no Android build of it yet, so the plugin that needs it does not load.
            |
            |Please add it to `prebuilds/packages.json`.
            |
            |- App: $appVersion
            |- Runtime: nodejs-mobile $runtime
            |- Plugin that needs it:
        """.trimMargin()
        return "$ISSUES_NEW?title=${encode(title)}&body=${encode(body)}"
    }

    private fun encode(s: String) = URLEncoder.encode(s, "UTF-8").replace("+", "%20")

    /** The records' directory in the prebuilds directory, as prebuilds.js writes them. */
    const val DIR = "missing"

    /** What prebuilds.js leaves in `build/Release` beside a build it put there. */
    const val MARKER = ".pocketsk-prebuild"

    /** Packages whose addon no phone can use and that load without it: prebuilds.js's list, with the reasons. */
    val NOT_NEEDED = setOf("@canboat/canboatjs")

    private const val FORMAT = 1.0

    private const val ISSUES_NEW = "https://github.com/KEGustafsson/signalk-server-android/issues/new"
}
