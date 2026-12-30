package fi.pocketsk.net

import android.content.res.Resources
import androidx.annotation.StringRes
import fi.pocketsk.R
import java.io.FileNotFoundException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLException

/**
 * What went wrong, in words the owner can act on, for the Dock and the notifications. An
 * exception's own `toString` leads with its class name ("java.net.UnknownHostException: Unable to
 * resolve host …"), which said nothing to anyone who is not reading the code; the log keeps that
 * form, since whoever helps reads the log.
 *
 * The network failures a phone on a boat meets every day get a sentence of their own; anything
 * else keeps its message, without the class name. The sentences are strings.xml's, so they are
 * translated with the rest of the app: which one a failure gets ([phrase], [npmPhrase]) is pure
 * and unit-tested, and [text] and [npm] say it in the phone's language.
 *
 * The app's resources are taken once, as the process starts ([init], from [fi.pocketsk.App]),
 * rather than passed by every caller: failures are put into words on worker threads all over the
 * app, the supervisor's, the installer's and the bridge's among them, which hold no screen.
 */
internal object Failure {

    /** What a failure says: one of the app's sentences with what fills its placeholder, or a message as it came. */
    sealed interface Phrase {
        data class Words(@param:StringRes val id: Int, val arg: String? = null) : Phrase
        data class Message(val text: String) : Phrase
    }

    /** The application's, which follow the phone's language; set before anything can fail. */
    @Volatile private var resources: Resources? = null

    /** From [fi.pocketsk.App.onCreate], with the application's resources. */
    fun init(resources: Resources) {
        this.resources = resources
    }

    /** [e] as a short phrase, lower case, to follow "failed:" or stand in brackets. */
    fun text(e: Throwable): String = say(phrase(e))

    /** Which sentence [e] gets. */
    fun phrase(e: Throwable): Phrase = when (e) {
        is UnknownHostException -> host(e.message)?.let { Phrase.Words(R.string.failure_host_unknown, it) }
            ?: Phrase.Words(R.string.failure_name_unknown)
        is SocketTimeoutException -> Phrase.Words(R.string.failure_timeout)
        is NoRouteToHostException, is ConnectException -> Phrase.Words(R.string.failure_connect)
        is SSLException -> Phrase.Words(R.string.failure_tls)
        // Android throws it for a file that is there but cannot be opened, too: no claim that it is missing.
        is FileNotFoundException -> e.message?.takeIf { it.isNotBlank() }?.let { Phrase.Words(R.string.failure_file_named, it) }
            ?: Phrase.Words(R.string.failure_file)
        else -> e.message?.takeIf { it.isNotBlank() }?.let { Phrase.Message(it) } ?: Phrase.Words(R.string.failure_unknown)
    }

    /**
     * npm's own error code in a line of its output (`npm error code ENOTFOUND`), as a phrase, or
     * null for any other line. npm exits 1 for all of them, so "exit code 1" told the owner
     * nothing; the code says whether the phone was offline, the registry silent or its certificate
     * not to be trusted. A full storage npm names in a warning alone.
     */
    fun npm(line: String): String? = npmPhrase(line)?.let(::say)

    /** Which sentence npm's error code in [line] gets, if it has one. */
    fun npmPhrase(line: String): Phrase? = when (if (NO_SPACE.containsMatchIn(line)) "ENOSPC" else NPM_CODE.find(line)?.groupValues?.get(1)) {
        // npm fetches from the registry and, for some packages, from elsewhere (GitHub): the
        // phrases name no host, since the line does not say which one failed.
        "ENOTFOUND", "EAI_AGAIN" -> Phrase.Words(R.string.failure_npm_offline)
        "ENETUNREACH" -> Phrase.Words(R.string.failure_npm_no_route)
        "ETIMEDOUT", "ESOCKETTIMEDOUT", "ECONNRESET", "ECONNREFUSED" -> Phrase.Words(R.string.failure_npm_no_answer)
        "ENOSPC" -> Phrase.Words(R.string.failure_npm_no_space)
        // A phone whose clock is wrong, or a Wi-Fi that answers for everyone until one has signed in.
        in UNTRUSTED -> Phrase.Words(R.string.failure_npm_untrusted)
        else -> null
    }

    /** npm ended well, but its answer, all of it in [said], could not be read. */
    fun npmUnreadable(said: String): String = say(npmUnreadablePhrase(said))

    /** Which sentence an unreadable answer gets, with as much of [said] as a screen has room for, on one line. */
    fun npmUnreadablePhrase(said: String): Phrase {
        val text = said.trim().replace(SPACES, " ").take(MAX_SAID)
        return if (text.isEmpty()) Phrase.Words(R.string.failure_npm_silent) else Phrase.Words(R.string.failure_npm_unreadable, text)
    }

    /** For an exception that carries no message at all. */
    val UNKNOWN: String get() = say(Phrase.Words(R.string.failure_unknown))

    /**
     * [phrase] in the phone's language. Without the resources, which only a process that never
     * ran [fi.pocketsk.App] lacks, the placeholder's text or the resource's id stands in: a
     * failure is never itself made to fail.
     */
    private fun say(phrase: Phrase): String = when (phrase) {
        is Phrase.Message -> phrase.text
        is Phrase.Words -> {
            val r = resources
            when {
                r == null -> phrase.arg ?: "#${phrase.id}"
                phrase.arg == null -> r.getString(phrase.id)
                else -> r.getString(phrase.id, phrase.arg)
            }
        }
    }

    /** The host Android's resolver names in quotes: `Unable to resolve host "registry.npmjs.org": …`. */
    private fun host(message: String?): String? = message?.let { QUOTED.find(it)?.groupValues?.get(1) }

    private const val MAX_SAID = 200
    private val SPACES = Regex("\\s+")
    private val QUOTED = Regex("\"([^\"]+)\"")
    private val NPM_CODE = Regex("""^npm (?:error|ERR!) code ([A-Z][A-Z0-9_]+)\b""")
    private val NO_SPACE = Regex("""^npm .*\bENOSPC\b""")

    /** OpenSSL's names, as Node gives them, for a certificate that is not the registry's own or not of now. */
    private val UNTRUSTED = setOf(
        "CERT_NOT_YET_VALID", "CERT_HAS_EXPIRED", "ERR_TLS_CERT_ALTNAME_INVALID", "SELF_SIGNED_CERT_IN_CHAIN",
        "DEPTH_ZERO_SELF_SIGNED_CERT", "UNABLE_TO_GET_ISSUER_CERT_LOCALLY", "UNABLE_TO_VERIFY_LEAF_SIGNATURE",
    )
}
