package tv.own.owntv.providers.jiotvplus

import java.time.Instant
import java.time.LocalDate
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.providers.ProviderCredentials
import tv.own.owntv.providers.ProviderId
import tv.own.owntv.providers.ProviderSession
import tv.own.owntv.providers.catalog.CatalogHttp
import tv.own.owntv.providers.catalog.ProviderChannel
import tv.own.owntv.providers.catalog.ProviderProgramme

/**
 * Deterministic fixtures for the JioTV+ catalogue/EPG wire shapes copied from `src/extras.rs`.
 * Nothing here contains an account value, host credential or live response.
 */
class JioTvPlusCatalogSourceTest {

    private val source = JioTvPlusCatalogSource(CatalogHttp(OkHttpClient()))

    /** Answers the two catalogue reads from a fixed map, keyed by their upstream path. */
    private class FakeCatalogue(private val replies: Map<String, String>) : Interceptor {
        val requested: MutableList<String> = mutableListOf()

        override fun intercept(chain: Interceptor.Chain): Response {
            val request = chain.request()
            val path = request.url.encodedPath
            requested += path
            val body = replies[path] ?: "{}"
            return Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("synthetic")
                .body(body.toResponseBody("application/json".toMediaType()))
                .build()
        }
    }

    private fun signedInSession(): ProviderSession = ProviderSession(
        provider = ProviderId.JIOTV_PLUS,
        credentials = ProviderCredentials.of(
            mapOf(
                "number" to "0000000000",
                "ssoToken" to "synthetic-sso",
                "subscriberId" to "synthetic-sub",
                "userId" to "synthetic-user",
                "authToken" to "synthetic-access",
                "refreshToken" to "synthetic-refresh",
            ),
        ),
        issuedAtEpochMillis = 1_700_000_000_000L,
        expiresAtEpochMillis = 1_800_000_000_000L,
    )

    private fun programme(
        channelId: String,
        title: String,
        startMillis: Long,
        endMillis: Long,
    ) = ProviderProgramme(
        channelId = channelId,
        title = title,
        startMillis = startMillis,
        endMillis = endMillis,
    )

    @Test
    fun `channels normalize ids guide ids categories logos and order`() {
        val body = JSONObject()
            .put(
                "data",
                JSONObject()
                    .put(
                        "202",
                        JSONObject()
                            .put("name", "Movies HD")
                            .put("channelNumber", 2)
                            .put("logoUrl", "https://logo.invalid/movies.png")
                            .put("subProvider", "JioCinema")
                            .put("genres", JSONArray().put("Unknown")),
                    )
                    .put(
                        "101",
                        JSONObject()
                            .put("contentId", "101")
                            .put("extId", "ext-101")
                            .put("name", "Sports One")
                            .put("channelNumber", 1)
                            .put("logoUrl", "")
                            .put("thumbnail", "https://logo.invalid/sports.png")
                            .put("genres", JSONArray().put("sports").put("News")),
                    ),
            )
            .toString()

        val channels = parseJioTvPlusChannels(body)

        assertEquals(listOf("ex_101", "ex_202"), channels?.map { it.id })
        assertEquals(listOf("101", "202"), channels?.map { it.guideId })
        assertEquals(listOf(1, 2), channels?.map { it.number })
        assertEquals("Sports", channels?.get(0)?.category)
        assertNull(channels?.get(1)?.category)
        assertEquals("https://logo.invalid/sports.png", channels?.get(0)?.logoUrl)
        assertEquals("https://logo.invalid/movies.png", channels?.get(1)?.logoUrl)
    }

    @Test
    fun `guide parses epoch millisecond intervals and normalizes channel ids`() {
        val byGuideId = mapOf(
            "101" to listOf(ProviderChannel(id = "ex_101", name = "Sports One")),
            "202" to listOf(ProviderChannel(id = "ex_202", name = "Movies HD")),
        )
        val body = JSONObject()
            .put(
                "data",
                JSONObject()
                    .put(
                        "101",
                        JSONArray()
                            .put(
                                JSONObject()
                                    .put("title", "Match")
                                    .put("description", "Synthetic fixture")
                                    .put("startEpoch", 1_765_000_000_000L)
                                    .put("endEpoch", 1_765_003_600_000L),
                            )
                            .put(
                                JSONObject()
                                    .put("title", "Analysis")
                                    .put("description", "")
                                    .put("startEpoch", 1_765_003_600_000L)
                                    .put("endEpoch", 1_765_007_200_000L),
                            ),
                    )
                    .put("999", JSONArray().put(JSONObject().put("title", "Not in catalogue"))),
            )
            .toString()

        val programmes = parseJioTvPlusGuide(body, byGuideId)

        assertEquals(2, programmes?.size)
        assertEquals("ex_101", programmes?.get(0)?.channelId)
        assertEquals("Match", programmes?.get(0)?.title)
        assertEquals(1_765_000_000_000L, programmes?.get(0)?.startMillis)
        assertEquals(1_765_003_600_000L, programmes?.get(0)?.endMillis)
        assertEquals("Synthetic fixture", programmes?.get(0)?.description)
        assertNull(programmes?.get(1)?.description)
    }

