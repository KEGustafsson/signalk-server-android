package fi.pocketsk

import android.app.Application
import fi.pocketsk.net.Failure
import fi.pocketsk.night.NightFilter
import fi.pocketsk.server.ServerState
import fi.pocketsk.server.ServerStatus
import fi.pocketsk.update.AppUpdater
import fi.pocketsk.widget.BoatWidget

/**
 * The process. It keeps the boat widget in step with the server's state for as long as it lives:
 * a server that starts, stops or gives up is shown on the home screen whether or not a screen of
 * the app is open ([BoatWidget]). It holds the helm screen's overlay ([night]) and puts it back
 * when the process starts again, as the owner left it.
 */
class App : Application() {
    /** The state the widget was last drawn for, so a log line, which observers also hear of, costs nothing. */
    private var drawn: ServerState? = null

    /** The night filter, the dimmed screen and the screen kept on: one overlay for the process. */
    internal val night by lazy { NightFilter(this) }

    override fun onCreate() {
        super.onCreate()
        // First: anything below may fail, and its failure is put into words from these.
        Failure.init(resources)
        ServerStatus.observe { state ->
            if (state != drawn) {
                drawn = state
                BoatWidget.render(this)
            }
        }
        night.apply()
        // Before any screen or job: an earlier run's update, still with the installer, would end
        // a backup, restore or reset this run starts.
        AppUpdater.abandonStale(this)
    }
}
