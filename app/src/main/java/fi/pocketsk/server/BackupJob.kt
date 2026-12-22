package fi.pocketsk.server

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import fi.pocketsk.bridge.BridgePlugin
import fi.pocketsk.install.InstallJob
import fi.pocketsk.net.Failure
import fi.pocketsk.net.transportThread
import fi.pocketsk.node.NodeRuntime
import fi.pocketsk.update.AppUpdater
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.concurrent.CopyOnWriteArraySet

/**
 * The Dock's one backup or restore at a time (docs/PLAN.md §16 10.8), held by the process like
 * [fi.pocketsk.install.InstallJob], so a rotation or the system's file picker coming and going
 * still finds the one that runs. The file is wherever the owner put it through the system's
 * picker: the phone, a card, Drive or Nextcloud. The passphrase is used once and wiped.
 *
 * A restore runs only while the server is stopped and writes `.signalk`'s files under
 * [DataStore.LOCK]; a start asked for at any time before npm is done waits for it ([isRestoring]). Then the bridge's plugin is put
 * in place and the plugins `package.json` lists are installed, as Signal K's own restore does:
 * `npm install --ignore-scripts` in `.signalk`, the App Store's flags. That needs the network; the
 * settings are restored whether or not it has it, and a plugin npm could not install is missing
 * until the restore is run again with the network there (or it is installed from the App Store).
 */
internal object BackupJob {

    /** What one backup or restore came to. */
    sealed interface State {
        val restore: Boolean

        data class Working(override val restore: Boolean, val installing: Boolean = false) : State
        data class Saved(val files: Int) : State {
            override val restore = false
        }

        /** [npmCode] is npm's exit code (0 when the plugins are in), null when it ran out of time. */
        data class Restored(val files: Int, val npmCode: Int?) : State {
            override val restore = true
        }

        data class Failed(override val restore: Boolean, val why: Why, val detail: String = "") : State
    }

    enum class Why { WRONG_PASSPHRASE, NOT_A_BACKUP, SERVER_RUNNING, NO_SERVER_YET, FAILED }

    /** A screen's view of the job: null before the first. Called on the job's thread, or the observing one at first. */
    fun interface Observer {
        fun onState(state: State?)
    }

    private val observers = CopyOnWriteArraySet<Observer>()
    @Volatile var latest: State? = null
        private set

    val isRunning: Boolean get() = latest is State.Working

    /**
     * A restore runs, from the moment it is asked for until npm is done: the supervisor starts no
     * server meanwhile ([Supervisor]), so none reads half a restore or a plugin tree npm is writing.
     */
    val isRestoring: Boolean get() = (latest as? State.Working)?.restore == true

    /** Writes a backup to [uri]; false, nothing started, while another runs. Wipes [passphrase]. */
    @Synchronized
    fun save(context: Context, uri: Uri, passphrase: CharArray): Boolean {
        // A reset empties the files a backup reads: one thing at a time touches them.
        // An install's trial run copies `.signalk` as this writes it; the app's update ends the process.
        if (isRunning || ResetJob.isRunning || InstallJob.isRunning || AppUpdater.updating(context)) return false.also { passphrase.fill(' ') }
        val app = context.applicationContext
        saving = uri
        savingBegun = false
        publish(State.Working(restore = false))
        work(app, restore = false) {
            // Wiped on every way out, a backup with nothing to put in it among them.
            val (entries, bytes) = try {
                val configDir = NodeRuntime(app).configDir
                val entries = synchronized(DataStore.LOCK) { Backup.collect(configDir) }
                entries to ByteArrayOutputStream().also { AesZip.write(it, entries, passphrase) }.toByteArray()
            } finally {
                passphrase.fill(' ')
            }
            try {
                (app.contentResolver.openOutputStream(uri, "wt") ?: throw IOException("the file cannot be written")).use {
                    // Emptied by the opening: whatever it held before is gone, and half a backup is worth nothing.
                    savingBegun = true
                    it.write(bytes)
                }
            } catch (e: Throwable) {
                // A provider may take the whole file and fail only as it is closed, and not with an
                // IOException alone: a backup that is there is saved.
                val holds = if (savingBegun) holds(app, uri, bytes) else false
                if (holds == null) {
                    // It may be whole, so it is not for this app to remove.
                    saving = null
                    ServerStatus.log(app).note("the backup's file cannot be read back; it is left where it is and may not be whole")
                }
                if (holds != true) throw e
                ServerStatus.log(app).note("the backup's file failed to close ($e), but holds the whole backup")
            }
            // Whole, and the owner's from here on: whatever fails after this does not remove it.
            saving = null
            ServerStatus.log(app).note("backup of ${entries.size} settings files saved")
            State.Saved(entries.size)
        }
        return true
    }

