package fi.pocketsk.server

import android.content.Context
import android.os.SystemClock
import fi.pocketsk.R
import fi.pocketsk.bridge.Bridge
import fi.pocketsk.bridge.BridgePlugin
import fi.pocketsk.install.HealthGate
import fi.pocketsk.install.InstallManager
import fi.pocketsk.install.Slots
import fi.pocketsk.net.Failure
import fi.pocketsk.net.Waiter
import fi.pocketsk.net.transportThread
import fi.pocketsk.node.NodeProcess
import fi.pocketsk.node.NodeRuntime
import fi.pocketsk.signalk.SignalKClient
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Runs the live signalk-server and keeps it running (docs/PLAN.md §6): the part of
 * [SignalKService] that knows nothing of notifications or locks.
 *
 * One `sk-supervisor` thread runs the server, `node <slot>/lib/node_modules/signalk-server/bin/
 * signalk-server`, from the slot `files/sk/current` points at when it starts, so a promotion
 * during a run changes nothing until the next one. Per run:
 *
 * - its output goes to [ServerLog] on an `sk-server-log` thread;
 * - an `sk-health` thread polls `GET /signalk` once a second until it answers, then every
 *   [HEALTH_POLL_MS] (§6's 30 s), and feeds the [HealthGate] while one is open; on the port
 *   `settings.json` names, read before the run, with SSL's redirect as the answer when SSL is
 *   on ([ServerEndpoint]), so a server moved off Signal K's defaults in the admin UI is not
 *   taken for a dead one and rolled back;
 * - when it ends, whatever is left of its process group is killed ([NodeProcess.reap]) before
 *   anything else, so no plugin's helper holds a port or a serial device against the next run.
 *
 * An exit nobody asked for goes to [RestartPolicy]; an exit asked for ([stop], [restart], a
 * failed gate) does not. A stop is SIGTERM to the group and SIGKILL [STOP_TIMEOUT_S] later if
 * the server is still there.
 *
 * The gate: [promoted] (from the installer) or [ServerPrefs.gateVersion] (a gate the process
 * died in) opens one when that version's first run starts. Three crashes in five minutes or no
 * answer within 90 s fail it: [InstallManager.rollback] makes the other slot live, marks this
 * version bad, and the server starts again from there. That call waits for an install in
 * progress to finish, since both rewrite `current`.
 *
 * Before every run the data folders are put where the owner chose ([placeData], [DataStore]): in
 * the app's folder on the phone's shared storage or on a card, which a computer sees over USB, and
 * which is waited for while it is out ([ServerState.Storage]). The files that stay in `.signalk`
 * are copied there too ([ConfigMirror]): every 30 s while the server runs, and once more when it
 * has ended; the computer's changes to those copies go into `.signalk` before the next start.
 *
 * LAN access ([ServerPrefs.lanAccess], docs/PLAN.md §11) is read before every run as well: off,
 * the server starts with [NodeRuntime.LOOPBACK_ENV] and it and its plugins listen on 127.0.0.1
 * alone. The Dock restarts a running server when the switch changes.
 *
 * Everything reported goes through [onState]; [onAlert] is for what the user should hear about
 * even with no screen open: a rollback, or giving up (with the [ServerState.Failed] it ends in).
 * Both are called on the supervisor's threads.
 */
internal class Supervisor(
    context: Context,
    private val runtime: NodeRuntime,
    private val log: ServerLog,
    private val prefs: ServerPrefs,
    private val onState: (ServerState) -> Unit,
    private val onAlert: (String, ServerState.Failed?) -> Unit,
) {
    private val app = context.applicationContext
    private val installs = InstallManager(app, runtime)
    private val policy = RestartPolicy()
    private val waiter = Waiter()

    /** Why the run in progress is being ended, if anyone asked. */
    private enum class Ask { NONE, STOP, RESTART, ROLLBACK }

    // All guarded by `this`.
    private var loop: Thread? = null
    private var wanted = false
    private var node: NodeProcess? = null
    private var ask = Ask.NONE

    /**
     * A [start] that came with the loop there but no server running: seen by the give-up in
     * [runLoop], which would otherwise drop it. Cleared at the loop's next pass, not at the spawn,
     * where one that came as a process died at once would be lost; a spawn it did ask for then
     * costs one more round of restarts at most. One that comes while the server runs asks for
     * nothing and is not noted.
     */
    private var startAsked = false
    private var gate: HealthGate? = null
    private var gateFor: String? = null

    /**
     * Whether the gate's version has been spawned since its gate opened: its clock starts at that
     * first spawn, not when the gate opened, since a run may wait first (a backup being restored,
     * which npm can take minutes over, or a card) and a server that has not started yet cannot be
     * blamed for not answering.
     */
    private var gateRan = false

    private var rollbackFirst = false
    private var gateFailure: String? = null

    /** The slot of the run in progress, set with [node]. */
    private var runSlot: String? = null

    /** When the data's card was last ejected ([storageEjected]), until it is seen gone. */
    private var ejectedAt: Long? = null

    /**
     * The card [ejectedAt] belongs to: a card chosen in the Dock after another was ejected is
     * not the one being taken out, and a card already in sends no mount to clear it.
     */
    private var ejectedVolume: String? = null

    /**
     * The folder a computer sees ([DataStore]'s root), as [placeData] last found it; null before.
     * Read and written under DataStore.LOCK, so a sync never goes to a root the data just left.
     */
    private var shown: File? = null

    // Of [mirror], on the supervisor's threads one at a time (under DataStore.LOCK): what was
    // last said, so a sync every 30 s says a thing once.
    private var mirrorWaiting = emptyList<String>()
    private val mirrorNoted = mutableSetOf<String>()
    private var mirrorError: String? = null

    @Volatile var state: ServerState = ServerState.Stopped
        private set

    /** True while the supervisor thread exists: running, starting, waiting or stopping. */
    val isActive: Boolean @Synchronized get() = loop != null

    /**
     * Starts the server unless it runs; one waiting out a backoff starts at once. [rollbackFirst]
     * makes the other slot live before the start (the "Roll back" of a server that gave up).
     */
    @Synchronized
    fun start(rollbackFirst: Boolean = false) {
        wanted = true
        if (rollbackFirst) this.rollbackFirst = true
        if (loop != null) {
            if (node?.process?.isAlive != true) startAsked = true
            if (state is ServerState.Waiting) waiter.wake()
            return
        }
        launch()
    }

    /** Stops the server and keeps it stopped. */
    @Synchronized
    fun stop() {
        wanted = false
        end(Ask.STOP)
    }

    /** Stops the server and starts it again, without counting it against the restart policy. */
    @Synchronized
    fun restart() {
        if (loop == null) return start()
        wanted = true
        end(Ask.RESTART)
    }

    /**
     * A new version was made live ([ServerPrefs.gateVersion] says which): a running server moves
     * to it now, under the health gate; a stopped one meets the gate on its next start. A run of
     * the live slot already (a gate rollback that found the new version live and started it) is
     * left be.
     */
    @Synchronized
    fun promoted() {
        if (loop == null) return
        val live = installs.liveSlot()
        if (node != null && live != null && live == runSlot) return
        restart()
    }

    /** The service is going: kill the group now, without the grace of [stop]. */
    @Synchronized
    fun shutdown() {
        wanted = false
        ask = Ask.STOP
        waiter.wake()
        node?.kill()
    }

    private fun end(why: Ask) {
        ask = why
        val n = node
        if (n == null) {
            // Between runs: waiting out a backoff, or about to spawn, which checks [ask] first.
            waiter.wake()
            return
        }
        publish(ServerState.Stopping)
        terminate(n)
    }

    /** SIGTERM to the group, SIGKILL [STOP_TIMEOUT_S] later if the server has not ended. */
    private fun terminate(n: NodeProcess) {
        n.terminate()
        thread(name = "sk-stop", isDaemon = true) {
            if (!n.process.waitFor(STOP_TIMEOUT_S, TimeUnit.SECONDS)) {
                log.note("still running ${STOP_TIMEOUT_S}s after SIGTERM: killing its process group")
                n.kill()
            }
        }
    }

    /** Under `this`. */
    private fun launch() {
        policy.reset()
        loop = transportThread("sk-supervisor", onError = { e ->
            log.note("supervisor failed: $e")
            synchronized(this) {
                wanted = false
                node?.kill()
            }
            finished(ServerState.Failed(Failure.text(e), rollbackTarget()))
        }) {
            finished(runLoop())
        }
    }

    /**
     * The loop has returned [last]: report it, unless a start came in after the loop decided to
     * end (a start that found the old loop still there only set [wanted]), which then gets a
     * loop of its own. Every way the loop gives up clears [wanted] first, so a set one here is
     * always a new request. Published under the lock, so a start right after cannot have its
     * Starting overtaken by this.
     */
    @Synchronized
    private fun finished(last: ServerState) {
        loop = null
        node = null
        if (wanted) return launch()
        publish(last)
        // Told only here, where the server is known to stay stopped: told as the loop gave up, a
        // start that came in between left a notice of failure, with a Roll back, for a server
        // that runs.
        if (last is ServerState.Failed) onAlert(last.reason, last)
    }

    /** Runs the server until it is stopped or given up on; returns the state to end in. */
    private fun runLoop(): ServerState {
        while (true) {
            val rollBack = synchronized(this) {
                if (!wanted) return ServerState.Stopped
                ask = Ask.NONE
                startAsked = false
                rollbackFirst.also { rollbackFirst = false }
            }
            if (rollBack) {
                val to = installs.rollback(bad = false, reason = "by hand, after the server gave up")
                log.note(to?.let { "rolled back by hand: slot $it is live" } ?: "nothing to roll back to")
                policy.reset()
            }
            val slot = installs.liveSlot()
            val version = slot?.let { installs.installedVersion(it) }
            if (slot == null || version == null) return failed(app.getString(R.string.server_not_installed))
            val main = runtime.serverMain(File(runtime.slots, slot))
            placeData()?.let { return it }
            // A stop, or a restart (a new choice in the Dock), that came during a long move: the
            // move is done, and the loop looks again before anything starts.
            if (synchronized(this) { !wanted || ask == Ask.RESTART }) continue
            // The card went while its data was being placed: back to waiting for it, not a start without it.
            if (dataCardGone()) continue
            val trial = armGate(version)
            val endpoint = readEndpoint()
            // Read once per run: a change in the Dock restarts the server to take effect.
            val lan = prefs.lanAccess
            // A restore of a backup writes .signalk's files and then has npm put the plugins back
            // (BackupJob), and a reset empties them (ResetJob): a server started meanwhile would
            // read half of it. Decided under the lock the restore looks at the state under, so
            // either the restore finds Starting and refuses, or this finds the restore and waits
            // for it to end; a reset stops the server first and waits for it.
            val restoring = synchronized(DataStore.LOCK) {
                held().also { if (!it) publish(ServerState.Starting(version, slot)) }
            }
            if (restoring) {
                waitForRestore(version)?.let { return it }
                continue
            }
            log.note(
                "starting signalk-server $version from slot $slot, HTTP on port ${endpoint.port}" +
                    (if (endpoint.ssl) " (redirecting to HTTPS)" else "") +
                    (if (trial) ", on trial after its promotion" else "") +
                    if (lan) "" else ", LAN access off: on 127.0.0.1 only",
            )
            // A wake left over from a stop that came between runs would cut the next backoff short.
            waiter.await(0)
            // The bridge's plugin, put in place again before every run (a new APK carries a new
            // one); a failure costs the phone's sensors, not the server.
            try {
                BridgePlugin.install(app, runtime)
            } catch (e: IOException) {
                log.note("android bridge plugin not installed: $e")
            }
            val startedAt = SystemClock.elapsedRealtime()
            val n = try {
                val env = mapOf(Bridge.ENV to Bridge.socketFile(app).absolutePath)
                runtime.spawn(main.absolutePath, extraEnv = if (lan) env else env + (NodeRuntime.LOOPBACK_ENV to NodeRuntime.LOOPBACK_ON))
            } catch (e: IOException) {
                log.note("could not start node: $e")
                return failed(app.getString(R.string.server_no_start, Failure.text(e)))
            }
            synchronized(this) {
                node = n
                runSlot = slot
                if (trial && gateFor == version && !gateRan) {
                    gate = HealthGate(promotedAt = startedAt)
                    gateRan = true
                }
                // A stop or restart that came while this was spawning found no node to signal.
                if (ask != Ask.NONE) {
                    publish(ServerState.Stopping)
                    terminate(n)
                }
            }
            val reader = thread(name = "sk-server-log") {
                try {
                    n.process.inputStream.bufferedReader().forEachLine(log::line)
                } catch (e: IOException) {
                    // Closed under it when the group was reaped, or a read error: a server nobody
                    // reads fills its pipe and stalls, so it goes when its reader does.
                    if (n.process.isAlive) {
                        log.note("reading its output failed: $e")
                        n.kill()
                    }
                }
            }
            val health = thread(name = "sk-health", isDaemon = true) { watch(n, version, slot, endpoint, lan, startedAt) }
            val code = n.process.waitFor()
            val whole = n.reap()
            health.interrupt()
            // What the server saved last, before anyone opens the folder to look.
            mirror(running = true)
            reader.join(DRAIN_MS)
            val now = SystemClock.elapsedRealtime()
            val why = synchronized(this) {
                node = null
                ask
            }
            log.note(
                "exit $code after ${(now - startedAt) / 1000} s" +
                    if (whole) "" else " (no process group: anything it started may still run)",
            )
            when (why) {
                Ask.STOP, Ask.RESTART -> continue
                Ask.ROLLBACK -> {
                    if (rollBackBad(version, synchronized(this) { gateFailure } ?: "failed after its update")) continue
                    // Nothing to roll back to: the restart policy's from here, as below for a
                    // crash, and no longer a request the give-up would take for a new one.
                    synchronized(this) { if (ask == Ask.ROLLBACK) ask = Ask.NONE }
                }
                Ask.NONE -> Unit
            }
            val failedGate = synchronized(this) {
                gate?.let {
                    it.crashed(now)
                    it.verdict(now) == HealthGate.Verdict.FAILED
                } == true
            }
            // With nothing to roll back to, the crash is the restart policy's like any other, and
            // waits its backoff rather than starting the same version again at once.
            if (failedGate && rollBackBad(version, "stopped ${HealthGate.CRASH_LIMIT} times within ${HealthGate.CRASH_WINDOW_MS / 60_000} min of starting after its update")) {
                continue
            }
            when (val d = policy.exited(code, startedAt, now)) {
                RestartPolicy.Decision.GiveUp -> {
                    // The give-up is this slot's run's: another slot made live while it was
                    // failing (an install that finished meanwhile, of the same version perhaps)
                    // is started instead, and so is a start or restart asked for since. Decided in
                    // one hold of the lock [promoted], [start] and [restart] take: what they ask
                    // for before it is seen here, and after it they set [wanted] again, which
                    // [finished] honours.
                    val goOn = synchronized(this) {
                        val live = installs.liveSlot()
                        (ask != Ask.NONE || startAsked || (live != null && live != slot)).also { if (!it) wanted = false }
                    }
                    if (goOn) {
                        log.note("signalk-server $version in slot $slot stopped too often, but something else was asked for since: looking again")
                        policy.reset()
                        continue
                    }
                    return failed(
                        app.getString(R.string.server_gave_up, RestartPolicy.FAILURE_LIMIT, RestartPolicy.WINDOW_MS / 60_000),
                        clearWanted = false,
                    )
                }
                is RestartPolicy.Decision.Restart -> if (d.delayMs > 0) {
                    log.note("starting again in ${d.delayMs / 1000} s")
                    publish(ServerState.Waiting(version, d.delayMs, app.getString(R.string.server_wait_ended)))
                    waiter.await(d.delayMs)
                } else {
                    // At once, but not shown as the run that just ended until the next one says so.
                    publish(ServerState.Starting(version, slot))
                }
            }
        }
    }

    /**
     * The health watch of one run: once a second until the server answers, then every
     * [HEALTH_POLL_MS]; publishes [ServerState.Running] whenever the answer changes, and feeds
     * the gate. A failed gate ends the run, and [runLoop] rolls back.
     */
    private fun watch(n: NodeProcess, version: String, slot: String, endpoint: ServerEndpoint, lan: Boolean, startedAt: Long) {
        val base = "http://127.0.0.1:${endpoint.port}"
        val client = SignalKClient(app, base, null)
        var answering: Boolean? = null
        var trial = false
        while (n.process.isAlive) {
            // The client has no log of its own here: every poll fails until the server listens.
            var why: String? = null
            val ok = when (val r = client.endpoints()) {
                is SignalKClient.Result.Ok -> true
                is SignalKClient.Result.Failed -> {
                    why = r.detail
                    endpoint.alive(ok = false, httpCode = r.httpCode)
                }
            }
            val now = SystemClock.elapsedRealtime()
            // Decided and published under the lock, so a stop that has published Stopping is
            // never followed by a Running from a poll that was already under way.
            synchronized(this) {
                if (node !== n || ask != Ask.NONE) return
                val g = gate
                if (ok) g?.answered(now)
                when (g?.verdict(now)) {
                    HealthGate.Verdict.FAILED -> {
                        gateFailure = "did not answer within ${HealthGate.ANSWER_WITHIN_MS / 1000} s of starting after its update"
                        ask = Ask.ROLLBACK
                        publish(ServerState.Stopping)
                        terminate(n)
                        return
                    }
                    HealthGate.Verdict.HEALTHY -> {
                        gate = null
                        gateFor = null
                        prefs.settle(version)
                        log.note("signalk-server $version passed its health gate")
                    }
                    HealthGate.Verdict.PENDING, null -> Unit
                }
                val onTrial = gate != null
                // Nothing before the first answer: until then the run is Starting.
                if ((ok || answering != null) && (ok != answering || onTrial != trial)) {
                    if (answering == true && !ok) log.note("not answering on $base" + (why?.let { ": $it" } ?: ""))
                    publish(ServerState.Running(version, slot, endpoint.port, ok, onTrial, startedAt, n.groupIdOrNull, lan))
                    answering = ok
                    trial = onTrial
                }
            }
            // With the health poll's cadence once the server answers: a settings file is small.
            if (answering != null) mirror(running = true)
            try {
                Thread.sleep(if (answering != null) HEALTH_POLL_MS else FIRST_POLL_MS)
            } catch (_: InterruptedException) {
                return
            }
        }
    }

    /**
     * Opens the health gate for [version] if it owes one ([ServerPrefs.gateVersion]) and none is
     * open for it. True when the coming run is on trial.
     *
     * A gate owed by another version is left where it is, never cleared here: the slot this run
     * starts from was read without the installer's lock (holding it would hold every start for
     * as long as an install runs), so it may be the slot a promotion is just moving away from,
     * and the version that owes the gate starts next, when [promoted] restarts the run. Only that
     * version's own gate verdict, or a rollback of it, clears what it owes.
     */
    private fun armGate(version: String): Boolean = synchronized(this) {
        if (prefs.gateVersion != version) {
            gate = null
            gateFor = null
            return false
        }
        if (gateFor != version) {
            gate = HealthGate(promotedAt = SystemClock.elapsedRealtime())
            gateFor = version
            gateRan = false
        }
        true
    }

    /**
     * The gate failed for [version]: back to the other slot, the version marked bad. Only while
     * [version] is still live: an install that finished while the rollback waited for it has made
     * another version live, which keeps its own pending gate and is started next, on trial.
     * True when the next run is of another version (rolled back, or one made live meanwhile);
     * false when there was nothing to roll back to, so the same version runs again.
     */
    private fun rollBackBad(version: String, why: String): Boolean {
        synchronized(this) {
            if (gateFor == version) {
                gate = null
                gateFor = null
            }
            gateFailure = null
        }
        prefs.settle(version)
        val to = installs.rollback(bad = true, reason = why, onlyFrom = version)
        if (to == null) {
            val live = installs.liveSlot()?.let { installs.installedVersion(it) }
            log.note(
                if (live != version) {
                    "signalk-server $version $why, but $live has been made live since: starting that"
                } else {
                    "signalk-server $version $why, and there is nothing to roll back to"
                },
            )
            return live != version
        }
        policy.reset()
        val back = installs.installedVersion(to) ?: "?"
        log.note("signalk-server $version $why: rolled back to $back in slot $to")
        onAlert(app.getString(R.string.server_rolled_back, version, back), null)
        return true
    }

    /**
     * Waits while a backup is restored, shown as a wait; the state to end in when the run is no
     * longer wanted meanwhile, else null once the restore is over.
     */
    private fun waitForRestore(version: String): ServerState? {
        log.note("waiting for the backup being restored or the reset, before starting")
        while (held()) {
            val why = app.getString(if (ResetJob.isResetting) R.string.server_wait_reset else R.string.server_wait_restore)
            publish(ServerState.Waiting(version, RESTORE_POLL_MS, why))
            waiter.await(RESTORE_POLL_MS)
            synchronized(this) {
                if (!wanted) return ServerState.Stopped
            }
        }
        return null
    }

    /** A restore or a reset is changing `.signalk`'s files: no server starts until it is done. */
    private fun held(): Boolean = BackupJob.isRestoring || ResetJob.isResetting

    /**
     * Puts the data folders where the owner chose ([DataStore]) before a run, and takes in what
     * waits in the USB inbox ([Inbox]) and the computer's changes to the settings files' copies
     * ([mirror]); null when the run may go on, else the state to end in.
     *
     * A chosen card that is not in the phone, or that was just taken out ([storageEjected]), is
     * waited for, checked every [CARD_POLL_MS] and at once when it is put in ([storageMounted]),
     * rather than given up on: the server without its data would start as a new one, and so is one
     * taken out in the middle of a move. The card the data is leaving is waited for too, but only
     * for [EARLIER_CARD_MS]: it may be gone for good. A folder that cannot be moved with the cards
     * in, tried twice, gives up, with the data left whole where it was.
     */
    private fun placeData(): ServerState? {
        val store = DataStore(runtime.configDir, log::note, DataVolumes::free, flush = DataVolumes::flush, starts = prefs.dataPlaced)
        // The end of the wait for the card the data is leaving, from when it is first missed.
        var until: Long? = null
        var again = false
        while (true) {
            var told: String? = null
            var root: File
            var to: String? = null

            // The time to the next look: the state to end in when the run is no longer wanted by
            // then, else null.
            fun await(): ServerState? {
                waiter.await(CARD_POLL_MS)
                synchronized(this) {
                    if (!wanted) return ServerState.Stopped
                    // A restart asked for while waiting (a new choice in the Dock) is this look.
                    if (ask == Ask.RESTART) ask = Ask.NONE
                }
                return null
            }

            // One look's wait for [name], where the data is, as [await].
            fun waitFor(name: String): ServerState? {
                if (told != name) log.note("waiting for $name, where the server's data is")
                told = name
                publish(ServerState.Storage(waiting = true, volume = name))
                return await()
            }

            while (true) {
                // Read again on every look: the owner may choose the phone while the card is away.
                val uuid = prefs.dataVolume
                if (uuid == null) {
                    // The phone's shared storage, there whenever the phone is unlocked; waited for
                    // like a card if not, since the server without its data would start as a new one.
                    val phone = DataVolumes.phone(app)
                    if (phone == null) {
                        waitFor(app.getString(R.string.server_storage_phone))?.let { return it }
                        continue
                    }
                    root = phone
                    to = null
                } else {
                    val name = prefs.dataVolumeName ?: uuid
                    val volume = DataVolumes.mounted(app, uuid)
                    val ejecting = synchronized(this) {
                        val at = ejectedAt
                        // Ejected and gone again: from here on it is a card coming back. Another card's
                        // eject says nothing about this one, and is kept: chosen again while still
                        // going, that card must wait like any other ejected card.
                        if (at != null && ejectedVolume == uuid && (volume == null || SystemClock.elapsedRealtime() - at > EJECT_HOLD_MS)) {
                            ejectedAt = null
                        }
                        ejectedAt != null && ejectedVolume == uuid
                    }
                    if (volume == null || ejecting) {
                        waitFor(name)?.let { return it }
                        continue
                    }
                    root = volume.root
                    to = name
                }
                val before = prefs.dataVolumeBefore
                if (before == null || before == uuid || DataVolumes.mounted(app, before) != null) break
                val name = prefs.dataVolumeBeforeName ?: before
                val now = SystemClock.elapsedRealtime()
                val end = until ?: (now + EARLIER_CARD_MS).also { until = it }
                if (now >= end) {
                    log.note("$name did not come back: going on without it")
                    told = null
                    break
                }
                waitFor(name)?.let { return it }
            }
            told?.let { log.note("$it is there") }
            try {
                // Moved and recorded in one hold of the lock: a sync from the last run's health
                // thread that reads [shown] in between would put the copies where the data was.
                synchronized(DataStore.LOCK) {
                    store.place(root, elsewhere(root), lenient = again) { rel ->
                        log.note("moving $rel to ${to ?: "the phone"}")
                        publish(ServerState.Storage(waiting = false, volume = to))
                    }
                    shown = root
                }
                prefs.dataIsPlaced()
                // The computer's changes to the settings files' copies, while nothing reads them.
                mirror(running = false)
                // What a computer left in the USB inbox, now the folders are where they belong; a
                // folder new to the server is made where they are.
                DataVolumes.inbox(app)?.let { dir ->
                    val taken = Inbox(dir, runtime.configDir, log::note, DataVolumes::free, card = root, flush = DataVolumes::flush).take()
                    if (taken.isNotEmpty()) log.note("taken in from the USB inbox: ${taken.joinToString()}")
                }
                return null
            } catch (e: IOException) {
                // The card taken out in the middle of a move: the move is whole on one side, and
                // the next place carries on from it once the card is back.
                if (dataCardGone()) {
                    log.note("${to ?: "the card"} went while the server's data was being moved: ${e.message ?: e}")
                    continue
                }
                // Not run on what is left: a move that failed part way can leave a folder only on
                // the card being left, which the eject watch, following the chosen card, would not
                // guard, and the settings copies would not be taken in.
                log.note("the server's data could not be moved: $e")
                if (again) return failed(app.getString(R.string.server_no_move, Failure.text(e)))
                // Once more in a while: the card it comes from may have lost its contact for a
                // moment, or a computer been at its files just then. A file that cannot be read
                // even so is left where it is.
                again = true
                await()?.let { return it }
            }
        }
    }

    /**
     * The data's folder on every volume in the phone but the chosen one: an earlier move may have
     * left there what a computer was still writing. Not on a card being taken out, which must not
     * be touched while it goes.
     */
    private fun elsewhere(root: File): List<File> {
        val going = synchronized(this) { ejectedVolume.takeIf { ejectedAt != null } }
        val cards = DataVolumes.list(app).filter { it.mounted && it.uuid != going }.map { it.root }
        return (listOfNotNull(DataVolumes.phone(app)) + cards).filter { it != root }
    }

    /**
     * Brings the copies of `.signalk`'s files in the folder a computer sees in line ([ConfigMirror]),
     * the computer's changes taken in only when not [running]. A failure is said once and costs
     * the copies, never the run: the server's own files are untouched by it.
     */
    private fun mirror(running: Boolean) {
        synchronized(DataStore.LOCK) {
            val root = shown ?: return
            try {
                // A backup restored since the last sync: its files are the phone's, whatever the
                // computer did to their copies before it.
                val marker = BackupJob.restoredMarker(runtime)
                val r = ConfigMirror(runtime.configDir, root, app.getString(R.string.data_readme)) { if (mirrorNoted.add(it)) log.note(it) }
                    .sync(running, ours = Backup.restored(marker))
                marker.delete()
                if (r.taken.isNotEmpty()) log.note("taken in from ${root.path}: ${r.taken.joinToString()}")
                if (r.waiting.isNotEmpty() && r.waiting != mirrorWaiting) {
                    log.note("changed in ${root.path}, taken in at the next start: ${r.waiting.joinToString()}")
                }
                mirrorWaiting = r.waiting
                mirrorError = null
            } catch (e: IOException) {
                val why = e.message ?: e.toString()
                if (why != mirrorError) log.note("the settings files could not be copied to ${root.path}: $why")
                mirrorError = why
            }
        }
    }

    /**
     * The card at [path] is being taken out ([ejecting]: Android's eject, sent while it is still
     * mounted) or is gone: a run on it ends now, so its files are closed before the card goes, and
     * the next waits until it is back ([placeData]). Only the eject is remembered: after the others
     * the card is not mounted, which is all [placeData] needs to wait.
     */
    @Synchronized
    fun storageEjected(path: String?, ejecting: Boolean) {
        val uuid = prefs.dataVolume ?: return
        if (!DataVolumes.isVolume(path, uuid)) return
        if (ejecting) {
            ejectedAt = SystemClock.elapsedRealtime()
            ejectedVolume = uuid
        }
        if (node != null) {
            log.note("${prefs.dataVolumeName ?: uuid} is being taken out: stopping the server until it is back")
            end(Ask.RESTART)
        } else {
            // Between runs: a spawn about to happen is ended by the restart it then finds.
            ask = Ask.RESTART
            waiter.wake()
        }
    }

    /**
     * Whether the card the data is on was ejected or is not mounted, after [placeData] found it;
     * with no card chosen, whether the phone's shared storage has gone (before the first unlock).
     */
    private fun dataCardGone(): Boolean {
        val uuid = prefs.dataVolume ?: return DataVolumes.phone(app) == null
        if (synchronized(this) { ejectedAt != null && ejectedVolume == uuid }) return true
        return DataVolumes.mounted(app, uuid) == null
    }

    /**
     * The card at [path] was put in: when it is the ejected card, its eject is over, whichever
     * card is chosen now (another card's eject stands); when it is the data's, a run waiting for
     * it looks now rather than at its next poll.
     */
    @Synchronized
    fun storageMounted(path: String?) {
        if (ejectedVolume?.let { DataVolumes.isVolume(path, it) } == true) ejectedAt = null
        val uuid = prefs.dataVolume ?: return
        if (!DataVolumes.isVolume(path, uuid)) return
        if (state is ServerState.Storage) waiter.wake()
    }

    /**
     * Gives up with [reason], said in the log; the state to end in, which [finished] tells the
     * owner of. [clearWanted] is false for a caller that cleared [wanted] itself, under the same
     * hold of the lock as its decision: cleared again here, a start asked for in between would be
     * lost.
     */
    private fun failed(reason: String, clearWanted: Boolean = true): ServerState {
        log.note("giving up: $reason")
        if (clearWanted) synchronized(this) { wanted = false }
        return ServerState.Failed(reason, rollbackTarget())
    }

    /**
     * The live configuration's HTTP port and SSL setting; Signal K's defaults when there is no
     * `settings.json` yet (a first start) or it cannot be read, which is what the server then
     * falls back to as well.
     */
    private fun readEndpoint(): ServerEndpoint = try {
        val json = JSONObject(File(runtime.configDir, "settings.json").readText())
        ServerEndpoint.of(json.opt("port"), json.opt("ssl"))
    } catch (_: IOException) {
        ServerEndpoint.DEFAULT
    } catch (_: JSONException) {
        ServerEndpoint.DEFAULT
    }

    /** The version a rollback would make live, when there is one that was not rolled back as bad. */
    private fun rollbackTarget(): String? {
        val live = installs.liveSlot() ?: return null
        val version = installs.installedVersion(Slots.inactive(live)) ?: return null
        return version.takeUnless { installs.history().isBad(it) }
    }

    private fun publish(state: ServerState) {
        this.state = state
        onState(state)
    }

    companion object {
        const val HEALTH_POLL_MS = 30_000L
        private const val FIRST_POLL_MS = 1_000L
        private const val STOP_TIMEOUT_S = 10L

        /** How long the exit waits for the last of the output once the group is gone. */
        private const val DRAIN_MS = 2_000L

        /** How often a run waiting for a restore looks whether it is over. */
        private const val RESTORE_POLL_MS = 2_000L

        /** How often a run waiting for its card looks for it. */
        private const val CARD_POLL_MS = 10_000L

        /** How long a start waits for the card the data is leaving ([ServerPrefs.dataVolumeBefore]). */
        private const val EARLIER_CARD_MS = 120_000L

        /** A card ejected and somehow still mounted after this is taken to have stayed. */
        private const val EJECT_HOLD_MS = 120_000L
    }
}
