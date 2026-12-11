package tv.own.owntv.providers.sync

import org.junit.Assert.assertEquals
import org.junit.Test
import tv.own.owntv.providers.ProviderId
import tv.own.owntv.providers.catalog.ProviderChannel

class ProviderChannelNumberingTest {
    private val feed = listOf(
        ProviderChannel("900", "Zulu", category = "News"),
        ProviderChannel("33", "Alpha", category = "Music"),
        ProviderChannel("410", "Delta", category = "News"),
    )

    private fun project(channels: List<ProviderChannel>) =
        providerChannels(7, ProviderId.JIOTV, channels, emptyMap())

    @Test fun `a wholly unnumbered carrier lineup is dialled by one-based feed position not name folder or id`() {
        val rows = project(feed)
        assertEquals(listOf(1, 2, 3), rows.map { it.number })
        assertEquals("33", rows.single { it.number == 2 }.remoteId)
        assertEquals(listOf(1, 3), rows.filterNot { it.remoteId == "33" }.map { it.number })
        assertEquals(rows.map { it.number }, project(feed).map { it.number })
    }

    @Test fun `a single official number replaces derived numbers without filling provider gaps`() {
        val sparse = listOf(feed[0], feed[1].copy(number = 101), feed[2])
        assertEquals(listOf(null, 101, null), project(sparse).map { it.number })
    }

    @Test fun `duplicate official numbers remain ambiguous rather than selecting a row by name or position`() {
        val rows = project(listOf(feed[0].copy(number = 807), feed[1].copy(number = 34), feed[2].copy(number = 807)))
        assertEquals(listOf("900", "410"), rows.filter { it.number == 807 }.map { it.remoteId })
        assertEquals("33", rows.single { it.number == 34 }.remoteId)
    }
}
