package tv.own.owntv.providers

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The active-provider generation is what lets catalogue consumers tell an actual switch or
 * reauthentication from a state emission that changed nothing relevant (for example a pending-login
 * edit). A -> B -> A must not look like "still A" to them.
 */
class ProviderSessionRevisionTest {

    private class FakeRepository : ProviderSessionRepository {
        private var stored: ProviderSessionSnapshot? = null

        override fun read(): ProviderSessionRead =
            stored?.let { ProviderSessionRead.Loaded(it) } ?: ProviderSessionRead.Empty

        override fun write(snapshot: ProviderSessionSnapshot): ProviderSessionWrite {
            stored = snapshot
            return ProviderSessionWrite.Written
        }
    }

    private fun session(provider: ProviderId, issuedAt: Long = 1_000): ProviderSession =
        ProviderSession(
            provider = provider,
            credentials = ProviderCredentials.empty(),
            issuedAtEpochMillis = issuedAt,
        )

    private fun manager() = ProviderSessionManager(FakeRepository(), Dispatchers.Unconfined)

    @Test
    fun `revision advances only when the effective active session changes`() = runBlocking {
        val manager = manager()
        manager.storeSession(session(ProviderId.JIOTV), makeActive = true)
        val initial = manager.state.value.revision

        // An inactive provider's session, and a pending login, do not affect the active catalogue.
        manager.storeSession(session(ProviderId.FASTWAY))
        assertEquals(initial, manager.state.value.revision)
        manager.beginLogin(ProviderId.TATA_PLAY, ProviderLoginMethod.OTP)
        assertEquals(initial, manager.state.value.revision)

        manager.switchActive(ProviderId.FASTWAY)
        val afterSwitch = manager.state.value.revision
        assertTrue("switch must advance the generation", afterSwitch > initial)

        manager.switchActive(ProviderId.JIOTV)
        val afterReturn = manager.state.value.revision
        assertTrue("A -> B -> A must still advance", afterReturn > afterSwitch)

        manager.storeSession(session(ProviderId.JIOTV, issuedAt = 2_000), makeActive = true)
        val afterReauth = manager.state.value.revision
        assertTrue("reauthentication must advance the generation", afterReauth > afterReturn)

        manager.logout(ProviderId.FASTWAY)
        assertEquals("inactive logout changes no active session", afterReauth, manager.state.value.revision)

        manager.logout(ProviderId.JIOTV)
        assertTrue("active logout must advance the generation", manager.state.value.revision > afterReauth)
    }

    @Test
    fun `active session snapshot carries the matching generation atomically`() = runBlocking {
        val manager = manager()
        manager.storeSession(session(ProviderId.JIOTV), makeActive = true)
        val snapshot = manager.activeProviderSession()

        assertEquals(ProviderId.JIOTV, snapshot?.provider)
        assertEquals(manager.state.value.revision, snapshot?.revision)
        assertEquals(ProviderId.JIOTV, snapshot?.session?.provider)

        manager.logout(ProviderId.JIOTV)

        assertNull(manager.activeProviderSession())
    }

    @Test
    fun `guarded publication runs only for the live active revision`() = runBlocking {
        val manager = manager()
        manager.storeSession(session(ProviderId.JIOTV), makeActive = true)
        manager.storeSession(session(ProviderId.FASTWAY))
        var published = 0

        val jioRevision = manager.state.value.revision
        manager.publishIfActiveSession(ProviderId.JIOTV, jioRevision) { published++ }
        assertEquals("the live session publishes", 1, published)

        manager.switchActive(ProviderId.FASTWAY)
        assertEquals(ProviderId.FASTWAY, manager.state.value.activeProvider)
        manager.publishIfActiveSession(ProviderId.JIOTV, jioRevision) { published++ }
        assertEquals("a superseded provider cannot publish", 1, published)

        // A -> B -> A keeps the provider id but not the generation, so the old result stays out.
        val fastwayRevision = manager.state.value.revision
        manager.switchActive(ProviderId.JIOTV)
        val returnedRevision = manager.state.value.revision
        manager.publishIfActiveSession(ProviderId.JIOTV, fastwayRevision) { published++ }
        assertEquals("a stale generation cannot publish after A -> B -> A", 1, published)

        manager.publishIfActiveSession(ProviderId.JIOTV, returnedRevision) { published++ }
        assertEquals("the returned session publishes", 2, published)
    }
}
