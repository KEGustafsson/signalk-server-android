package fi.pocketsk

import android.os.Build

/**
 * Android 17's local network protection, decided in one pure place. An app that targets API 37
 * (this one does) needs the runtime permission ACCESS_LOCAL_NETWORK, part of the Nearby devices
 * group, for any traffic to or from a local address: the server's own listeners reached by other
 * devices on the LAN (a browser on a tablet showing the admin UI), mDNS advertising and discovery,
 * and an NMEA gateway at 192.168.x.x. Without it TCP times out and UDP fails with EPERM,
 * deep in the stack, so it has to be asked for before those are used, not diagnosed after.
 * Earlier releases grant it with INTERNET, so below [Build.VERSION_CODES.CINNAMON_BUN] nothing is
 * ever needed.
 *
 * Loopback is not the local network: the server and the bridge talking to each other on 127.0.0.1,
 * or the phone's own browser showing the admin UI from there, never need it. (Ported from Crew Radio; whether a child process inherits the grant
 * is spike R1b in docs/PLAN.md.)
 */
internal object LocalNetwork {
    /** Manifest.permission.ACCESS_LOCAL_NETWORK (API 37), written out so no older-API reference inlines it; pinned by the test. */
    const val PERMISSION = "android.permission.ACCESS_LOCAL_NETWORK"

    /**
     * Whether running the server needs it: with LAN access on (the default; other devices reach the
     * server) it does, a server that listens on loopback alone does not.
     */
    fun forServer(sdk: Int, lanAccess: Boolean): Boolean = lanAccess && sdk >= Build.VERSION_CODES.CINNAMON_BUN

    /**
     * Whether other devices reach a server with LAN access on ([lan]): not with the permission
     * refused, whatever it listens on. [allowed] is null where Android does not ask for it.
     */
    fun letsIn(lan: Boolean, allowed: Boolean?): Boolean = lan && allowed != false

    /**
     * Whether to look for other servers on the network: not before the permission is given.
     * Without it Android 17 answers a search with its own device picker, over the app. That pauses
     * the app, which ends the search and with it the picker, and brings the app back to search
     * again: a flicker without end, on the first page of a new install. [allowed] as above.
     */
    fun maySearch(allowed: Boolean?): Boolean = allowed != false
}
