package fi.pocketsk.bridge

import fi.pocketsk.bridge.AlarmNotice.Step
import fi.pocketsk.bridge.BridgeProtocol.Alarm
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AlarmNoticeTest {
    private val book = AlarmBook()
    private val notice = AlarmNotice()
    private val anchor = Alarm("a", "notifications.navigation.anchor", "alarm", "Dragging, 40 m", sound = true, action = Alarm.SILENCE)
    private val further = anchor.copy(message = "Dragging, 45 m")
    private val fire = Alarm("f", "notifications.fire", "emergency", "Fire", sound = true, action = Alarm.ACKNOWLEDGE)

    private fun step(vararg alarms: Alarm, begins: Boolean = false) = notice.step(book.update(alarms.toList()), begins)
    private fun refused(inCall: Boolean = false, shows: Boolean = true) = notice.answered(refused = true, inCall = inCall, shows = shows)

    @Test
    fun aSilentOneIsPostedForWhateverElseItSays() {
        assertEquals(Step.NOTHING, step())
        assertEquals(Step.POST, step(anchor, begins = true))
        assertEquals(Step.NOTHING, step(anchor))
        assertEquals(Step.POST, step(further))
        assertEquals(Step.POST, step(further, anchor.copy(id = "b")))
    }

    @Test
    fun oneThatRingsWaitsWithATextThatChangesAndNotWithAnotherAlarm() {
        refused()
        assertEquals(Step.POST, step(anchor, begins = true))
        // Posted quietly the sound would end, and otherwise start over with every metre.
        assertEquals(Step.NOTHING, step(further))
        assertEquals(Step.SOON, step(further, fire))
        assertEquals(Step.NOTHING, step(further, fire))
        // When it rings anew, and after a swipe.
        notice.gone()
        assertFalse(notice.isShown)
        assertEquals(Step.POST, step(further, fire))
    }

    @Test
    fun aSilencedOneIsPostedAtOnce() {
        refused()
        step(anchor, begins = true)
        book.silence("a", Alarm.SILENCE)
        notice.quiet()
        assertFalse(notice.rings)
        assertEquals(Step.POST, notice.step(book.view(), begins = false))
    }

    @Test
    fun itRingsOnlyWhereTheAppMayNot() {
        notice.answered(refused = false, inCall = false, shows = true)
        assertFalse(notice.rings)
        refused(inCall = true)
        assertFalse("a phone call refuses every app", notice.rings)
        refused()
        assertTrue("and after it only this one", notice.rings)
        refused(inCall = true)
        assertTrue("which rings on through the next", notice.rings)
        notice.answered(refused = false, inCall = false, shows = true)
        assertFalse("the app was opened, and plays its own", notice.rings)
        refused(shows = false)
        assertFalse("one not shown cannot ring", notice.rings)
    }

    @Test
    fun theAppsSoundBeginsAnewOnlyWhenItWasNotHeard() {
        fun allowed() = notice.answered(refused = false, inCall = false, shows = true)
        assertFalse(allowed())
        assertFalse("heard all along", allowed())
        refused()
        assertTrue("its screen was closed and opened again", allowed())
        assertFalse(allowed())
        refused(inCall = true)
        notice.quiet()
        assertFalse("another alarm begins with its own", allowed())
    }
}
