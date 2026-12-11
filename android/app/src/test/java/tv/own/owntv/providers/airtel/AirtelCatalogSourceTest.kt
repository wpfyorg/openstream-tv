package tv.own.owntv.providers.airtel

import java.io.IOException
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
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
import tv.own.owntv.providers.catalog.CatalogHttp
import tv.own.owntv.providers.catalog.ProviderChannel

/**
 * Drives [AirtelCatalogSource] through an offline OkHttp interceptor. Every fixture is synthetic;
 * no live Airtel session, account id or network call is involved.
 */
class AirtelCatalogSourceTest {

    private class FakeProvider(
        private val respond: (Request) -> Response,
    ) : Interceptor {
        val requests = mutableListOf<Request>()

        override fun intercept(chain: Interceptor.Chain): Response {
            val request = chain.request()
            requests += request
            return respond(request)
        }
    }

    private fun response(request: Request, body: String): Response = Response.Builder()
        .request(request)
        .protocol(Protocol.HTTP_1_1)
        .code(200)
        .message("OK")
        .body(body.toResponseBody("application/json".toMediaType()))
        .build()

    private fun http(provider: FakeProvider): OkHttpClient = OkHttpClient.Builder()
        .addInterceptor(provider)
        .callTimeout(5, TimeUnit.SECONDS)
        .build()

    private fun session(): ProviderSession = ProviderSession(
        provider = ProviderId.AIRTEL_XSTREAM,
        credentials = ProviderCredentials.of(
            mapOf(
                AirtelProtocol.KEY_UID to "uid-1",
                AirtelProtocol.KEY_TOKEN to "signing-token",
                AirtelProtocol.KEY_AUTH_TOKEN to "playback-token",
                AirtelProtocol.KEY_MSISDN to "+919999999999",
                AirtelProtocol.KEY_DEVICE_UDID to "0123456789abcdef",
                AirtelProtocol.KEY_DEVICE_NAME to "openstream",
                AirtelProtocol.KEY_DEVICE_MODEL to "Airtel Xstream",
                AirtelProtocol.KEY_DEVICE_OS_VERSION to "34",
                AirtelProtocol.PROPERTY_PREFIX + "cp" to "cp-value",
                AirtelProtocol.PROPERTY_PREFIX + "ln" to "hi",
            ),
        ),
    )

    @Test
    fun `channels map entitled rows, prefer HD logos and sort by number`() = runBlocking {
        val provider = FakeProvider {
            response(
                it,
                """
                {"channels":[
                  {"id":"1002","title":"Zee TV","channelNo":2,"hd":true,
                   "imgs":{"LOGO":"https://img.example/2.png"}},
                  {"id":"1001","title":"Star Plus","channelNo":1,"hd":true,
                   "imgs":{"LOGO":"https://img.example/1.png",
                           "LOGO_HD":"https://img.example/1-hd.png"}},
                  {"id":"","title":"ignored"}
                ]}
                """.trimIndent(),
            )
        }
        val source = AirtelCatalogSource(CatalogHttp(http(provider)))
        val channels = source.channels(session())

        assertEquals(listOf("airtel_1001", "airtel_1002"), channels.map { it.id })
        assertEquals(ProviderChannel(
            id = "airtel_1001",
            name = "Star Plus",
            category = null,
            logoUrl = "https://img.example/1-hd.png",
            guideId = "1001",
            number = 1,
        ), channels[0])
        assertEquals("1002", channels[1].guideId)
        assertEquals(2, channels[1].number)

        assertEquals(1, provider.requests.size)
        val request = provider.requests[0]
        assertEquals("https", request.url.scheme)
        assertEquals("epg.airtel.tv", request.url.host)
        assertEquals("/app/v3/content/channels", request.url.encodedPath)
        assertEquals("MOBILITY", request.url.queryParameter("appId"))
        assertEquals("cp-value", request.url.queryParameter("cp"))
        assertEquals("hi", request.url.queryParameter("ln"))
        assertEquals("hi", request.header("x-atv-lang"))
        assertTrue(request.header("x-atv-did").orEmpty().startsWith("0123456789abcdef:"))
        assertEquals(
            AirtelProtocol.signatureHeader(
                uid = "uid-1",
                token = "signing-token",
                method = "GET",
                path = "/app/v3/content/channels",
                encodedQuery = request.url.encodedQuery.orEmpty(),
                body = "",
            ),
            request.header("x-atv-utkn"),
        )
        assertNull(request.header("Authorization"))
    }

