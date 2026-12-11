package tv.own.owntv.providers.iptvorg

import java.io.IOException
import java.io.StringReader
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import tv.own.owntv.providers.catalog.ProviderChannel
import tv.own.owntv.providers.playback.PlaybackProtocol

/**
 * Offline regression tests for the iptv-org country metadata.
 *
 * The metadata is optional and sits beside the catalogue: it joins to channels only by the exact
 * `id` / `tvg-id`, never guesses a country, never claims one for a channel without a row, and a bad
 * or oversized document fails on its own while the last complete map keeps serving. An OkHttp
 * interceptor supplies every response, so the fixed public URL is never resolved.
 */
class IptvOrgCountriesTest {

    private class FakeDocument(
        var body: String,
        var contentType: String = "application/json",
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

    private fun entry(id: String, tvgId: String?) = IptvOrgCatalogEntry(
        channel = ProviderChannel(id = id, name = id),
        manifestUrl = "https://cdn.example.com/live/$id.m3u8".toHttpUrl(),
        protocol = PlaybackProtocol.HLS,
        tvgId = tvgId,
    )

    private fun read(json: String): Map<String, String> = readChannelCountries(StringReader(json))

    private fun expectFailure(json: String) {
        try {
            read(json)
            fail("expected malformed country metadata to be rejected: $json")
        } catch (_: IOException) {
        }
    }

    // --- The document ----------------------------------------------------------------------

    @Test
    fun `metadata rows map channel ids to their country exactly`() {
        val countries = read(
            """
            [
              {"id":"News.uk","name":"News","country":"GB","alt_names":["News HD"],"is_nsfw":false},
              {"id":"Movie.us","country":"US"},
              {"id":42,"country":"FR"},
              {"id":"NoCountry.uk","name":"No Country"}
            ]
            """.trimIndent(),
        )

        // Only a string id with a usable country joins; the id keeps its exact case.
        assertEquals(mapOf("News.uk" to "GB", "Movie.us" to "US"), countries)
    }

    @Test
    fun `a country value that is not a two-letter uppercase code stays unmatched`() {
        val countries = read(
            """
            [
              {"id":"Lower.uk","country":"gb"},
              {"id":"Long.us","country":"USA"},
              {"id":"Empty.fr","country":""},
              {"id":"Good.de","country":"DE"}
            ]
            """.trimIndent(),
        )

        assertEquals(mapOf("Good.de" to "DE"), countries)
    }

    @Test
    fun `a repeated channel id is rejected rather than guessed`() {
        // Country metadata declares id unique; a repeat with another country is not a row to pick.
        expectFailure(
            """
            [
              {"id":"News.uk","country":"GB"},
              {"id":"News.uk","country":"US"}
            ]
            """.trimIndent(),
        )
    }

    @Test
    fun `an empty, truncated or extended document fails as a whole`() {
        listOf(
            "",
            "[]",
            """[{"id":"A.uk","country":"GB"}""",
            """[{"id":"A.uk","country":"GB"}] trailing""",
            "#EXTM3U",
        ).forEach(::expectFailure)
    }

    // --- The join --------------------------------------------------------------------------

    @Test
    fun `the playlist variant suffix is removed before the exact join`() {
        assertEquals("00sReplay.us", metadataChannelId("00sReplay.us@SD"))
        assertEquals("7thHeaven.se", metadataChannelId("7thHeaven.se@DK"))
        // A feed that ever drops the suffix still joins exactly; nothing else is rewritten.
        assertEquals("Bare.de", metadataChannelId("Bare.de"))
    }

    @Test
    fun `the join uses the exact metadata id and never invents a country`() {
        val snapshot = listOf(
            // The official index ships ids like `News.uk@SD`; the API document's id is the base.
            entry("iptvorg_news", "News.uk@SD"),
            entry("iptvorg_news_hd", "News.uk@HD"),
            entry("iptvorg_lower", "news.uk@SD"),
            entry("iptvorg_unknown", "Unknown.zz@SD"),
            entry("iptvorg_movie", "Movie.us@HD"),
            entry("iptvorg_bare", "Bare.de"),
            entry("iptvorg_plain", null),
        )

        val byCountry = iptvOrgChannelsByCountry(
            snapshot,
            mapOf("News.uk" to "GB", "Movie.us" to "US", "Bare.de" to "DE"),
        )

        // Both feed variants of one channel join by its base id, while the lowercase variant and
        // the channels without a metadata row are not assigned anywhere — they stay visible under
        // All countries only.
        assertEquals(
            mapOf(
                "GB" to setOf("iptvorg_news", "iptvorg_news_hd"),
                "US" to setOf("iptvorg_movie"),
                "DE" to setOf("iptvorg_bare"),
            ),
            byCountry,
        )
    }

    @Test
    fun `feed dedupe leaves one stable id per channel under its country`() {
        val feed = sequenceOf(
            "#EXTM3U",
            "#EXTINF:-1 tvg-id=\"News.uk@SD\" group-title=\"News\",News",
            "https://cdn.example.com/live/news.m3u8",
            "#EXTINF:-1 tvg-id=\"News.uk@SD\" group-title=\"News\",News Backup",
            "https://backup.example.com/live/news.m3u8",
            "#EXTINF:-1 tvg-id=\"Movie.us@HD\" group-title=\"Movies\",Movie",
            "https://cdn.example.com/live/movie.m3u8",
        )
        val metadata = mapOf("News.uk" to "GB", "Movie.us" to "US")

        val first = IptvOrgM3u.parse(feed)
        val byCountry = iptvOrgChannelsByCountry(first, metadata)

        // Alternate URLs for one logical channel collapsed to a single id before the join.
        assertEquals(2, first.size)
        assertEquals(1, byCountry.getValue("GB").size)
        assertEquals(1, byCountry.getValue("US").size)

        // Identity is stable across refresh, so the country sets stay stable too.
        val again = iptvOrgChannelsByCountry(IptvOrgM3u.parse(feed), metadata)
        assertEquals(byCountry, again)
    }

    // --- Caching, bounds and failure isolation ---------------------------------------------

    @Test
    fun `refresh keeps the last complete metadata and backs off after a failure`() = runBlocking {
        var now = 1_000L
        val fake = FakeDocument("""[{"id":"News.uk","country":"GB"}]""")
        val countries = IptvOrgCountries(fake.client, clock = { now })

        countries.refresh()
        assertEquals(mapOf("News.uk" to "GB"), countries.countryByTvgId.value)
        assertEquals(1, fake.requests)
        assertEquals(IptvOrgUrls.countriesUrl.toString(), fake.request?.url?.toString())
        assertEquals("GET", fake.request?.method)
        assertNull(fake.request?.header("Authorization"))
        assertNull(fake.request?.header("Cookie"))

        // A success is reused for an hour; the shared public document is not reread per tune.
        now += 60_000L
        countries.refresh()
        assertEquals(1, fake.requests)

        // An HTML error page fails on its own: the last complete map keeps serving.
        fake.body = "<html>not metadata</html>"
        fake.contentType = "text/html; charset=utf-8"
        now += 60L * 60_000L
        countries.refresh()
        assertEquals(mapOf("News.uk" to "GB"), countries.countryByTvgId.value)
        assertEquals(2, fake.requests)

        // A failure backs off for 30 s before retrying, independently of the M3U feed.
        now += 1_000L
        countries.refresh()
        assertEquals(2, fake.requests)

        now += 30_000L
        countries.refresh()
        assertEquals(3, fake.requests)
        assertEquals(mapOf("News.uk" to "GB"), countries.countryByTvgId.value)
    }

    @Test
    fun `a malformed body never escapes refresh and a later read recovers`() = runBlocking {
        var now = 1_000L
        val fake = FakeDocument("""{"channels":[]}""")
        val countries = IptvOrgCountries(fake.client, clock = { now })

        // An object instead of the documented array is a parse failure, not a crash.
        countries.refresh()
        assertTrue(countries.countryByTvgId.value.isEmpty())

        fake.body = """[{"id":"News.uk","country":"GB"}]"""
        now += 30_000L
        countries.refresh()
        assertEquals(mapOf("News.uk" to "GB"), countries.countryByTvgId.value)
        assertEquals(2, fake.requests)
    }

    @Test
    fun `a document over the byte ceiling keeps the last good metadata`() = runBlocking {
        var now = 1_000L
        val fake = FakeDocument("""[{"id":"A.uk","country":"GB"}]""")
        val countries = IptvOrgCountries(fake.client, clock = { now }, maxBytes = 40)

        countries.refresh()
        assertEquals(mapOf("A.uk" to "GB"), countries.countryByTvgId.value)

        // A larger, otherwise valid document is refused by the byte ceiling: no partial map and
        // no replacement of what already worked.
        fake.body = """[{"id":"B.us","country":"US"},{"id":"C.fr","country":"FR"}]"""
        now += 60L * 60_000L
        countries.refresh()

        assertEquals(mapOf("A.uk" to "GB"), countries.countryByTvgId.value)
        assertEquals(2, fake.requests)
    }

    @Test
    fun `a non-success status fails without replacing the last good metadata`() = runBlocking {
        var now = 1_000L
        val fake = FakeDocument("""[{"id":"A.uk","country":"GB"}]""")
        val countries = IptvOrgCountries(fake.client, clock = { now })

        countries.refresh()
        fake.code = 503
        now += 60L * 60_000L
        countries.refresh()

        assertEquals(mapOf("A.uk" to "GB"), countries.countryByTvgId.value)
        assertEquals(2, fake.requests)
    }
}
