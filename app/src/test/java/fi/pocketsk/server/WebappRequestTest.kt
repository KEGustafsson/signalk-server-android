package fi.pocketsk.server

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class WebappRequestTest {
    private val starting = ServerState.Starting("2.35.1", "a")
    private val running = ServerState.Running("2.35.1", "a", 3000, answering = false, onTrial = false, startedAt = 0, group = null, lan = true)
    private val stopping = ServerState.Stopping
    private val stopped = ServerState.Stopped
    private fun failed() = ServerState.Failed("it stopped", null)

    private var state: ServerState = stopped
    private var stops = Stops()

    private fun go(vararg states: ServerState) {
        for (s in states) {
            stops = stops.next(state, s)
            state = s
        }
    }

    private fun ask() = WebappRequest.of("@signalk/freeboard-sk", state, stops)
    private fun WebappRequest.now() = follow(state, stops)

    @Test
    fun oneAskedForWithTheServerStoppedOrRunningStandsUntilItComesToRest() {
        for (first in listOf(stopped, failed(), running)) {
            go(first)
            val asked = ask()
            assertEquals(asked, asked.now())
            go(starting, running)
            assertEquals(asked, asked.now())
            go(stopping)
            assertEquals("a restart may be all it is", asked, asked.now())
            go(starting)
            assertEquals(asked, asked.now())
            go(stopping, stopped)
            assertNull(asked.now())
            go(starting, running)
            assertNull("a stop the screen missed", asked.now())
        }
    }

    @Test
    fun aServerThatGivesUpDropsIt() {
        go(starting)
        val asked = ask()
        go(failed())
        assertNull(asked.now())
        // Asked for again, and the start fails before it begins.
        val again = ask()
        assertNotNull(again.now())
        go(failed())
        assertNull(again.now())
    }

    @Test
    fun oneAskedForWhileStoppingWaitsForThatStopAndStartsTheServer() {
        go(running, stopping)
        val asked = ask()
        assertNotNull(asked.stopping)
        assertEquals(asked, asked.now())
        go(stopped)
        val over = asked.now()!!
        assertNull(over.stopping)
        assertEquals(over, over.now())
        go(starting, running)
        assertEquals(over, over.now())
        go(stopping, stopped)
        assertNull(over.now())
    }

    @Test
    fun oneAskedForDuringARestartIsDroppedByALaterStopThoughTheScreenSawNeither() {
        go(running, stopping)
        val asked = ask()
        go(starting)
        assertNull(asked.now()!!.stopping)
        go(running, stopping, stopped)
        assertNull(asked.now())
    }

    @Test
    fun aServerThatGivesUpAfterThatStopOrInsteadOfItDropsIt() {
        go(running, stopping)
        val instead = ask()
        go(failed())
        assertNull(instead.now())
        go(starting, running, stopping)
        val after = ask()
        go(starting, failed(), starting)
        assertNull(after.now())
    }

    @Test
    fun oneKeptFromAProcessThatHasGoneIsDroppedOnceThatOneHadStoppedAnything() {
        go(running, stopping, stopped, starting)
        val asked = ask()
        go(stopping)
        val waiting = ask()
        assertNull(asked.follow(stopped, Stops()))
        assertNull(waiting.follow(stopped, Stops()))
    }
}
