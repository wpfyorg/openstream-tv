package tv.own.owntv.providers.vzy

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
import okio.Buffer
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

/**
 * Drives [VzyCatalogSource] through an offline interceptor. The fixtures use synthetic Kaltura
 * assets and session values; no anonymous Kaltura session is requested and no live asset exists.
 */
class VzyCatalogSourceTest {

    private class RecordedRequest(val request: Request, val body: String)

    private class FakeProvider(
        private val respond: (RecordedRequest) -> Response,
    ) : Interceptor {
        val requests = mutableListOf<RecordedRequest>()

        override fun intercept(chain: Interceptor.Chain): Response {
            val request = chain.request()
            val body = request.body?.let { payload ->
                Buffer().also(payload::writeTo).readUtf8()
            }.orEmpty()
            val recorded = RecordedRequest(request, body)
            requests += recorded
            return respond(recorded)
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

    private fun session(serviceBase: String = DEFAULT_SERVICE): ProviderSession = ProviderSession(
        provider = ProviderId.VZY,
        credentials = ProviderCredentials.of(
            mapOf(
                "ks" to "anonymous-ks",
                "udid" to "ATV_0123456789abcdef",
                "epgCollectionId" to "366801",
                "serviceBase" to serviceBase,
            ),
        ),
    )

    private fun asset(
        id: Long,
        name: String,
        entitlement: String,
        number: Int? = null,
        images: String = "[]",
    ): JSONObject = JSONObject()
        .put("id", id)
        .put("name", name)
        .put(
            "metas",
            JSONObject()
                .put("EntitlementType", JSONObject().put("value", entitlement))
                .apply {
                    number?.let { put("ChannelNumber", JSONObject().put("value", it)) }
                },
        )
        .put("images", JSONArray(images))

    @Test
    fun `channels page through the free tier and ignore premium rows`() = runBlocking {
        val provider = FakeProvider { recorded ->
            val page = JSONObject(recorded.body).getJSONObject("pager").getInt("pageIndex")
            val objects = when (page) {
                1 -> listOf(
                    asset(
                        id = 1,
                        name = "Free One",
                        entitlement = "Free",
                        number = 1,
                        images = """[
                          {"imageTypeName":"1x1","url":"https://img.example/1-square.png"},
                          {"imageTypeName":"16x9","url":"https://img.example/1-wide.png"}
                        ]""",
                    ),
                    asset(id = 2, name = "Paid Two", entitlement = "Premium"),
                )
                2 -> listOf(
                    asset(id = 3, name = "Free Three", entitlement = "Free", number = 3),
                )
                else -> emptyList()
            }
            response(
                recorded.request,
                """{"result":{"totalCount":3,"objects":[${objects.joinToString(",")}]}}""",
            )
        }
        val source = VzyCatalogSource(CatalogHttp(http(provider)))
        val channels = source.channels(session())

        assertEquals(listOf("vzy_1", "vzy_3"), channels.map { it.id })
        assertEquals(
            ProviderChannel(
                id = "vzy_1",
                name = "Free One",
                category = null,
                logoUrl = "https://img.example/1-wide.png",
                guideId = "1",
                number = 1,
            ),
            channels[0],
        )
        assertEquals("3", channels[1].guideId)
        assertEquals(3, channels[1].number)
        assertNull(channels[1].logoUrl)

        assertEquals(2, provider.requests.size)
        assertEquals(
            listOf(1, 2),
            provider.requests.map {
                JSONObject(it.body).getJSONObject("pager").getInt("pageIndex")
            },
        )
        val first = provider.requests[0]
        assertEquals("POST", first.request.method)
        assertEquals("5093.dsp1.ott.kaltura.com", first.request.url.host)
        assertEquals("/api_v3/service/asset/action/list", first.request.url.encodedPath)
        assertEquals("okhttp/4.12.0", first.request.header("User-Agent"))
        val body = JSONObject(first.body)
        assertEquals("anonymous-ks", body.getString("ks"))
        assertEquals("11.0.2.1", body.getString("apiVersion"))
        val filter = body.getJSONObject("filter")
        assertEquals("KalturaChannelFilter", filter.getString("objectType"))
        assertEquals(366801L, filter.getLong("idEqual"))
        assertEquals("ChannelNumber", filter.getJSONObject("dynamicOrderBy").getString("name"))
        assertEquals("META_ASC", filter.getJSONObject("dynamicOrderBy").getString("orderBy"))
        assertEquals(200, body.getJSONObject("pager").getInt("pageSize"))
        assertTrue(first.request.url.query == null)
    }

    @Test
    fun `a non-provider service base falls back before sending the session`() = runBlocking {
        val provider = FakeProvider { recorded ->
            response(recorded.request, """{"result":{"totalCount":0,"objects":[]}}""")
        }
        val source = VzyCatalogSource(CatalogHttp(http(provider)))
        val channels = source.channels(
            session(serviceBase = "https://collector.example.com/api_v3/service/"),
        )

        assertTrue(channels.isEmpty())
        val request = provider.requests.single().request
        assertEquals("https://5093.dsp1.ott.kaltura.com/api_v3/service/asset/action/list", request.url.toString())
    }

    @Test(expected = IOException::class)
    fun `a Kaltura application error is a failed catalogue read not an empty one`() {
        runBlocking {
            val provider = FakeProvider { recorded ->
                response(
                    recorded.request,
                    """{"result":{"error":{"code":"INVALID_KS","message":"expired"}}}""",
                )
            }
            VzyCatalogSource(CatalogHttp(http(provider))).channels(session())
        }
    }

    @Test(expected = IOException::class)
    fun `a root-level Kaltura error fails the catalogue read`() {
        runBlocking {
            val provider = FakeProvider { recorded ->
                response(
                    recorded.request,
                    """{"objectType":"KalturaAPIException","error":{"code":"500011"}}""",
                )
            }
            VzyCatalogSource(CatalogHttp(http(provider))).channels(session())
        }
    }

    @Test(expected = IOException::class)
    fun `a Kaltura application error fails the guide read`() {
        runBlocking {
            val provider = FakeProvider { recorded ->
                response(
                    recorded.request,
                    """{"result":{"error":{"code":"500016","message":"session expired"}}}""",
                )
            }
            VzyCatalogSource(CatalogHttp(http(provider))).guide(
                session(),
                listOf(ProviderChannel(id = "vzy_1", name = "Free One", guideId = "1")),
                LocalDate.of(2026, 12, 4),
            )
        }
    }

    @Test
    fun `guide maps seconds to millis only for the requested channels`() = runBlocking {
        val provider = FakeProvider { recorded ->
            response(
                recorded.request,
                """
                {"epgChunk":{
                  "1":[{"id":9,"name":"Show","description":"Description",
                        "startDate":1793923200,"endDate":1793926800}],
                  "99":[{"name":"Not requested","startDate":1793923200,"endDate":1793926800}]
                }}
                """.trimIndent(),
            )
        }
        val source = VzyCatalogSource(CatalogHttp(http(provider)))
        val day = LocalDate.of(2026, 12, 4)
        val channels = listOf(
            ProviderChannel(id = "vzy_1", name = "Free One", guideId = "1"),
            ProviderChannel(id = "vzy_3", name = "Free Three", guideId = "3"),
            ProviderChannel(id = "not-a-vzy-id", name = "Ignored", guideId = "x"),
        )
        val programmes = source.guide(session(), channels, day)

        assertEquals(1, programmes.size)
        assertEquals("vzy_1", programmes[0].channelId)
        assertEquals("Show", programmes[0].title)
        assertEquals(1_793_923_200_000L, programmes[0].startMillis)
        assertEquals(1_793_926_800_000L, programmes[0].endMillis)
        assertEquals("Description", programmes[0].description)

        val request = provider.requests.single().request
        assertEquals("cache.dsp1.ott.kaltura.com", request.url.host)
        assertEquals(
            "/api_v3/service/epg/action/get/date/${day.toEpochDay() * 86_400}/slots/all",
            request.url.encodedPath,
        )
        assertEquals("1,3", request.url.queryParameter("channels"))
        assertEquals("1", request.url.queryParameter("pageIndex"))
        assertEquals("100", request.url.queryParameter("pageSize"))
        val zone = ZoneId.systemDefault()
        val offset = zone.rules
            .getOffset(day.atStartOfDay(zone).toInstant())
            .totalSeconds / 60
        assertEquals(offset.toString(), request.url.queryParameter("offsetInMin"))
        assertEquals("Bearer anonymous-ks", request.header("Authorization"))
        assertEquals("okhttp/4.12.0", request.header("User-Agent"))
    }

    @Test(expected = IOException::class)
    fun `an expired anonymous session is rejected before a request`() {
        runBlocking {
            val provider = FakeProvider { recorded ->
                response(recorded.request, """{"result":{"totalCount":0,"objects":[]}}""")
            }
            val source = VzyCatalogSource(CatalogHttp(http(provider)))
            source.channels(
                ProviderSession(
                    provider = ProviderId.VZY,
                    credentials = ProviderCredentials.of(mapOf("ks" to "anonymous-ks")),
                    issuedAtEpochMillis = 0,
                    expiresAtEpochMillis = 1,
                ),
            )
        }
    }

    private companion object {
        const val DEFAULT_SERVICE = "https://5093.dsp1.ott.kaltura.com/api_v3/service/"
    }
}
