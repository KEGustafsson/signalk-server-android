package fi.pocketsk.server

import android.content.Context
import fi.pocketsk.install.InstallJob
import fi.pocketsk.update.AppUpdater

/**
 * One thing at a time touches the server's files: an install's trial run copies `.signalk`, a
 * restore writes it, a backup reads it and a reset empties it, and each would find half of the
 * other's. The app's own update ends the process, and with it whatever of these runs in it.
 */
internal object ServerJobs {
    /** An install, a backup, a restore or a reset runs: the app's update waits for it. */
    val running: Boolean get() = InstallJob.isRunning || BackupJob.isRunning || ResetJob.isRunning

    /** One of them runs, or the app's update does: none of them may start. */
    fun busy(context: Context): Boolean = running || AppUpdater.updating(context)
}
