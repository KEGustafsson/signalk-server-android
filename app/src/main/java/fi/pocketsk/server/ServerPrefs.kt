package fi.pocketsk.server

import android.content.Context
import androidx.core.content.edit
import kotlin.properties.ReadWriteProperty
import kotlin.reflect.KProperty

/**
 * The supervisor's few settings and its memory across processes, in their own preferences file
 * (excluded from backups with every other one, data_extraction_rules.xml): whether the server
 * should be running, so a restart by the system ([android.app.Service.START_STICKY]) or after an
 * app update brings it back; whether it starts with the phone; and which promoted version still
 * owes its health gate, so a gate interrupted by the process dying is run on the next start.
 */
internal class ServerPrefs(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    /** Started by someone and not stopped since. */
    var running by flag(RUNNING)

    /** The setup wizard has been finished once; the Dock comes first from then on. */
    var setupDone by flag(SETUP_DONE)

    /**
     * Precise location has been asked for once. Android shows no rationale both before the first
     * request and after a refusal it will not ask again, so only this tells the two apart.
     */
    var locationAsked by flag(LOCATION_ASKED)

    /** Bluetooth (Nearby devices) has been asked for once, for the same reason as [locationAsked]. */
    var bluetoothAsked by flag(BLUETOOTH_ASKED)

    /**
     * Bluetooth LE scanning (BLUETOOTH_SCAN) has been asked for once, apart from [bluetoothAsked]:
     * a phone set up before the app scanned has asked for BLUETOOTH_CONNECT alone, and must get
     * the dialog for this one rather than the settings page.
     */
    var bluetoothScanAsked by flag(BLUETOOTH_SCAN_ASKED)

    /**
     * The permissions the server needs (notifications, local network) that have been asked for,
     * for the same reason as [locationAsked]: one asked before and showing no rationale is one
     * Android will not ask again, and its settings page is opened instead.
     */
    var permissionsAsked: Set<String>
        get() = prefs.getStringSet(PERMISSIONS_ASKED, null).orEmpty().toSet()
        set(value) = prefs.edit { putStringSet(PERMISSIONS_ASKED, value) }

    /**
     * The card the server's data folders live on ([DataStore], [DataVolumes]), by its UUID; null
     * for the phone, whose shared storage holds them then ([DataVolumes.phone]). [dataVolumeName] is its name as the Dock last showed it, for the messages
     * about a card that is not there.
     */
    var dataVolume: String?
        get() = prefs.getString(DATA_VOLUME, null)
        set(value) = prefs.edit { if (value == null) remove(DATA_VOLUME) else putString(DATA_VOLUME, value) }

    var dataVolumeName: String?
        get() = prefs.getString(DATA_VOLUME_NAME, null)
        set(value) = prefs.edit { if (value == null) remove(DATA_VOLUME_NAME) else putString(DATA_VOLUME_NAME, value) }

    /** The Dock looks for a newer build of the app once a day ([fi.pocketsk.update.AppUpdater]). */
    var appUpdateChecks by flag(APP_UPDATE_CHECKS, default = true)

    /**
     * Other devices on the boat's network reach the server (docs/PLAN.md §11): on by default, a
     * server is a hub. Off, every node the supervisor starts listens on 127.0.0.1 alone
     * ([fi.pocketsk.node.NodeRuntime.LOOPBACK_ENV]), from the next start.
     */
    var lanAccess by flag(LAN_ACCESS, default = true)

    /** Start the server when the phone has booted. */
    var autostart by flag(AUTOSTART)

    /** The setup wizard has been opened: with a server installed too, it goes on until it is finished ([setupDone]). */
    val settingUp by flag(SETTING_UP)

    /**
     * A phone being set up from new: [autostart] is on unless its owner has said otherwise, since
     * a boat's server is expected back after a flat battery, and the wizard shows the switch. A
     * phone set up before this keeps what it has.
     */
    fun newPhone() {
        prefs.edit {
            putBoolean(SETTING_UP, true)
            if (!prefs.contains(AUTOSTART)) putBoolean(AUTOSTART, true)
        }
    }

    /**
     * The server was last started, or restarted, by its owner with the setup finished, and not from
     * the Quick Settings tile during it. Kept, since Android and the app start it again by
     * themselves ([SignalKService.resume]), which makes it neither more nor less the owner's.
     */
    var ownStart by flag(OWN_START)

    /** The server has answered a start of the owner's own ([ownStart]). */
    var served by flag(SERVED)

    /**
     * Whether the phone's start starts the server too: as the owner set it ([autostart]), but on a
     * phone set up from new ([settingUp]) only once the setup is finished and the server has
     * answered a start of the owner's own since ([served]). Home then opens its admin UI, where
     * they make its admin user; until it is made, anyone on the boat's network could make it.
     */
    val startsWithPhone: Boolean get() = autostart && (!settingUp || (setupDone && served))

    /** The version promoted last whose health gate (docs/PLAN.md §5.2 step 6) has not closed yet. */
    val gateVersion: String?
        get() = prefs.getString(GATE_VERSION, null)

    /**
     * [version] owes its health gate: the installer, just before it makes [version] live. Under
     * the same lock as [settle], so the two never interleave.
     */
    fun owe(version: String) = synchronized(GATE_LOCK) {
        prefs.edit { putString(GATE_VERSION, version) }
    }

    /**
     * [version]'s gate has closed (passed, failed or rolled back): forgets it, but only while it
     * is still the one owed. A newer version's gate recorded meanwhile is the newer version's to
     * close, and a check and a clear made apart would wipe it between them.
     */
    fun settle(version: String) = synchronized(GATE_LOCK) {
        if (prefs.getString(GATE_VERSION, null) == version) prefs.edit { remove(GATE_VERSION) }
    }

    /** A setting that is on or off, kept under [key]. */
    private fun flag(key: String, default: Boolean = false) = object : ReadWriteProperty<ServerPrefs, Boolean> {
        override fun getValue(thisRef: ServerPrefs, property: KProperty<*>): Boolean = prefs.getBoolean(key, default)
        override fun setValue(thisRef: ServerPrefs, property: KProperty<*>, value: Boolean) = prefs.edit { putBoolean(key, value) }
    }

    private companion object {
        /** Process-wide: the installer's thread and the supervisor's each hold their own ServerPrefs. */
        val GATE_LOCK = Any()

        const val FILE = "server"
        const val RUNNING = "running"
        const val AUTOSTART = "autostart"
        const val LAN_ACCESS = "lan_access"
        const val APP_UPDATE_CHECKS = "app_update_checks"
        const val SETUP_DONE = "setup_done"
        const val SETTING_UP = "setting_up"
        const val OWN_START = "own_start"
        const val SERVED = "served"
        const val LOCATION_ASKED = "location_asked"
        const val BLUETOOTH_ASKED = "bluetooth_asked"
        const val BLUETOOTH_SCAN_ASKED = "bluetooth_scan_asked"
        const val PERMISSIONS_ASKED = "permissions_asked"
        const val GATE_VERSION = "gate_version"
        const val DATA_VOLUME = "data_volume"
        const val DATA_VOLUME_NAME = "data_volume_name"
    }
}