    /** Restores the backup at [uri]; false, nothing started, while another runs. Wipes [passphrase]. */
    @Synchronized
    fun restore(context: Context, uri: Uri, passphrase: CharArray): Boolean {
        // An install's trial run copies `.signalk` as this writes it; the app's update ends the process.
        if (isRunning || ResetJob.isRunning || InstallJob.isRunning || AppUpdater.updating(context)) return false.also { passphrase.fill(' ') }
        val app = context.applicationContext
        publish(State.Working(restore = true))
        work(app, restore = true) {
            val entries = try {
                AesZip.read(read(app, uri), passphrase)
            } finally {
                passphrase.fill(' ')
            }
            val runtime = NodeRuntime(app)
            if (!runtime.configDir.isDirectory) return@work State.Failed(true, Why.NO_SERVER_YET)
            val written = synchronized(DataStore.LOCK) {
                if (!stopped()) return@work State.Failed(true, Why.SERVER_RUNNING)
                Backup.restore(runtime.configDir, File(runtime.home, STAGING), entries, restoredMarker(runtime))
            }
            val log = ServerStatus.log(app)
            log.note("restored ${written.size} settings files from a backup: ${written.joinToString(", ")}")
            publish(State.Working(restore = true, installing = true))
            // The settings are in from here on: a failure now is the plugins', and says so, rather
            // than a "not restored" that would leave the owner thinking the old settings stand.
            val code = try {
                BridgePlugin.install(app, runtime)
                runtime.ensureExtracted()
                log.note("$ npm ${NPM_ARGS.joinToString(" ")} (in .signalk, the plugins package.json lists)")
                runtime.npm(*NPM_ARGS, cwd = runtime.configDir).drain(NPM_TIMEOUT_S) { log.line(it) }
            } catch (e: IOException) {
                log.note("the restored plugins could not be installed: ${e.message ?: e}")
                NPM_NOT_RUN
            }
            log.note(
                when (code) {
                    0 -> "the restored plugins are installed"
                    null -> "npm ran out of time installing the restored plugins"
                    NPM_NOT_RUN -> "npm did not run"
                    else -> "npm failed with exit code $code installing the restored plugins"
                },
            )
            State.Restored(written.size, code)
        }
        return true
    }

    fun observe(observer: Observer) {
        observers += observer
        observer.onState(latest)
    }

    fun detach(observer: Observer) {
        observers -= observer
    }

    private fun work(app: Context, restore: Boolean, body: () -> State) {
        transportThread(if (restore) "backup-restore" else "backup-save", onError = { e -> finish(app, restore, e) }) {
            publish(body())
        }
    }

    private fun finish(app: Context, restore: Boolean, e: Throwable) {
        // The file the picker made for a backup that failed holds nothing a restore could read.
        if (!restore) saving?.let { discard(app, it, written = savingBegun) }
        val state = when (e) {
            is AesZip.WrongPassphrase -> State.Failed(restore, Why.WRONG_PASSPHRASE)
            is AesZip.NotOurs -> State.Failed(restore, Why.NOT_A_BACKUP, e.message.orEmpty())
            else -> State.Failed(restore, Why.FAILED, Failure.text(e))
        }
        ServerStatus.log(app).note("${if (restore) "restore" else "backup"} failed: $e")
        publish(state)
    }

