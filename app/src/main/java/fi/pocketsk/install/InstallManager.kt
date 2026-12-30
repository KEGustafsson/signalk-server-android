package fi.pocketsk.install

import android.content.Context
import android.system.ErrnoException
import android.system.Os
import fi.pocketsk.R
import fi.pocketsk.net.Failure
import fi.pocketsk.node.NodeProcess
import fi.pocketsk.node.NodeRuntime
import fi.pocketsk.server.DataStore
import fi.pocketsk.server.DataVolumes
import fi.pocketsk.server.FileTree
import fi.pocketsk.server.ServerState
import fi.pocketsk.server.ServerStatus
import fi.pocketsk.server.WholeFile
import fi.pocketsk.signalk.SignalKClient
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.Writer
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Installs signalk-server into the inactive slot, proves it starts, and makes it live
 * (docs/PLAN.md §5.1–5.2):
 *
 * 1. pick the slot `files/sk/current` does not point at ([Slots.inactive]) and wipe it;
 * 2. `npm install -g --prefix <slot> <spec>`, its output to [Listener] and `files/logs/install.log`;
 * 3. smoke test: the new server started on port 3999 with a copy of the live configuration and
 *    sample data, until `GET /signalk` answers or 60 s pass, then stopped with its process group;
 * 4. promote: `current` repointed in one rename, so a reader sees the old link or the new one;
 * 5. record the outcome in `files/sk/install-history.json` ([InstallHistory]).
 *
 * The inactive slot holds the version before the live one, the one [rollback] goes back to, so
 * an install gives that up: with two slots there is room for the live version and one other.
 * A failed install empties the slot again rather than leave a server there that never passed
 * its smoke test, which [rollback] would otherwise make live. An install the app did not live to
 * finish (killed during npm's minutes) cannot empty it: a marker beside the slot, written before
 * the wipe and removed only once the trial run passed, keeps such a slot out of [installedVersion]
 * and so out of [rollback], though npm may have left a whole `package.json` in it.
 *
 * Restarting the live server from the new slot and watching it ([HealthGate]) is the
 * supervisor's (§6, SignalKService); a failed gate comes back here as [rollback]. Plugins and
 * webapps live in `.signalk/node_modules`, outside the slots, so they survive both.
 *
 * Everything here blocks (npm runs for minutes) and is called from a worker thread, one install
 * or rollback at a time in the process: [InstallJob] runs it for the screens.
 *
 * Unlike the plan's first sketch this is a blocking API with a listener, not a suspend function
 * returning a Flow: the app has no coroutines and adds no library for one caller.
 */
internal class InstallManager(context: Context, private val runtime: NodeRuntime) {
    private val app = context.applicationContext
    private val sk = runtime.slots.parentFile ?: File(app.filesDir, "sk")
    private val historyFile = File(sk, "install-history.json")
    private val versionsFile = File(sk, "versions.json")
    private val logFile = File(app.filesDir, "logs/install.log")

    /** Where an install comes from (§5.1). The GitHub mirror is not here yet. */
    sealed interface Source {
        /** The npm registry: [version], or the latest release when null. */
        data class Registry(val version: String? = null) : Source

        /**
         * A `.tgz` made by `npm pack` on any machine (sideload): the server without the packages it
         * depends on, which npm still downloads.
         */
        data class Tarball(val file: File) : Source

        /**
         * A `.tgz` at an `https://` address ([VersionChoices.webAddress]): a build published by CI or
         * attached to a release, which npm downloads and installs as it would a version.
         */
        data class Url(val url: String) : Source
    }

    /** How an install is going; [tail] is the last lines of its log. */
    sealed interface State {
        data class Installing(val slot: String, val tail: String) : State
        data class Verifying(val slot: String, val tail: String) : State
        /** [history] includes this install, so a screen can show it without reading the file itself. */
        data class Done(val version: String, val slot: String, val history: InstallHistory) : State
        data class Failed(val reason: String, val tail: String) : State
    }

    fun interface Listener {
        /** Called on the installing thread, at most twice a second while output streams. */
        fun onState(state: State)
    }

    /** The slot `current` points at, or null on a phone where nothing has been made live. */
    fun liveSlot(): String? = try {
        Slots.nameOf(Os.readlink(runtime.current.absolutePath))
    } catch (_: ErrnoException) {
        null
    }

    /**
     * The signalk-server version installed in [slot], read from its package.json; null if none,
     * or if an install into it never finished ([installingMarker]).
     */
    fun installedVersion(slot: String): String? =
        if (installingMarker(slot).exists()) null else packageVersion(slot)

    /** The version npm wrote into [slot]'s package.json, finished or not. */
    private fun packageVersion(slot: String): String? {
        val pkg = File(slotDir(slot), "lib/node_modules/signalk-server/package.json")
        return try {
            JSONObject(pkg.readText()).optString("version").ifEmpty { null }
        } catch (_: IOException) {
            null
        } catch (_: JSONException) {
            null
        }
    }

    /**
     * What has happened on this phone so far; empty when the file is missing or unreadable. Read
     * without the install lock, which an install holds for minutes: the file is only ever
     * replaced whole, by a rename, so a reader sees the old one or the new one.
     */
    fun history(): InstallHistory = readHistory()

    /**
     * signalk-server's published versions, newest first, from `npm view signalk-server versions`,
     * remembered for [maxAgeMs] in `files/sk/versions.json` so the Updates card does not ask the
     * registry every time it is opened. Throws [IOException] when npm cannot answer and nothing
     * is remembered, or when it was to be asked now (a [maxAgeMs] of 0): an old list would have
     * the owner's own "Check for updates" say "Up to date" with the phone offline.
     */
    @Throws(IOException::class)
    fun listAvailable(withPrereleases: Boolean = false, maxAgeMs: Long = VERSIONS_MAX_AGE_MS): List<ServerVersion> {
        val cached = readVersions()
        val texts = if (cached != null && System.currentTimeMillis() - cached.first < maxAgeMs) {
            cached.second
        } else {
            val fetched = try {
                fetchVersions()
            } catch (e: IOException) {
                cached?.second?.takeIf { maxAgeMs > 0 } ?: throw e
            }
            // Only a cache: an answer npm gave is used even when it cannot be kept.
            if (fetched !== cached?.second) {
                try {
                    writeVersions(fetched)
                } catch (_: IOException) {
                    // Asked again next time.
                }
            }
            fetched
        }
        return ServerVersion.newestFirst(texts, withPrereleases)
    }

    /**
     * Installs from [source] into the inactive slot, smoke-tests it and promotes it; returns the
     * final [State.Done] or [State.Failed], having told [listener] along the way. A version the
     * health gate rolled back before ([InstallHistory.isBad]) is refused unless [allowBad]. The
     * live slot is touched only by the promotion, and not at all when anything fails.
     *
     * [onPromoting] hears the version just before `current` moves to it, under the same lock as
     * [rollback]: whatever the supervisor must know about a new live version (that it owes a
     * health gate) is then recorded before any rollback waiting for the lock can see it live.
     * After the call returns would be too late: the supervisor could start it ungated meanwhile.
     */
    fun install(
        source: Source,
        allowBad: Boolean = false,
        onPromoting: (String) -> Unit = {},
        listener: Listener,
    ): State {
        // Waited for before the lock, not under it: the rollback that ends that run takes the
        // lock too, and would wait for this wait. Under the lock the run only checks again.
        val until = System.nanoTime() + OLD_RUN_WAIT_MS * 1_000_000
        while (oldRunIn(Slots.inactive(liveSlot())) && System.nanoTime() < until) Thread.sleep(POLL_MS)
        return synchronized(LOCK) { Run(source, allowBad, onPromoting, listener).execute() }
    }

    /** The slot a starting or running server runs from; null when none runs. */
    private fun runningFrom(state: ServerState): String? = when (state) {
        is ServerState.Starting -> state.slot
        is ServerState.Running -> state.slot
        else -> null
    }

    /**
     * Whether a server may still run from [slot]: right after a rollback `current` points at the
     * other slot, but the old run ends only when the supervisor gets to its restart. A server
     * stopping says no slot, and may be that old run until it has exited and been reaped, so it
     * counts whatever its slot.
     */
    private fun oldRunIn(slot: String): Boolean =
        ServerStatus.state.let { it == ServerState.Stopping || runningFrom(it) == slot }

    /**
     * Makes the other slot live again: the health gate's way out ([bad] true, the version left is
     * marked [InstallHistory.Outcome.BAD]) and the Updates card's "Rollback to …" ([bad] false).
     * Returns the slot now live, or null when there is nothing to go back to: no live slot, an
     * empty other slot, or a version there that was itself rolled back as bad.
     *
     * [onlyFrom] is the version the caller means to leave, checked under the same lock as an
     * install: the health gate's verdict is about one version, and an install may have made
     * another live while the rollback waited for it. That newer version is then left alone,
     * not marked bad for its predecessor's failure, and null is returned.
     *
     * [onlyFromSlot] is the slot the caller saw live, checked the same way: the Version page's
     * Roll back names it, so a second tap before the page caught up finds the other slot live
     * and does nothing, even when both slots hold the same version (after a reinstall), which a
     * version alone cannot tell apart.
     */
    fun rollback(bad: Boolean, reason: String? = null, onlyFrom: String? = null, onlyFromSlot: String? = null): String? = synchronized(LOCK) {
        val live = liveSlot() ?: return null
        if (onlyFromSlot != null && live != onlyFromSlot) return null
        if (onlyFrom != null && installedVersion(live) != onlyFrom) return null
        val target = Slots.inactive(live)
        val targetVersion = installedVersion(target) ?: return null
        val history = readHistory()
        if (history.isBad(targetVersion)) return null
        promote(target)
        val liveVersion = installedVersion(live)
        writeHistory(
            history + InstallHistory.Entry(
                System.currentTimeMillis(), liveVersion ?: "?", live, SOURCE_ROLLBACK, InstallHistory.goingBack(bad, liveVersion, targetVersion),
                reason ?: "back to $targetVersion in slot $target",
            ),
        )
        target
    }

    /**
     * Appends [e], class and all, to the install log, which the diagnostics bundle carries: the
     * owner is shown [Failure.text], and whoever helps reads this. A log that cannot be written
     * loses the line, not the failure, which still reaches the screen.
     */
    fun noteFailure(e: Throwable) {
        try {
            logFile.parentFile?.mkdirs()
            logFile.appendText("failed: $e" + (e.cause?.let { " ($it)" } ?: "") + "\n")
        } catch (_: IOException) {
            // Said on the screen all the same.
        }
    }

    /** One install, from the wipe to the record; the tail and its throttle are its own. */
    private inner class Run(
        private val source: Source,
        private val allowBad: Boolean,
        private val onPromoting: (String) -> Unit,
        private val listener: Listener,
    ) {
        private val tail = ArrayDeque<String>()
        private var lastPost = 0L
        private val slot = Slots.inactive(liveSlot())

        /** True from the smoke test on, so the output that follows is reported as [State.Verifying]. */
        private var verifying = false

        /** True once the slot has been wiped for this install, so a failure empties it again. */
        private var wiped = false

        /** The version made live, once it is: from then on nothing is a failure of this install. */
        private var promoted: String? = null

        fun execute(): State {
            val state = try {
                attempt()
            } catch (e: Exception) {
                // Broadly: whatever went wrong, it is recorded and reported, not thrown at a screen.
                // After the promotion the install has happened, whatever the log does (closing it
                // can still throw on a full disk), so it is reported as done.
                // The owner reads the plain words; the install log and the history keep the exception.
                promoted?.let { State.Done(it, slot, readHistory()) } ?: run {
                    noteFailure(e)
                    fail(Failure.text(e), detail = "$e")
                }
            }
            listener.onState(state)
            return state
        }

        private fun attempt(): State {
            (source as? Source.Registry)?.version?.let { if (!allowBad && readHistory().isBad(it)) return refused(it) }
            runtime.ensureExtracted()
            checkOldRun()
            // Looked at when it was picked, and again now that the kept version is about to go: it
            // lies in the cache, which Android may have cleared since.
            if (source is Source.Tarball && !VersionChoices.isServer(source.file)) return fail(app.getString(R.string.install_file_gone))
            // The kept version goes only when npm is there to put another in its place: what a file
            // depends on comes from its registry too. Not by asking for the version, which npm
            // answers from its cache when it is offline.
            if (installedVersion(slot) != null) ask("ping")
            val dir = slotDir(slot)
            // Before the wipe: from here until the trial run passes, the slot is no version.
            val marker = installingMarker(slot)
            marker.parentFile?.mkdirs()
            if (!marker.exists() && !marker.createNewFile()) throw IOException(app.getString(R.string.install_no_folder), IOException("could not create $marker"))
            wiped = true
            FileTree.delete(dir)
            // The owner reads the message; the folder, which names the install slot, goes to the log as the cause.
            if (!dir.mkdirs()) throw IOException(app.getString(R.string.install_no_folder), IOException("could not create $dir"))
            logFile.parentFile?.mkdirs()
            return logFile.bufferedWriter().use { log ->
                val spec = when (source) {
                    is Source.Registry -> source.version?.let { "$PACKAGE@$it" } ?: PACKAGE
                    is Source.Tarball -> source.file.absolutePath
                    is Source.Url -> source.url
                }
                val logged = (source as? Source.Url)?.let { VersionChoices.forLog(it.url) } ?: spec
                logOnly(log, "$ npm install -g --prefix $dir $logged ${NPM_ARGS.joinToString(" ")}")
                // Published now, not with npm's first line: a screen recreated before it has a state to replay.
                listener.onState(State.Installing(slot, tailText()))
                var npmError: String? = null
                val code = runtime.npm("install", "-g", "--prefix", dir.absolutePath, spec, *NPM_ARGS)
                    .drain(INSTALL_TIMEOUT_S) {
                        npmError = npmError ?: Failure.npm(it)
                        // npm names the address it fetched, as it understood it: the log and the
                        // screen get every address without its credential.
                        line(log, VersionChoices.redact(it), now = false)
                    }
                when {
                    code == null -> return@use fail(app.getString(R.string.install_slow, INSTALL_TIMEOUT_S / 60), log)
                    code != 0 -> return@use fail(npmError ?: app.getString(R.string.install_npm_failed, code), log)
                }
                val version = packageVersion(slot) ?: return@use fail(app.getString(R.string.install_not_server), log)
                if (!allowBad && readHistory().isBad(version)) return@use refused(version, log)
                verifying = true
                listener.onState(State.Verifying(slot, tailText()))
                smokeTest(dir, log)?.let { return@use fail(it, log, version) }
                if (!marker.delete() && marker.exists()) {
                    logOnly(log, "could not delete $marker")
                    return@use fail(app.getString(R.string.install_no_folder), log, version)
                }
                onPromoting(version)
                promote(slot)
                // Live from here on: nothing that fails afterwards may empty the slot.
                wiped = false
                promoted = version
                record(version, InstallHistory.Outcome.PROMOTED, null)
                logOnly(log, "signalk-server $version is live in slot $slot")
                State.Done(version, slot, readHistory())
            }
        }

        /**
         * Refuses to wipe a slot a server may still run from ([oldRunIn]). [install] waited for
         * that before taking the lock; still so now, the install fails at once rather than hold
         * the lock that the rollback ending the run needs.
         */
        private fun checkOldRun() {
            if (oldRunIn(slot)) throw IOException(app.getString(R.string.install_old_run))
        }

        /**
         * Starts the new server on [SMOKE_PORT] with a copy of the live configuration and sample
         * data, and waits for its discovery document; null when it answered, otherwise why not.
         * The copy has mDNS and SSL off: the test server must neither announce a second Signal K
         * server on the boat's network nor move to its HTTPS port, and every listener it has
         * moves to a port of its own, beside the live server's, on 127.0.0.1 alone
         * ([NodeRuntime.LOOPBACK_ENV]): only this phone polls it, and its copy of the live
         * security settings is nothing to offer the boat's network for a minute.
         */
        private fun smokeTest(dir: File, log: Writer): String? {
            val verify = File(app.cacheDir, "verify")
            FileTree.delete(verify)
            try {
                copyConfig(verify, log)?.let { return it }
                quietSettings(File(verify, "settings.json"), log)
                val client = SignalKClient(app, "http://127.0.0.1:$SMOKE_PORT", null)
                // Something else answering there would pass a test the new server never took.
                if (client.endpoints() is SignalKClient.Result.Ok) {
                    return app.getString(R.string.install_trial_port, SMOKE_PORT)
                }
                logOnly(log, "$ PORT=$SMOKE_PORT DISABLEPLUGINS=1 signalk-server --sample-nmea0183-data   # smoke test")
                val node = runtime.spawn(
                    runtime.serverMain(dir).absolutePath, "--sample-nmea0183-data",
                    extraEnv = mapOf(
                        "SIGNALK_NODE_CONFIG_DIR" to verify.absolutePath,
                        "PORT" to "$SMOKE_PORT",
                        "TCPSTREAMPORT" to "$SMOKE_TCP_PORT",
                        "NMEA0183PORT" to "$SMOKE_NMEA_PORT",
                        // No plugin runs in the trial: the bridge's would take the phone's sensors
                        // and alarms from the live server, and others would talk to the boat.
                        DISABLE_PLUGINS to "1",
                        NodeRuntime.LOOPBACK_ENV to NodeRuntime.LOOPBACK_ON,
                    ),
                )
                val p = node.process
                try {
                    // Read while the poll runs, or a chatty server fills its pipe and stalls.
                    val reader = thread(name = "install-smoke-log", isDaemon = true) {
                        try {
                            p.inputStream.bufferedReader().forEachLine { synchronized(log) { line(log, it, now = false) } }
                        } catch (_: IOException) {
                            // The stream closes under it when the group is killed.
                        }
                    }
                    val started = System.nanoTime()
                    var answered = false
                    while (p.isAlive && System.nanoTime() - started < SMOKE_TIMEOUT_NS) {
                        // An answer counts only while the new server still runs: its own.
                        if (client.endpoints() is SignalKClient.Result.Ok && p.isAlive) {
                            answered = true
                            break
                        }
                        Thread.sleep(POLL_MS)
                    }
                    val ms = (System.nanoTime() - started) / 1_000_000
                    val exited = !p.isAlive
                    stop(node)
                    reader.join(DRAIN_MS)
                    return synchronized(log) {
                        when {
                            answered -> {
                                line(log, "(the new server answered after $ms ms)", now = true)
                                null
                            }
                            exited -> app.getString(R.string.install_trial_stopped, p.exitValue())
                            else -> app.getString(R.string.install_trial_silent, SMOKE_TIMEOUT_NS / 1_000_000_000)
                        }
                    }
                } finally {
                    // Whatever threw meanwhile, neither the trial server nor anything it started
                    // outlives the trial; stopping one already stopped only reaps it again.
                    stop(node)
                }
            } finally {
                // Never deleteRecursively: the copy holds links to the live data and the bridge's plugin.
                FileTree.deleteQuietly(verify)
            }
        }

        /** SIGTERM to the trial's process group, SIGKILL after [STOP_TIMEOUT_S], and reaped. */
        private fun stop(node: NodeProcess) {
            if (node.process.isAlive) node.terminate()
            if (!node.process.waitFor(STOP_TIMEOUT_S, TimeUnit.SECONDS)) node.kill()
            node.process.waitFor()
            node.reap()
        }

        /**
         * The live configuration, plugins and all, copied with the system's own `cp -a` so its
         * symlinks (`node_modules/.bin`) stay links. A phone with no configuration yet gets an
         * empty one, as a first start would. Data folders on a card ([DataStore]) are links too,
         * and become empty folders in the copy ([DataStore.detach]).
         */
        private fun copyConfig(verify: File, log: Writer): String? {
            val live = runtime.configDir
            if (live.list().isNullOrEmpty()) {
                if (verify.mkdirs()) return null
                logOnly(log, "could not create $verify")
                return app.getString(R.string.install_no_folder)
            }
            // Its few lines of output go to a file, not a pipe, so its deadline holds even if it hangs.
            val out = File(app.cacheDir, "verify-cp.txt")
            try {
                val cp = ProcessBuilder(CP, "-a", live.absolutePath, verify.absolutePath)
                    .redirectErrorStream(true)
                    .redirectOutput(out)
                    .start()
                val finished = cp.waitFor(COPY_TIMEOUT_S, TimeUnit.SECONDS)
                if (!finished) {
                    cp.destroyForcibly()
                    cp.waitFor()
                }
                if (out.isFile) out.forEachLine { line(log, it, now = false) }
                return when {
                    !finished -> app.getString(R.string.install_trial_copy_slow)
                    cp.exitValue() != 0 -> {
                        logOnly(log, "cp exit code ${cp.exitValue()}")
                        app.getString(R.string.install_trial_copy)
                    }
                    else -> try {
                        // Data folders on a card are links in the copy: the test must not write the live data.
                        DataStore(verify, { line(log, it, now = false) }, DataVolumes::free).detach()
                        null
                    } catch (e: IOException) {
                        logOnly(log, "preparing the trial run's configuration failed: $e")
                        app.getString(R.string.install_trial_copy)
                    }
                }
            } finally {
                out.delete()
            }
        }

        private fun quietSettings(settings: File, log: Writer) {
            val json = try {
                if (settings.isFile) JSONObject(settings.readText()) else JSONObject()
            } catch (_: JSONException) {
                // The test then runs on the server's defaults, still a test of the new version.
                line(log, "(settings.json does not parse: the trial run uses the server's defaults)", now = true)
                JSONObject()
            }
            // Nor any connection of the boat's: a trial fed sample data must not send it to a
            // gateway or plotter, so its own sample stream is the only provider it runs.
            json.put("mdns", false).put("ssl", false).put("pipedProviders", JSONArray())
            settings.writeText(json.toString(2))
        }

        private fun refused(version: String, log: Writer? = null): State =
            fail(app.getString(R.string.install_refused, version), log, version)

        /** Ends the install with [reason] on screen; the log and the history get [detail]. */
        private fun fail(reason: String, log: Writer? = null, version: String? = null, detail: String = reason): State {
            log?.let { line(it, "failed: $detail", now = true) }
            if (wiped) FileTree.deleteQuietly(slotDir(slot))
            record(version ?: (source as? Source.Registry)?.version ?: "?", InstallHistory.Outcome.FAILED, detail)
            return State.Failed(reason, tailText())
        }

        private fun record(version: String, outcome: InstallHistory.Outcome, detail: String?) {
            val from = when (source) {
                is Source.Registry -> SOURCE_REGISTRY
                is Source.Tarball -> source.file.name
                is Source.Url -> VersionChoices.forLog(source.url)
            }
            try {
                writeHistory(readHistory() + InstallHistory.Entry(System.currentTimeMillis(), version, slot, from, outcome, detail))
            } catch (_: IOException) {
                // A history that cannot be written loses one line, not the install.
            }
        }

        private fun line(log: Writer, text: String, now: Boolean) {
            log.appendLine(text)
            tail.addLast(text)
            while (tail.size > TAIL_LINES) tail.removeFirst()
            val t = System.nanoTime()
            if (!now && t - lastPost < UPDATE_INTERVAL_NS) return
            lastPost = t
            log.flush()
            listener.onState(if (verifying) State.Verifying(slot, tailText()) else State.Installing(slot, tailText()))
        }

        /**
         * A line for the log file alone: the commands with their install folder, and exceptions.
         * The tail is on the Dock's and the setup page's screen, which shows npm's and the
         * server's own output and the app's lines in the owner's words.
         */
        private fun logOnly(log: Writer, text: String) {
            log.appendLine(text)
            log.flush()
        }

        private fun tailText() = tail.joinToString("\n")
    }

    private fun slotDir(slot: String) = File(runtime.slots, slot)

    /** Beside [slot], not in it: npm's wipe and install of the slot cannot take it away. */
    private fun installingMarker(slot: String) = File(runtime.slots, "$slot$INSTALLING")

    /** Points `current` at [slot] in one rename over the old link, never a moment without one. */
    private fun promote(slot: String) {
        val next = File(sk, "current.new")
        next.delete()
        Os.symlink(Slots.linkTarget(slot), next.absolutePath)
        Os.rename(next.absolutePath, runtime.current.absolutePath)
    }

    /**
     * signalk-server's versions as npm's registry has them now. With an empty cache of its own each
     * time: offline npm answers from its cache, ends well and says nothing of it.
     */
    private fun fetchVersions(): List<String> = synchronized(VIEW_LOCK) {
        runtime.ensureExtracted()
        val cache = File(app.cacheDir, "npm-view")
        FileTree.deleteQuietly(cache)
        try {
            val said = ask("view", PACKAGE, "versions", "--json", "--cache=${cache.path}")
            // With what npm said instead, which is all there is to find the reason by.
            ServerVersion.published(said) ?: throw IOException(Failure.npmUnreadable(VersionChoices.redact(said)))
        } finally {
            FileTree.deleteQuietly(cache)
        }
    }

    /**
     * What npm says to [args], a question to its registry; throws [IOException], in the owner's words,
     * when it cannot be asked. With one try more, not npm's two: offline, the second would come after
     * [ASK_TIMEOUT_S], and all there was to say would be that nothing answered in time.
     */
    private fun ask(vararg args: String): String {
        val out = StringBuilder()
        var npmError: String? = null
        val code = runtime.npm(*args, "--fetch-retries=1").drain(ASK_TIMEOUT_S) {
            npmError = npmError ?: Failure.npm(it)
            out.appendLine(it)
        }
        if (code != 0) {
            throw IOException(if (code == null) app.getString(R.string.failure_timeout) else npmError ?: app.getString(R.string.install_npm_failed, code))
        }
        return out.toString()
    }

    private fun readVersions(): Pair<Long, List<String>>? = try {
        val json = JSONObject(versionsFile.readText())
        val a = json.getJSONArray("versions")
        json.getLong("fetchedAt") to List(a.length()) { a.getString(it) }
    } catch (_: IOException) {
        null
    } catch (_: JSONException) {
        null
    }

    private fun writeVersions(versions: List<String>) {
        val json = JSONObject().put("fetchedAt", System.currentTimeMillis()).put("versions", JSONArray(versions))
        writeAtomically(versionsFile, json.toString())
    }

    /**
     * The history file, entry by entry: one entry this build cannot read (a newer build's outcome,
     * a damaged line) is left out alone, because the next write would otherwise replace the whole
     * file with what was read, BAD markers and all.
     */
    private fun readHistory(): InstallHistory {
        val a = try {
            JSONArray(historyFile.readText())
        } catch (_: IOException) {
            return InstallHistory()
        } catch (_: JSONException) {
            return InstallHistory()
        }
        return InstallHistory(
            (0 until a.length()).mapNotNull { i ->
                try {
                    val e = a.getJSONObject(i)
                    InstallHistory.Entry(
                        at = e.getLong("at"),
                        version = e.getString("version"),
                        slot = e.getString("slot"),
                        source = e.getString("source"),
                        outcome = InstallHistory.Outcome.valueOf(e.getString("outcome")),
                        detail = e.optString("detail").ifEmpty { null },
                    )
                } catch (_: JSONException) {
                    null
                } catch (_: IllegalArgumentException) {
                    // An outcome this build does not know, from a newer one.
                    null
                }
            },
        )
    }

    private fun writeHistory(history: InstallHistory) {
        val a = JSONArray()
        for (e in history.entries) {
            a.put(
                JSONObject()
                    .put("at", e.at)
                    .put("version", e.version)
                    .put("slot", e.slot)
                    .put("source", e.source)
                    .put("outcome", e.outcome.name)
                    .apply { e.detail?.let { put("detail", it) } },
            )
        }
        writeAtomically(historyFile, a.toString(2))
    }

    /** One writer at a time: two screens may be reading the versions at once. */
    private fun writeAtomically(file: File, text: String) = synchronized(WRITE_LOCK) { WholeFile.write(file, text) }

    companion object {
        const val PACKAGE = "signalk-server"

        /** Where the smoke test answers, beside the live server's 3000 (§5.2). */
        const val SMOKE_PORT = 3999

        /** The test server's Signal K TCP stream and NMEA 0183 TCP ports, beside the live 8375 and 10110. */
        const val SMOKE_TCP_PORT = 8376
        const val SMOKE_NMEA_PORT = 10111

        /**
         * Global, as on a Pi (§5.1); scripts in the foreground so their output reaches the log, and
         * each request on a line of its own, or a lost connection shows nothing for many minutes.
         */
        private val NPM_ARGS = arrayOf("--omit=dev", "--no-audit", "--no-fund", "--foreground-scripts", "--loglevel=http")

        private const val SOURCE_REGISTRY = "npm"
        private const val SOURCE_ROLLBACK = "rollback"
        private const val CP = "/system/bin/cp"
        private const val INSTALL_TIMEOUT_S = 20 * 60L
        private const val ASK_TIMEOUT_S = 60L
        private const val COPY_TIMEOUT_S = 5 * 60L
        private const val SMOKE_TIMEOUT_NS = 60_000_000_000L
        private const val STOP_TIMEOUT_S = 10L
        private const val POLL_MS = 1_000L
        private const val DRAIN_MS = 2_000L
        private const val TAIL_LINES = 300
        private const val OLD_RUN_WAIT_MS = 30_000L
        private const val INSTALLING = ".installing"

        /** signalk-server's switch that leaves every plugin off (its interfaces/plugins.js). */
        private const val DISABLE_PLUGINS = "DISABLEPLUGINS"
        private const val UPDATE_INTERVAL_NS = 500_000_000L
        const val VERSIONS_MAX_AGE_MS = 24 * 60 * 60_000L

        /** One install or rollback at a time in the process: both rewrite the slots and `current`. */
        private val LOCK = Any()
        private val WRITE_LOCK = Any()

        /** One look at the versions at a time: each has the same folder for its cache. */
        private val VIEW_LOCK = Any()
    }
}