    @Test
    fun `subscription map filters only where the provider supplied a decision`() {
        val rows = parseJioTvPlusChannelRows(
            JSONObject()
                .put(
                    "data",
                    JSONObject()
                        .put(
                            "1",
                            JSONObject()
                                .put("name", "Premium")
                                .put("channelNumber", 1)
                                .put("subProvider", "SonyLIV"),
                        )
                        .put(
                            "2",
                            JSONObject()
                                .put("name", "Free")
                                .put("channelNumber", 2)
                                .put("subProvider", ""),
                        ),
                )
                .toString(),
        )
        val subscriptions = parseJioTvPlusSubscriptions(
            JSONObject()
                .put("code", 200)
                .put(
                    "data",
                    JSONObject().put(
                        "subscriptions",
                        JSONObject()
                            .put("SonyLIV-Premium", false)
                            .put("SonyLIV", true),
                    ),
                )
                .toString(),
        )

        assertEquals("SonyLIV", rows?.get(0)?.subProvider)
        assertEquals(false, jioTvPlusAllowed("SonyLIV", subscriptions!!))
        assertEquals(true, jioTvPlusAllowed("UnknownProvider", subscriptions))
        assertEquals(true, jioTvPlusAllowed("", subscriptions))
        assertEquals(
            mapOf("SonyLIV-Premium" to false, "SonyLIV" to true),
            subscriptions,
        )
        assertNull(parseJioTvPlusSubscriptions("""{"code":401,"data":{}}"""))
        assertNull(parseJioTvPlusSubscriptions("""{"data":{}}"""))
    }

    @Test
    fun `requests use the Rust content headers and bounded day window`() {
        val channels = source.channelsRequest()

        assertEquals(
            "https://content-jiotvplus.media.jio.com/metadata/v2/livechannels",
            channels.url.toString(),
        )
        assertEquals("37ca682625d7", channels.header("x-apisignatures"))
        assertEquals("ce1eb674jdkc", channels.header("x-feature-code"))
        assertEquals("androidtv", channels.header("x-platform"))
        assertEquals("LiveTv", channels.header("x-page"))
        assertNull(channels.header("ssotoken"))
        assertNull(channels.header("x-accesstoken"))
        assertNull(channels.header("Authorization"))

        val guide = source.guideRequest(listOf("101", "202"), dayOffset = 2)

        assertEquals("""["101","202"]""", guide.url.queryParameter("contentIds"))
        assertEquals("[2]", guide.url.queryParameter("offsets"))
        assertEquals("Player", guide.header("x-page"))
        assertEquals("37ca682625d7", guide.header("x-apisignatures"))
        assertNull(guide.header("ssotoken"))

        val subscriptions = source.subscriptionsRequest(
            ssoToken = "synthetic-sso",
            subscriberId = "synthetic-sub",
            userId = "synthetic-user",
            authToken = "synthetic-access",
        )
        assertEquals(
            "https://api-jiotvplus.media.jio.com/user/v2/subscription",
            subscriptions.url.toString(),
        )
        assertEquals("synthetic-sso", subscriptions.header("ssotoken"))
        assertEquals("synthetic-sub", subscriptions.header("subId"))
        assertEquals("synthetic-user", subscriptions.header("uniqueid"))
        assertEquals("synthetic-access", subscriptions.header("x-accesstoken"))
        assertEquals("LiveTv", subscriptions.header("x-page"))
    }

    @Test
    fun `day offsets use IST day boundaries`() {
        // 2026-12-04T20:00Z is 2026-12-05 01:30 IST.
        val now = Instant.parse("2026-12-04T20:00:00Z").toEpochMilli()

        assertEquals(0L, jioTvPlusDayOffset(LocalDate.of(2026, 12, 5), now))
        assertEquals(1L, jioTvPlusDayOffset(LocalDate.of(2026, 12, 6), now))
        assertEquals(-1L, jioTvPlusDayOffset(LocalDate.of(2026, 12, 4), now))
    }

