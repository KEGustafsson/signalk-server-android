package fi.pocketsk.server

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import fi.pocketsk.node.NodeRuntime

/**
 * Brings the server back without anyone opening the app (docs/PLAN.md §6): after a reboot when it
 * is to start with the phone ([ServerPrefs.startsWithPhone]), and after an update of this app when
 * it was running before (an update ends the process, and a boat should not lose its server to one).
 * Both broadcasts are among the few that Android 12 and later still let start a foreground service
 * from the background.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val prefs = ServerPrefs(context)
        val start = when (intent.action) {
            // Two small files are read here, on the main thread, with nothing on the screen to hold up.
            Intent.ACTION_BOOT_COMPLETED -> prefs.startsWithPhone { AdminUser.exists(NodeRuntime(context).configDir) }
            Intent.ACTION_MY_PACKAGE_REPLACED -> prefs.running
            else -> false
        }
        if (!start) return
        try {
            SignalKService.start(context, unasked = intent.action == Intent.ACTION_BOOT_COMPLETED)
        } catch (e: IllegalStateException) {
            // Refused after all (a vendor's own background rules): said in the log, for the screen.
            ServerStatus.log(context).note("could not start after ${intent.action}: $e")
        }
    }
}
