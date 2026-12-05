package tv.own.owntv.providers.iptvorg

import java.io.IOException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.providers.ProviderCredentials
import tv.own.owntv.providers.ProviderId
import tv.own.owntv.providers.ProviderSession
import tv.own.owntv.providers.playback.NativePlayback
import tv.own.owntv.providers.playback.PlaybackFailure
import tv.own.owntv.providers.playback.PlaybackProtocol
import tv.own.owntv.providers.playback.PlaybackResolutionException

/**
 * Offline resolution tests. The fake catalogue stands in for the feed reader, so no socket, DNS
 * lookup or manifest probe is involved.
 */
class IptvOrgPlaybackSourceTest {

    private class FakeCatalog(
        initial: List<IptvOrgCatalogEntry>,
        private val refreshed: List<IptvOrgCatalogEntry> = initial,
        private val failRefresh: Boolean = false,
    ) : IptvOrgCatalog {
        private var cache = initial
        var refreshes = 0
        var cachedReads = 0

        override suspend fun entries(forceRefresh: Boolean): List<IptvOrgCatalogEntry> {
            if (!forceRefresh) {
                cachedReads++
                return cache
            }
            refreshes++
            if (failRefresh) throw IOException("synthetic feed failure")
            cache = refreshed
            return cache
        }
    }

    private fun entries(): List<IptvOrgCatalogEntry> = IptvOrgM3u.parse(
        sequenceOf(
            "#EXTM3U",
            "#EXTINF:-1 tvg-id=\"News.uk\" group-title=\"News\",News",
            "https://cdn.example.com/live/news.m3u8",
            "#EXTINF:-1 tvg-id=\"Movie.us\" group-title=\"Movies\",Movie",
            "https://cdn.example.com/live/movie.mpd",
        ),
    )

    private fun session(provider: ProviderId = ProviderId.IPTV_ORG) = ProviderSession(
        provider = provider,
        credentials = ProviderCredentials.empty(),
        issuedAtEpochMillis = 1,
    )

    private suspend fun failureOf(block: suspend () -> NativePlayback): PlaybackFailure {
        try {
            block()
        } catch (failure: PlaybackResolutionException) {
            return failure.reason
        }
        throw AssertionError("expected PlaybackResolutionException")
    }

    @Test
    fun `resolves an HLS entry without credentials or headers`() = runBlocking {
        val catalog = FakeCatalog(entries())
        val source = IptvOrgPlaybackSource(catalog)
        val news = catalog.entries(false).first()

        val playback = source.resolve(session(), news.channel.id)

        assertEquals("https://cdn.example.com/live/news.m3u8", playback.manifestUrl.toString())
        assertEquals(PlaybackProtocol.HLS, playback.protocol)
        assertTrue(playback.headers.isEmpty())
        assertNull(playback.key)
        assertNull(playback.drm)
    }

    @Test
    fun `resolves a DASH entry`() = runBlocking {
        val catalog = FakeCatalog(entries())
        val source = IptvOrgPlaybackSource(catalog)
        val movie = catalog.entries(false).last()

        val playback = source.resolve(session(), movie.channel.id)

        assertEquals("https://cdn.example.com/live/movie.mpd", playback.manifestUrl.toString())
        assertEquals(PlaybackProtocol.DASH, playback.protocol)
    }

    @Test
    fun `credentials on the session are never forwarded to a public manifest`() = runBlocking {
        val catalog = FakeCatalog(entries())
        val source = IptvOrgPlaybackSource(catalog)
        val news = catalog.entries(false).first()
        val credentialed = ProviderSession(
            provider = ProviderId.IPTV_ORG,
            credentials = ProviderCredentials.of(mapOf("token" to "synthetic-secret")),
            issuedAtEpochMillis = 1,
        )

        val playback = source.resolve(credentialed, news.channel.id)

        assertTrue(playback.headers.isEmpty())
        assertTrue(playback.toString().contains("headers=0"))
        assertTrue(!playback.toString().contains("synthetic-secret"))
    }

    @Test
    fun `a channel missing from the cache triggers one bounded catalogue refresh`() = runBlocking {
        val catalog = FakeCatalog(
            initial = emptyList(),
            refreshed = entries(),
        )
        val source = IptvOrgPlaybackSource(catalog)
        val newsId = entries().first().channel.id

        val playback = source.resolve(session(), newsId)

        assertEquals("https://cdn.example.com/live/news.m3u8", playback.manifestUrl.toString())
        assertEquals(1, catalog.refreshes)
    }

    @Test
    fun `an unknown channel is unavailable after one refresh`() = runBlocking {
        val catalog = FakeCatalog(entries())
        val source = IptvOrgPlaybackSource(catalog)

        val reason = failureOf { source.resolve(session(), "iptvorg_not_a_channel") }

        assertEquals(PlaybackFailure.UNAVAILABLE, reason)
        assertEquals(1, catalog.refreshes)
    }

    @Test
    fun `a failed catalogue refresh is reported as unavailable`() = runBlocking {
        val catalog = FakeCatalog(emptyList(), failRefresh = true)
        val source = IptvOrgPlaybackSource(catalog)

        val reason = failureOf { source.resolve(session(), "iptvorg_any") }

        assertEquals(PlaybackFailure.UNAVAILABLE, reason)
        assertEquals(1, catalog.refreshes)
    }

    @Test
    fun `a session for another provider is refused before catalogue access`() = runBlocking {
        val catalog = FakeCatalog(entries())
        val source = IptvOrgPlaybackSource(catalog)

        val reason = failureOf { source.resolve(session(ProviderId.VZY), "iptvorg_any") }

        assertEquals(PlaybackFailure.UNAVAILABLE, reason)
        assertEquals(0, catalog.cachedReads)
        assertEquals(0, catalog.refreshes)
    }
}
