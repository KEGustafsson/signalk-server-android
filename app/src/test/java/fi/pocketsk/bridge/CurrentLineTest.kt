package fi.pocketsk.bridge

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CurrentLineTest {
    @Test
    fun whatWasReadBeforeAChangeIsNotSentAfterIt() {
        val sent = CopyOnWriteArrayList<String>()
        val hasRead = CountDownLatch(1)
        val goOn = CountDownLatch(1)
        val first = AtomicBoolean(true)
        var value = "followed"
        val line = CurrentLine(
            read = {
                value.also {
                    if (first.getAndSet(false)) {
                        hasRead.countDown()
                        goOn.await(5, TimeUnit.SECONDS)
                    }
                }
            },
            send = { sent += it },
        )
        val connecting = thread { line.tell() }
        assertTrue(hasRead.await(5, TimeUnit.SECONDS))
        value = "off"
        val stopping = thread { line.tell() }
        // Time for the second to overtake the first, were it let.
        stopping.join(200)
        goOn.countDown()
        connecting.join(5_000)
        stopping.join(5_000)
        assertEquals(listOf("followed", "off"), sent)
    }
}
