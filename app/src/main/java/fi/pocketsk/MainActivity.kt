package fi.pocketsk

import android.app.NotificationManager
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Intent
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.OpenableColumns
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Scaffold
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import fi.pocketsk.bridge.BleScanner
import fi.pocketsk.bridge.BluetoothSerial
import fi.pocketsk.bridge.SerialPrefs
import fi.pocketsk.bridge.UsbSerial
import fi.pocketsk.install.InstallJob
import fi.pocketsk.install.InstallManager
import fi.pocketsk.install.MissingBuilds
import fi.pocketsk.install.ReleaseNotesSource
import fi.pocketsk.install.Slots
import fi.pocketsk.net.Failure
import fi.pocketsk.net.transportThread
import fi.pocketsk.night.NightFilter
import fi.pocketsk.night.NightSettings
import fi.pocketsk.power.PowerPrefs
import fi.pocketsk.power.PowerProfile
import fi.pocketsk.satellite.Satellite
import fi.pocketsk.satellite.SatelliteJob
import fi.pocketsk.node.NodeRuntime
import fi.pocketsk.server.Backup
import fi.pocketsk.server.BackupJob
import fi.pocketsk.server.DataStore
import fi.pocketsk.server.DataVolumes
import fi.pocketsk.server.DiagnosticsBundle
import fi.pocketsk.server.FileTree
import fi.pocketsk.server.Inbox
import fi.pocketsk.server.LanAddress
import fi.pocketsk.server.LogFilter
import fi.pocketsk.server.ResetJob
import fi.pocketsk.server.ServerPrefs
import fi.pocketsk.server.ServerState
import fi.pocketsk.server.ServerStatus
import fi.pocketsk.server.ServerUsage
import fi.pocketsk.server.SignalKService
import fi.pocketsk.signalk.SignalKDiscovery
import fi.pocketsk.signalk.Webapps
import fi.pocketsk.ui.AppActions
import fi.pocketsk.ui.AppModel
import fi.pocketsk.ui.Available
import fi.pocketsk.ui.DockScreen
import fi.pocketsk.ui.Notes
import fi.pocketsk.ui.PermissionsView
import fi.pocketsk.ui.PocketTheme
import fi.pocketsk.ui.SetupScreen
import fi.pocketsk.ui.SlotsView
import fi.pocketsk.ui.StorageView
import fi.pocketsk.update.AppUpdater
import java.io.File
import java.io.IOException
import java.net.NetworkInterface
import java.net.SocketException
import java.nio.file.Files

/**
 * The app's screen (docs/PLAN.md §5.3, §8.1): the setup wizard until it has been finished once,
 * the Dock after it. Everything it shows lives in the process ([ServerStatus], [InstallJob]) or
 * on disk, so a rotation or a reopened app picks it up where it was; this activity only fills
 * [AppModel] from those, off the main thread for anything that touches files or npm, and turns
 * the screens' [AppActions] into calls on the service and the installer.
 *
 * Opened with [ACTION_START] (the Quick Settings tile, when Android refused it a start of its
 * own), it starts the server as the Dock's Start would; only through [START_FROM_TILE], the
 * manifest's alias that no other app can open, since this activity itself is open to all.
 */
class MainActivity : ComponentActivity() {
    private lateinit var runtime: NodeRuntime
    private lateinit var installs: InstallManager
    private lateinit var prefs: ServerPrefs
    private val model = AppModel()
    private val usage = ServerUsage { model.usage = it }

    /** A restartWithLocation stop is on its way; the start follows once the server has stopped. Main thread. */
    private var restartPending = false

    /** Counts the sideload picks, main thread only, so a slow copy cannot replace a newer one. */
    private var picks = 0

    /** Null until the first read of the prefs and the slots says which screen comes first. */
    private var setupDone by mutableStateOf<Boolean?>(null)

    /**
     * A webapp asked for by a shortcut, a deep link or the Webapps card, opened in the browser
     * once the server answers. Main thread only; kept across a rotation.
     */
    private var pendingWebapp: String? = null

    /**
     * True when [pendingWebapp] came while the server was stopping: it is started once the stop
     * is over. Only then, so a stop asked for after the link (from the tile, say) is not undone.
     * Set when the request comes ([requestWebapp]), never inferred later, and kept across a
     * rotation: after one, a server found stopping may be stopping for the owner. Main thread.
     */
    private var startWhenStopped = false

    /**
     * [ServerStatus.stops] when [pendingWebapp] came: a stop since then drops it, whether this
     * screen was told of that stop or was away, or got to hear only of the start after it.
     */
    private var stopsWhenAsked = 0

    /** Whether the server, now in [state] after [stops], came to rest since the webapp was asked for, but for the stop it waits for. */
    private fun stoppedSinceAsked(state: ServerState, stops: Int): Boolean =
        stops - stopsWhenAsked !in 0..(if (startWhenStopped) 1 else 0) || (startWhenStopped && state is ServerState.Failed)

    private val serverObserver = ServerStatus.Observer { state ->
        val before = model.server
        val wasActive = before.isActive
        model.server = state
        refreshLog()
        // Counted rather than told from [state] and [before], which miss a stop with a start right
        // after it. The one stop a webapp may be waiting for is no reason to drop it.
        val stops = ServerStatus.stops
        if (stoppedSinceAsked(state, stops)) {
            // The server gave up (the Dock and the notification say why), a restart or rollback
            // that was stopping it included, or was stopped before it answered (from the Dock, the
            // tile or the notification): the webapp asked for is dropped, or it would open by
            // surprise whenever the server is next started by hand. One asked for while it is
            // stopping still starts it once it has stopped; one asked for while it is Stopped or
            // Failed starts it.
            pendingWebapp = null
            startWhenStopped = false
        } else if (startWhenStopped && state !is ServerState.Stopping) {
            startWhenStopped = false
            stopsWhenAsked = stops
            serveWebapp()
        } else {
            openPendingWebapp()
        }
        model.devices = ServerStatus.devices
        model.alarms = ServerStatus.alarms
        model.locationHeld = ServerStatus.locationHeld
        model.deltaRate = ServerStatus.deltaRate
        finishRestart()
        // A start, a rollback or an end changes what is live or where it is reached.
        if (state is ServerState.Starting || state.isActive != wasActive) refreshSlots()
        if (state is ServerState.Running) refreshAddress()
        // A run starts with what the App Store installed before it.
        if (state is ServerState.Starting && before !is ServerState.Starting) refreshWebapps()
        // A move under way or just done changes what is free where. Not on every publish of the same
        // state: a starting server's every log line comes here.
        if (state is ServerState.Storage || state::class != before::class || state.isActive != wasActive) refreshStorage()
    }

