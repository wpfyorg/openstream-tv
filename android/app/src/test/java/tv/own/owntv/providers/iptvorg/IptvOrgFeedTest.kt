package tv.own.owntv.providers.iptvorg

import java.io.IOException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.providers.ProviderCredentials
import tv.own.owntv.providers.ProviderId
import tv.own.owntv.providers.ProviderSession
import tv.own.owntv.providers.playback.PlaybackFailure
import tv.own.owntv.providers.playback.PlaybackResolutionException

/**
 * Offline feed-reader tests. An OkHttp interceptor supplies the response, so the fixed public URL
 * is never resolved and no socket is opened.
 */
class IptvOrgFeedTest {

    private class FakeFeed(
        var body: String,
        var contentType: String = "audio/x-mpegurl",
        var code: Int = 200,
    ) {
        var requests = 0
        var request: Request? = null

        val client: OkHttpClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                requests++
                request = chain.request()
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(code)
                    .message("synthetic")
                    .body(body.toResponseBody(contentType.toMediaType()))
                    .build()
            }
            .build()
    }

    private val body = """
        #EXTM3U
        #EXTINF:-1 tvg-id="News.uk" group-title="News",News
        https://cdn.example.com/live/news.m3u8
    """.trimIndent()

    @Test
    fun `reads the fixed public feed once and serves the cache afterwards`() = runBlocking {
        val fake = FakeFeed(body)
        val feed = IptvOrgFeed(fake.client)

        val first = feed.entries(forceRefresh = true)
        feed.publish(first)
        val cached = feed.entries(forceRefresh = false)

        assertEquals(1, first.size)
        assertEquals(first, cached)
        assertEquals(1, fake.requests)
        assertEquals("GET", fake.request?.method)
        assertNull(fake.request?.body)
        assertEquals(IptvOrgUrls.feedUrl.toString(), fake.request?.url?.toString())
        assertNull(fake.request?.header("Authorization"))
        assertNull(fake.request?.header("Cookie"))
    }

    @Test
    fun `a fetched snapshot stays out of cached lookups until the Room write commits`() = runBlocking {
        var now = 1_000L
        val fake = FakeFeed(body)
        val feed = IptvOrgFeed(fake.client, clock = { now }, freshForMillis = 1L)
        val source = IptvOrgCatalogSource(feed)
        val session = ProviderSession(
            provider = ProviderId.IPTV_ORG,
            credentials = ProviderCredentials.empty(),
            issuedAtEpochMillis = 1,
        )

        val first = feed.entries(forceRefresh = true)
        feed.publish(first)
        assertEquals(first, feed.entries(forceRefresh = false))

        fake.body = """
            #EXTM3U
            #EXTINF:-1 tvg-id="Movie.uk" group-title="Movies",Movie
            https://cdn.example.com/live/movie.m3u8
        """.trimIndent()
        now += 10L
        val nextChannels = source.channels(session)

        // The write has not committed (failed/cancelled): playback keeps the last published
        // snapshot, so the retained visible channel still resolves.
        assertEquals(first, feed.entries(forceRefresh = false))

        // A later successful write commits and publishes the new snapshot together.
        source.committed(nextChannels)
        val published = feed.entries(forceRefresh = false)
        assertEquals(listOf("Movie"), published.map { it.channel.name })
    }

    @Test
    fun `a cold retained-row lookup caches the uncommitted fetch without repeated downloads`() = runBlocking {
        var now = 1_000L
        val fake = FakeFeed(body)
        val feed = IptvOrgFeed(fake.client, clock = { now }, freshForMillis = 1L)
        val source = IptvOrgPlaybackSource(feed)
        val session = ProviderSession(
            provider = ProviderId.IPTV_ORG,
            credentials = ProviderCredentials.empty(),
            issuedAtEpochMillis = 1,
        )
        val id = IptvOrgM3u.parse(body.lineSequence()).single().channel.id

        val first = source.resolve(session, id)
        now += 10L
        val second = source.resolve(session, id)

        assertEquals(first, second)
        assertEquals(1, fake.requests)
    }

    @Test
    fun `an empty refresh does not erase the cold-start fallback`() = runBlocking {
        var now = 1_000L
        val fake = FakeFeed(body)
        val feed = IptvOrgFeed(fake.client, clock = { now }, freshForMillis = 1L)
        val source = IptvOrgPlaybackSource(feed)
        val session = ProviderSession(
            provider = ProviderId.IPTV_ORG,
            credentials = ProviderCredentials.empty(),
            issuedAtEpochMillis = 1,
        )
        val id = IptvOrgM3u.parse(body.lineSequence()).single().channel.id
        val first = source.resolve(session, id)

        fake.body = "#EXTM3U"
        now += 10L
        try {
            source.resolve(session, "iptvorg_missing")
        } catch (_: PlaybackResolutionException) {
        }
        now += 10L
        val again = source.resolve(session, id)

        assertEquals(first, again)
        assertEquals(2, fake.requests)
    }

    @Test
    fun `a published snapshot serves a later forced refresh without another read`() = runBlocking {
        val fake = FakeFeed(body)
        val feed = IptvOrgFeed(fake.client, freshForMillis = 60_000L)

        val first = feed.entries(forceRefresh = true)
        feed.publish(first)
        val again = feed.entries(forceRefresh = true)

        assertEquals(first, again)
        assertEquals(1, fake.requests)
    }

    @Test
    fun `a response over the byte ceiling fails without replacing the cache`() = runBlocking {
        val fake = FakeFeed(body)
        val feed = IptvOrgFeed(fake.client, IptvOrgLimits(maxBytes = 32))

        try {
            feed.entries(forceRefresh = true)
            org.junit.Assert.fail("expected the byte ceiling to reject the feed")
        } catch (_: IOException) {
        }
        assertTrue(feed.entries(forceRefresh = false).isEmpty())
    }

    @Test
    fun `an HTML error page served with HTTP 200 is rejected`() = runBlocking {
        val fake = FakeFeed("<html>not a playlist</html>", contentType = "text/html; charset=utf-8")
        val feed = IptvOrgFeed(fake.client)

        try {
            feed.entries(forceRefresh = true)
            org.junit.Assert.fail("expected an HTML response to be rejected")
        } catch (_: IOException) {
        }
    }

    @Test
    fun `a non-success status is rejected`() = runBlocking {
        val fake = FakeFeed(body, code = 503)
        val feed = IptvOrgFeed(fake.client)

        try {
            feed.entries(forceRefresh = true)
            org.junit.Assert.fail("expected a non-success status to be rejected")
        } catch (_: IOException) {
        }
    }

    @Test
    fun `a forced refresh inside the freshness window reuses the snapshot`() = runBlocking {
        var now = 1_000L
        val fake = FakeFeed(body)
        val feed = IptvOrgFeed(
            fake.client,
            clock = { now },
            freshForMillis = 30_000L,
        )

        feed.entries(forceRefresh = true)
        feed.entries(forceRefresh = true)
        assertEquals(1, fake.requests)

        now += 30_000L
        feed.entries(forceRefresh = true)
        assertEquals(2, fake.requests)
    }

    @Test
    fun `an oversized catalogue fails the refresh and backs off on the last good snapshot`() = runBlocking {
        var now = 1_000L
        val fake = FakeFeed(body)
        val feed = IptvOrgFeed(
            fake.client,
            limits = IptvOrgLimits(maxChannels = 1),
            clock = { now },
            freshForMillis = 1L,
            retryAfterMillis = 30_000L,
        )
        val good = feed.entries(forceRefresh = true)
        feed.publish(good)
        assertEquals(1, good.size)

        fake.body = """
            #EXTM3U
            #EXTINF:-1 tvg-id="One.uk",One
            https://cdn.example.com/live/one.m3u8
            #EXTINF:-1 tvg-id="Two.uk",Two
            https://cdn.example.com/live/two.m3u8
        """.trimIndent()
        now += 10_000L

        try {
            feed.entries(forceRefresh = true)
            org.junit.Assert.fail("expected the oversized feed to fail the refresh")
        } catch (_: IOException) {
        }
        assertEquals(good, feed.entries(forceRefresh = false))
        assertEquals(2, fake.requests)

        now += 1_000L
        assertEquals(good, feed.entries(forceRefresh = true))
        assertEquals(2, fake.requests)

        now += 30_000L
        try {
            feed.entries(forceRefresh = true)
            org.junit.Assert.fail("expected the retry to fail again")
        } catch (_: IOException) {
        }
        assertEquals(3, fake.requests)
    }

    @Test
    fun `an empty refresh keeps the last good snapshot and backs off`() = runBlocking {
        var now = 1_000L
        val fake = FakeFeed(body)
        val feed = IptvOrgFeed(
            fake.client,
            clock = { now },
            freshForMillis = 1L,
            retryAfterMillis = 30_000L,
        )
        val good = feed.entries(forceRefresh = true)
        feed.publish(good)

        fake.body = """
            #EXTM3U
            #EXTINF:-1 tvg-id="Bad.uk",Bad
            http://insecure.example/live.m3u8
        """.trimIndent()
        now += 10_000L

        assertTrue(feed.entries(forceRefresh = true).isEmpty())
        assertEquals(good, feed.entries(forceRefresh = false))
        assertEquals(2, fake.requests)

        now += 1_000L
        assertEquals(good, feed.entries(forceRefresh = true))
        assertEquals(2, fake.requests)
    }

    @Test
    fun `concurrent missing-channel resolves share one feed read`() = runBlocking {
        val fake = FakeFeed(body)
        val feed = IptvOrgFeed(fake.client)
        val source = IptvOrgPlaybackSource(feed)
        val session = ProviderSession(
            provider = ProviderId.IPTV_ORG,
            credentials = ProviderCredentials.empty(),
            issuedAtEpochMillis = 1,
        )

        val reasons = coroutineScope {
            List(2) {
                async {
                    try {
                        source.resolve(session, "iptvorg_missing")
                        throw AssertionError("expected PlaybackResolutionException")
                    } catch (failure: PlaybackResolutionException) {
                        failure.reason
                    }
                }
            }.map { it.await() }
        }

        assertEquals(listOf(PlaybackFailure.UNAVAILABLE, PlaybackFailure.UNAVAILABLE), reasons)
        assertEquals(1, fake.requests)
    }
}
