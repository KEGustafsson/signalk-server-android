package fi.pocketsk.bridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LineQueueTest {
    private fun LineQueue.drain(): List<String> = List(size) { take()!! }

    @Test
    fun linesGoOutInTheOrderTheyCame() {
        val q = LineQueue(readings = 4, others = 4)
        q.offer("r1", reading = true)
        q.offer("c1", reading = false)
        q.offer("r2", reading = true)
        assertEquals(listOf("r1", "c1", "r2"), q.drain())
        assertEquals(0, q.dropped)
    }

    @Test
    fun aFullQueueLosesItsOldestReadingNeverALineThatMustArrive() {
        val q = LineQueue(readings = 2, others = 4)
        q.offer("satellite", reading = false)
        q.offer("r1", reading = true)
        q.offer("silence", reading = false)
        q.offer("r2", reading = true)
        q.offer("r3", reading = true)
        q.offer("r4", reading = true)
        assertEquals(listOf("satellite", "silence", "r3", "r4"), q.drain())
        assertEquals(2, q.dropped)
    }

    @Test
    fun linesThatMustArrivePilingUpMeanThePluginStoppedReading() {
        val q = LineQueue(readings = 2, others = 2)
        repeat(5) { q.offer("r$it", reading = true) }
        assertTrue(q.offer("c1", reading = false))
        assertTrue(q.offer("c2", reading = false))
        assertFalse(q.offer("c3", reading = false))
        assertEquals(listOf("r3", "r4", "c1", "c2"), q.drain())
        // Room again once the writer has caught up.
        assertTrue(q.offer("c3", reading = false))
    }

    @Test
    fun closingEndsATakeAndTakesNothingMore() {
        val q = LineQueue(readings = 2, others = 2)
        q.offer("r1", reading = true)
        var got: String? = "not yet"
        val writer = Thread { got = q.run { take(); take() } }
        writer.start()
        Thread.sleep(50)
        q.close()
        writer.join(2_000)
        assertFalse(writer.isAlive)
        assertNull(got)
        assertTrue(q.offer("c1", reading = false))
        assertEquals(0, q.size)
    }
}