    /**
     * The file the picker made for the backup being saved: it exists before anything is written,
     * and is removed if the save fails ([finish]). Set under the job's lock, read on its thread.
     */
    @Volatile private var saving: Uri? = null

    /** Whether [saving] has been opened for writing, which empties it. */
    @Volatile private var savingBegun = false

    /**
     * Removes [uri], a document the picker gave for a backup that came to nothing: refused,
     * failed, or asked for by a screen that lost its passphrase meanwhile. An empty `.zip` left in
     * the owner's Drive or Downloads would look like a backup. The picker also gives a file that
     * was there before, chosen to be written over: until this app has [written] to it that is the
     * owner's earlier backup, so only an empty one goes then. A provider that cannot delete keeps
     * it, and the log says so. Blocking: a worker thread only.
     */
    fun discard(context: Context, uri: Uri, written: Boolean = false) {
        val log = ServerStatus.log(context)
        try {
            val empty = written || context.contentResolver.openInputStream(uri)?.use { it.read() < 0 } == true
            if (!empty) {
                log.note("the backup file chosen was there before and is left as it was")
                return
            }
            // A provider may answer false rather than throw: the file stayed.
            if (!DocumentsContract.deleteDocument(context.contentResolver, uri)) log.note("could not remove the unused backup file: the provider kept it")
        } catch (e: IOException) {
            log.note("could not remove the unused backup file: $e")
        } catch (e: RuntimeException) {
            // Refused or unsupported by the provider: the same.
            log.note("could not remove the unused backup file: $e")
        }
    }

    /** Whether the file at [uri] is [bytes], whole; null when it cannot be read. */
    private fun holds(app: Context, uri: Uri, bytes: ByteArray): Boolean? = try {
        read(app, uri).contentEquals(bytes)
    } catch (_: Throwable) {
        // Whatever went wrong, out of memory among it, says nothing about the file.
        null
    }

    /** The file at [uri], refused past [AesZip.MAX_BYTES] before it is all read. */
    private fun read(app: Context, uri: Uri): ByteArray {
        val input = app.contentResolver.openInputStream(uri) ?: throw IOException("the file cannot be read")
        return input.use {
            val out = ByteArrayOutputStream()
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = it.read(buf)
                if (n < 0) break
                out.write(buf, 0, n)
                if (out.size() > AesZip.MAX_BYTES) throw AesZip.NotOurs("over ${AesZip.MAX_BYTES / (1024 * 1024)} MB")
            }
            out.toByteArray()
        }
    }

    /** Whether no server runs or is on its way, which a restore needs: it must not change the files under one. */
    private fun stopped(): Boolean = ServerStatus.state.let { it is ServerState.Stopped || it is ServerState.Failed }

    @Synchronized
    private fun publish(state: State) {
        latest = state
        for (o in observers) o.onState(state)
    }

    /**
     * What the last restore wrote, until the USB folder's next sync has taken it as the phone's
     * ([Backup.restore], the supervisor's mirror). Beside `.signalk`, not in it, so it is not
     * copied to the USB folder itself.
     */
    fun restoredMarker(runtime: NodeRuntime): File = File(runtime.home, RESTORED)

    /** In `files/home`, beside `.signalk`: the same file system, and kept out of backups with it. */
    private const val STAGING = ".pocketsk-restore"
    private const val RESTORED = ".pocketsk-restored"

    /** The code a restore reports when npm could not be started at all. */
    private const val NPM_NOT_RUN = -1

    private val NPM_ARGS = arrayOf("install", "--ignore-scripts", "--omit=dev", "--no-audit", "--no-fund")
    private const val NPM_TIMEOUT_S = 20 * 60L
}
