// The one place in the app where a deprecated platform call is allowed, and why: each one below is
// the only form the platform offers on the API levels it is called on, and every caller reaches it
// behind that API check. A deprecated constant with a stable value is not here: it is written out
// by hand beside its caller and pinned by a unit test (WifiLockModes).
@file:Suppress("DEPRECATION")

package fi.pocketsk

import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.Signature
import android.media.AudioAttributes
import android.net.nsd.NsdManager
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.service.quicksettings.TileService
import android.net.nsd.NsdServiceInfo
import android.telephony.CellInfoCdma
import android.telephony.CellInfoGsm
import android.telephony.CellInfoLte
import android.telephony.CellInfoWcdma
import android.telephony.TelephonyManager
import android.view.Window
import android.view.WindowManager
import fi.pocketsk.bridge.Readings
import java.net.InetAddress

/**
 * Deprecated platform calls with no replacement on the levels that use them. Nothing here decides
 * anything: the callers keep their API checks and their policy, this only makes the call.
 */
object LegacyPlatform {

    // ---- mDNS, below API 34 ----------------------------------------------------------------------
    // registerServiceInfoCallback and NsdServiceInfo.hostAddresses replace both from API 34.

    /** One-shot resolve of a discovered service. */
    fun resolveService(manager: NsdManager, info: NsdServiceInfo, listener: NsdManager.ResolveListener) {
        manager.resolveService(info, listener)
    }

    /** The single address a pre-34 resolve reports. */
    fun hostOf(info: NsdServiceInfo): InetAddress? = info.host

    // ---- Quick Settings tile, below API 34 -------------------------------------------------------
    // startActivityAndCollapse(PendingIntent) replaces it from API 34, which refuses the Intent form.

    /** Opens [intent] from the tile and closes the panel. */
    // Lint cannot see the caller's API check from here (ServerTile and NightTile call the
    // PendingIntent form on API 34 and later); below 34 this Intent form is the only one there is.
    @SuppressLint("StartActivityAndCollapseDeprecated")
    fun startActivityAndCollapse(tile: TileService, intent: Intent) {
        tile.startActivityAndCollapse(intent)
    }

    // ---- Vibration, below API 33 -------------------------------------------------------------------
    // vibrate(VibrationEffect, VibrationAttributes) replaces it from API 33; below that this is the
    // only form that carries a usage, which battery saver lets through for an alarm.

    /** [effect] on [vibrator], with [attributes]' usage (an alarm's). */
    fun vibrate(vibrator: Vibrator, effect: VibrationEffect, attributes: AudioAttributes) {
        vibrator.vibrate(effect, attributes)
    }

    // ---- The app's own update ------------------------------------------------------------------

    /** Who installed [packageName], below API 30; getInstallSourceInfo replaces it from 30. */
    fun installerPackageName(pm: PackageManager, packageName: String): String? = pm.getInstallerPackageName(packageName)

    /** What Android reads of the APK at [path], below API 33; the PackageInfoFlags form replaces it from 33. */
    fun packageArchiveInfo(pm: PackageManager, path: String, flags: Int): PackageInfo? = pm.getPackageArchiveInfo(path, flags)

    /** The version code of [info], below API 28; longVersionCode replaces versionCode from 28. */
    fun packageVersionCode(info: PackageInfo): Long =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) info.longVersionCode else info.versionCode.toLong()

    /** An archive's signers, below API 28; SigningInfo replaces signatures from 28. */
    fun archiveSignatures(info: PackageInfo): Array<Signature>? = info.signatures

    /** The installed app's signers, below API 28; SigningInfo replaces signatures from 28. */
    fun installedSignatures(pm: PackageManager, packageName: String): Array<Signature>? =
        pm.getPackageInfo(packageName, PackageManager.GET_SIGNATURES)?.signatures

    // ---- The cellular reading, below API 29 -----------------------------------------------------
    // SignalStrength.getCellSignalStrengths replaces the per-radio CellInfo subclasses from 29;
    // before that getAllCellInfo and the subclasses' strengths are the only form there is.

    /**
     * The cells serving the phone, below API 29, as [Readings.Cell]s; empty when it reports none.
     * getAllCellInfo lists the neighbours too, so only the registered ones are kept: the reading
     * is the serving cell's power, beside the operator and roaming of the phone's own network.
     * It needs a location permission on these releases, which the bridge does not ask for its
     * cellular reading: without it the platform refuses, and the reading keeps those two alone.
     */
    internal fun cellularCells(tm: TelephonyManager): List<Readings.Cell> =
        try {
            tm.allCellInfo.orEmpty().mapNotNull { info ->
                if (!info.isRegistered) return@mapNotNull null
                val s = when (info) {
                    is CellInfoGsm -> info.cellSignalStrength
                    is CellInfoCdma -> info.cellSignalStrength
                    is CellInfoLte -> info.cellSignalStrength
                    is CellInfoWcdma -> info.cellSignalStrength
                    else -> null
                } ?: return@mapNotNull null
                Readings.Cell(s.level, s.dbm)
            }
        } catch (_: SecurityException) {
            emptyList()
        }

    // ---- The alarm screen, below API 27 ---------------------------------------------------------
    // showWhenLocked and turnScreenOn replace these window flags from API 27; on API 26 they are
    // the only way the alarm screen comes up over the lock screen with the screen turned on.

    /** Shows [window] over the lock screen and turns the screen on, below API 27. */
    fun wakeOverLockScreen(window: Window) {
        window.addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON)
    }
}
