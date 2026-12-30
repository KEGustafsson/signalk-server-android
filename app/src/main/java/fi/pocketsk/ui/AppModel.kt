package fi.pocketsk.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import fi.pocketsk.bridge.AlarmBook
import fi.pocketsk.bridge.BridgeProtocol
import fi.pocketsk.install.InstallHistory
import fi.pocketsk.install.InstallManager
import fi.pocketsk.install.MissingBuilds
import fi.pocketsk.install.ReleaseNotes
import fi.pocketsk.install.ServerVersion
import fi.pocketsk.night.NightSettings
import fi.pocketsk.power.PowerProfile
import fi.pocketsk.satellite.Satellite
import fi.pocketsk.satellite.SatelliteJob
import fi.pocketsk.server.BackupJob
import fi.pocketsk.server.DataVolumes
import fi.pocketsk.server.Inbox
import fi.pocketsk.server.LogFilter
import fi.pocketsk.server.ResetJob
import fi.pocketsk.server.ServerStatus
import fi.pocketsk.server.ServerUsage
import fi.pocketsk.signalk.SignalKDiscovery
import fi.pocketsk.signalk.Webapps
import fi.pocketsk.update.AppUpdater
import java.io.File

/**
 * What the Dock and the setup wizard show, as Compose state. The activity fills it from the
 * process-wide [ServerStatus] and [fi.pocketsk.install.InstallJob] and from reads it makes on a
 * worker thread, and writes it on the main thread only; the screens read it and call [AppActions].
 */
internal class AppModel {
    var server by mutableStateOf(ServerStatus.state)
    /** The Logs card's lines, the newest of those [logKind] and [logQuery] choose. */
    var log by mutableStateOf("")
    var logKind by mutableStateOf(LogFilter.Kind.ALL)
    var logQuery by mutableStateOf("")
    /** A diagnostics bundle is being written. */
    var sharing by mutableStateOf(false)
    var install by mutableStateOf<InstallManager.State?>(null)
    var installing by mutableStateOf(false)

    /** Null until first read: the slots, their versions and the history, read off the main thread. */
    var slots by mutableStateOf<SlotsView?>(null)
    var available by mutableStateOf<Available>(Available.Unknown)
    /** signalk-server's release notes, read from GitHub when the Updates card opens them. */
    var notes by mutableStateOf<Notes>(Notes.Unknown)
    /** The app's own update; null where a store that keeps the app current installed it. */
    var app by mutableStateOf<AppUpdater.State?>(null)
    /** The Dock looks for a newer build of the app once a day. */
    var appChecks by mutableStateOf(true)
    /** Android lets the app ask to install apps, which its own update needs. */
    var appInstallsAllowed by mutableStateOf(false)
    var lanAddress by mutableStateOf<String?>(null)
    /** [fi.pocketsk.server.ServerPrefs.lanAccess]: the boat's network reaches the server, or this phone alone. */
    var lanAccess by mutableStateOf(true)
    var permissions by mutableStateOf(PermissionsView())
    var devices by mutableStateOf<List<BridgeProtocol.Device>>(emptyList())
    var alarms by mutableStateOf(AlarmBook.View.NONE)
    /** [ServerStatus.locationHeld]: false is a server that runs without the phone's GNSS. */
    var locationHeld by mutableStateOf<Boolean?>(null)
    /** The running server's uptime, CPU and memory, looked at while the Dock is in front; null while none runs. */
    var usage by mutableStateOf<ServerUsage.Usage?>(null)
    /** [ServerStatus.deltaRate]: what the server takes in, deltas a second; null without the bridge's plugin. */
    var deltaRate by mutableStateOf<Double?>(null)

    /** Where the server's data is and where it could go; null until first read, off the main thread. */
    var storage by mutableStateOf<StorageView?>(null)

    /** Native addons installed without an Android build ([fi.pocketsk.install.MissingBuilds]), read off the main thread. */
    var missingBuilds by mutableStateOf<List<MissingBuilds.Missing>>(emptyList())

    /** Satellite mode ([SatelliteJob]), and the other Signal K servers found on the network meanwhile. */
    var satellite by mutableStateOf<SatelliteJob.State>(SatelliteJob.State.Off)
    var satelliteFound by mutableStateOf<List<SignalKDiscovery.Found>>(emptyList())

    /** The webapps installed, by title; null until first read, off the main thread. */
    var webapps by mutableStateOf<List<Webapps.Webapp>?>(null)
    /** The home screen takes pinned shortcuts. */
    var canPin by mutableStateOf(false)

    /** The helm screen's settings, and whether the app may draw over other apps, which they need. */
    var night by mutableStateOf(NightSettings())
    var nightAllowed by mutableStateOf(false)

