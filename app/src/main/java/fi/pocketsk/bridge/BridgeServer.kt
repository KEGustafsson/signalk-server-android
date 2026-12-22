package fi.pocketsk.bridge

import android.net.LocalServerSocket
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.Process
import android.system.ErrnoException
import android.system.Os
import fi.pocketsk.net.Backoff
import fi.pocketsk.net.Waiter
import fi.pocketsk.net.transportThread
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The app's end of the bridge socket (docs/PLAN.md §7): a Unix stream socket at [path], in the
 * app's private files, so only this app's own processes (the server it runs, as the same user)
 * can reach it; each connection's peer is checked to be this app's user anyway, since the file
 * mode is the only other guard. One peer at a time: a new connection (a restarted server) takes
 * the place of the old one.
 *
 * Lines out go through a [LineQueue] drained by a writer thread, so a plugin that stops reading
 * costs the oldest readings, never a blocked sensor thread, and never a line that is said only
 * once. Lines in are cut at [BridgeProtocol.MAX_LINE]; a longer one closes the connection. Every
 * callback runs on one of this class's threads, never the main one.
 *
 * Each [start] is a [Run] of its own, with its own flag, socket and peer, which only its [stop]
 * ends: an accept loop that outlives the stop's wait for it (an accept that would not return)
 * then finds its own run over, and cannot close or unlink what the next start set up. The socket
 * file is removed only while it is still the one this run bound, since a bridge started after
 * this one listens at the same path.
 */
