package fi.pocketsk.server

import fi.pocketsk.bridge.Json
import java.io.File
import java.io.IOException

/**
 * Whether the server has its admin user, as its own files say: `settings.json` names a security
 * strategy and `security.json` has a user of type `admin`, both written when the first one is made
 * in the admin UI (signalk-server's `enableSecurity`). Until then anyone who reaches that UI can
 * make it, so the phone's start leaves such a server alone unless its owner said otherwise
 * ([ServerPrefs.startsWithPhone]).
 *
 * Read when it is asked for rather than remembered: resetting the server's settings takes the user
 * away, and a restored backup brings one. Nothing read here is kept or logged. Unit-tested on the
 * host's file system.
 */
internal object AdminUser {
    fun exists(configDir: File): Boolean = try {
        val strategy = (read(configDir, "settings.json")["security"] as? Map<*, *>)?.get("strategy") as? String
        val users = read(configDir, "security.json")["users"] as? List<*>
        users.orEmpty().any { (it as? Map<*, *>)?.get("type") == "admin" } && !strategy.isNullOrEmpty()
    } catch (_: IOException) {
        false
    } catch (_: Json.ParseException) {
        false
    }

    private fun read(dir: File, name: String): Map<*, *> = Json.parse(File(dir, name).readText()) as? Map<*, *> ?: emptyMap<String, Any?>()
}