    /** The power profile chosen ([fi.pocketsk.power.PowerRules]). */
    var power by mutableStateOf(PowerProfile.HARBOR)

    /** The backup or restore running or last finished ([fi.pocketsk.server.BackupJob]); null before the first. */
    var backup by mutableStateOf<BackupJob.State?>(null)

    /** The reset running or last finished ([fi.pocketsk.server.ResetJob]); null before the first. */
    var reset by mutableStateOf<ResetJob.State?>(null)

    /** A reset runs: nothing else may touch the server's files meanwhile. */
    val resetting: Boolean get() = reset.let { it is ResetJob.State.Stopping || it is ResetJob.State.Working }

    /** The app's update is downloading or with the installer, which ends this process when it commits. */
    val appUpdating: Boolean get() = app.let { it is AppUpdater.State.Downloading || it is AppUpdater.State.Installing }

    /**
     * Something runs that the others must wait for: an install, a backup or restore, a reset, or
     * the app's own update. One at a time, as the jobs themselves enforce; the screens disable
     * what would be refused rather than let it fail.
     */
    val busy: Boolean get() = serverJob || appUpdating || installerStuck

    /**
     * An install or a restore runs with no server beside it, whose service would keep the app at
     * work: Android stops an app that is out of sight within a minute, npm with it, and the
     * processor sleeps with the screen. So the screen is kept on, and the owner asked to stay.
     */
    val needsApp: Boolean get() = !server.isActive && (installing || backup.let { it is BackupJob.State.Working && it.restore })

    /** An install, a backup, a restore or a reset runs, which the app's update waits for. */
    val serverJob: Boolean get() = installing || resetting || backup is BackupJob.State.Working

    /**
     * An earlier run's app update may still be with Android's installer, which could not be
     * cleared ([fi.pocketsk.update.AppUpdater.staleSession]): the server's jobs wait for it.
     */
    var installerStuck by mutableStateOf(false)

    /** A sideloaded `.tgz`, copied into the app's cache, once one has been picked. */
    var tarball by mutableStateOf<File?>(null)
    var tarballName by mutableStateOf<String?>(null)
}

/** The two slots as the Updates card shows them. */
internal data class SlotsView(
    val live: String?,
    val liveVersion: String?,
    val other: String,
    val otherVersion: String?,
    val history: InstallHistory,
)

/**
 * The Storage card: the card the data is on ([chosen], its UUID, and [chosenName]; both null for
 * the phone), the phone's free and total bytes, and the cards in the phone now.
 */
internal data class StorageView(
    val chosen: String?,
    val chosenName: String?,
    val phoneFree: Long,
    val phoneTotal: Long,
    val volumes: List<DataVolumes.Volume>,
    /** The files waiting in the USB inbox, and their bytes; null when the phone's shared storage is not there. */
    val inbox: Inbox.Waiting?,
)

/** signalk-server's published versions, as far as asked. */
internal sealed interface Available {
    data object Unknown : Available
    data object Loading : Available
    data class Loaded(val versions: List<ServerVersion>) : Available
    data class Failed(val reason: String) : Available
}

/** signalk-server's release notes, as far as asked. */
internal sealed interface Notes {
    data object Unknown : Notes
    data object Loading : Notes
    data class Loaded(val releases: List<ReleaseNotes.Release>) : Notes
    data class Failed(val reason: String) : Notes
}

/**
 * What is granted. Null where it does not apply on this phone: notifications below Android 13,
 * local network access below Android 17, full-screen alarms below Android 14. [location] is precise location, for the bridge's GNSS:
 * optional, since the server runs without it.
 */
internal data class PermissionsView(
    val notifications: Boolean? = null,
    val localNetwork: Boolean? = null,
    val location: Boolean = false,
    /**
     * Nearby devices on Android 12+: talking to paired Bluetooth devices (BLUETOOTH_CONNECT), for
     * the serial devices, and scanning for Bluetooth LE ones (BLUETOOTH_SCAN).
     */
    val bluetooth: Boolean = true,
    /** The alarm's full-screen intent ([fi.pocketsk.bridge.PhoneAlarm]), which wakes a locked phone. */
    val fullScreen: Boolean? = null,
    val batteryUnrestricted: Boolean = false,
    val autostart: Boolean = false,
)

