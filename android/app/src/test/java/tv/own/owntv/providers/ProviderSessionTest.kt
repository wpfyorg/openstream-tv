package tv.own.owntv.providers

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProviderSessionTest {

    private val account = ProviderAccount("sub-42", label = "Sub 42")

    @Test
    fun `credentials never render their values`() {
        val credentials = ProviderCredentials.of(mapOf("accessToken" to "s3cr3t-token-value"))
        assertEquals("ProviderCredentials(1 entries)", credentials.toString())
        assertFalse(credentials.toString().contains("s3cr3t-token-value"))
        assertEquals("s3cr3t-token-value", credentials.value("accessToken"))
        assertNull(credentials.value("missing"))
    }

    @Test
    fun `asMap is a defensive copy`() {
        val credentials = ProviderCredentials.of(mapOf("token" to "t1"))
        val copy = credentials.asMap().toMutableMap()
        copy["token"] = "mutated"
        assertEquals("t1", credentials.value("token"))
        assertEquals("t1", credentials.asMap()["token"])
    }

    @Test
    fun `a blank credential key is rejected`() {
        try {
            ProviderCredentials.of(mapOf(" " to "t1"))
            org.junit.Assert.fail("blank credential key must be rejected")
        } catch (expected: IllegalArgumentException) {
        }
    }

    @Test
    fun `credentials with the same entries are equal`() {
        assertEquals(
            ProviderCredentials.of(mapOf("a" to "1", "b" to "2")),
            ProviderCredentials.of(mapOf("a" to "1", "b" to "2")),
        )
    }

    @Test
    fun `sessions never render credentials or account ids`() {
        val session = ProviderSession(
            provider = ProviderId.JIOTV,
            credentials = ProviderCredentials.of(mapOf("ssoToken" to "sso-secret", "uniqueId" to "acc-9")),
            account = account,
            issuedAtEpochMillis = 1_000,
            expiresAtEpochMillis = 2_000,
        )
        val rendered = session.toString()
        assertFalse(rendered.contains("sso-secret"))
        assertFalse(rendered.contains("acc-9"))
        assertFalse(rendered.contains("Sub 42"))
    }

    @Test
    fun `expiry uses the session's own timestamp`() {
        val session = ProviderSession(
            provider = ProviderId.JIOTV,
            credentials = ProviderCredentials.empty(),
            issuedAtEpochMillis = 1_000,
            expiresAtEpochMillis = 2_000,
        )
        assertFalse(session.isExpiredAt(1_999))
        assertTrue(session.isExpiredAt(2_000))
        val openEnded = ProviderSession(provider = ProviderId.VZY, credentials = ProviderCredentials.empty())
        assertFalse(openEnded.isExpiredAt(Long.MAX_VALUE))
    }

    @Test
    fun `a session expiring before it was issued is rejected`() {
        try {
            ProviderSession(
                provider = ProviderId.JIOTV,
                credentials = ProviderCredentials.empty(),
                issuedAtEpochMillis = 2_000,
                expiresAtEpochMillis = 1_999,
            )
            org.junit.Assert.fail("expiry before issuance must be rejected")
        } catch (expected: IllegalArgumentException) {
        }
    }

    @Test
    fun `a negative issuance time is rejected`() {
        try {
            ProviderSession(
                provider = ProviderId.JIOTV,
                credentials = ProviderCredentials.empty(),
                issuedAtEpochMillis = -1,
            )
            org.junit.Assert.fail("negative issuance must be rejected")
        } catch (expected: IllegalArgumentException) {
        }
    }

    @Test
    fun `the summary carries no credentials`() {
        val summary = ProviderSession(
            provider = ProviderId.FASTWAY,
            credentials = ProviderCredentials.of(mapOf("accessToken" to "fw-secret")),
            account = account,
            issuedAtEpochMillis = 5,
        ).summary()
        assertEquals(ProviderId.FASTWAY, summary.provider)
        assertEquals("Sub 42", summary.accountLabel)
        assertEquals(5L, summary.issuedAtEpochMillis)
        assertNull(summary.expiresAtEpochMillis)
    }

    @Test
    fun `a snapshot keeps the active provider pointing at a stored session`() {
        try {
            ProviderSessionSnapshot(
                activeProvider = ProviderId.JIOTV,
                sessions = mapOf(ProviderId.FASTWAY to ProviderSession(ProviderId.FASTWAY, ProviderCredentials.empty())),
            )
            org.junit.Assert.fail("an active provider without a session must be rejected")
        } catch (expected: IllegalArgumentException) {
        }
        try {
            ProviderSessionSnapshot(
                sessions = mapOf(ProviderId.JIOTV to ProviderSession(ProviderId.FASTWAY, ProviderCredentials.empty())),
            )
            org.junit.Assert.fail("a session stored under another provider must be rejected")
        } catch (expected: IllegalArgumentException) {
        }
    }

    @Test
    fun `a snapshot copies its sessions so later caller mutation cannot break the invariants`() {
        val sessions = mutableMapOf<ProviderId, ProviderSession>(
            ProviderId.JIOTV to ProviderSession(ProviderId.JIOTV, ProviderCredentials.empty()),
        )
        val snapshot = ProviderSessionSnapshot(activeProvider = ProviderId.JIOTV, sessions = sessions)

        sessions.clear()

        assertEquals(ProviderId.JIOTV, snapshot.activeProvider)
        assertTrue(snapshot.sessions.containsKey(ProviderId.JIOTV))
        assertEquals(ProviderId.JIOTV, snapshot.sessions.getValue(ProviderId.JIOTV).provider)
    }

    @Test(expected = UnsupportedOperationException::class)
    @Suppress("UNCHECKED_CAST")
    fun `a snapshot sessions map rejects mutation through a downcast`() {
        val snapshot = ProviderSessionSnapshot(
            activeProvider = ProviderId.JIOTV,
            sessions = mutableMapOf(
                ProviderId.JIOTV to ProviderSession(ProviderId.JIOTV, ProviderCredentials.empty()),
            ),
        )

        (snapshot.sessions as MutableMap<ProviderId, ProviderSession>).clear()
    }

    @Test
    fun `copy preserves the snapshot contract and equality`() {
        val snapshot = ProviderSessionSnapshot(
            activeProvider = ProviderId.JIOTV,
            sessions = mapOf(ProviderId.JIOTV to ProviderSession(ProviderId.JIOTV, ProviderCredentials.empty())),
        )

        assertEquals(snapshot, snapshot.copy(activeProvider = ProviderId.JIOTV))
        assertEquals(snapshot, ProviderSessionSnapshot(snapshot.activeProvider, snapshot.sessions))
    }
}
