package fi.pocketsk.bridge

import fi.pocketsk.bridge.BridgeProtocol.Alarm
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AlarmBookTest {
    private val book = AlarmBook()
    private val anchor = Alarm("a", "notifications.navigation.anchor", "alarm", "Anchor dragging", sound = true, action = Alarm.SILENCE)
    private val engine = Alarm("e", "notifications.propulsion.port.temperature", "warn", "Engine hot", sound = true, action = Alarm.SILENCE)

    @Test
    fun anAlarmWithSoundRingsAndTheMostUrgentHeadsTheList() {
        val view = book.update(listOf(engine, anchor))
        assertTrue(view.ring)
        assertEquals(listOf(anchor, engine), view.alarms)
        assertEquals(anchor, view.head)
    }

    @Test
    fun anAlarmTheServerSilencedIsShownButDoesNotRing() {
        val view = book.update(listOf(anchor.copy(sound = false)))
        assertFalse(view.ring)
        assertEquals(1, view.alarms.size)
    }

    @Test
    fun silenceQuietsThePhoneAtOnceUntilTheAlarmGetsWorse() {
        book.update(listOf(anchor))
        assertEquals(anchor, book.silence("a", "silence"))
        assertFalse(book.view().ring)
        assertEquals(setOf("a"), book.view().quiet)
        // The server could not silence it: still quiet here.
        assertFalse(book.update(listOf(anchor)).ring)
        assertTrue(book.update(listOf(anchor.copy(state = "emergency"))).ring)
        assertTrue(book.view().quiet.isEmpty())
    }

    @Test
    fun aSilenceTheServerNeverShowedIsSaidAgainAndOneItTookIsNot() {
        book.update(listOf(anchor, engine))
        book.silence("a", "silence")
        // Still sounding there: it has not heard.
        book.update(listOf(anchor, engine))
        assertEquals(listOf(anchor), book.untaken())
        // Taken; a server that raises it again after a restart is not silenced for it.
        book.update(listOf(anchor.copy(sound = false), engine))
        book.update(listOf(anchor, engine))
        assertTrue(book.untaken().isEmpty())
        assertEquals(setOf("a"), book.view().quiet)
    }

    @Test
    fun aSilenceIsSaidAgainOnceAfterEachNewConnection() {
        book.connected()
        book.update(listOf(anchor))
        assertTrue(book.again().isEmpty())
        book.silence("a", "silence")
        book.update(listOf(anchor))
        assertTrue("the connection it was said on still stands", book.again().isEmpty())
        book.connected()
        book.update(listOf(anchor))
        assertEquals(listOf(anchor), book.again())
        assertTrue(book.again().isEmpty())
    }

    @Test
    fun aSilenceIsNotSaidAgainToAPluginThatMayPassItOn() {
        book.update(listOf(anchor))
        book.silence("a", "silence")
        book.connected()
        // The phone follows a main server, and the plugin does not say how the alarm stands there.
        book.update(listOf(anchor.inSatellite()))
        assertTrue(book.again().isEmpty())
        // It has been told of that server, and says so.
        val told = anchor.copy(main = Alarm.Main.UNHEARD)
        book.update(listOf(told))
        assertEquals(listOf(told), book.again())
    }

    @Test
    fun theMainServersQuietGoesWithThePlugin() {
        val quiet = anchor.copy(sound = false, main = Alarm.Main.QUIET)
        book.update(listOf(quiet, engine.copy(sound = false, main = Alarm.Main.SOUNDS), engine.copy(id = "f", sound = false, action = null, main = Alarm.Main.UNSEEN)))
        book.silence("a", Alarm.SILENCE)
        book.update(book.view().alarms)
        assertEquals(AlarmBook.Hush.EVERYWHERE, book.view().hush(quiet))
        // The alarms stand while it is away; one that sounded there may sound still.
        assertEquals(listOf("UNHEARD", "SOUNDS", "UNHEARD"), book.lost().alarms.map { it.main.name })
        assertEquals(AlarmBook.Hush.OWN, book.view().hush(book.view().head!!))
        // Followed by no other: that the server took it was its own word.
        book.update(listOf(quiet.copy(main = Alarm.Main.NONE)))
        assertEquals(AlarmBook.Hush.EVERYWHERE, book.lost().let { it.hush(it.head!!) })
    }

    @Test
    fun aSilenceIsNotSaidAgainForAnAlarmThatWentOrGotWorse() {
        book.update(listOf(anchor, engine))
        book.silence("a", "silence")
        book.silence("e", "silence")
        book.update(listOf(anchor.copy(state = "emergency")))
        assertTrue(book.untaken().isEmpty())
    }

    @Test
    fun aSilenceIsNotSaidAgainForAnAlarmThatOffersSomethingElseByNow() {
        book.update(listOf(anchor, engine.copy(action = null)))
        book.silence("a", "silence")
        book.silence("e", null)
        book.update(listOf(anchor.copy(action = "acknowledge"), engine))
        assertTrue(book.untaken().isEmpty())
        // Acknowledged there meanwhile, and raised again: not the owner's old choice to make.
        book.update(listOf(anchor, engine))
        assertTrue(book.untaken().isEmpty())
    }

    @Test
    fun anAlarmThatGoesAndComesBackRingsAgain() {
        book.update(listOf(anchor))
        book.silence("a", "silence")
        assertFalse(book.update(emptyList()).ring)
        assertTrue(book.update(listOf(anchor)).ring)
    }

    @Test
    fun silencingOneLeavesTheOtherRinging() {
        book.update(listOf(anchor, engine))
        book.silence("a", "silence")
        assertTrue(book.view().ring)
        book.silence("e", "silence")
        assertFalse(book.view().ring)
    }

    @Test
    fun aSilencePressedAsTheAlarmBecameAnEmergencyLeavesItRinging() {
        book.update(listOf(anchor.copy(state = "emergency", action = "acknowledge")))
        assertNull(book.silence("a", "silence"))
        assertTrue(book.view().ring)
        assertTrue(book.untaken().isEmpty())
    }

    @Test
    fun silenceOfAnUnknownAlarmDoesNothing() {
        book.update(listOf(anchor))
        assertNull(book.silence("x", "silence"))
        assertTrue(book.view().ring)
    }

    @Test
    fun clearForgetsEverything() {
        book.update(listOf(anchor))
        book.silence("a", "silence")
        assertEquals(AlarmBook.View.NONE, book.clear())
        assertNull(book.view().head)
        assertTrue(book.update(listOf(anchor)).ring)
    }

    @Test
    fun anAlarmSaysWhereItIsQuiet() {
        fun hush(id: String) = book.view().let { v -> v.hush(v.alarms.first { it.id == id }) }
        val hornless = Alarm("h", "notifications.mob", "alarm", "", sound = true, action = null)
        book.update(listOf(anchor, engine, hornless))
        assertEquals(AlarmBook.Hush.NONE, hush("a"))
        // Asked of the server, which has not answered yet.
        book.silence("a", Alarm.SILENCE)
        assertEquals(AlarmBook.Hush.ASKED, hush("a"))
        // The server offers nothing for this one: quiet on the phone alone.
        book.silence("h", null)
        assertEquals(AlarmBook.Hush.HERE, hush("h"))
        // Taken by the server, which shows it silent and offers Acknowledge from then on.
        book.update(listOf(anchor.copy(sound = false, action = Alarm.ACKNOWLEDGE), engine.copy(sound = false), hornless))
        assertEquals(AlarmBook.Hush.EVERYWHERE, hush("a"))
        assertEquals(AlarmBook.Hush.SERVER, hush("e"))
        assertEquals(AlarmBook.Hush.HERE, hush("h"))
    }

    @Test
    fun anAlarmOfTheBoatsMainServerIsNotQuietThereUntilThatServerSaysSo() {
        fun hush() = book.view().let { v -> v.hush(v.alarms.single()) }
        book.update(listOf(anchor.copy(main = Alarm.Main.SOUNDS)))
        assertEquals(AlarmBook.Hush.NONE, hush())
        book.silence("a", Alarm.SILENCE)
        assertEquals(AlarmBook.Hush.ASKED, hush())
        // The phone's own server has silenced its copy; the boat's screens hang on the other one.
        val here = anchor.copy(sound = false, action = Alarm.ACKNOWLEDGE)
        book.update(listOf(here.copy(main = Alarm.Main.SOUNDS)))
        assertEquals(AlarmBook.Hush.MAIN, hush())
        assertFalse(book.view().ring)
        book.update(listOf(here.copy(main = Alarm.Main.QUIET)))
        assertEquals(AlarmBook.Hush.EVERYWHERE, hush())
        // Its link is down, or it knows nothing of this alarm: no word on the boat's other screens.
        // Nor is there one from a plugin that does not say.
        for (main in listOf(Alarm.Main.UNHEARD, Alarm.Main.UNTOLD)) {
            book.update(listOf(here.copy(main = main)))
            assertEquals(AlarmBook.Hush.OWN, hush())
        }
        // Silenced on the phone's server by someone else: the main server goes on all the same.
        book.clear()
        book.update(listOf(here.copy(main = Alarm.Main.SOUNDS)))
        assertEquals(AlarmBook.Hush.MAIN, hush())
        for (main in listOf(Alarm.Main.QUIET, Alarm.Main.UNHEARD)) {
            book.update(listOf(here.copy(main = main)))
            assertEquals(AlarmBook.Hush.SERVER, hush())
        }
    }

    @Test
    fun anAcknowledgeOfASilentAlarmIsSaidAgainUntilTheServerTakesIt() {
        val silent = anchor.copy(sound = false, action = Alarm.ACKNOWLEDGE)
        book.update(listOf(silent))
        book.silence("a", Alarm.ACKNOWLEDGE)
        // The plugin was away when it was pressed, and says what it knew: silent, and not acknowledged.
        book.update(listOf(silent))
        assertEquals(listOf(silent), book.untaken())
        // Silent as it is, the server has not said that it took the Acknowledge.
        assertEquals(AlarmBook.Hush.UNSEEN, book.view().hush(silent))
        // Nor does that hide a main server that still sounds it.
        assertEquals(AlarmBook.Hush.MAIN, book.view().hush(silent.copy(main = Alarm.Main.SOUNDS)))
        val seen = silent.copy(action = null)
        book.update(listOf(seen))
        assertTrue(book.untaken().isEmpty())
        assertEquals(AlarmBook.Hush.EVERYWHERE, book.view().hush(seen))
        // The phone's own server took it, and the boat's main server, quiet as it was, has not.
        assertEquals(AlarmBook.Hush.MAIN_UNSEEN, book.view().hush(seen.copy(main = Alarm.Main.UNSEEN)))
    }

    @Test
    fun anAlarmWithNoMessageSaysWhatItIsAboutRatherThanItsPath() {
        assertEquals("Anchor dragging", AlarmBook.text(anchor))
        assertEquals("Navigation, anchor", AlarmBook.text(anchor.copy(message = "")))
        assertEquals("Propulsion, port, oil pressure", AlarmBook.subject("notifications.propulsion.port.oilPressure"))
        assertEquals("Mob", AlarmBook.subject("notifications.mob"))
        assertEquals("Tanks, fresh water, 0, current level", AlarmBook.subject("notifications.tanks.freshWater.0.currentLevel"))
    }
}
