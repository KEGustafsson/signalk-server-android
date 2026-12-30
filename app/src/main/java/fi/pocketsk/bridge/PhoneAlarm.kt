package fi.pocketsk.bridge

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import fi.pocketsk.AlarmActivity
import fi.pocketsk.LegacyPlatform
import fi.pocketsk.R
import fi.pocketsk.bridge.BridgeProtocol.Alarm
import fi.pocketsk.net.reporting
import fi.pocketsk.server.ServerStatus
import fi.pocketsk.server.SignalKService

/**
 * The boat's alarms on the phone (docs/PLAN.md §7.1, alarms in): an anchor alarm that wakes a
 * phone asleep in a pocket, which no webapp can do. The plugin sends the alarms ([update]),
 * [AlarmBook] says what to show and whether to ring, and this does it: a notification on a
 * channel of its own with a full-screen intent ([AlarmActivity], over the lock screen, the screen
 * turned on), the phone's alarm sound looped on the alarm stream, and vibration, until the alarm
 * is silenced, on the phone ([silence], which the plugin is told of) or anywhere else on the boat
 * (the server's next list has it without sound).
 *
 * The sound is played here rather than as the channel's: a notification's sound plays once, or
 * until the shade is pulled down when insistent, while an alarm must go on until someone silences
 * it; and on the alarm stream it is heard with the phone on silent and through Do Not Disturb's
 * default, which lets alarms through. The channel is silent for that reason. Without the
 * notification permission the phone still rings and vibrates; without the full-screen permission
 * (Android 14 and later, the Dock asks for it) the alarm is a heads-up notification and the screen
 * stays dark, but rings all the same.
 *
 * Android 17 lets an app whose service was started with no screen of it open, as at boot and after
 * an update, play nothing from the background, and says so only by refusing the audio focus. The
 * alarm is then a notification on a second channel, which has the alarm sound itself: that one is
 * Android's own to play ([AlarmNotice]).
 *
 * When the plugin goes (the server restarting), the alarms stand for [LOST_MS], so a restart
 * neither silences an anchor alarm nor rings it twice; then they are cleared, since nothing would
 * tell the phone they ended. Everything runs on "bridge-alarm".
 */
