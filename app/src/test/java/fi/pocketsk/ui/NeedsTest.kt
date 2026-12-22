package fi.pocketsk.ui

import fi.pocketsk.ui.Needs.Input
import fi.pocketsk.ui.Needs.Need
import fi.pocketsk.ui.Needs.Row
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NeedsTest {

    @Test
    fun aServerWithNothingWrongNeedsNothing() {
        assertEquals(emptyList<Need>(), Needs.list(Input()))
    }

    @Test
    fun troubleComesBeforeWhatIsOnOffer() {
        val all = Input(
            serverFailed = true,
            permissionsMissing = true,
            gpsRestart = true,
            usbWaiting = true,
            cardMissing = true,
            mainServerTrouble = true,
            missingBuilds = true,
            batteryRestricted = true,
            passageNeedsOverlay = true,
            serverUpdate = true,
            appUpdate = true,
            inboxFiles = 3,
        )
        assertEquals(
            listOf(
                Need.SERVER_FAILED, Need.PERMISSIONS, Need.GPS_RESTART, Need.USB_PERMISSION, Need.CARD_MISSING,
                Need.MAIN_SERVER, Need.MISSING_BUILDS, Need.BATTERY, Need.PASSAGE_OVERLAY, Need.SERVER_UPDATE,
                Need.APP_UPDATE, Need.INBOX,
            ),
            Needs.list(all),
        )
    }

    @Test
    fun nothingThatStartsAnotherJobIsOfferedWhileOneRuns() {
        val busy = Input(idle = false, serverFailed = true, serverUpdate = true, inboxFiles = 2, appUpdate = true)
        // Not even the app's own update, whose installer replaces the process running the job.
        assertEquals(emptyList<Need>(), Needs.list(busy))
    }

    @Test
    fun withNoServerInstalledOnlyTheInstallIsAskedForOfTheServer() {
        val none = Input(serverInstalled = false, serverFailed = true, serverUpdate = true, batteryRestricted = true)
        assertEquals(listOf(Need.NO_SERVER), Needs.list(none))
    }

    @Test
    fun aRowIsMarkedExactlyWhenItsTabHasTheNeed() {
        // A server that failed during an install: no dot, so its Log row is not red either.
        val installing = Needs.list(Input(idle = false, serverFailed = true))
        assertFalse(Needs.alert(installing, Row.LOG))
        val failed = Needs.list(Input(serverFailed = true))
        assertTrue(Needs.alert(failed, Row.LOG))
        // A restricted battery with no server installed: no dot, and the Permissions row agrees.
        val noServer = Needs.list(Input(serverInstalled = false, batteryRestricted = true))
        assertFalse(Needs.alert(noServer, Row.PERMISSIONS))
        assertTrue(Needs.alert(noServer, Row.VERSIONS))
        assertTrue(Needs.alert(Needs.list(Input(batteryRestricted = true)), Row.PERMISSIONS))
    }

    @Test
    fun anOfferMarksItsRowAsAnOfferAndTroubleAsTrouble() {
        val both = Needs.list(Input(cardMissing = true, inboxFiles = 1))
        assertTrue(Needs.alert(both, Row.DATA))
        assertTrue(Needs.offered(both, Row.DATA))
        val inbox = Needs.list(Input(inboxFiles = 1))
        assertFalse(Needs.alert(inbox, Row.DATA))
        assertTrue(Needs.offered(inbox, Row.DATA))
        val update = Needs.list(Input(serverUpdate = true, appUpdate = true))
        assertTrue(Needs.offered(update, Row.VERSIONS))
        assertTrue(Needs.offered(update, Row.APP_UPDATE))
        assertFalse(Needs.alert(update, Row.VERSIONS))
        // Offered only while nothing runs, like the dot.
        assertFalse(Needs.offered(Needs.list(Input(idle = false, inboxFiles = 1)), Row.DATA))
    }

    @Test
    fun everyNeedIsTroubleOrAnOffer() {
        val offers = Need.entries.filter { it.offer }.toSet()
        assertEquals(setOf(Need.SERVER_UPDATE, Need.APP_UPDATE, Need.INBOX), offers)
    }

    @Test
    fun theMissingGrantsAreCountedWhereTheyApply() {
        assertEquals(0, Needs.permissionsToAllow(null, null, location = true, fullScreen = null, batteryUnrestricted = true))
        assertEquals(2, Needs.permissionsToAllow(false, true, location = false, fullScreen = true, batteryUnrestricted = true))
        assertEquals(5, Needs.permissionsToAllow(false, false, location = false, fullScreen = false, batteryUnrestricted = false))
    }
}
