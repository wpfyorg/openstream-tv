package tv.own.owntv.providers

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProviderSessionCodecTest {

    private fun session(
        provider: ProviderId = ProviderId.JIOTV,
        account: ProviderAccount? = null,
        issuedAt: Long = 1_000,
        expiresAt: Long? = null,
    ) = ProviderSession(
        provider = provider,
        credentials = ProviderCredentials.of(
            mapOf("accessToken" to "token-${provider.wireId}", "deviceId" to "device-1"),
        ),
        account = account,
        issuedAtEpochMillis = issuedAt,
        expiresAtEpochMillis = expiresAt,
    )

    @Test
    fun `a snapshot round trips every field`() {
        val snapshot = ProviderSessionSnapshot(
            activeProvider = ProviderId.TATA_PLAY,
            sessions = mapOf(
                ProviderId.JIOTV to session(),
                ProviderId.TATA_PLAY to session(
                    provider = ProviderId.TATA_PLAY,
                    account = ProviderAccount("sub-7", "Living room"),
                    expiresAt = 9_000,
                ),
            ),
        )

        val decoded = ProviderSessionCodec.decode(ProviderSessionCodec.encode(snapshot))

        assertEquals(snapshot, decoded)
        assertEquals(ProviderId.TATA_PLAY, decoded.activeProvider)
        assertEquals("Living room", decoded.sessions.getValue(ProviderId.TATA_PLAY).account?.label)
        assertEquals(9_000L, decoded.sessions.getValue(ProviderId.TATA_PLAY).expiresAtEpochMillis)
        assertNull(decoded.sessions.getValue(ProviderId.JIOTV).account)
    }

    @Test
    fun `encoding is deterministic and provider ordered`() {
        val snapshot = ProviderSessionSnapshot(
            activeProvider = ProviderId.JIOTV,
            sessions = mapOf(
                ProviderId.VZY to session(ProviderId.VZY),
                ProviderId.JIOTV to session(ProviderId.JIOTV),
            ),
        )
        val first = ProviderSessionCodec.encode(snapshot)
        val second = ProviderSessionCodec.encode(snapshot)
        assertEquals(first, second)
        assertFalse(first.indexOf("jiotv") > first.indexOf("vzy"))
    }

    @Test
    fun `an accountless iptv-org guest session round trips`() {
        val session = ProviderSession(
            provider = ProviderId.IPTV_ORG,
            credentials = ProviderCredentials.empty(),
            issuedAtEpochMillis = 1_000,
        )
        val snapshot = ProviderSessionSnapshot(
            activeProvider = ProviderId.IPTV_ORG,
            sessions = mapOf(ProviderId.IPTV_ORG to session),
        )

        val decoded = ProviderSessionCodec.decode(ProviderSessionCodec.encode(snapshot))

        assertEquals(snapshot, decoded)
        assertTrue(decoded.sessions.getValue(ProviderId.IPTV_ORG).credentials.isEmpty)
        assertNull(decoded.sessions.getValue(ProviderId.IPTV_ORG).expiresAtEpochMillis)
    }

    @Test
    fun `an empty snapshot round trips`() {
        val decoded = ProviderSessionCodec.decode(ProviderSessionCodec.encode(ProviderSessionSnapshot()))
        assertEquals(ProviderSessionSnapshot(), decoded)
    }

    @Test
    fun `malformed json is rejected`() {
        assertFailure(SessionCodecFailure.MALFORMED_JSON) {
            ProviderSessionCodec.decode("{not json")
        }
    }

    @Test
    fun `an unsupported format version is rejected`() {
        assertFailure(SessionCodecFailure.UNSUPPORTED_VERSION) {
            ProviderSessionCodec.decode("""{"version":2,"activeProvider":null,"sessions":[]}""")
        }
        assertFailure(SessionCodecFailure.UNSUPPORTED_VERSION) {
            ProviderSessionCodec.decode("""{"activeProvider":null,"sessions":[]}""")
        }
    }

    @Test
    fun `an unknown provider is rejected`() {
        assertFailure(SessionCodecFailure.UNKNOWN_PROVIDER) {
            ProviderSessionCodec.decode(
                """{"version":1,"activeProvider":null,"sessions":[
                    {"provider":"not_real","credentials":{},"issuedAtEpochMillis":0}
                ]}""",
            )
        }
    }

    @Test
    fun `an unknown active provider is rejected`() {
        assertFailure(SessionCodecFailure.UNKNOWN_PROVIDER) {
            ProviderSessionCodec.decode("""{"version":1,"activeProvider":"not_real","sessions":[]}""")
        }
    }

    @Test
    fun `a duplicated provider is rejected`() {
        assertFailure(SessionCodecFailure.DUPLICATE_SESSION) {
            ProviderSessionCodec.decode(
                """{"version":1,"activeProvider":null,"sessions":[
                    {"provider":"jiotv","credentials":{},"issuedAtEpochMillis":0},
                    {"provider":"jiotv","credentials":{},"issuedAtEpochMillis":0}
                ]}""",
            )
        }
    }

    @Test
    fun `an active provider without a session is rejected`() {
        assertFailure(SessionCodecFailure.ACTIVE_PROVIDER_WITHOUT_SESSION) {
            ProviderSessionCodec.decode("""{"version":1,"activeProvider":"jiotv","sessions":[]}""")
        }
    }

    @Test
    fun `a session without credentials is rejected`() {
        assertFailure(SessionCodecFailure.MALFORMED_JSON) {
            ProviderSessionCodec.decode(
                """{"version":1,"activeProvider":null,"sessions":[
                    {"provider":"jiotv","issuedAtEpochMillis":0}
                ]}""",
            )
        }
    }

    @Test
    fun `a non-string credential value is rejected`() {
        assertFailure(SessionCodecFailure.INVALID_SESSION) {
            ProviderSessionCodec.decode(
                """{"version":1,"activeProvider":null,"sessions":[
                    {"provider":"jiotv","credentials":{"token":42},"issuedAtEpochMillis":0}
                ]}""",
            )
        }
    }

    @Test
    fun `an account without an id is rejected`() {
        assertFailure(SessionCodecFailure.INVALID_SESSION) {
            ProviderSessionCodec.decode(
                """{"version":1,"activeProvider":null,"sessions":[
                    {"provider":"tata_play","credentials":{},"account":{"id":""},"issuedAtEpochMillis":0}
                ]}""",
            )
        }
    }

    @Test
    fun `a session that expires before it was issued is rejected`() {
        assertFailure(SessionCodecFailure.INVALID_SESSION) {
            ProviderSessionCodec.decode(
                """{"version":1,"activeProvider":null,"sessions":[
                    {"provider":"jiotv","credentials":{},"issuedAtEpochMillis":2000,"expiresAtEpochMillis":1999}
                ]}""",
            )
        }
    }

    private fun assertFailure(expected: SessionCodecFailure, block: () -> Unit) {
        try {
            block()
            org.junit.Assert.fail("expected $expected")
        } catch (actual: SessionCodecException) {
            assertEquals(expected, actual.failure)
        }
    }
}