    @Test
    fun `a midnight overlap is today coverage and never stale`() = runBlocking {
        val today = LocalDate.of(2026, 12, 5)
        val midnightCross = listOf(
            programme(
                channelId = "ex_101",
                title = "Late",
                startMillis = jioTvPlusDayStartMillis(today) - 3_600_000L,
                endMillis = jioTvPlusDayStartMillis(today) + 3_600_000L,
            ),
        )

        assertTrue(jioTvPlusOverlapsDay(midnightCross, today))
        assertEquals(0L, jioTvPlusStaleDayCount(midnightCross, today))

        var fetches = 0
        val result = fetchJioTvPlusGuideForDay(0L, today) { fetches++; midnightCross }

        assertEquals(1, fetches)
        assertEquals(midnightCross, result)
    }

    @Test
    fun `stale today is corrected once with a requested-day replacement`() = runBlocking {
        val today = LocalDate.of(2026, 12, 5)
        val stale = listOf(
            programme(
                "ex_101",
                "Yesterday",
                jioTvPlusDayStartMillis(today.minusDays(1)) + 3_600_000L,
                jioTvPlusDayStartMillis(today.minusDays(1)) + 7_200_000L,
            ),
        )
        val fresh = listOf(
            programme(
                "ex_101",
                "Today",
                jioTvPlusDayStartMillis(today) + 3_600_000L,
                jioTvPlusDayStartMillis(today) + 7_200_000L,
            ),
        )
        val requested = mutableListOf<Long>()

        val result = fetchJioTvPlusGuideForDay(0L, today) { offset ->
            requested += offset
            if (requested.size == 1) stale else fresh
        }

        assertEquals(listOf(0L, 1L), requested)
        assertEquals(fresh, result)
    }

    @Test
    fun `stale future day is corrected once at the lag-adjusted offset`() = runBlocking {
        val today = LocalDate.of(2026, 12, 5)
        val tomorrow = today.plusDays(1)
        val todayCoverage = listOf(
            programme(
                "ex_101",
                "Today",
                jioTvPlusDayStartMillis(today) + 3_600_000L,
                jioTvPlusDayStartMillis(today) + 7_200_000L,
            ),
        )
        val tomorrowCoverage = listOf(
            programme(
                "ex_101",
                "Tomorrow",
                jioTvPlusDayStartMillis(tomorrow) + 3_600_000L,
                jioTvPlusDayStartMillis(tomorrow) + 7_200_000L,
            ),
        )
        val requested = mutableListOf<Long>()

        val result = fetchJioTvPlusGuideForDay(1L, tomorrow) { offset ->
            requested += offset
            if (requested.size == 1) todayCoverage else tomorrowCoverage
        }

        assertEquals(listOf(1L, 2L), requested)
        assertEquals(tomorrowCoverage, result)
    }

    @Test
    fun `a replacement without requested-day overlap is not accepted`() = runBlocking {
        val today = LocalDate.of(2026, 12, 5)
        val stale = listOf(
            programme(
                "ex_101",
                "Yesterday",
                jioTvPlusDayStartMillis(today.minusDays(1)) + 3_600_000L,
                jioTvPlusDayStartMillis(today.minusDays(1)) + 7_200_000L,
            ),
        )

        val result = fetchJioTvPlusGuideForDay(0L, today) { stale }

        assertEquals(stale, result)
    }

    @Test
    fun `malformed guide rows are rejected`() {
        val byGuideId = mapOf("101" to listOf(ProviderChannel(id = "ex_101", name = "One")))
        val entries = JSONArray()
            .put(JSONObject().put("title", "").put("startEpoch", 1_000L).put("endEpoch", 2_000L))
            .put(
                JSONObject()
                    .put("title", JSONObject.NULL)
                    .put("startEpoch", 1_000L)
                    .put("endEpoch", 2_000L),
            )
            .put(JSONObject().put("title", "Zero").put("startEpoch", 0L).put("endEpoch", 2_000L))
            .put(JSONObject().put("title", "Negative").put("startEpoch", -1L).put("endEpoch", 2_000L))
            .put(JSONObject().put("title", "Reversed").put("startEpoch", 3_000L).put("endEpoch", 3_000L))
            .put(JSONObject().put("title", "MissingEnd").put("startEpoch", 1_000L))
            .put(JSONObject().put("title", "NegativeEnd").put("startEpoch", 1_000L).put("endEpoch", -5L))
            .put(
                JSONObject()
                    .put("title", "Good")
                    .put("description", JSONObject.NULL)
                    .put("startEpoch", 1_000L)
                    .put("endEpoch", 2_000L),
            )
        val body = JSONObject().put("data", JSONObject().put("101", entries)).toString()

        val programmes = parseJioTvPlusGuide(body, byGuideId)

        assertEquals(1, programmes?.size)
        assertEquals("Good", programmes?.single()?.title)
        assertNull(programmes?.single()?.description)
    }

