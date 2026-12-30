package fi.pocketsk.bridge

/**
 * The alarm's notification (docs/PLAN.md §7.1, alarms in): when it is posted again, and whether it
 * has the alarm's sound. Pure, so every rule is unit-tested; [PhoneAlarm] asks Android, posts it
 * and keeps the time.
 *
 * As a rule the app plays the alarm itself, and the notification is silent and posted again
 * whenever it has something else to say. Where Android lets the app play nothing the notification
 * [rings] in its place. Android ends that sound for good, and tells nobody, when the shade is
 * opened, when another app's notification is heard and when this one is quietly updated; any other
 * update starts it over. So one that rings is posted again for another alarm alone, and besides
 * that every [AGAIN_MS], with what the alarms say by then.
 *
 * Nor does Android tell when it lets the app play, with a screen of it open, or mutes what it
 * plays, with that screen gone. So it is asked every [AGAIN_MS] for as long as an alarm rings.
 */
internal class AlarmNotice {
    enum class Step {
        /** It says so already, or will when it rings again. */
        NOTHING,
        POST,

        /** After [SOON_MS]: Android mutes what rings within a second of the last. */
        SOON,
    }

    /** Whether the alarm's sound is the notification's, and not the app's. */
    var rings = false
        private set

    /** Whether the app was let play when it last asked. */
    private var allowed = true

    /** What it says, as far as that decides whether it is posted again; null while none is shown. */
    private var said: List<Any?>? = null

    val isShown: Boolean get() = said != null

    /**
     * Android's answer to the app asking whether it may play, which it [refused] or not. A phone
     * call refuses it as well, and there the app's own sound is heard, unless the notification rang
     * before it. One that may not be shown ([shows]) cannot ring. True when the app's sound has to
     * begin anew: it may play again, and what it played in between was not heard.
     */
    fun answered(refused: Boolean, inCall: Boolean, shows: Boolean): Boolean {
        val anew = !refused && !allowed
        allowed = !refused
        rings = refused && shows && (rings || !inCall)
        return anew
    }

    /** No alarm rings now. */
    fun quiet() {
        rings = false
        allowed = true
    }

    /** What to do with the notification for [view]; [begins] when an alarm has just begun to ring. */
    fun step(view: AlarmBook.View, begins: Boolean): Step {
        val head = view.head ?: return Step.NOTHING
        val says = if (rings) {
            listOf(head.id, head.state, head.action)
        } else {
            listOf(head.id, head.state, head.message, head.action, view.alarms.size, view.ring, head.id in view.quiet)
        }
        if (says == said && !begins) return Step.NOTHING
        val soon = rings && isShown && !begins
        said = says
        return if (soon) Step.SOON else Step.POST
    }

    /** None is shown any more, or the one shown is to be posted anew. */
    fun gone() {
        said = null
    }

    companion object {
        /** How often the app asks whether it may play, and a notification that rings does so anew. */
        const val AGAIN_MS = 30_000L
        const val SOON_MS = 1_500L
    }
}