    @Test
    fun `guide maps upstream ids to canonical channels and normalizes seconds`() = runBlocking {
        val provider = FakeProvider {
            response(
                it,
                """
                {"programGuide":{"1001":[
                  {"title":"Show","subtitle":"Description",
                   "startTime":1700000000,"endTime":1700003600000},
                  {"title":"Later","startTime":1700003600000,"endTime":1700007200000}
                ]}}
                """.trimIndent(),
            )
        }
        val source = AirtelCatalogSource(CatalogHttp(http(provider)))
        val day = LocalDate.of(2026, 12, 4)
        val channels = listOf(
            ProviderChannel(
                id = "airtel_1001",
                name = "Star Plus",
                guideId = "1001",
            ),
        )
        val programmes = source.guide(session(), channels, day)

        assertEquals(2, programmes.size)
        assertEquals("airtel_1001", programmes[0].channelId)
        assertEquals("Show", programmes[0].title)
        assertEquals(1_700_000_000_000L, programmes[0].startMillis)
        assertEquals(1_700_003_600_000L, programmes[0].endMillis)
        assertEquals("Description", programmes[0].description)
        assertEquals(1_700_003_600_000L, programmes[1].startMillis)
        assertNull(programmes[1].description)

        val windows = airtelGuideWindows(day, ZoneId.systemDefault())
        assertEquals(windows.size, provider.requests.size)
        provider.requests.zip(windows).forEach { (request, window) ->
            assertEquals("/app/v3/content/epg", request.url.encodedPath)
            assertEquals(window.first.toString(), request.url.queryParameter("startTime"))
            assertEquals(window.second.toString(), request.url.queryParameter("endTime"))
            assertEquals("MOBILITY", request.url.queryParameter("appId"))
        }
    }

    @Test
    fun `device-local guide date spans every overlapping IST window`() {
        val day = LocalDate.of(2026, 12, 4)
        val zone = ZoneId.of("America/Los_Angeles")
        val windows = airtelGuideWindows(day, zone)
        assertEquals(2, windows.size)
        val localStart = day.atStartOfDay(zone).toInstant().toEpochMilli()
        val localEnd = day.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
        assertEquals(localStart, windows.first().first)
        assertEquals(localEnd, windows.last().second)
        assertEquals(airtelGuideDayStartMillis(day.plusDays(1)), windows.first().second)
        assertEquals(airtelGuideDayStartMillis(day.plusDays(1)), windows.last().first)
    }

    @Test
    fun `guide day boundaries are IST midnights independent of the device zone`() {
        // Literal IST values, so the assertion cannot be satisfied by any device-zone midnight:
        // 2026-12-04T00:00+05:30 == 2026-12-03T18:30Z, 2026-12-05T00:00+05:30 == 2026-12-04T18:30Z.
        assertEquals(
            1_796_322_600_000L,
            airtelGuideDayStartMillis(LocalDate.of(2026, 12, 4)),
        )
        assertEquals(
            1_796_409_000_000L,
            airtelGuideDayStartMillis(LocalDate.of(2026, 12, 5)),
        )
        // One IST day, no DST: the end of a day is exactly 24h after its start.
        assertEquals(
            24L * 60L * 60L * 1000L,
            airtelGuideDayStartMillis(LocalDate.of(2026, 12, 5)) -
                airtelGuideDayStartMillis(LocalDate.of(2026, 12, 4)),
        )
        assertEquals("+05:30", AIRTEL_GUIDE_ZONE.id)
    }

    @Test
    fun `guide drops rows with blank, missing, zero or reversed intervals`() = runBlocking {
        val provider = FakeProvider {
            response(
                it,
                """
                {"programGuide":{"1001":[
                  {"title":"Valid","startTime":1700000000000,"endTime":1700003600000},
                  {"title":"   ","startTime":1700000000000,"endTime":1700003600000},
                  {"startTime":1700000000000,"endTime":1700003600000},
                  {"title":"Missing start","endTime":1700003600000},
                  {"title":"Zero start","startTime":0,"endTime":1700003600000},
                  {"title":"Missing end","startTime":1700000000000},
                  {"title":"Reversed","startTime":1700003600000,"endTime":1700000000000},
                  {"title":"Equal","startTime":1700000000000,"endTime":1700000000000}
                ]}}
                """.trimIndent(),
            )
        }
        val source = AirtelCatalogSource(CatalogHttp(http(provider)))
        val programmes = source.guide(
            session(),
            listOf(ProviderChannel(id = "airtel_1001", name = "Star Plus", guideId = "1001")),
            LocalDate.of(2026, 12, 4),
        )

        assertEquals(listOf("Valid"), programmes.map { it.title })
        assertEquals(1_700_000_000_000L, programmes[0].startMillis)
        assertEquals(1_700_003_600_000L, programmes[0].endMillis)
    }

    @Test(expected = IOException::class)
    fun `guide surfaces an upstream success false as a failure`() {
        runBlocking {
            val provider = FakeProvider {
                response(
                    it,
                    """
                    {"success":false,"programGuide":{"1001":[
                      {"title":"Show","startTime":1700000000000,"endTime":1700003600000}
                    ]}}
                    """.trimIndent(),
                )
            }
            val source = AirtelCatalogSource(CatalogHttp(http(provider)))
            source.guide(
                session(),
                listOf(ProviderChannel(id = "airtel_1001", name = "Star Plus", guideId = "1001")),
                LocalDate.of(2026, 12, 4),
            )
        }
    }

    @Test(expected = IOException::class)
    fun `an incomplete session is rejected before a request`() {
        runBlocking {
            val provider = FakeProvider { response(it, """{"channels":[]}""") }
            val source = AirtelCatalogSource(CatalogHttp(http(provider)))
            source.channels(
                ProviderSession(
                    provider = ProviderId.AIRTEL_XSTREAM,
                    credentials = ProviderCredentials.of(mapOf(AirtelProtocol.KEY_UID to "uid-only")),
                ),
            )
        }
    }
}
