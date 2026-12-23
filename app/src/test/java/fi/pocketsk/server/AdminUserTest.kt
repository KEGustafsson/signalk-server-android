package fi.pocketsk.server

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** Whether the server's own files say that it has its admin user. */
class AdminUserTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun exists(settings: String?, security: String?): Boolean {
        val dir = tmp.newFolder()
        settings?.let { File(dir, "settings.json").writeText(it) }
        security?.let { File(dir, "security.json").writeText(it) }
        return AdminUser.exists(dir)
    }

    private val on = """{"interfaces":{},"port":3000,"security":{"strategy":"./tokensecurity"}}"""
    private val admin = """{"allow_readonly":true,"expiration":"1d","users":[{"username":"skipper","type":"admin","password":"$2b$10${'$'}x"}],"devices":[],"acls":[]}"""

    @Test
    fun theFirstUserMadeInTheAdminUiIsOne() {
        assertTrue(exists(on, admin))
    }

    @Test
    fun aServerJustInstalledHasNone() {
        assertFalse(exists(null, null))
        assertFalse(exists("""{"interfaces":{},"port":3000}""", null))
        // Security on, and nobody to use it: whoever comes first is the admin.
        assertFalse(exists(on, """{"users":[]}"""))
        assertFalse(exists(on, """{"devices":[]}"""))
    }

    @Test
    fun securityTurnedOffAgainOpensItToAnyone() {
        assertFalse(exists("""{"port":3000,"security":{}}""", admin))
        assertFalse(exists("""{"port":3000}""", admin))
    }

    @Test
    fun aUserWhoMayNotChangeTheServerIsNoAdmin() {
        assertFalse(exists(on, """{"users":[{"username":"crew","type":"readonly"},{"username":"mate","type":"readwrite"}]}"""))
        assertTrue(exists(on, """{"users":[{"username":"crew","type":"readonly"},{"username":"skipper","type":"admin"}]}"""))
    }

    @Test
    fun filesThatCannotBeReadSayNothingOfOne() {
        assertFalse(exists("not JSON", admin))
        assertFalse(exists(on, """{"users":[{"type":"admin"}"""))
        assertFalse(exists("[]", admin))
        assertFalse(exists(on, """{"users":"admin"}"""))
    }

    @Test
    fun theServerStartsWithThePhoneOnceItHasOneOrWhenItsOwnerSaysSo() {
        fun starts(chose: Boolean? = null, fresh: Boolean = true, lan: Boolean = true, admin: Boolean = false) =
            AdminUser.startsWithPhone(chose, fresh, lan) { admin }
        assertFalse(starts())
        assertTrue(starts(admin = true))
        // Nobody else reaches it.
        assertTrue(starts(lan = false))
        assertTrue(starts(chose = true))
        assertFalse(starts(chose = false, admin = true, lan = false))
        // A phone set up before this waits for its owner to say so, as it did.
        assertFalse(starts(fresh = false, admin = true, lan = false))
        assertTrue(starts(chose = true, fresh = false))
    }
}