internal class BridgeServer(
    private val path: File,
    private val onConnected: (Peer) -> Unit,
    private val onLine: (Peer, String) -> Unit,
    private val onDisconnected: (Peer) -> Unit,
    private val note: (String) -> Unit,
) {
    /** The socket file a run bound, by device and inode: a later bind at the same path is another file. */
    private data class FileKey(val dev: Long, val ino: Long)

    /** One start's accept loop and what it holds. */
    private class Run {
        @Volatile var on = true
        val waiter = Waiter()
        var thread: Thread? = null

        // Guarded by the BridgeServer.
        var server: LocalServerSocket? = null
        var bound: LocalSocket? = null
        var file: FileKey? = null
        var peer: Peer? = null
    }

    // Guarded by `this`.
    private var run: Run? = null

    @Synchronized
    fun start() {
        if (run != null) return
        val r = Run()
        run = r
        r.thread = transportThread("bridge-accept", onError = { note("bridge stopped: $it") }) { acceptLoop(r) }
    }

    /** Closes the socket and the connection; returns once the accept thread has gone. */
    fun stop() {
        val (r, thread) = synchronized(this) {
            val current = run ?: return
            run = null
            current.on = false
            current to current.thread
        }
        r.waiter.wake()
        // accept() does not return when its socket is closed under it, so a connection of our
        // own wakes it; the loop sees its run over and closes everything.
        try {
            LocalSocket().use { it.connect(LocalSocketAddress(path.absolutePath, LocalSocketAddress.Namespace.FILESYSTEM)) }
        } catch (_: IOException) {
            // Not listening (between binds): the waiter wake above ends the loop instead.
        }
        thread?.join(JOIN_MS)
        closeAll(r)
    }

    private fun acceptLoop(r: Run) {
        val backoff = Backoff(firstMs = 1_000, maxMs = 30_000)
        while (r.on) {
            val listening = try {
                bind(r)
            } catch (e: IOException) {
                if (r.on) note("bridge socket: cannot listen at $path: $e")
                closeAll(r)
                r.waiter.await(backoff.next())
                continue
            }
            backoff.reset()
            try {
                while (r.on) {
                    val s = listening.accept()
                    if (!r.on) {
                        s.close()
                        break
                    }
                    admit(r, s)
                }
            } catch (e: IOException) {
                if (r.on) note("bridge socket: $e")
            }
            closeAll(r)
            // A socket that keeps failing is bound again after a pause, not in a tight loop.
            if (r.on) r.waiter.await(backoff.next())
        }
    }

    private fun bind(r: Run): LocalServerSocket {
        path.delete()                 // a socket file left by a process that died is in the way
        val socket = LocalSocket(LocalSocket.SOCKET_STREAM)
        socket.bind(LocalSocketAddress(path.absolutePath, LocalSocketAddress.Namespace.FILESYSTEM))
        val listening = LocalServerSocket(socket.fileDescriptor)
        val file = keyOf(path)
        synchronized(this) {
            r.bound = socket
            r.server = listening
            r.file = file
        }
        return listening
    }

    private fun admit(r: Run, s: LocalSocket) {
        val uid = try {
            s.peerCredentials.uid
        } catch (e: IOException) {
            note("bridge socket: cannot tell who connected: $e")
            s.close()
            return
        }
        if (uid != Process.myUid()) {
            note("bridge socket: refused a connection from uid $uid")
            s.close()
            return
        }
        val next = Peer(s) { p -> synchronized(this) { if (r.peer === p) r.peer = null } }
        val old = synchronized(this) { r.peer.also { r.peer = next } }
        old?.close()
        next.start()
    }

    private fun closeAll(r: Run) {
        val p: Peer?
        val srv: LocalServerSocket?
        val b: LocalSocket?
        val file: FileKey?
        synchronized(this) {
            p = r.peer
            srv = r.server
            b = r.bound
            file = r.file
            r.peer = null
            r.server = null
            r.bound = null
            r.file = null
        }
        p?.close()
        // Both hold the same FileDescriptor, which the first close invalidates: no double close.
        try { srv?.close() } catch (_: IOException) {}
        try { b?.close() } catch (_: IOException) {}
        if (file != null && keyOf(path) == file) path.delete()
    }

    /** The file at [file] now, or null when there is none. */
    private fun keyOf(file: File): FileKey? = try {
        Os.lstat(file.absolutePath).let { FileKey(it.st_dev, it.st_ino) }
    } catch (_: ErrnoException) {
        null
    }

    /** One connected plugin; [release] lets go of it in the run that admitted it. */
    inner class Peer internal constructor(private val socket: LocalSocket, private val release: (Peer) -> Unit) {
        private val queue = LineQueue(readings = READINGS, others = OTHERS)
        private val closed = AtomicBoolean(false)

        /** False once the connection has ended, or a newer one took its place. */
        val isOpen get() = !closed.get()

        /** Readings dropped because the plugin was not reading, for the log. */
        val dropped get() = queue.dropped

        /**
         * Queues [line] for the plugin. A reading may cost the oldest waiting one; a line that is
         * said once never is, and a pile of those means the plugin stopped reading, so the
         * connection is closed for it to connect again and be told everything afresh.
         */
        fun send(line: String) {
            if (!isOpen) return
            if (!queue.offer(line, BridgeProtocol.isReading(line))) {
                note("bridge: the plugin stopped reading; its connection is closed for it to connect again")
                hangUp()
            }
        }

        /**
         * Ends the connection without [close]'s callback, which takes the bridge's lock: a sender
         * may hold a lock of its own (a serial device's), that the bridge takes under its lock,
         * and the two would wait for each other. The reader finds the end of the input and closes.
         */
        private fun hangUp() {
            queue.close()
            try { socket.shutdownInput() } catch (_: IOException) {}
            try { socket.shutdownOutput() } catch (_: IOException) {}
        }

        fun start() {
            transportThread("bridge-write", onError = { close() }) {
                val out = socket.outputStream
                while (isOpen) {
                    val line = queue.take() ?: break
                    out.write((line + "\n").toByteArray(Charsets.UTF_8))
                    out.flush()
                }
            }
            transportThread("bridge-read", onError = { if (isOpen) note("bridge read: $it"); close() }) {
                // A newer connection may have taken this one's place before its reader ran.
                if (!isOpen) return@transportThread
                onConnected(this)
                val input = socket.inputStream
                val line = ByteArrayOutputStream()
                val buf = ByteArray(4096)
                while (isOpen) {
                    val n = input.read(buf)
                    if (n < 0) break
                    for (i in 0 until n) {
                        val b = buf[i]
                        if (b == NL) {
                            if (line.size() > 0) onLine(this, line.toString(Charsets.UTF_8.name()))
                            line.reset()
                        } else {
                            line.write(b.toInt())
                            if (line.size() > BridgeProtocol.MAX_LINE) throw IOException("a line longer than ${BridgeProtocol.MAX_LINE} bytes")
                        }
                    }
                }
                close()
            }
        }

        /** Ends the connection; [onDisconnected] is told once, whichever thread gets here first. */
        fun close() {
            if (!closed.compareAndSet(false, true)) return
            queue.close()              // the writer is waiting in take()
            try { socket.shutdownInput() } catch (_: IOException) {}
            try { socket.close() } catch (_: IOException) {}
            release(this)
            onDisconnected(this)
        }
    }

    private companion object {
        /** Readings waiting for a plugin that has fallen behind, past which the oldest goes. */
        const val READINGS = 256

        /** Lines said once waiting, past which the plugin has stopped reading. */
        const val OTHERS = 256
        const val JOIN_MS = 2_000L
        const val NL = '\n'.code.toByte()
    }
}
