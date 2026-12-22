package fi.pocketsk.server

import android.content.Context
import android.os.Handler
import android.os.Looper
import fi.pocketsk.bridge.AlarmBook
import fi.pocketsk.bridge.BridgeProtocol
import java.io.File
import java.util.concurrent.CopyOnWriteArraySet

/**
 * The server's state and log as the screens see them, held for the process rather than by the
 * service: a screen opened after the server gave up (no service any more) still shows why, and
 * one rotation hands the same state to the next screen, the way [fi.pocketsk.install.InstallJob]
 * does for an install. Every screen alive observes (the Dock under the runtime checks too).
 */
internal object ServerStatus {

    /** A screen's view of the server. Called on the main thread. */
    fun interface Observer {
        /** [state] changed, or the log grew, or [devices] or [alarms] did; read [ServerLog.tail] for the log. */
        fun onChange(state: ServerState)
    }

    @Volatile var state: ServerState = ServerState.Stopped
        private set

    /** The serial devices the bridge sees, with their byte counts; empty while no server runs. */
    @Volatile var devices: List<BridgeProtocol.Device> = emptyList()
        private set

    /** The boat's alarms as the phone shows them; none while no server runs. */
    @Volatile var alarms: AlarmBook.View = AlarmBook.View.NONE
        private set

    /**
     * Whether the running server's foreground service holds the location type, which is what lets
     * the phone's GNSS reach it with no screen of the app in front: false when location is allowed
     * but Android refused the type (a start at boot or from the tile), null when no server runs.
     */
    @Volatile var locationHeld: Boolean? = null
        private set

    /**
     * The deltas a second the running server takes in, as its own statistics count them every
     * 5 s and the bridge's plugin passes them on; null while no plugin is connected.
     */
    @Volatile var deltaRate: Double? = null
        private set

    /**
     * The boat's readings for the home-screen widget, as the bridge's plugin last sent them; null
     * while no plugin is connected. Not told to observers: it comes every 2 s and only the widget,
     * which the bridge draws itself, shows it.
     */
    @Volatile var glance: BridgeProtocol.Glance? = null
        private set

    private val observers = CopyOnWriteArraySet<Observer>()
    private var log: ServerLog? = null
    private val main = Handler(Looper.getMainLooper())
    private var logPending = false

    /** The process's [ServerLog], made on first use. */
    @Synchronized
    fun log(context: Context): ServerLog = log ?: ServerLog(File(context.applicationContext.filesDir, "logs")).also {
        it.listener = ::logged
        log = it
    }

    /** Adds [observer] to those told, and tells it the state at once. Main thread. */
    fun observe(observer: Observer) {
        observers += observer
        observer.onChange(state)
    }

    /** Stops telling [observer]. Main thread. */
    fun detach(observer: Observer) {
        observers -= observer
    }

    private fun tell() {
        for (o in observers) o.onChange(state)
    }

    /**
     * How many times the server has come to rest, stopped or given up, in this process: a screen
     * that did not follow for a while learns from it that one was missed.
     */
    @Volatile var stops = 0
        private set

    /** From the supervisor, on its threads. */
    @Synchronized
    fun publish(state: ServerState) {
        // A start that failed before it began goes from one rest to another: it counts too.
        val failed = state is ServerState.Failed && this.state !is ServerState.Failed
        if (failed || (!state.isActive && this.state.isActive)) stops++
        this.state = state
        main.post(::tell)
    }

    /** From the bridge's USB thread: the devices plugged in, or their byte counts, changed. */
    fun publishDevices(list: List<BridgeProtocol.Device>) {
        devices = list
        main.post(::tell)
    }

    /** From the service, on the main thread: the foreground service took the location type, or could not. */
    fun publishLocation(held: Boolean?) {
        if (locationHeld == held) return
        locationHeld = held
        main.post(::tell)
    }

    /**
     * From the bridge's reader: the server's delta rate, or null when the plugin has gone. Told
     * every time, unlike the others: it comes once in 5 s and is hardly ever the same twice.
     */
    fun publishDeltaRate(rate: Double?) {
        deltaRate = rate
        main.post(::tell)
    }

    /** From the bridge's reader: the widget's readings, or null when the plugin has gone. */
    fun publishGlance(g: BridgeProtocol.Glance?) {
        glance = g
    }

    /** From the bridge's alarm thread: the boat's alarms, or how the phone rings for them, changed. */
    fun publishAlarms(view: AlarmBook.View) {
        alarms = view
        main.post(::tell)
    }

    /**
     * The log grew: the screen hears of it at most every [LOG_GAP_MS], so a chatty plugin does
     * not re-render a 300-line view for every line, and the last line of a burst is never left
     * unshown, since the post that comes due reads the log as it is then.
     */
    private fun logged() {
        synchronized(this) {
            if (logPending) return
            logPending = true
        }
        main.postDelayed({
            synchronized(this) { logPending = false }
            tell()
        }, LOG_GAP_MS)
    }

    private const val LOG_GAP_MS = 500L
}
