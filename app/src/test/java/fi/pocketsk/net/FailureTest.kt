package fi.pocketsk.net

import fi.pocketsk.R
import fi.pocketsk.net.Failure.Phrase
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.FileNotFoundException
import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLHandshakeException

class FailureTest {

    @Test
    fun anUnknownHostIsNamedAndTheInternetSuspected() {
        val e = UnknownHostException("Unable to resolve host \"registry.npmjs.org\": No address associated with hostname")
        assertEquals(Phrase.Words(R.string.failure_host_unknown, "registry.npmjs.org"), Failure.phrase(e))
        assertEquals(Phrase.Words(R.string.failure_name_unknown), Failure.phrase(UnknownHostException()))
    }

    @Test
    fun theDailyNetworkFailuresGetASentence() {
        assertEquals(Phrase.Words(R.string.failure_timeout), Failure.phrase(SocketTimeoutException("timeout")))
        assertEquals(Phrase.Words(R.string.failure_connect), Failure.phrase(ConnectException("failed to connect to /192.168.1.9 (port 3000): ECONNREFUSED")))
        assertEquals(Phrase.Words(R.string.failure_connect), Failure.phrase(NoRouteToHostException("No route to host")))
        assertEquals(Phrase.Words(R.string.failure_tls), Failure.phrase(SSLHandshakeException("Chain validation failed")))
    }

    @Test
    fun anythingElseKeepsItsMessageWithoutTheClassName() {
        assertEquals(Phrase.Message("npm view gave no version list"), Failure.phrase(IOException("npm view gave no version list")))
        assertEquals(Phrase.Words(R.string.failure_file_named, "/x/y (Permission denied)"), Failure.phrase(FileNotFoundException("/x/y (Permission denied)")))
        assertEquals(Phrase.Words(R.string.failure_file), Failure.phrase(FileNotFoundException()))
        assertEquals(Phrase.Words(R.string.failure_unknown), Failure.phrase(IllegalStateException()))
        assertEquals(Phrase.Words(R.string.failure_unknown), Failure.phrase(IOException(" ")))
    }

    @Test
    fun aMessageIsSaidAsItCame() {
        // Needs no resources: the words are the exception's own.
        assertEquals("npm view gave no version list", Failure.text(IOException("npm view gave no version list")))
    }

    @Test
    fun anAnswerOfNpmsThatCannotBeReadIsShown() {
        assertEquals(Phrase.Words(R.string.failure_npm_unreadable, "WARNING: linker"), Failure.npmUnreadablePhrase(" WARNING: linker\n"))
        assertEquals(Phrase.Words(R.string.failure_npm_unreadable, "[ \"2.38.0\","), Failure.npmUnreadablePhrase("[\n  \"2.38.0\",\n"))
        assertEquals(200, (Failure.npmUnreadablePhrase("x".repeat(1000)) as Phrase.Words).arg?.length)
        for (nothing in listOf("", " \n")) assertEquals(Phrase.Words(R.string.failure_npm_silent), Failure.npmUnreadablePhrase(nothing))
    }

    @Test
    fun npmsErrorCodeSaysWhatHappened() {
        val offline = Phrase.Words(R.string.failure_npm_offline)
        assertEquals(offline, Failure.npmPhrase("npm error code ENOTFOUND"))
        assertEquals(offline, Failure.npmPhrase("npm ERR! code EAI_AGAIN"))
        assertEquals(Phrase.Words(R.string.failure_npm_no_answer), Failure.npmPhrase("npm error code ETIMEDOUT"))
        assertEquals(Phrase.Words(R.string.failure_npm_no_route), Failure.npmPhrase("npm error code ENETUNREACH"))
        assertEquals(Phrase.Words(R.string.failure_npm_no_space), Failure.npmPhrase("npm error code ENOSPC"))
        assertEquals(Phrase.Words(R.string.failure_npm_no_space), Failure.npmPhrase("npm warn tar TAR_ENTRY_ERROR ENOSPC: no space left on device, write"))
        for (code in listOf("CERT_NOT_YET_VALID", "CERT_HAS_EXPIRED", "ERR_TLS_CERT_ALTNAME_INVALID", "SELF_SIGNED_CERT_IN_CHAIN")) {
            assertEquals(Phrase.Words(R.string.failure_npm_untrusted), Failure.npmPhrase("npm error code $code"))
        }
        assertEquals(null, Failure.npmPhrase("npm error code E404"))
        assertEquals(null, Failure.npmPhrase("npm error errno ENOTFOUND"))
        assertEquals(null, Failure.npmPhrase("added 758 packages in 3m"))
    }
}