    @Test
    fun `explicit JSON null channel fields are absent and fallbacks apply`() {
        val item = JSONObject()
            .put("contentId", JSONObject.NULL)
            .put("name", JSONObject.NULL)
            .put("logoUrl", JSONObject.NULL)
            .put("thumbnail", "https://logo.invalid/thumb.png")
            .put("subProvider", JSONObject.NULL)
            .put("channelNumber", JSONObject.NULL)
            .put("genres", JSONArray().put(JSONObject.NULL).put("News"))
        val body = JSONObject().put("data", JSONObject().put("101", item)).toString()

        val rows = parseJioTvPlusChannelRows(body)
        val row = rows?.single()

        assertEquals("ex_101", row?.channel?.id)
        assertEquals("101", row?.channel?.guideId)
        assertEquals("", row?.channel?.name)
        assertEquals("https://logo.invalid/thumb.png", row?.channel?.logoUrl)
        assertEquals("", row?.subProvider)
        assertNull(row?.channel?.number)
        assertEquals("News", row?.channel?.category)
    }

    @Test
    fun `test feeds and deep links are parsed but never exposed as channels`() {
        val rows = parseJioTvPlusChannelRows(
            JSONObject()
                .put(
                    "data",
                    JSONObject()
                        .put(
                            "1",
                            JSONObject()
                                .put("name", "Movies HD")
                                .put("channelNumber", 1)
                                .put("playbackType", "playback"),
                        )
                        .put(
                            "2",
                            JSONObject()
                                .put("name", "Test Feed 1")
                                .put("channelNumber", 2)
                                .put("playbackType", "playback"),
                        )
                        .put(
                            "3",
                            JSONObject()
                                .put("name", "Partner App")
                                .put("channelNumber", 3)
                                .put("playbackType", "deeplink"),
                        )
                        .put(
                            "4",
                            JSONObject()
                                .put("name", "No Type")
                                .put("channelNumber", 4),
                        ),
                )
                .toString(),
        )

        assertEquals(listOf("playback", "playback", "deeplink", ""), rows?.map { it.playbackType })
        assertEquals(listOf(true, false, false, true), rows?.map(::jioTvPlusCatalogueVisible))
        assertEquals(listOf(false, true, false, false), rows?.map { it.isTestChannel })
    }

    @Test
    fun `channels exposes only the playable visible rows of the signed-in account`() = runBlocking {
        val upstream = FakeCatalogue(
            mapOf(
                "/user/v2/subscription" to JSONObject()
                    .put("code", 200)
                    .put(
                        "data",
                        JSONObject().put(
                            "subscriptions",
                            JSONObject().put("SonyLIV-Premium", false).put("JioCinema", true),
                        ),
                    )
                    .toString(),
                "/metadata/v2/livechannels" to JSONObject()
                    .put(
                        "data",
                        JSONObject()
                            .put(
                                "1",
                                JSONObject()
                                    .put("name", "Movies HD")
                                    .put("channelNumber", 1)
                                    .put("playbackType", "playback"),
                            )
                            .put(
                                "2",
                                JSONObject()
                                    .put("name", "Test Feed 1")
                                    .put("channelNumber", 2)
                                    .put("playbackType", "playback"),
                            )
                            .put(
                                "3",
                                JSONObject()
                                    .put("name", "Partner App")
                                    .put("channelNumber", 3)
                                    .put("playbackType", "deeplink"),
                            )
                            .put(
                                "4",
                                JSONObject()
                                    .put("name", "Premium Sports")
                                    .put("channelNumber", 4)
                                    .put("playbackType", "playback")
                                    .put("subProvider", "SonyLIV"),
                            )
                            .put(
                                "5",
                                JSONObject()
                                    .put("name", "Cinema")
                                    .put("channelNumber", 5)
                                    .put("playbackType", "playback")
                                    .put("subProvider", "JioCinema"),
                            ),
                    )
                    .toString(),
            ),
        )
        val filtered = JioTvPlusCatalogSource(
            CatalogHttp(OkHttpClient.Builder().addInterceptor(upstream).build()),
        )

        val channels = filtered.channels(signedInSession())

        assertEquals(listOf("ex_1", "ex_5"), channels.map { it.id })
        assertEquals(
            listOf("/user/v2/subscription", "/metadata/v2/livechannels"),
            upstream.requested,
        )
    }

    @Test
    fun `malformed bodies are rejected rather than invented as empty catalogues`() {
        assertNull(parseJioTvPlusChannels("not json"))
        assertNull(parseJioTvPlusGuide("not json", emptyMap()))
        assertEquals(
            emptyList<ProviderChannel>(),
            parseJioTvPlusChannels("""{"data":{}}"""),
        )
    }
}
