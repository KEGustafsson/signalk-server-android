package fi.pocketsk.signalk

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import androidx.annotation.RequiresApi
import fi.pocketsk.LegacyPlatform
import java.net.Inet4Address
import java.net.InetAddress

/**
 * Finds the boat's Signal K server on the network, so nobody has to type an address.
 *
 * Signal K servers advertise `_signalk-http._tcp` over mDNS, which is exactly what the settings
 * row wants: open it, and a moment later the server is listed with its host and port. It is a
 * convenience and never a requirement — the user can always type an address, and a boat network
 * that blocks multicast still works.
 *
 * Discovery is stopped as soon as the screen that started it goes away: mDNS keeps a multicast
 * socket open, and this app already asks a lot of the Wi-Fi radio.
 */
class SignalKDiscovery(context: Context) {

    /** A server as it advertises itself. [url] is ready to store. */
    data class Found(val name: String, val url: String)

    private val nsd = context.applicationContext.getSystemService(Context.NSD_SERVICE) as? NsdManager
    private var listener: NsdManager.DiscoveryListener? = null

    /**
     * Resolutions still registered (API 34+). Each unregisters itself once it has an address, but
     * one for a server that goes quiet first never does, and it holds the caller's [start]
     * callbacks — the settings screen — and an mDNS socket until the process ends. [stop] ends them.
     * Touched from binder threads as well as the caller's, hence the synchronized set.
     */
    private val resolving: MutableSet<Any> = java.util.Collections.synchronizedSet(HashSet())

    /** Below API 34: moved on by [stop], so a resolve of this one's still running then reports to nobody. Guarded by [legacy]. */
    private var generation = 0

    /** True when this phone has no mDNS at all; the caller then shows the manual row only. */
    val available: Boolean get() = nsd != null

