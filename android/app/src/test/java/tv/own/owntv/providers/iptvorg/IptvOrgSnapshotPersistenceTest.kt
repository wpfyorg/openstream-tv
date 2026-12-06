package tv.own.owntv.providers.iptvorg

import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.providers.ProviderCredentials
import tv.own.owntv.providers.ProviderId
import tv.own.owntv.providers.ProviderSession
import tv.own.owntv.providers.playback.PlaybackFailure
import tv.own.owntv.providers.playback.PlaybackResolutionException

/**
 * Offline checks that the committed snapshot survives a process recreation. The HTTP client is an
 * interceptor, so no socket is opened and a "restart" is just a second feed/store pair over the
 * same temporary file.
 */
class IptvOrgSnapshotPersistenceTest {

    private val directory: File = Files.createTempDirectory("iptv-org-restart").toFile()

    @After
    fun cleanUp() {
        directory.deleteRecursively()
    }

    private class FakeFeed(
        var body: String,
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
                    .body(body.toResponseBody("audio/x-mpegurl".toMediaType()))
                    .build()
            }
            .build()
    }

    private val body = """
        #EXTM3U
        #EXTINF:-1 tvg-id="News.uk" group-title="News",News
        https://cdn.example.com/live/news.m3u8
        #EXTINF:-1 tvg-id="Movie.us" group-title="Movies",Movie
        https://cdn.example.com/live/movie.mpd
    """.trimIndent()

    private fun store(): IptvOrgSnapshotStore =
        IptvOrgSnapshotStore(File(directory, IptvOrgSnapshotStore.FILE_NAME))

    private fun session() = ProviderSession(
        provider = ProviderId.IPTV_ORG,
        credentials = ProviderCredentials.empty(),
        issuedAtEpochMillis = 1,
    )

    /** Runs the real catalogue source and its post-Room-commit hook to produce the file. */
    private suspend fun commitFirstLaunch(): String {
        val feed = IptvOrgFeed(FakeFeed(body).client, snapshotStore = store())
        val source = IptvOrgCatalogSource(feed)
        val channels = source.channels(session())
        source.committed(channels)
        return channels.first().id
    }

    @Test
    fun `a committed snapshot resolves retained rows after process recreation without a feed read`() = runBlocking {
        val newsId = commitFirstLaunch()

        val restarted = FakeFeed(body = "", code = 503)
        val rebooted = IptvOrgFeed(restarted.client, snapshotStore = store())
        val playback = IptvOrgPlaybackSource(rebooted).resolve(session(), newsId)

        assertEquals("https://cdn.example.com/live/news.m3u8", playback.manifestUrl.toString())
        assertEquals(0, restarted.requests)
        assertEquals(2, rebooted.entries(forceRefresh = false).size)
    }

    @Test
    fun `a failed index request after restart still leaves the committed snapshot tunable`() = runBlocking {
        val newsId = commitFirstLaunch()

        val restarted = FakeFeed(body = "", code = 503)
        val rebooted = IptvOrgFeed(restarted.client, snapshotStore = store())
        try {
            rebooted.entries(forceRefresh = true)
            org.junit.Assert.fail("expected the restarted feed read to fail")
        } catch (_: IOException) {
        }

        val playback = IptvOrgPlaybackSource(rebooted).resolve(session(), newsId)

        assertEquals("https://cdn.example.com/live/news.m3u8", playback.manifestUrl.toString())
        assertEquals(1, restarted.requests)
    }

    @Test
    fun `a channel missing from the restored snapshot still performs one bounded forced refresh`() = runBlocking {
        commitFirstLaunch()

        val restarted = FakeFeed(body = "", code = 503)
        val rebooted = IptvOrgFeed(restarted.client, snapshotStore = store())
        val reason = try {
            IptvOrgPlaybackSource(rebooted).resolve(session(), "iptvorg_missing")
            throw AssertionError("expected PlaybackResolutionException")
        } catch (failure: PlaybackResolutionException) {
            failure.reason
        }

        assertEquals(PlaybackFailure.UNAVAILABLE, reason)
        assertEquals(1, restarted.requests)
    }

    @Test
    fun `a failed snapshot write keeps the previous launch's entry tunable`() = runBlocking {
        val newsId = commitFirstLaunch()
        // Block the atomic temporary path, so the new snapshot cannot be written.
        assertTrue(File(directory, IptvOrgSnapshotStore.FILE_NAME + IptvOrgSnapshotStore.TEMP_SUFFIX).mkdirs())

        val secondLaunch = IptvOrgFeed(FakeFeed(body).client, snapshotStore = store())
        val replacement = IptvOrgM3u.parse(
            sequenceOf("#EXTM3U", "#EXTINF:-1 tvg-id=\"Other.uk\",Other", "https://cdn.example.com/live/other.m3u8"),
        )
        secondLaunch.publish(replacement)

        val restarted = FakeFeed(body = "", code = 503)
        val rebooted = IptvOrgFeed(restarted.client, snapshotStore = store())
        val playback = IptvOrgPlaybackSource(rebooted).resolve(session(), newsId)

        assertEquals("https://cdn.example.com/live/news.m3u8", playback.manifestUrl.toString())
        assertEquals(0, restarted.requests)
    }
}
