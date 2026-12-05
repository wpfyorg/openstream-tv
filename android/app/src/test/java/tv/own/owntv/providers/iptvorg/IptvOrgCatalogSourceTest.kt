package tv.own.owntv.providers.iptvorg

import java.io.IOException
import java.time.LocalDate
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.providers.ProviderCredentials
import tv.own.owntv.providers.ProviderId
import tv.own.owntv.providers.ProviderSession

class IptvOrgCatalogSourceTest {

    private class FakeCatalog(private val entries: List<IptvOrgCatalogEntry>) : IptvOrgCatalog {
        var refreshes = 0

        override suspend fun entries(forceRefresh: Boolean): List<IptvOrgCatalogEntry> {
            if (forceRefresh) refreshes++
            return entries
        }
    }

    private fun session(provider: ProviderId = ProviderId.IPTV_ORG) = ProviderSession(
        provider = provider,
        credentials = ProviderCredentials.empty(),
        issuedAtEpochMillis = 1,
    )

    private fun entries(): List<IptvOrgCatalogEntry> = IptvOrgM3u.parse(
        sequenceOf(
            "#EXTM3U",
            "#EXTINF:-1 tvg-id=\"News.uk\" group-title=\"News\",News",
            "https://cdn.example.com/live/news.m3u8",
        ),
    )

    @Test
    fun `channels forces one feed refresh and maps the stable catalogue`() = runBlocking {
        val catalog = FakeCatalog(entries())
        val source = IptvOrgCatalogSource(catalog)

        val channels = source.channels(session())

        assertEquals(1, catalog.refreshes)
        assertEquals(1, channels.size)
        assertTrue(channels.single().id.startsWith("iptvorg_"))
        assertEquals("News", channels.single().name)
        assertNull(channels.single().guideId)
    }

    @Test
    fun `guide reports no guide support instead of an empty schedule`() = runBlocking {
        val source = IptvOrgCatalogSource(FakeCatalog(entries()))

        val guide = source.guide(session(), emptyList(), LocalDate.of(2026, 12, 5))

        assertNull(guide)
    }

    @Test
    fun `an empty feed fails the sync instead of replacing the projected rows`() = runBlocking {
        val source = IptvOrgCatalogSource(FakeCatalog(emptyList()))

        try {
            source.channels(session())
            org.junit.Assert.fail("expected an empty catalogue to be rejected")
        } catch (_: IOException) {
        }
    }

    @Test
    fun `a session for another provider is rejected`() = runBlocking {
        val source = IptvOrgCatalogSource(FakeCatalog(entries()))

        try {
            source.channels(session(ProviderId.VZY))
            org.junit.Assert.fail("expected a provider mismatch to be rejected")
        } catch (_: IOException) {
        }
    }
}