/** What the screens can ask for; the activity does it. */
internal interface AppActions {
    fun startServer()
    fun stopServer()
    fun restartServer()
    fun openAdmin()
    fun loadVersions(refresh: Boolean)
    /** signalk-server's release notes for the Updates card, from GitHub or the day's copy. */
    fun loadNotes()
    /** signalk-server's releases on GitHub, in the browser. */
    fun openReleases()
    /** The app's privacy policy, in the browser. */
    fun openPrivacyPolicy()
    /**
     * Downloads the app's newer build and hands it to Android's installer; first, while Android
     * does not let the app install apps, the setting that allows it.
     */
    fun updateApp()
    /** The app's own release on offer, on GitHub in the browser. */
    fun openAppRelease()
    /** Looks for a newer build of the app now, GitHub asked afresh, the daily look on or not. */
    fun checkAppUpdate()

    /** Turns the Dock's daily look for a newer build of the app on or off. */
    fun setAppChecks(on: Boolean)
    /** Installs [source]; [allowBad] when the owner picked a version the health gate rolled back here, and was told so. */
    fun install(source: InstallManager.Source, allowBad: Boolean = false)
    fun pickTarball()
    /** Makes the version kept live again, if [fromSlot] is still the slot live: a second tap before the page catches up does nothing. */
    fun rollBack(fromSlot: String)
    fun askPermissions()
    fun askLocation()
    fun openBatterySettings()
    /** The phone's Bluetooth settings, where a device is paired. */
    fun openBluetoothSettings()
    /** The bridge plugin's settings in the admin UI: the sensors it asks for, the USB devices' baud rates. */
    fun openBridgeSettings()
    fun setAutostart(on: Boolean)
    /** Lets the boat's network reach the server, or this phone alone; a running server restarts. */
    fun setLanAccess(on: Boolean)
    fun finishSetup(startServer: Boolean)
    fun openRuntimeChecks()
    fun levelAttitude()
    /** Android's dialog that allows the app the USB device at [address]. */
    fun allowDevice(address: String)
    /** Reads the paired Bluetooth device at [address], or stops reading it. */
    fun chooseBluetooth(address: String, chosen: Boolean)
    /** Asks for the Bluetooth permission the serial devices need. */
    fun askBluetooth()
    /** Silence (or Acknowledge) for the boat's [alarm], as it was shown. */
    fun silenceAlarm(alarm: BridgeProtocol.Alarm)
    /** The alarm screen: every alarm, and where each is quiet. */
    fun openAlarms()
    /** The system's page that allows the app full-screen alarms (Android 14 and later). */
    fun openFullScreenSettings()
    /** Stops the server and starts it again from this screen, so its service may take location. */
    fun restartWithLocation()
    /** Moves the server's data to [volume], or to the phone when null; the server restarts to do it. */
    fun chooseStorage(volume: DataVolumes.Volume?)

    /** Chooses the power profile: the phone serves the plugin and dims the screen as it says. */
    fun setPower(profile: PowerProfile)

    /** Saves a backup encrypted with [passphrase] where the owner picks; [passphrase] is wiped once used. */
    fun saveBackup(passphrase: CharArray)

    /** Restores a backup the owner picks, opened with [passphrase]; [passphrase] is wiped once used. */
    fun restoreBackup(passphrase: CharArray)

    /**
     * The server's settings, users, plugins and their settings back to a first start, the data
     * kept; a running server stops for it and starts again.
     */
    fun resetSettings()

    /** Everything deleted, the data too, and the app's data cleared by Android: the app ends and opens as installed. */
    fun resetEverything()

    /** Opens a new issue on GitHub asking for [missing]'s Android build. */
    fun requestBuild(missing: MissingBuilds.Missing)

    /** Takes what waits in the USB inbox into the server's data folders now. */
    fun takeInbox()

    /**
     * Follows the boat's main Signal K server at [url], named [name] (satellite mode): asks it for
     * access first, and restarts this phone's server with the link once approved.
     */
    fun followServer(url: String, name: String)

    /** Satellite mode off, or its access request no longer waited for. */
    fun stopFollowing()

    /** What of the phone's own goes to the main server followed: [change] applied to what is set now. */
    fun setSatellitePush(change: (Satellite.Push) -> Satellite.Push)

    /** Asks the main server followed for read/write, which sending needs. */
    fun askWrite()

    /** No longer waits for read/write. */
    fun cancelWrite()

    /** Shows the log's lines of [kind] that hold every word of [query]. */
    fun filterLog(kind: LogFilter.Kind, query: String)

    /** Writes a diagnostics bundle and offers it to the share sheet. */
    fun shareDiagnostics()

    /** The webapp [name] in the browser, the server started first when it is stopped. */
    fun openWebapp(name: String)

    /** Asks the home screen to pin a shortcut that opens the webapp [name]. */
    fun pinWebapp(name: String)

    /** Keeps the helm screen's settings and puts them on the screen at once. */
    fun setNight(settings: NightSettings)

    /** The system's page that allows the app to draw over other apps, for the night filter. */
    fun openOverlaySettings()
}
