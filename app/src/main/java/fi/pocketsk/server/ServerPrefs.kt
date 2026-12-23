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
     * for the phone, whose shared storage holds them then ([DataVolumes.phone]). [dataVolumeName]
     * is its name as the Dock last showed it, for the messages about a card that is not there.
     */
    val dataVolume: String? get() = prefs.getString(DATA_VOLUME, null)
    val dataVolumeName: String? get() = prefs.getString(DATA_VOLUME_NAME, null)

    /**
     * The card the data was on, and in the phone, when another place was chosen for it; null once
     * it has been moved. After a flat battery it may be up later than the phone, and is waited for
     * a while then, since what is still on it would start again empty.
     */
    val dataVolumeBefore: String? get() = prefs.getString(DATA_VOLUME_BEFORE, null)
    val dataVolumeBeforeName: String? get() = prefs.getString(DATA_VOLUME_BEFORE_NAME, null)

    /**
     * The data goes to the card [uuid], called [name] (null: to the phone). [cards] are those in
     * the phone now: one that is out as another place is chosen is not waited for.
     */
    fun chooseDataVolume(uuid: String?, name: String?, cards: Collection<String>) {
        val before = dataVolume
        prefs.edit {
            // The first place left stays the one before while nothing has been moved from it yet.
            if (dataVolumeBefore == null && before in cards) {
                putString(DATA_VOLUME_BEFORE, before)
                putString(DATA_VOLUME_BEFORE_NAME, dataVolumeName)
            }
            putString(DATA_VOLUME, uuid)
            putString(DATA_VOLUME_NAME, name)
        }
    }

    /** How many times the server's data has been put in place for a start of it ([DataStore]). */
    val dataPlaced: Int get() = prefs.getInt(DATA_PLACED, 0)

    /** The data is in place, all of it that is in the phone, and the server about to start. */
    fun dataIsPlaced() = prefs.edit {
        putInt(DATA_PLACED, dataPlaced + 1)
        remove(DATA_VOLUME_BEFORE)
        remove(DATA_VOLUME_BEFORE_NAME)
    }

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

    /**
     * The setup wizard has been opened on a phone set up from new: with a server installed too, it
     * goes on until it is finished ([setupDone]).
     */
    var settingUp by flag(SETTING_UP)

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
        const val LOCATION_ASKED = "location_asked"
        const val BLUETOOTH_ASKED = "bluetooth_asked"
        const val BLUETOOTH_SCAN_ASKED = "bluetooth_scan_asked"
        const val PERMISSIONS_ASKED = "permissions_asked"
        const val GATE_VERSION = "gate_version"
        const val DATA_VOLUME = "data_volume"
        const val DATA_VOLUME_BEFORE = "data_volume_before"
        const val DATA_VOLUME_BEFORE_NAME = "data_volume_before_name"
        const val DATA_PLACED = "data_placed"
        const val DATA_VOLUME_NAME = "data_volume_name"
    }
}
