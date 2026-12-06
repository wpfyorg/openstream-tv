package tv.own.owntv.providers

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProviderIdTest {

    @Test
    fun `every provider has a unique wire id`() {
        val ids = ProviderId.entries.map { it.wireId }
        assertEquals(ProviderId.entries.size, ids.toSet().size)
        assertEquals(
            listOf(
                "jiotv",
                "jiotv_plus",
                "fastway",
                "airtel_xstream",
                "tata_play",
                "playbox_tv",
                "vzy",
                "iptv_org",
            ),
            ids,
        )
    }

    @Test
    fun `wire ids round trip`() {
        ProviderId.entries.forEach { assertEquals(it, ProviderId.fromWireId(it.wireId)) }
        assertNull(ProviderId.fromWireId("not_a_provider"))
        assertNull(ProviderId.fromWireId(""))
    }

    @Test
    fun `login capabilities mirror each provider's upstream flow`() {
        listOf(ProviderId.JIOTV, ProviderId.JIOTV_PLUS, ProviderId.AIRTEL_XSTREAM, ProviderId.PLAYBOX_TV)
            .forEach { provider ->
                assertTrue(provider.wireId, provider.loginCapabilities.supports(ProviderLoginMethod.OTP))
                assertFalse(
                    provider.wireId,
                    provider.loginCapabilities.supports(ProviderLoginMethod.PASSWORD),
                )
                assertFalse(provider.wireId, provider.loginCapabilities.supports(ProviderLoginMethod.GUEST))
            }
        assertTrue(ProviderId.FASTWAY.loginCapabilities.supports(ProviderLoginMethod.PASSWORD))
        assertFalse(ProviderId.FASTWAY.loginCapabilities.supports(ProviderLoginMethod.OTP))
        assertTrue(ProviderId.VZY.loginCapabilities.supports(ProviderLoginMethod.GUEST))
        assertFalse(ProviderId.VZY.loginCapabilities.supports(ProviderLoginMethod.OTP))
        assertFalse(ProviderId.VZY.loginCapabilities.supports(ProviderLoginMethod.PASSWORD))
        assertTrue(ProviderId.IPTV_ORG.loginCapabilities.supports(ProviderLoginMethod.GUEST))
        assertFalse(ProviderId.IPTV_ORG.loginCapabilities.supports(ProviderLoginMethod.OTP))
        assertFalse(ProviderId.IPTV_ORG.loginCapabilities.supports(ProviderLoginMethod.PASSWORD))
    }

    @Test
    fun `only Tata Play requires an account selection`() {
        assertTrue(ProviderId.TATA_PLAY.loginCapabilities.requiresAccountSelection)
        ProviderId.entries
            .filter { it != ProviderId.TATA_PLAY }
            .forEach { assertFalse(it.wireId, it.loginCapabilities.requiresAccountSelection) }
    }

    @Test
    fun `capabilities always list at least one method`() {
        ProviderId.entries.forEach {
            assertTrue(it.loginCapabilities.methods.isNotEmpty())
        }
    }

    @Test
    fun `an account without an id is rejected`() {
        try {
            ProviderAccount(" ")
            org.junit.Assert.fail("blank account id must be rejected")
        } catch (expected: IllegalArgumentException) {
        }
    }
}
