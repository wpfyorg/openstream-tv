package tv.own.owntv.providers.iptvorg

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.providers.ProviderId
import tv.own.owntv.providers.ProviderLoginResult

class IptvOrgAdapterTest {

    @Test
    fun `guest sign-in returns an accountless open-ended session`() = runBlocking {
        val adapter = IptvOrgAdapter(clock = { 4_200L })

        val result = adapter.signInAnonymously() as ProviderLoginResult.Authenticated
        val session = result.session

        assertEquals(ProviderId.IPTV_ORG, session.provider)
        assertTrue(session.credentials.isEmpty)
        assertNull(session.account)
        assertEquals(4_200L, session.issuedAtEpochMillis)
        assertNull(session.expiresAtEpochMillis)
        assertTrue(session.credentials.asMap().isEmpty())
    }
}