    /**
     * Starts looking. [onFound] is called on a binder thread, once per server, and may be called
     * again for the same one — the caller keeps a set. [onDone] reports that discovery could not
     * be started at all.
     */
    fun start(onFound: (Found) -> Unit, onDone: (String?) -> Unit) {
        val manager = nsd ?: return onDone("no mDNS on this phone")
        stop()
        val discovery = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) = Unit
            override fun onServiceFound(info: NsdServiceInfo) = resolve(manager, info, onFound)
            override fun onServiceLost(info: NsdServiceInfo) = Unit
            override fun onDiscoveryStopped(serviceType: String) = Unit
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                onDone("discovery failed ($errorCode)")
            }
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
        }
        listener = discovery
        try {
            manager.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, discovery)
        } catch (e: IllegalArgumentException) {
            listener = null
            onDone(e.message)
        }
    }

    fun stop() {
        val manager = nsd ?: return
        listener?.let {
            listener = null
            try {
                manager.stopServiceDiscovery(it)
            } catch (_: IllegalArgumentException) {
                // Already stopped by the framework; nothing to undo.
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            stopResolving(manager)
        } else {
            synchronized(legacy) {
                waiting.removeAll { it.owner === this }
                generation++
            }
        }
    }

    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    private fun stopResolving(manager: NsdManager) {
        val pending = synchronized(resolving) { resolving.toList().also { resolving.clear() } }
        for (callback in pending) {
            try {
                manager.unregisterServiceInfoCallback(callback as NsdManager.ServiceInfoCallback)
            } catch (_: IllegalArgumentException) {
                // Already unregistered by the framework.
            }
        }
    }

    /**
     * A found service carries only a name until it is resolved. `resolveService` was replaced on
     * API 34 by a callback that also follows a service changing address, so both paths exist: the
     * newer one where it is there, the older one below it. Each is its own method so the version
     * guard covers the whole body, callbacks included.
     */
    private fun resolve(manager: NsdManager, info: NsdServiceInfo, onFound: (Found) -> Unit) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) resolveWithCallback(manager, info, onFound)
        else resolveLegacy(manager, info, onFound)
    }

    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    private fun resolveWithCallback(manager: NsdManager, info: NsdServiceInfo, onFound: (Found) -> Unit) {
        val callback = object : NsdManager.ServiceInfoCallback {
            override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) = Unit
            override fun onServiceUpdated(updated: NsdServiceInfo) {
                // Stopped meanwhile: the screen that asked has gone, and stop() is unregistering this.
                if (!resolving.remove(this)) return
                urlOf(updated.hostAddresses, updated.port)?.let { onFound(Found(updated.serviceName, it)) }
                // One address is all the settings row needs; a callback left registered holds a
                // socket open for a server that has already been listed.
                try {
                    manager.unregisterServiceInfoCallback(this)
                } catch (_: IllegalArgumentException) {
                    // Already unregistered by the framework.
                }
            }
            override fun onServiceLost() = Unit
            override fun onServiceInfoCallbackUnregistered() = Unit
        }
        resolving.add(callback)
        try {
            manager.registerServiceInfoCallback(info, { it.run() }, callback)
        } catch (_: IllegalArgumentException) {
            // The service went away between being found and being resolved.
            resolving.remove(callback)
        }
    }

    /**
     * Below API 34 the one-shot resolve is the only way, through [LegacyPlatform]: queued, and
     * run one after another ([waiting]).
     */
    private fun resolveLegacy(manager: NsdManager, info: NsdServiceInfo, onFound: (Found) -> Unit) {
        synchronized(legacy) {
            waiting.addLast(Pending(info, this, generation, onFound))
            if (legacyRunning) return
            legacyRunning = true
        }
        resolveNext(manager)
    }

    private companion object {
        const val SERVICE_TYPE = "_signalk-http._tcp."

        /** A found service waiting for its resolve, for [owner] as it was at [generation]. */
        class Pending(val info: NsdServiceInfo, val owner: SignalKDiscovery, val generation: Int, val onFound: (Found) -> Unit)

        /**
         * Below API 34: the found services waiting for a resolve, and whether one is running. The
         * platform's NsdService runs one resolve at a time for an app and fails the next with
         * FAILURE_ALREADY_ACTIVE, so resolving each as it was found lost every one found while
         * another was resolving: with LAN access on, this phone's own server is always found too,
         * and the boat's main server often went unlisted. One queue for the process, since the app
         * has one NsdManager whatever screen asks (a screen made again finds the old one's resolve
         * still running). Guarded by [legacy]: the callbacks come on binder threads.
         */
        val legacy = Any()
        val waiting = ArrayDeque<Pending>()
        var legacyRunning = false

        /** Resolves the next service waiting, if any; each answer, found or failed, starts the one after. */
        fun resolveNext(manager: NsdManager) {
            while (true) {
                val next = synchronized(legacy) {
                    waiting.removeFirstOrNull() ?: run {
                        legacyRunning = false
                        return
                    }
                }
                val listener = object : NsdManager.ResolveListener {
                    override fun onResolveFailed(failed: NsdServiceInfo, errorCode: Int) = resolveNext(manager)
                    override fun onServiceResolved(resolved: NsdServiceInfo) {
                        // Not for a screen that has stopped looking since it was found.
                        val current = synchronized(legacy) { next.generation == next.owner.generation }
                        if (current) {
                            urlOf(listOfNotNull(LegacyPlatform.hostOf(resolved)), resolved.port)?.let {
                                next.onFound(Found(resolved.serviceName, it))
                            }
                        }
                        resolveNext(manager)
                    }
                }
                try {
                    LegacyPlatform.resolveService(manager, next.info, listener)
                    return
                } catch (_: IllegalArgumentException) {
                    // Refused at once (a listener NsdManager already holds): on to the next.
                }
            }
        }

        /**
         * An IPv4 address is what a boat network hands out and what the user recognises in the
         * settings row, so a service advertising both is listed by its v4 address.
         */
        fun urlOf(addresses: List<InetAddress>, port: Int): String? {
            val (v4, v6) = addresses.partition { it is Inet4Address }
            // The first that can be dialled: an IPv6 address with a zone is refused by normalise.
            return (v4 + v6).firstNotNullOfOrNull {
                SignalKUrl.normalise("http://${it.hostAddress}:${port.takeIf { p -> p > 0 } ?: SignalKUrl.DEFAULT_PORT}")
            }
        }
    }
}
