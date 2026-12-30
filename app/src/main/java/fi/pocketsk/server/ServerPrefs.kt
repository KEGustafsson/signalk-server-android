package fi.pocketsk.server

import android.content.Context
import android.provider.Settings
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

    /**
     * Started by someone and not stopped since, in this run of the phone ([runs]): a server that did
     * not come back when the phone restarted, autostart being off, is not running any more, and an
     * update of the app weeks later must not start it, on whatever network the phone is then.
     */
    var running: Boolean
        get() = runs(prefs.getBoolean(RUNNING, false), if (prefs.contains(RAN_IN_BOOT)) prefs.getInt(RAN_IN_BOOT, 0) else null, boot)
        set(value) = prefs.edit {
            putBoolean(RUNNING, value)
            putInt(RAN_IN_BOOT, boot)
        }

    /** How many times the phone has started: this tells one run of it from the next. */
    private val boot by lazy { Settings.Global.getInt(context.applicationContext.contentResolver, Settings.Global.BOOT_COUNT, 0) }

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

    companion object {
        /**
         * Whether a server that was [started] in the phone's run [inBoot] is running in its run [boot].
         * One started by an earlier version of the app did not say in which: it counts as running.
         */
        fun runs(started: Boolean, inBoot: Int?, boot: Int): Boolean = started && (inBoot == null || inBoot == boot)

        /** Process-wide: the installer's thread and the supervisor's each hold their own ServerPrefs. */
        private val GATE_LOCK = Any()

        private const val FILE = "server"
        private const val RUNNING = "running"
        private const val RAN_IN_BOOT = "ran_in_boot"
        private const val AUTOSTART = "autostart"
        private const val LAN_ACCESS = "lan_access"
        private const val APP_UPDATE_CHECKS = "app_update_checks"
        private const val SETUP_DONE = "setup_done"
        private const val SETTING_UP = "setting_up"
        private const val LOCATION_ASKED = "location_asked"
        private const val BLUETOOTH_ASKED = "bluetooth_asked"
        private const val BLUETOOTH_SCAN_ASKED = "bluetooth_scan_asked"
        private const val PERMISSIONS_ASKED = "permissions_asked"
        private const val GATE_VERSION = "gate_version"
        private const val DATA_VOLUME = "data_volume"
        private const val DATA_VOLUME_NAME = "data_volume_name"
    }
}
