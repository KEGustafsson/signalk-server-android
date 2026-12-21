package fi.pocketsk.bridge

import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * The lines waiting for the plugin, in the order they were sent, for one connection's writer
 * thread ([BridgeServer]). Readings (a sensor's, a serial device's bytes, a Bluetooth LE
 * advertisement: [BridgeProtocol.isReading]) come all the time and the next one replaces a lost
 * one, so with [readings] of them waiting the oldest reading goes to make room. Every other line
 * (the satellite link and its token, the widget's on and off, a silence, the device list) is sent
 * once and never again, so it is never dropped: losing one left the server sounding an alarm the
 * phone had silenced, or the plugin not following the main server, until the next reconnect.
 * Those are few, and more than [others] of them waiting means the plugin has stopped reading
 * altogether, which [offer] reports so the connection can be closed and the plugin, connecting
 * again, be told everything afresh.
 */
internal class LineQueue(private val readings: Int, private val others: Int) {
    private class Entry(val line: String, val reading: Boolean)

    private val lock = ReentrantLock()
    private val ready = lock.newCondition()

    // Guarded by [lock].
    private val lines = ArrayDeque<Entry>()
    private var waitingReadings = 0
    private var closed = false

    /** Readings dropped to make room, for the log when the connection ends. */
    @Volatile var dropped = 0
        private set

    /**
     * Queues [line]; false when it is not a reading and [others] lines that are not are already
     * waiting, so the plugin is not reading and the line was not queued. A closed queue takes
     * nothing and says true: there is no one left to tell.
     */
    fun offer(line: String, reading: Boolean): Boolean = lock.withLock {
        if (closed) return true
        if (reading) {
            if (waitingReadings >= readings) {
                val oldest = lines.indexOfFirst { it.reading }
                lines.removeAt(oldest)
                waitingReadings--
                dropped++
            }
            waitingReadings++
        } else if (lines.size - waitingReadings >= others) {
            return false
        }
        lines.addLast(Entry(line, reading))
        ready.signal()
        true
    }

    /** The next line, waiting for one; null once the queue is closed. */
    fun take(): String? = lock.withLock {
        while (lines.isEmpty() && !closed) ready.await()
        if (closed) return null
        val e = lines.removeFirst()
        if (e.reading) waitingReadings--
        e.line
    }

    /** Lets go of whatever waits and ends a [take] in progress. */
    fun close() = lock.withLock {
        closed = true
        lines.clear()
        waitingReadings = 0
        ready.signalAll()
    }

    /** How many lines wait, readings and others together. */
    val size: Int get() = lock.withLock { lines.size }
}