    /** Whether this install updates itself: not where a store that keeps it current installed it. */
    private val selfUpdates by lazy { AppUpdater.selfUpdates(this) }

    private val appUpdateObserver = AppUpdater.Observer { state ->
        runOnUiThread {
            model.app = state
            // An update started here tries the old session's cleanup again first: whatever it
            // found shows at once, not only at the next return to the app.
            model.installerStuck = AppUpdater.staleSession
            showInstallConfirmation()
        }
    }

    private val installObserver = InstallJob.Observer { state, running ->
        runOnUiThread {
            model.install = state
            model.installing = running
            if (!running) {
                refreshSlots()
                // Its npm may have left a native addon without an Android build.
                refreshMissingBuilds()
            }
        }
    }

    private val askThenStart = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { granted ->
        ServerActions.noteRefused(this, granted)
        refreshPermissions()
        SignalKService.start(this)
    }

    private val askOnly = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { granted ->
        ServerActions.noteRefused(this, granted)
        refreshPermissions()
    }

    /** Precise and approximate together, as Android asks; GNSS needs the precise one. */
    private val askLocationLauncher = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        refreshPermissions()
        SignalKService.permissionsChanged(this)
    }

    /** Bluetooth for the paired serial devices and the Bluetooth LE scan; the bridge looks again whatever the answer. */
    private val askBluetoothLauncher = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        refreshPermissions()
        SignalKService.permissionsChanged(this)
    }

    private val pickFile = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) copyTarball(uri)
    }

    private val backupObserver = BackupJob.Observer { state ->
        runOnUiThread {
            model.backup = state
            // The plugins npm put back may be webapps, or need an addon that has no Android build.
            if (state is BackupJob.State.Restored) {
                refreshWebapps()
                refreshMissingBuilds()
            }
        }
    }

    private val resetObserver = ResetJob.Observer { state ->
        runOnUiThread {
            model.reset = state
            // The plugins and webapps went with the settings.
            if (state is ResetJob.State.Done) {
                refreshWebapps()
                refreshMissingBuilds()
            }
        }
    }

    /**
     * The job's state as it is when the main thread gets to it, not as it was when posted: a state
     * a worker published just before a cancel on this thread would otherwise land after it.
     */
    private val satelliteObserver = SatelliteJob.Observer { runOnUiThread { SatelliteJob.current?.let { model.satellite = it } } }

    /**
     * The boat's other Signal K servers, looked for while this screen is in front so the Satellite
     * card can offer them ([findServers]); mDNS keeps a multicast socket open, so not a moment longer.
     */
    private val discovery by lazy { SignalKDiscovery(this) }

    /**
     * The Backup card's passphrase, from its button to the file picker's answer and no longer. Not
     * in the saved state: a screen recreated meanwhile asks for it again rather than keep it.
     */
    private var pendingPassphrase: CharArray? = null

    private val createBackup = registerForActivityResult(ActivityResultContracts.CreateDocument(BACKUP_TYPE)) { uri ->
        withPassphrase(uri, created = true) { u, p -> BackupJob.save(this, u, p) }
    }

    private val openBackup = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        withPassphrase(uri) { u, p -> BackupJob.restore(this, u, p) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        runtime = NodeRuntime(this)
        installs = InstallManager(this, runtime)
        prefs = ServerPrefs(this)
        setContent {
            PocketTheme {
                // The Dock has a scaffold of its own, for its bottom bar.
                if (setupDone == true) {
                    DockScreen(model, actions)
                } else {
                    Scaffold { padding ->
                        val inner = Modifier.padding(padding)
                        when (setupDone) {
                            false -> SetupScreen(model, actions, inner)
                            else -> Box(inner.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
                        }
                    }
                }
            }
        }
        // A phone where a server was installed before the wizard existed (the runtime checks'
        // installer) has nothing to set up.
        transportThread("dock-first-read", onError = {
            runOnUiThread {
                setupDone = prefs.setupDone
                serveWebapp()
            }
        }) {
            val done = prefs.setupDone || installs.liveSlot() != null
            runOnUiThread {
                setupDone = done
                serveWebapp()
            }
        }
        // Before the observer, which may finish them at once: a restart or a webapp asked for
        // before a rotation.
        restartPending = savedInstanceState?.getBoolean(STATE_RESTART_PENDING) == true
        pendingWebapp = savedInstanceState?.getString(STATE_PENDING_WEBAPP)
        startWhenStopped = savedInstanceState?.getBoolean(STATE_START_WHEN_STOPPED) == true
        stopsWhenAsked = savedInstanceState?.getInt(STATE_STOPS_WHEN_ASKED) ?: ServerStatus.stops
        observeServer()
        // Not from onResume, which runs before the lifecycle says RESUMED: AndroidX moves it there
        // only once onResume has returned, so the check in finishRestart would always fail.
        lifecycle.addObserver(
            LifecycleEventObserver { _, event ->
                when (event) {
                    Lifecycle.Event.ON_START -> observeServer()
                    Lifecycle.Event.ON_STOP -> stopObservingServer()
                    Lifecycle.Event.ON_RESUME -> {
                        finishRestart()
                        // Here, not from refreshAppUpdate in onResume: the confirmation needs
                        // the screen in front, which the lifecycle says only now.
                        showInstallConfirmation()
                        usage.start()
                        findServers()
                    }
                    // The figures are for this screen only: nothing reads /proc while it is hidden.
                    Lifecycle.Event.ON_PAUSE -> {
                        usage.stop()
                        discovery.stop()
                    }
                    else -> Unit
                }
            },
        )
        InstallJob.observe(installObserver)
        BackupJob.observe(backupObserver)
        ResetJob.observe(resetObserver)
        SatelliteJob.observe(this, satelliteObserver)
        model.appChecks = prefs.appUpdateChecks
        model.lanAccess = prefs.lanAccess
        if (selfUpdates) AppUpdater.observe(appUpdateObserver)
        refreshSlots()
        refreshStorage()
        if (savedInstanceState == null) handle(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        // A stopped screen brought back by a link hears of the server before it acts on the link.
        observeServer()
        handle(intent)
    }

    /** Whether [serverObserver] is attached. Main thread. */
    private var observingServer = false

    /** True once [serverObserver] has been detached: what it was not told is then looked up. */
    private var wasAway = false

    /**
     * Follows the server's state, told it at once. The state is told on every log flush and every
     * device or rate change, and each one filters the log here and looks up the address: so only
     * while the screen can be seen (from its creation, or a link that brings it back, to its
     * stop), not for the days a boat phone keeps the Dock behind its home screen. Told at once,
     * the screen is current again as it comes back, and a change missed meanwhile still counts.
     */
    private fun observeServer() {
        if (observingServer) return
        observingServer = true
        // The version shown may no longer be the live one: a rollback while the screen was away.
        if (wasAway) refreshSlots()
        ServerStatus.observe(serverObserver)
    }

    private fun stopObservingServer() {
        if (observingServer) wasAway = true
        observingServer = false
        ServerStatus.detach(serverObserver)
    }

    override fun onResume() {
        super.onResume()
        // An earlier run's update the installer would not give up: tried again, and the Dock
        // told whether the server's jobs still wait for it.
        AppUpdater.updating(this)
        model.installerStuck = AppUpdater.staleSession
        // Settings opened from here (battery, an app permission) may have changed something.
        refreshPermissions()
        refreshAddress()
        // A card put in or taken out while the app was in the background.
        refreshStorage()
        // A webapp installed from the admin UI's App Store while the browser was in front, and any
        // native addon that install left without an Android build.
        refreshWebapps()
        refreshMissingBuilds()
        // Back from the setting that lets the app install apps, or a day since the last look.
        refreshAppUpdate()
        // With the app in front a running server may take location, which it could not when it
        // was started at boot; or it must give it up, taken back in the settings.
        SignalKService.permissionsChanged(this)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_RESTART_PENDING, restartPending)
        outState.putString(STATE_PENDING_WEBAPP, pendingWebapp)
        outState.putBoolean(STATE_START_WHEN_STOPPED, startWhenStopped)
        outState.putInt(STATE_STOPS_WHEN_ASKED, stopsWhenAsked)
    }

    /**
     * The second half of restartWithLocation, once the server has stopped: started again from
     * here it takes location. Only with this screen in front, since that is what gives the start
     * location (and lets it start at all); a stop that ends while the screen is hidden waits for it
     * to come back.
     */
    private fun finishRestart() {
        if (!restartPending || !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return
        if (ServerStatus.state.isActive) {
            // The stop cleared running; set again, a server was started since, and the restart a
            // stale saved state still asks for is done (or no longer wanted).
            if (prefs.running) restartPending = false
            return
        }
        restartPending = false
        startServer()
    }

    override fun onDestroy() {
        stopObservingServer()
        InstallJob.detach(installObserver)
        BackupJob.detach(backupObserver)
        ResetJob.detach(resetObserver)
        SatelliteJob.detach(satelliteObserver)
        AppUpdater.detach(appUpdateObserver)
        super.onDestroy()
    }

    /**
     * What the intent that opened the screen asks: the tile's start, or a webapp's link. Not when
     * it comes from Recents, which hands back the task's first intent: the owner reopening the app
     * there would otherwise start a server they had stopped, or open a webapp again.
     */
    private fun handle(intent: Intent?) {
        if (intent != null && (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0) return
        when {
            intent?.action == ACTION_START && intent.component?.className == START_FROM_TILE -> startServer()
            intent?.action == Intent.ACTION_VIEW && intent.data?.scheme == Webapps.SCHEME -> {
                val name = Webapps.nameOf(intent.data?.host, intent.data?.path) ?: return
                requestWebapp(name)
            }
        }
    }

    /** A webapp asked for by a shortcut, a deep link or the Webapps card: opened once the server answers. */
    private fun requestWebapp(name: String) {
        pendingWebapp = name
        // Together, and from the server itself: the screen may not have been told of the last change.
        synchronized(ServerStatus) {
            startWhenStopped = ServerStatus.state is ServerState.Stopping
            stopsWhenAsked = ServerStatus.stops
        }
        serveWebapp()
    }

    /**
     * [pendingWebapp], once it is known whether a server is installed: with none (the wizard
     * not finished) there is nothing to open and the link is dropped; with one, a stopped server
     * is started first, the way the tile starts it (a stopping one once it has stopped), and the
     * webapp opens when it answers.
     */
    private fun serveWebapp() {
        if (pendingWebapp == null) return
        when (setupDone) {
            null -> return
            false -> pendingWebapp = null
            true -> {
                val (state, stops) = synchronized(ServerStatus) { ServerStatus.state to ServerStatus.stops }
                if (stoppedSinceAsked(state, stops)) {
                    // Stopped since, and this screen is about to hear of it: not started again.
                    pendingWebapp = null
                    startWhenStopped = false
                    return
                }
                if (!state.isActive) startServer()
                openPendingWebapp()
            }
        }
    }

    /** The webapps found on disk at the last look, by name, for their icons when one is pinned. Main thread. */
    private var webappFiles: Map<String, WebappShortcuts.Found> = emptyMap()

    /**
     * The number of the latest [refreshWebapps], main thread: two scans can overlap (a resume and
     * a start), and the one that finishes last need not be the one that read the disk last.
     */
    private var webappScan = 0

    /** The installed webapps, read from their packages on a worker thread. */
    private fun refreshWebapps() {
        model.canPin = WebappShortcuts.pinSupported(this)
        val scan = ++webappScan
        transportThread("dock-webapps", onError = {}) {
            val found = WebappShortcuts.list(runtime)
            runOnUiThread {
                if (scan != webappScan) return@runOnUiThread
                webappFiles = found.associateBy { it.webapp.name }
                model.webapps = found.map { it.webapp }
            }
        }
    }

    /**
     * The number of the latest [refreshMissingBuilds], main thread: like [webappScan], since the end
     * of an install, a restore and a resume can each start one while another is still reading.
     */
    private var missingScan = 0

    /** The native addons left without an Android build ([MissingBuilds]), read on a worker thread. */
    private fun refreshMissingBuilds() {
        val scan = ++missingScan
        transportThread("dock-missing-builds", onError = {}) {
            val missing = MissingBuilds.read(File(runtime.prebuilds, MissingBuilds.DIR))
            runOnUiThread { if (scan == missingScan) model.missingBuilds = missing }
        }
    }

    /**
     * Looks for the boat's other Signal K servers, this phone's own left out ([Satellite.own]): it
     * advertises itself while LAN access is on. Found on a binder thread, listed on this one.
     */
    private fun findServers() {
        model.satelliteFound = emptyList()
        try {
            discovery.start(
                onFound = { found ->
                    if (!Satellite.own(found.url, ownAddresses())) {
                        runOnUiThread { if (model.satelliteFound.none { it.url == found.url }) model.satelliteFound += found }
                    }
                },
                onDone = {},
            )
        } catch (_: SecurityException) {
            // Android 17 without Nearby devices finds nothing; the card's address field still works.
        }
    }

    /** This phone's addresses, as [Satellite.own] compares them. */
    private fun ownAddresses(): Set<String> = try {
        NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
            .flatMap { it.inetAddresses.toList() }
            .mapNotNull { it.hostAddress }
            .toSet()
    } catch (_: SocketException) {
        emptySet()
    }

    /** Satellite mode: [url] asked for access ([SatelliteJob]), the link handed to the plugin once approved. */
    private fun followServer(url: String, name: String) {
        // Following this phone's own server is a loop; a typed address can name it.
        if (Satellite.own(url, ownAddresses())) {
            Toast.makeText(this, R.string.main_own_server, Toast.LENGTH_LONG).show()
            return
        }
        SatelliteJob.follow(this, url, name)
        // Android 17 holds every connection to the boat's network behind Nearby devices.
        askPermissions()
    }

    /** A new issue on GitHub asking for [missing]'s Android build, in the browser. */
    private fun requestBuild(missing: MissingBuilds.Missing) {
        val url = MissingBuilds.requestUrl(missing, BuildConfig.VERSION_NAME, fi.pocketsk.node.BuildConfig.NODEJS_MOBILE_VERSION)
        try {
            startActivity(Intent(Intent.ACTION_VIEW, url.toUri()))
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, getString(R.string.no_browser, url), Toast.LENGTH_LONG).show()
        }
    }

    /** Pins [name] to the home screen; its icon, a file of up to 2 MB, is read and decoded on a worker thread. */
    private fun pinWebapp(name: String) {
        val found = webappFiles[name] ?: return
        transportThread("dock-pin", onError = { e -> ServerStatus.log(applicationContext).note("pinning $name failed: $e") }) {
            val icon = WebappShortcuts.icon(this, found.icon)
            runOnUiThread {
                // Android takes the request only from an app in view, and throws otherwise: one the
                // owner has left meanwhile is dropped.
                if (!lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return@runOnUiThread
                try {
                    if (!WebappShortcuts.pin(this, found, icon)) Toast.makeText(this, R.string.dock_webapps_pin_none, Toast.LENGTH_LONG).show()
                } catch (e: IllegalStateException) {
                    ServerStatus.log(applicationContext).note("pinning $name failed: $e")
                }
            }
        }
    }

    /** Opens [pendingWebapp] in the browser if the server answers now; otherwise a later state will. */
    private fun openPendingWebapp() {
        val name = pendingWebapp ?: return
        val running = ServerStatus.state as? ServerState.Running ?: return
        if (!running.answering) return
        pendingWebapp = null
        ServerActions.openWebapp(this, name)
    }

    // ---- what the screens ask for ----------------------------------------------------------------

    /** The screens' [AppActions], kept off the activity's public face (the types are the app's own). */
    private val actions = object : AppActions {
        override fun startServer() = this@MainActivity.startServer()
        override fun stopServer() = this@MainActivity.stopServer()
        override fun restartServer() = this@MainActivity.restartServer()
        override fun openAdmin() = this@MainActivity.openAdmin()
        override fun loadVersions(refresh: Boolean) = this@MainActivity.loadVersions(refresh)
        override fun loadNotes() = this@MainActivity.loadNotes()
        override fun openReleases() = this@MainActivity.openReleases()
        override fun updateApp() = this@MainActivity.updateApp()
        override fun openAppRelease() = this@MainActivity.openAppRelease()
        override fun checkAppUpdate() {
            if (selfUpdates) AppUpdater.check(this@MainActivity, maxAgeMs = 0)
        }

        override fun setAppChecks(on: Boolean) = this@MainActivity.setAppChecks(on)
        override fun install(source: InstallManager.Source, allowBad: Boolean) = this@MainActivity.install(source, allowBad)
        override fun pickTarball() = this@MainActivity.pickTarball()
        override fun rollBack(fromSlot: String) = this@MainActivity.rollBack(fromSlot)
        override fun askPermissions() = this@MainActivity.askPermissions()
        override fun askLocation() = this@MainActivity.askLocation()
        override fun openBatterySettings() = this@MainActivity.openBatterySettings()
        override fun setAutostart(on: Boolean) = this@MainActivity.setAutostart(on)
        override fun setLanAccess(on: Boolean) = this@MainActivity.setLanAccess(on)
        override fun finishSetup(startServer: Boolean) = this@MainActivity.finishSetup(startServer)
        override fun openRuntimeChecks() = this@MainActivity.openRuntimeChecks()
        override fun levelAttitude() = SignalKService.level(this@MainActivity)

        override fun allowDevice(address: String) = UsbSerial.askPermission(this@MainActivity, address)

        override fun chooseBluetooth(address: String, chosen: Boolean) {
            SerialPrefs(this@MainActivity).choose(address, chosen)
            SignalKService.devicesChanged(this@MainActivity)
        }

        override fun askBluetooth() = askBluetoothPermission()

        override fun silenceAlarm(id: String) = SignalKService.silence(this@MainActivity, id)

        override fun openFullScreenSettings() = this@MainActivity.openFullScreenSettings()

        override fun restartWithLocation() {
            if (!model.server.isActive) return
            restartPending = true
            stopServer()
        }

        override fun chooseStorage(volume: DataVolumes.Volume?) = this@MainActivity.chooseStorage(volume)

        override fun takeInbox() = this@MainActivity.takeInbox()
        override fun followServer(url: String, name: String) = this@MainActivity.followServer(url, name)
        override fun stopFollowing() = SatelliteJob.stop(this@MainActivity)
        override fun setSatellitePush(change: (Satellite.Push) -> Satellite.Push) = SatelliteJob.setPush(this@MainActivity, change)
        override fun askWrite() = SatelliteJob.askWrite(this@MainActivity)
        override fun cancelWrite() = SatelliteJob.cancelWrite(this@MainActivity)
        override fun requestBuild(missing: MissingBuilds.Missing) = this@MainActivity.requestBuild(missing)

        override fun saveBackup(passphrase: CharArray) {
            holdPassphrase(passphrase)
            createBackup.launch(Backup.fileName(System.currentTimeMillis()))
        }

        override fun restoreBackup(passphrase: CharArray) {
            holdPassphrase(passphrase)
            openBackup.launch(BACKUP_TYPES)
        }

        override fun resetSettings() {
            ResetJob.settings(this@MainActivity)
        }

        override fun resetEverything() {
            ResetJob.everything(this@MainActivity)
        }

        override fun filterLog(kind: LogFilter.Kind, query: String) {
            model.logKind = kind
            model.logQuery = query
            refreshLog()
        }

        override fun shareDiagnostics() = this@MainActivity.shareDiagnostics()

        override fun openWebapp(name: String) = requestWebapp(name)

        override fun pinWebapp(name: String) = this@MainActivity.pinWebapp(name)

        override fun setNight(settings: NightSettings) {
            model.night = settings
            NightFilter.of(this@MainActivity).save(settings)
        }

        override fun setPower(profile: PowerProfile) {
            model.power = profile
            PowerPrefs(this@MainActivity).profile = profile
            // The bridge serves the plugin's subscription again, and Passage's dimming comes or goes.
            SignalKService.powerChanged(this@MainActivity)
            NightFilter.of(this@MainActivity).apply()
        }

        override fun openOverlaySettings() = this@MainActivity.openOverlaySettings()
    }

    private fun holdPassphrase(passphrase: CharArray) {
        pendingPassphrase?.fill(' ')
        pendingPassphrase = passphrase
    }

    /** Hands the picked file and the passphrase held for it to [run]; a cancelled pick wipes the passphrase. */
    private fun withPassphrase(uri: Uri?, created: Boolean = false, run: (Uri, CharArray) -> Boolean) {
        val p = pendingPassphrase
        pendingPassphrase = null
        when {
            uri == null -> p?.fill(' ')
            // The screen was made again while the picker was open (a rotation, the process
            // ended), and the passphrase went with it: the file a new backup was to go in is
            // empty, and is removed rather than left there.
            p == null -> {
                if (created) discardBackupFile(uri)
                Toast.makeText(this, R.string.dock_backup_again_please, Toast.LENGTH_LONG).show()
            }
            // Refused: an install, a reset or the app's update began while the picker was open.
            // The same: the empty file goes.
            !run(uri, p) -> {
                if (created) discardBackupFile(uri)
                Toast.makeText(this, R.string.backup_busy, Toast.LENGTH_LONG).show()
            }
        }
    }

    /** A backup file the picker made and nothing was written to, removed off the main thread (a provider's call). */
    private fun discardBackupFile(uri: Uri) {
        val app = applicationContext
        transportThread("dock-backup-discard", onError = {}) { BackupJob.discard(app, uri) }
    }

    private fun startServer() {
        val wanted = ServerActions.missingPermissions(this, prefs.lanAccess)
        if (wanted.isEmpty()) {
            SignalKService.start(this)
        } else {
            prefs.permissionsAsked += wanted
            askThenStart.launch(wanted.toTypedArray())
        }
    }

    private fun stopServer() = SignalKService.stop(this)

    /**
     * The data's new place, which the supervisor moves it to before the next run: a running
     * server restarts for it now, a stopped one moves it when it is started.
     */
    private fun chooseStorage(volume: DataVolumes.Volume?) {
        prefs.dataVolume = volume?.uuid
        prefs.dataVolumeName = volume?.name
        SignalKService.restart(this)
        refreshStorage()
    }

    private fun restartServer() = SignalKService.restart(this)

    private fun openAdmin() = ServerActions.openAdmin(this)

    /** npm's versions, kept 24 h by [InstallManager.listAvailable]; [refresh] asks npm again. */
    private fun loadVersions(refresh: Boolean) {
        if (model.available == Available.Loading) return
        if (!refresh && model.available is Available.Loaded) return
        model.available = Available.Loading
        if (refresh) {
            // Asked again: the notes too, for a release published since they were read, and the
            // app's own release.
            notesRefresh = true
            if (model.notes !is Notes.Loading) model.notes = Notes.Unknown
            if (selfUpdates) AppUpdater.check(this, maxAgeMs = 0)
        }
        transportThread("dock-versions", onError = { e ->
            val why = failure("reading the versions", e)
            runOnUiThread { model.available = Available.Failed(why) }
        }) {
            val result = try {
                // Betas too: the version lists show them when asked, and the offer never does.
                Available.Loaded(installs.listAvailable(withPrereleases = true, maxAgeMs = if (refresh) 0 else InstallManager.VERSIONS_MAX_AGE_MS))
            } catch (e: IOException) {
                Available.Failed(failure("reading the versions", e))
            }
            runOnUiThread { model.available = result }
        }
    }

    /**
     * [e] in plain words for the screen ([Failure.text]), after the exception itself goes to the
     * log for whoever helps: what the owner reads never names a class, and the log always does.
     */
    private fun failure(what: String, e: Throwable): String {
        val app = applicationContext
        // The log writes to a file, and one caller (the installer's confirmation) is on the main thread.
        transportThread("dock-log", onError = {}) { ServerStatus.log(app).note("$what failed: $e") }
        return Failure.text(e)
    }

    /** Set by "Check for updates", so the next look at the notes asks GitHub rather than the day's copy. */
    private var notesRefresh = false

    /** The release notes, read once a screen asks for them; GitHub's answer is kept a day. */
    private fun loadNotes() {
        if (model.notes == Notes.Loading || model.notes is Notes.Loaded) return
        model.notes = Notes.Loading
        val maxAge = if (notesRefresh) 0 else InstallManager.VERSIONS_MAX_AGE_MS
        notesRefresh = false
        val source = ReleaseNotesSource(File(cacheDir, RELEASE_NOTES))
        transportThread("dock-notes", onError = { e ->
            val why = failure("reading the release notes", e)
            runOnUiThread { notesRead(Notes.Failed(why)) }
        }) {
            val result = try {
                Notes.Loaded(source.releases(maxAge))
            } catch (e: IOException) {
                Notes.Failed(failure("reading the release notes", e))
            }
            runOnUiThread { notesRead(result) }
        }
    }

    /**
     * A load's result, unless "Check for updates" was pressed while it ran: that answer may be
     * the day's copy, so the notes go back to unknown and an open section reads them again.
     */
    private fun notesRead(result: Notes) {
        model.notes = if (notesRefresh) Notes.Unknown else result
    }

    /**
     * Whether the app may install apps, and a look for its own newer build once a day while the
     * owner leaves the daily look on and nothing newer is on offer already.
     */
    private fun refreshAppUpdate() {
        model.appInstallsAllowed = packageManager.canRequestPackageInstalls()
        if (!selfUpdates || !prefs.appUpdateChecks) return
        val state = AppUpdater.state
        val looked = state == AppUpdater.State.Idle || state == AppUpdater.State.UpToDate ||
            (state is AppUpdater.State.Failed && state.release == null)
        if (looked) AppUpdater.check(this, AppUpdater.CHECK_MAX_AGE_MS)
    }

    /** Android's confirmation of the app's update, once, while this screen is in front to start it. */
    private fun showInstallConfirmation() {
        if (!lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return
        val confirm = AppUpdater.takeConfirmation() ?: return
        try {
            startActivity(confirm)
        } catch (e: ActivityNotFoundException) {
            AppUpdater.installEnded(PackageInstaller.STATUS_FAILURE, failure("the installer's confirmation", e))
        }
    }

    /**
     * The app's newer build to Android's installer; while Android does not let the app install
     * apps, the setting that allows it first, after which the owner presses Update again.
     */
    private fun updateApp() {
        if (!packageManager.canRequestPackageInstalls()) {
            try {
                startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.fromParts("package", packageName, null)))
            } catch (_: ActivityNotFoundException) {
                startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
            }
            return
        }
        AppUpdater.update(this)
    }

    /** The release on offer on GitHub, or the app's releases when none is. */
    private fun openAppRelease() {
        val page = when (val s = AppUpdater.state) {
            is AppUpdater.State.Available -> s.release.page
            is AppUpdater.State.Failed -> s.release?.page
            is AppUpdater.State.Refused -> s.release.page
            else -> null
        }?.takeIf { it.startsWith("https://") } ?: AppUpdater.URL_RELEASES
        try {
            startActivity(Intent(Intent.ACTION_VIEW, page.toUri()))
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, getString(R.string.no_browser, page), Toast.LENGTH_LONG).show()
        }
    }

    private fun setAppChecks(on: Boolean) {
        prefs.appUpdateChecks = on
        model.appChecks = on
        refreshAppUpdate()
    }

    private fun openReleases() {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, ReleaseNotesSource.URL_PAGE.toUri()))
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, getString(R.string.no_browser, ReleaseNotesSource.URL_PAGE), Toast.LENGTH_LONG).show()
        }
    }

    private fun install(source: InstallManager.Source, allowBad: Boolean) {
        model.install = null
        // Refused because one is running already (begun elsewhere, and not yet past its first
        // state): this screen follows that one, whose states reach it through the observer.
        model.installing = ServerActions.install(this, runtime, source, allowBad) || InstallJob.isRunning
    }

    private fun pickTarball() = pickFile.launch(TARBALL_TYPES)

    /** Back to the other slot's version, by hand: no version is marked bad, and a running server moves to it. */
    private fun rollBack(fromSlot: String) {
        val app = applicationContext
        transportThread("dock-rollback", onError = { e -> ServerStatus.log(app).note("rollback failed: $e") }) {
            // Only from the slot the owner saw live: a second tap before the page caught up would
            // otherwise switch straight back, the same version in both slots or not.
            val to = installs.rollback(bad = false, reason = getString(R.string.dock_rollback_reason), onlyFromSlot = fromSlot)
            ServerStatus.log(app).note(to?.let { "rolled back by hand: slot $it is live" } ?: "nothing to roll back to")
            if (to != null) SignalKService.promoted(app)
            refreshSlots()
        }
    }

    /**
     * Asks for what the server needs (notifications, local network), or, once Android has stopped
     * showing the dialog for every one still missing (refused twice, or "don't ask again"), opens
     * this app's settings page, where they can still be allowed, as [askLocation] does: without
     * it the Allow button did nothing and the row stayed red for good.
     */
    private fun askPermissions() {
        val wanted = ServerActions.missingPermissions(this)
        if (wanted.isEmpty()) return
        val asked = prefs.permissionsAsked
        if (wanted.all { it in asked && !shouldShowRequestPermissionRationale(it) } && openAppSettings()) return
        prefs.permissionsAsked = asked + wanted
        askOnly.launch(wanted.toTypedArray())
    }

    /** This app's page in the system settings; false where the build has none. */
    private fun openAppSettings(): Boolean = try {
        startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
        true
    } catch (_: ActivityNotFoundException) {
        false
    }

    /**
     * Asks for precise location, or, once Android has stopped showing the dialog (refused twice,
     * or "don't ask again"), opens this app's own settings page, where it can still be allowed.
     * Asked before and no rationale is how that refusal looks; the first request looks the same
     * but for [ServerPrefs.locationAsked].
     */
    private fun askLocation() {
        val fine = android.Manifest.permission.ACCESS_FINE_LOCATION
        // Where the build has no settings page, the request below is all there is.
        if (prefs.locationAsked && !shouldShowRequestPermissionRationale(fine) && openAppSettings()) return
        prefs.locationAsked = true
        askLocationLauncher.launch(arrayOf(fine, android.Manifest.permission.ACCESS_COARSE_LOCATION))
    }

    /**
     * Asks for Bluetooth (Nearby devices: talking to paired devices and scanning for Bluetooth LE
     * ones, one dialog for both) on Android 12 and later, or, once Android has stopped showing the
     * dialog for every one still missing, opens this app's settings page, as [askLocation] does.
     */
    private fun askBluetoothPermission() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        val connect = android.Manifest.permission.BLUETOOTH_CONNECT
        val scan = android.Manifest.permission.BLUETOOTH_SCAN
        val missing = listOf(connect, scan).filter { ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isEmpty()) return
        // Android shows no rationale both before a first request and after a refusal it will not
        // ask again; the flags tell the two apart, one per permission, since scanning came later.
        val asked = mapOf(connect to prefs.bluetoothAsked, scan to prefs.bluetoothScanAsked)
        // Where the build has no settings page, the request below is all there is.
        if (missing.all { asked[it] == true && !shouldShowRequestPermissionRationale(it) } && openAppSettings()) return
        prefs.bluetoothAsked = true
        prefs.bluetoothScanAsked = true
        askBluetoothLauncher.launch(missing.toTypedArray())
    }

    /**
     * Android 14 and later's page for this app's full-screen intents, which the alarm needs to
     * wake a locked phone; the app's own settings page where a build has no such page.
     */
    private fun openFullScreenSettings() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return
        val app = Uri.fromParts("package", packageName, null)
        try {
            startActivity(Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT, app))
        } catch (_: ActivityNotFoundException) {
            try {
                startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, app))
            } catch (_: ActivityNotFoundException) {
                // Nothing to open on this build.
            }
        }
    }

    /**
     * The list of apps the battery optimiser leaves alone, where the user picks this one. Not the
     * one-tap request dialog: that needs a permission Google Play allows only for a few kinds of
     * app, and lint flags it, while the list asks for nothing.
     */
    private fun openBatterySettings() {
        try {
            startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, R.string.perm_battery_none, Toast.LENGTH_LONG).show()
        }
    }

    private fun setAutostart(on: Boolean) {
        prefs.autostart = on
        refreshPermissions()
    }

    /**
     * LAN access on or off. A server listens where it was started, so a running one restarts to
     * move; turned on, the local network permission it then needs is asked for (Android 17).
     */
    private fun setLanAccess(on: Boolean) {
        prefs.lanAccess = on
        model.lanAccess = on
        SignalKService.restart(this)
        if (on) askPermissions()
    }

    private fun finishSetup(startServer: Boolean) {
        prefs.setupDone = true
        setupDone = true
        if (startServer) startServer()
    }

    /**
     * The runtime checks screen is in debug builds only (`src/debug`), so it is named by its class
     * name: release code cannot refer to the class, and the Dock shows the button only in debug.
     */
    private fun openRuntimeChecks() {
        if (BuildConfig.DEBUG) startActivity(Intent().setClassName(this, "$packageName.SpikeActivity"))
    }

    // ---- reads -----------------------------------------------------------------------------------

    /** The slots, their versions and the history: file reads, so off the main thread. */
    private fun refreshSlots() {
        transportThread("dock-slots", onError = {}) {
            val live = installs.liveSlot()
            val other = Slots.inactive(live)
            val view = SlotsView(
                live = live,
                liveVersion = live?.let { installs.installedVersion(it) },
                other = other,
                otherVersion = if (live == null) null else installs.installedVersion(other),
                history = installs.history(),
            )
            runOnUiThread { model.slots = view }
        }
    }

    private fun inbox(card: File? = null): Inbox? =
        DataVolumes.inbox(this)?.let { Inbox(it, runtime.configDir, ServerStatus.log(this)::note, DataVolumes::free, card = card) }

    /** The USB inbox into the data folders, on a worker thread; what came is in the server's log. */
    private fun takeInbox() {
        transportThread("dock-inbox", onError = {}) {
            // A new folder goes where the data is, read under the lock a move holds, so a choice
            // made meanwhile is the one used; with the chosen card not in, the files wait for it.
            val log = ServerStatus.log(this)
            val taken = synchronized(DataStore.LOCK) {
                val uuid = prefs.dataVolume
                val card = if (uuid == null) DataVolumes.phone(this) else DataVolumes.mounted(this, uuid)?.root
                if (card == null) {
                    log.note("the USB inbox waits for ${prefs.dataVolumeName ?: uuid ?: getString(R.string.server_storage_phone)}, where the server's data is")
                    emptyList()
                } else {
                    inbox(card)?.take().orEmpty()
                }
            }
            if (taken.isNotEmpty()) log.note("taken in from the USB inbox: ${taken.joinToString()}")
            refreshStorage()
        }
    }

    /**
     * The Logs card's lines: the newest [LOG_LINES] of the [LOG_SCAN] latest that the filter keeps.
     * On the main thread, at most every half second ([ServerStatus]): a few thousand short
     * matches, no file.
     */
    private fun refreshLog() {
        val filtered = model.logKind != LogFilter.Kind.ALL || model.logQuery.isNotBlank()
        val lines = ServerStatus.log(this).lines(if (filtered) LOG_SCAN else LOG_LINES)
        model.log = LogFilter.select(lines, model.logKind, model.logQuery, LOG_LINES).joinToString("\n")
    }

    /** Writes a diagnostics bundle on a worker thread, then offers it to the share sheet. */
    private fun shareDiagnostics() {
        if (model.sharing) return
        model.sharing = true
        val summary = diagnosticsSummary()
        val app = applicationContext
        transportThread("dock-diagnostics", onError = { e ->
            val why = failure("the diagnostics", e)
            runOnUiThread {
                model.sharing = false
                Toast.makeText(this, getString(R.string.dock_log_share_failed, why), Toast.LENGTH_LONG).show()
            }
        }) {
            val file = DiagnosticsBundle.write(app, runtime, summary)
            runOnUiThread {
                model.sharing = false
                share(file)
            }
        }
    }

    /** The server as the Dock sees it, for the bundle's device.txt. */
    private fun diagnosticsSummary(): String = buildString {
        appendLine("server: ${model.server}")
        model.slots?.let { appendLine("slots: live ${it.live ?: "none"} ${it.liveVersion ?: ""}, other ${it.other} ${it.otherVersion ?: ""}") }
        appendLine("data: ${prefs.dataVolumeName ?: prefs.dataVolume ?: "on the phone"}")
        appendLine("permissions: ${model.permissions}")
        appendLine("devices: ${model.devices.size}, delta rate: ${model.deltaRate ?: "unknown"}")
    }

    /**
     * Hands [file] to the share sheet, readable by the app chosen for this one share. The grant
     * goes in the clip data as well as the flag, which is how Android 10 and later pass it on
     * through the chooser.
     */
    private fun share(file: File) {
        val uri = FileProvider.getUriForFile(this, "$packageName.files", file)
        val send = Intent(Intent.ACTION_SEND)
            .setType("application/zip")
            .putExtra(Intent.EXTRA_STREAM, uri)
            .putExtra(Intent.EXTRA_SUBJECT, getString(R.string.dock_log_share_subject, BuildConfig.VERSION_NAME))
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        send.clipData = ClipData.newRawUri(file.name, uri)
        try {
            startActivity(Intent.createChooser(send, getString(R.string.dock_log_share)))
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, R.string.dock_log_share_none, Toast.LENGTH_LONG).show()
        }
    }

    /** The cards and their room: Android makes its folders on them as it lists them, so off the main thread. */
    private fun refreshStorage() {
        transportThread("dock-storage", onError = {}) {
            val files = filesDir
            val view = StorageView(
                chosen = prefs.dataVolume,
                chosenName = prefs.dataVolumeName,
                phoneFree = DataVolumes.free(files),
                phoneTotal = DataVolumes.total(files),
                volumes = DataVolumes.list(this),
                inbox = inbox()?.let { if (it.prepare()) it.waiting() else null },
            )
            runOnUiThread { model.storage = view }
        }
    }

    private fun refreshAddress() {
        transportThread("dock-address", onError = {}) {
            val address = LanAddress.ofThisPhone()
            runOnUiThread { model.lanAddress = address }
        }
    }

    /**
     * The system's page that allows the app to draw over other apps, opened on this app; the
     * list of all apps where the phone has no page of its own for one.
     */
    private fun openOverlaySettings() {
        val one = Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.fromParts("package", packageName, null))
        try {
            startActivity(one)
        } catch (_: ActivityNotFoundException) {
            try {
                startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION))
            } catch (_: ActivityNotFoundException) {
                Toast.makeText(this, R.string.dock_helm_overlay_none, Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun refreshPermissions() {
        fun granted(p: String) = ContextCompat.checkSelfPermission(this, p) == PackageManager.PERMISSION_GRANTED
        model.permissions = PermissionsView(
            notifications = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                granted(android.Manifest.permission.POST_NOTIFICATIONS)
            } else {
                null
            },
            localNetwork = if (LocalNetwork.forServer(Build.VERSION.SDK_INT, lanAccess = true) == LocalNetwork.Need.REQUIRED) {
                granted(LocalNetwork.PERMISSION)
            } else {
                null
            },
            location = granted(android.Manifest.permission.ACCESS_FINE_LOCATION),
            // Below Android 12 both are install-time permissions; the scan's location is the row above.
            bluetooth = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) BluetoothSerial.allowed(this) && BleScanner.allowed(this) else true,
            fullScreen = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                getSystemService(NotificationManager::class.java)?.canUseFullScreenIntent() == true
            } else {
                null
            },
            batteryUnrestricted = getSystemService(PowerManager::class.java)?.isIgnoringBatteryOptimizations(packageName) == true,
            autostart = prefs.autostart,
        )
        // Allowed to draw over other apps, or not, in the settings opened from here: the overlay follows.
        val night = NightFilter.of(this)
        model.night = night.settings()
        model.nightAllowed = night.allowed()
        model.power = PowerPrefs(this).profile
        night.apply()
    }

    /**
     * Copies the picked `.tgz` into the app's cache, where npm can read it as a file: a document
     * from the system picker is a content URI, not a path. Each pick gets a directory of its own,
     * the file written under a temporary name and renamed to the picked file's name when whole
     * (that name is what the install history records), so a second pick never writes over the
     * file a running install is reading, and only the newest pick becomes the choice.
     */
    private fun copyTarball(uri: Uri) {
        val pick = ++picks
        val app = applicationContext
        transportThread("dock-sideload", onError = { e -> ServerStatus.log(app).note("could not read $uri: $e") }) {
            val shown = contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            } ?: uri.lastPathSegment
            val name = shown?.replace(UNSAFE_NAME, "_")?.trim('.', '_')?.takeIf { it.isNotEmpty() && it != PARTIAL } ?: "signalk-server.tgz"
            val dir = Files.createTempDirectory(File(cacheDir, SIDELOAD_DIR).apply { mkdirs() }.toPath(), "pick-").toFile()
            val partial = File(dir, PARTIAL)
            val target = File(dir, name)
            try {
                val input = contentResolver.openInputStream(uri) ?: throw IOException("$uri cannot be opened")
                input.use { i -> partial.outputStream().use { o -> i.copyTo(o) } }
                if (!partial.renameTo(target)) throw IOException("cannot rename $PARTIAL to $name")
            } catch (e: IOException) {
                FileTree.deleteQuietly(dir)
                throw e
            }
            runOnUiThread { pickCopied(pick, target, shown ?: name) }
        }
    }

    /**
     * A copy is whole: the choice if it is the newest pick, else dropped. The picks before it are
     * deleted unless an install is running, which may be reading one of them, and except those
     * still being copied; one left behind that way goes with the next pick made while nothing
     * installs, or with the cache.
     */
    private fun pickCopied(pick: Int, file: File, name: String) {
        val dir = file.parentFile ?: return
        if (pick != picks) {
            FileTree.deleteQuietly(dir)
            return
        }
        model.tarball = file
        model.tarballName = name
        if (!InstallJob.isRunning) {
            File(cacheDir, SIDELOAD_DIR).listFiles()
                ?.filter { it != dir && !File(it, PARTIAL).exists() }
                ?.forEach { FileTree.deleteQuietly(it) }
        }
    }

    companion object {
        /** Starts the server as the Dock's Start would: from the Quick Settings tile, through [START_FROM_TILE]. */
        const val ACTION_START = "fi.pocketsk.action.OPEN_AND_START"

        /**
         * The manifest's activity-alias for [ACTION_START], not exported: another app may open
         * this activity, but not start the server through it.
         */
        const val START_FROM_TILE = "fi.pocketsk.StartFromTile"

        private const val LOG_LINES = 60

        /** How far back a filter looks: the latest lines of the log's two megabytes in memory. */
        private const val LOG_SCAN = 5000

        /** Saved across a rotation: a restartWithLocation whose start is still to come. */
        private const val STATE_RESTART_PENDING = "restart_pending"

        /** Saved across a rotation: a webapp to open once the server answers. */
        private const val STATE_PENDING_WEBAPP = "pending_webapp"

        /** Saved across a rotation: whether that webapp came while the server was stopping. */
        private const val STATE_START_WHEN_STOPPED = "start_when_stopped"
        private const val STATE_STOPS_WHEN_ASKED = "stops_when_asked"

        /** Under the cache: the sideloaded tarballs, a directory per pick. */
        private const val SIDELOAD_DIR = "sideload"

        /** A pick's file while it is being copied. */
        private const val PARTIAL = "copying.part"

        /** GitHub's answer for the release notes, in the cache Android may clear: it is fetched again. */
        private const val RELEASE_NOTES = "release-notes.json"

        /** What a picked file's name may not carry into a path or an npm argument. */
        private val UNSAFE_NAME = Regex("[^A-Za-z0-9._-]")

        /** What a `.tgz` from `npm pack` is called, depending on who serves it. */
        /** A backup is a zip; Drive and some file managers call any file they do not know a stream of bytes. */
        private const val BACKUP_TYPE = "application/zip"
        private val BACKUP_TYPES = arrayOf(BACKUP_TYPE, "application/x-zip-compressed", "application/octet-stream")

        private val TARBALL_TYPES = arrayOf("application/gzip", "application/x-gzip", "application/x-tar", "application/octet-stream")
    }
}
