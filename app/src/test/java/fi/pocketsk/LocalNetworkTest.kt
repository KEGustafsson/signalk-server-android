package fi.pocketsk

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalNetworkTest {
    private val android16 = 36
    private val android17 = 37

    @Test
    fun enforcedFromAndroid17() {
        assertEquals("CINNAMON_BUN is API 37", 37, android.os.Build.VERSION_CODES.CINNAMON_BUN)
        assertEquals(android.Manifest.permission.ACCESS_LOCAL_NETWORK, LocalNetwork.PERMISSION)
        assertFalse(LocalNetwork.forServer(android16, lanAccess = true))
    }

    @Test
    fun aServerOthersReachNeedsItALoopbackOnlyOneDoesNot() {
        assertTrue(LocalNetwork.forServer(android17, lanAccess = true))
        assertFalse(LocalNetwork.forServer(android17, lanAccess = false))
    }

    @Test
    fun aSearchWaitsForThePermission() {
        assertFalse("Android 17 would open its device picker over the app", LocalNetwork.maySearch(allowed = false))
        assertTrue(LocalNetwork.maySearch(allowed = true))
        assertTrue("before Android 17", LocalNetwork.maySearch(allowed = null))
    }

    @Test
    fun refusedNobodyElseIsLetIn() {
        assertTrue(LocalNetwork.letsIn(lan = true, allowed = true))
        assertFalse(LocalNetwork.letsIn(lan = true, allowed = false))
        assertTrue("before Android 17", LocalNetwork.letsIn(lan = true, allowed = null))
        assertFalse(LocalNetwork.letsIn(lan = false, allowed = true))
    }
}