internal class PhoneAlarm(
    context: Context,
    private val send: (String) -> Unit,
    private val note: (String) -> Unit,
) {
    private val app = context.applicationContext
    private val thread = HandlerThread("bridge-alarm").apply { start() }
    private val handler = Handler(thread.looper)
    private val book = AlarmBook()
    private val attributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_ALARM)
        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
        .build()

    // All below on [thread] only.
    private var shown = AlarmBook.View.NONE
    private val notice = AlarmNotice()
    private var ringing = false
    /** Since when the alarm shown first has stood in the place of another one (monotonic); null when it did not. */
    private var movedUp: Long? = null
    private var player: MediaPlayer? = null
    private var focus: AudioFocusRequest? = null
    private var vibrator: Vibrator? = null

    private val forget = Runnable {
        note("alarm: no word of the alarms from the server's plugin since it went; the phone's are cleared")
        show(book.clear())
    }

    /** Asks Android again whether the app may play, and has a notification that rings do so anew ([AlarmNotice]). */
    private val again = Runnable {
        val rang = notice.rings
        sound()
        if (rang || notice.rings) {
            notice.gone()
            notify(shown, alert = false)
        }
    }

    init {
        handler.post {
            reporting({ note("alarm: cannot make the alarm channel: $it") }) { createChannel() }
            // An ongoing alarm notification outlives a process that died while it stood, and the
            // plugin that comes back with the server tells the phone of alarms only once there
            // are some: without this, a stale alarm would stay in the shade for the whole run. An
            // alarm that still stands is sent again by the server and posted afresh.
            reporting({}) { app.getSystemService(NotificationManager::class.java)?.cancel(ID) }
        }
    }

    /** The plugin's list of the boat's alarms. */
    fun update(list: List<Alarm>) = handler.post {
        handler.removeCallbacks(forget)
        show(book.update(list))
    }

    /** The owner's Silence for the alarm [id], shown offering [action]: quiet on the phone now, and on the server as it allows. */
    fun silence(id: String, action: String?) = handler.post {
        // The next alarm that rings takes a silenced one's place, its button under the same thumb: a
        // second tap, meant for the first, must not silence one nobody has read.
        if (id == shown.head?.id && movedUp?.let { SystemClock.elapsedRealtime() - it < READ_MS } == true) return@post
        val alarm = book.silence(id, action) ?: return@post
        note("alarm: ${alarm.path} silenced on the phone")
        alarm.action?.let { send(BridgeProtocol.silence(id, it)) }
        show(book.view())
    }

    /**
     * The alarm was swiped from the shade, as Android 14 and later allow: while it rings it is shown
     * again, with its Silence. A quiet one stays away until it has something else to say.
     */
    fun swiped() = handler.post {
        if (!shown.ring) return@post
        notice.gone()
        notify(shown, alert = false)
    }

    /**
     * A screen of the app is in front, and a permission may have been granted (notifications,
     * full-screen alarms): the app may play an alarm it could not play before, and one that could not
     * be shown is posted, as if it had just begun.
     */
    fun refresh() = handler.post {
        if (handler.hasCallbacks(again)) again.run()
        if (!notice.isPosted) notify(shown, alert = shown.ring)
    }

    /** The boat's main server at [url] is followed, or none ([AlarmBook.follow]). */
    fun follow(url: String?) = handler.post { show(book.follow(url)) }

    /**
     * The plugin went, or connected anew: the alarms stand a while for it to tell of them. One that
     * has just started says nothing while it knows of no alarm.
     */
    fun lost() = handler.post {
        handler.removeCallbacks(forget)
        show(book.lost())
        if (shown.alarms.isNotEmpty()) handler.postDelayed(forget, LOST_MS)
    }

    /** The server stopped: no alarms. */
    fun stop() = handler.post {
        handler.removeCallbacks(forget)
        show(book.clear())
    }

    /** For good, when the service goes. */
    fun close() = handler.post {
        handler.removeCallbacks(forget)
        show(book.clear())
        thread.quitSafely()
    }

    private fun show(view: AlarmBook.View) {
        val before = shown.alarms.associate { it.id to it.state }
        for (a in view.alarms) if (before[a.id] != a.state) note("alarm: ${a.state} ${a.path}: ${a.message}")
        val rang = shown.ring
        val was = shown.head?.path
        if (view.head?.path != was) movedUp = if (was == null) null else SystemClock.elapsedRealtime()
        shown = view
        ServerStatus.publishAlarms(view)
        ring(view.ring)
        notify(view, alert = view.ring && !rang)
    }

    // ---- notification --------------------------------------------------------------------------

    /**
     * The most urgent alarm, with Silence (or Acknowledge, for an emergency, which Signal K does not
     * let be silenced) while there is something to do about it, and the full-screen intent while
     * it rings. [alert] when an alarm has just begun to ring, which is when the full-screen screen
     * opens: Android opens it for a new notification alone, so one that still stands for a silenced
     * alarm goes first.
     */
    private fun notify(view: AlarmBook.View, alert: Boolean) {
        val nm = app.getSystemService(NotificationManager::class.java) ?: return
        val head = view.head
        if (head == null) {
            notice.gone()
            nm.cancel(ID)
            return
        }
        // Not taken as shown then, so a permission granted while the alarm stands posts it ([refresh]).
        if (!mayNotify()) return
        when (notice.step(view, alert)) {
            AlarmNotice.Step.NOTHING -> Unit
            AlarmNotice.Step.SOON -> handler.postDelayed(again, AlarmNotice.SOON_MS)
            AlarmNotice.Step.POST -> reporting({ note("alarm: cannot show the alarm: $it") }) {
                if (alert) nm.cancel(ID)
                nm.notify(ID, build(view, head, alert))
            }
        }
    }

    private fun build(view: AlarmBook.View, head: Alarm, alert: Boolean): Notification {
        val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val open = PendingIntent.getActivity(
            app,
            0,
            Intent(app, AlarmActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_USER_ACTION),
            flags,
        )
        val text = AlarmBook.text(head)
        val subject = AlarmBook.subject(head.path)
        val more = view.alarms.size - 1
        val b = NotificationCompat.Builder(app, if (notice.rings) CHANNEL_LOUD else CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(app.getString(R.string.alarm_title, stateLabel(app, head.state)))
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(if (text == subject) text else "$text\n$subject"))
            .setContentIntent(open)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setOngoing(true)
            .setDeleteIntent(PendingIntent.getService(app, SWIPED_CODE, SignalKService.alarmSwipedIntent(app), flags))
            .setOnlyAlertOnce(!alert && !notice.rings)
        if (more > 0) b.setSubText(app.resources.getQuantityString(R.plurals.alarm_more, more, more))
        if (view.ring) b.setFullScreenIntent(open, true)
        if (head.action != null || head.id !in view.quiet) {
            val silence = PendingIntent.getService(app, SILENCE_CODE, SignalKService.silenceIntent(app, head), flags)
            b.addAction(0, app.getString(actionLabel(head)), silence)
        }
        val n = b.build()
        // Android repeats the channel's sound, as [play] does.
        if (notice.rings) n.flags = n.flags or Notification.FLAG_INSISTENT
        return n
    }

    /** Without the permission the alarm is not shown, but it still rings. */
    private fun mayNotify(): Boolean = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
        ContextCompat.checkSelfPermission(app, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    /**
     * Silent and vibration-free: the sound and the vibration are this class's own (see above). From
     * Android 17 also the channel that has the sound, for a run that may play none ([AlarmNotice]).
     */
    private fun createChannel() {
        val nm = app.getSystemService(NotificationManager::class.java) ?: return
        fun channel(id: String, name: Int, says: Int, sound: Uri?) = nm.createNotificationChannel(
            NotificationChannel(id, app.getString(name), NotificationManager.IMPORTANCE_HIGH).apply {
                description = app.getString(says)
                setSound(sound, if (sound == null) null else attributes)
                enableVibration(false)
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            },
        )
        channel(CHANNEL, R.string.alarm_channel, R.string.alarm_channel_description, null)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.CINNAMON_BUN) {
            channel(CHANNEL_LOUD, R.string.alarm_channel_loud, R.string.alarm_channel_loud_description, sounds().firstOrNull())
        }
    }

    // ---- sound and vibration -------------------------------------------------------------------

    private fun ring(on: Boolean) {
        if (on == ringing) return
        ringing = on
        if (on) startRinging() else stopRinging()
    }

    private fun startRinging() {
        if (app.getSystemService(AudioManager::class.java)?.getStreamVolume(AudioManager.STREAM_ALARM) == 0) {
            note("alarm: the phone's alarm volume is at 0: the alarm vibrates but is not heard")
        }
        sound()
        if (notice.rings) {
            note("alarm: Android gives the app no sound until it is opened, so the notification rings in its place")
        } else if (player == null) {
            note("alarm: no alarm sound could be played; the phone vibrates only")
        }
        vibrator = app.getSystemService(Vibrator::class.java)?.takeIf { it.hasVibrator() }?.also { v ->
            val effect = VibrationEffect.createWaveform(VIBRATION, 0)
            reporting({ note("alarm: cannot vibrate: $it") }) {
                // With the alarm usage on every level: a vibration without it (the bare form below
                // Android 13) is one battery saver may drop, and an anchor alarm in a pocket is
                // then neither heard nor felt.
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    v.vibrate(effect, VibrationAttributes.createForUsage(VibrationAttributes.USAGE_ALARM))
                } else {
                    LegacyPlatform.vibrate(v, effect, attributes)
                }
            }
        }
    }

    /**
     * The app's own sound, or the notification's where Android 17 says, by refusing the focus, that
     * the app may play nothing now. That can change either way, so it is asked again later. A focus
     * that may come later is good enough: a phone call puts it off then, and does not refuse it.
     */
    private fun sound() {
        handler.removeCallbacks(again)
        val mayRefuse = Build.VERSION.SDK_INT >= Build.VERSION_CODES.CINNAMON_BUN
        val audio = app.getSystemService(AudioManager::class.java)
        if (audio != null) {
            val ask = focus ?: AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                .setAudioAttributes(attributes)
                .setAcceptsDelayedFocusGain(true)
                .setOnAudioFocusChangeListener({}, handler)
                .build()
            focus = ask
            reporting({}) {
                val refused = audio.requestAudioFocus(ask) == AudioManager.AUDIOFOCUS_REQUEST_FAILED && mayRefuse
                if (notice.answered(refused, shows = mayNotify())) hush()
            }
        }
        if (notice.rings) hush() else if (player == null) player = sounds().firstNotNullOfOrNull(::play)
        if (mayRefuse) handler.postDelayed(again, AlarmNotice.AGAIN_MS)
    }

    /** Ends the app's own sound. */
    private fun hush() {
        player?.let { p -> reporting({}) { p.stop() }; p.release() }
        player = null
    }

    private fun stopRinging() {
        handler.removeCallbacks(again)
        hush()
        notice.quiet()
        vibrator?.let { v -> reporting({}) { v.cancel() } }
        vibrator = null
        focus?.let { f -> reporting({}) { app.getSystemService(AudioManager::class.java)?.abandonAudioFocusRequest(f) } }
        focus = null
    }

    /** The phone's alarm sound, else its ringtone, else its notification sound: whichever plays. */
    private fun sounds(): List<Uri> = listOf(RingtoneManager.TYPE_ALARM, RingtoneManager.TYPE_RINGTONE, RingtoneManager.TYPE_NOTIFICATION)
        .mapNotNull { RingtoneManager.getDefaultUri(it) }

    /** [uri] looped on the alarm stream, or null when it cannot be played (no such sound set). */
    private fun play(uri: Uri): MediaPlayer? {
        val p = MediaPlayer()
        return try {
            p.setAudioAttributes(attributes)
            p.setDataSource(app, uri)
            p.isLooping = true
            p.prepare()
            p.start()
            p
        } catch (e: Exception) {
            // Broadly: a missing sound, a provider that refuses it, a codec; the next is tried.
            p.release()
            null
        }
    }

    companion object {
        private const val CHANNEL = "alarms"
        private const val CHANNEL_LOUD = "alarms-loud"

        /** The service's own notifications are 1 and 2. */
        private const val ID = 3
        private const val SILENCE_CODE = 20
        private const val SWIPED_CODE = 21

        /** How long an alarm has stood in a silenced one's place before a Silence for it is taken. */
        private const val READ_MS = 1_000L

        /** How long the alarms stand without the plugin, for a server restart to bring it back. */
        private const val LOST_MS = 2 * 60_000L

        /** Off, on, off, on, a pause: repeated from the start. */
        private val VIBRATION = longArrayOf(0, 800, 400, 800, 1200)

        /** The state as the alarm's title says it. */
        fun stateLabel(context: Context, state: String): String = context.getString(
            when (state) {
                "emergency" -> R.string.alarm_state_emergency
                "alarm" -> R.string.alarm_state_alarm
                "warn" -> R.string.alarm_state_warn
                else -> R.string.alarm_state_alert
            },
        )

        /** Acknowledge where the server allows only that (an emergency), else Silence. */
        fun actionLabel(alarm: Alarm): Int = if (alarm.action == Alarm.ACKNOWLEDGE) R.string.alarm_acknowledge else R.string.alarm_silence
    }
}
