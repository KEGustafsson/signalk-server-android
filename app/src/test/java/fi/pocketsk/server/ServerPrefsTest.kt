package fi.pocketsk.server

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ServerPrefsTest {
    @Test
    fun aServerRunsUntilItIsStoppedOrThePhoneRestartsWithoutIt() {
        assertTrue(ServerPrefs.runs(started = true, inBoot = 41, boot = 41))
        assertFalse(ServerPrefs.runs(started = false, inBoot = 41, boot = 41))
        assertFalse("an update of the app must not start it now", ServerPrefs.runs(started = true, inBoot = 41, boot = 42))
        assertTrue("this very update must", ServerPrefs.runs(started = true, inBoot = null, boot = 41))
    }
}
