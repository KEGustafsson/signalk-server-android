package fi.pocketsk.bridge

import fi.pocketsk.bridge.BridgeProtocol.Alarm
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AlarmPlacesTest {
    private val book = AlarmBook()
    private val places = AlarmPlaces()
    private fun alarm(name: String, id: String = name) = Alarm(id, "notifications.$name", "alarm", name, sound = true, action = Alarm.SILENCE)
    private fun read(name: String, now: Long) = places.isRead("notifications.$name", now)

    @Test
    fun oneThatMovesUpUnderTheThumbIsNotReadAtOnce() {
        places.shown(book.update(listOf(alarm("a"), alarm("b"), alarm("c"))), 0)
        assertTrue("they came together, each to a place of its own", read("a", 0) && read("b", 0) && read("c", 0))
        // The second row is silenced, and the third takes its place.
        book.silence("b", Alarm.SILENCE)
        places.shown(book.view(), 5_000)
        assertFalse(read("c", 5_150))
        assertTrue("the first has not moved", read("a", 5_150))
        assertTrue(read("c", 6_000))
    }

    @Test
    fun aNewOneInTheFirstPlaceIsNotReadAtOnce() {
        places.shown(book.update(listOf(alarm("a"))), 0)
        places.shown(book.update(listOf(alarm("b").copy(state = "emergency"), alarm("a"))), 5_000)
        assertFalse(read("b", 5_150))
        assertTrue("which had no button there before", read("a", 5_150))
    }

    @Test
    fun onesThatComeAndGoCanStillBeSilenced() {
        // A depth at its limit, twice a second, above an anchor alarm that stays.
        val depth = alarm("depth").copy(state = "emergency")
        places.shown(book.update(listOf(alarm("anchor"))), 0)
        for (t in 5_000L..9_000L step 500) {
            places.shown(book.update(listOf(depth, alarm("anchor"))), t)
            assertTrue("$t", read("anchor", t))
            assertTrue("$t", read("depth", t + 200) == t > 5_000)
            places.shown(book.update(listOf(alarm("anchor"))), t + 250)
            assertTrue("$t", read("anchor", t + 250))
        }
        // Long after, it is new again.
        places.shown(book.update(listOf(depth, alarm("anchor"))), 60_000)
        assertFalse(read("depth", 60_200))
    }

    @Test
    fun aSecondTapDoesNotReachOneThatStoodThereAMomentAgo() {
        places.shown(book.update(listOf(alarm("anchor"))), 0)
        places.shown(book.update(listOf(alarm("depth").copy(state = "emergency"), alarm("anchor"))), 5_000)
        book.silence("depth", Alarm.SILENCE)
        places.silenced()
        places.shown(book.view(), 8_000)
        assertFalse(read("anchor", 8_150))
        assertTrue(read("anchor", 9_000))
    }

    @Test
    fun theSameAlarmWithAnotherIdHasNotMoved() {
        places.shown(book.update(listOf(alarm("a", id = "1"))), 0)
        places.shown(book.update(listOf(alarm("a", id = "2"))), 5_000)
        assertTrue(read("a", 5_000))
    }

    @Test
    fun oneThatGoesAndComesBackStartsAfresh() {
        places.shown(book.update(listOf(alarm("a"), alarm("b"))), 0)
        places.shown(book.update(listOf(alarm("b"))), 1_000)
        assertFalse(read("b", 1_500))
        places.shown(book.update(emptyList()), 1_600)
        places.shown(book.update(listOf(alarm("b"))), 1_700)
        assertTrue(read("b", 1_700))
    }
}
