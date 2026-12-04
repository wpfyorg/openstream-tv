package tv.own.owntv.providers.jiotv

import java.io.IOException
import java.time.Instant
import java.time.LocalDate
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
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
import org.junit.Assert.fail
import org.junit.Test
import tv.own.owntv.providers.ProviderCredentials
import tv.own.owntv.providers.ProviderId
import tv.own.owntv.providers.ProviderSession
import tv.own.owntv.providers.catalog.CatalogHttp
import tv.own.owntv.providers.catalog.ProviderChannel
import tv.own.owntv.providers.catalog.ProviderProgramme

class JioTvCatalogSourceTest {

    private class ScriptedHttp(private val respond: (Request) -> Response) : Interceptor {
        val requests: MutableList<Request> = Collections.synchronizedList(mutableListOf<Request>())

        override fun intercept(chain: Interceptor.Chain): Response {
            val request = chain.request()
            requests += request
            return respond(request)
        }
    }

    private fun response(code: Int, body: String): Response = Response.Builder()
        .request(Request.Builder().url("https://example.invalid/").build())
        .protocol(Protocol.HTTP_1_1)
        .code(code)
        .message("test")
        .body(body.toResponseBody("application/json".toMediaType()))
        .build()

    private fun source(http: ScriptedHttp, nowMillis: () -> Long = { FIXED_NOW_MILLIS }): JioTvCatalogSource {
        val client = OkHttpClient.Builder().addInterceptor(http).build()
        return JioTvCatalogSource(CatalogHttp(client), nowMillis)
    }

    private fun session(credentials: Map<String, String> = JIO_CREDENTIALS): ProviderSession =
        ProviderSession(
            provider = ProviderId.JIOTV,
            credentials = ProviderCredentials.of(credentials),
            issuedAtEpochMillis = 0,
        )

    @Test
    fun `channels maps upstream rows and sends the established auth headers`() = runBlocking {
        val http = ScriptedHttp {
            response(
                200,
                """
                {"code":200,"message":"ok","result":[
                  {"channel_id":154,"channel_name":"Sony SAB","channelCategoryId":5,
                   "logoUrl":"https://jiotv.catchup.cdn.jio.com/logo/154.png"},
                  {"channel_id":"299","channel_name":"Sports One","channelCategoryId":"8"}
                ]}
                """.trimIndent(),
            )
        }

        val channels = source(http).channels(session())

        assertEquals(listOf("154", "299"), channels.map { it.id })
        assertEquals(listOf("Sony SAB", "Sports One"), channels.map { it.name })
        assertEquals(listOf("Entertainment", "Sports"), channels.map { it.category })
        assertEquals(
            "https://jiotv.catchup.cdn.jio.com/logo/154.png",
            channels.first().logoUrl,
        )
        assertNull(channels.last().logoUrl)
        assertNull(channels.first().number)
        assertEquals("154", channels.first().guideId)

        val request = http.requests.single()
        assertEquals(
            "https://jiotvapi.cdn.jio.com/apis/v3.1/getMobileChannelList/get/" +
                "?langId=6&os=android&devicetype=phone&usertype=JIO&version=315&langId=6",
            request.url.toString(),
        )
        assertEquals("sso-token", request.header("ssoToken"))
        assertEquals("crm-1", request.header("crmid"))
        assertEquals("unique-1", request.header("uniqueId"))
        assertEquals("access-token", request.header("accesstoken"))
    }

    @Test
    fun `channels pins logo resolution to the JioTV image CDN and drops unsafe relative values`() =
        runBlocking {
            val http = ScriptedHttp {
                response(
                    200,
                    """
                    {"code":200,"message":"ok","result":[
                      {"channel_id":154,"channel_name":"Relative","logoUrl":"154.png"},
                      {"channel_id":155,"channel_name":"Absolute HTTPS",
                       "logoUrl":"https://jiotv.catchup.cdn.jio.com/logo/155.png"},
                      {"channel_id":156,"channel_name":"Absolute HTTP",
                       "logoUrl":"http://legacy.example/156.png"},
                      {"channel_id":157,"channel_name":"Off-host scheme relative",
                       "logoUrl":"//other.example/157.png"},
                      {"channel_id":158,"channel_name":"Slash only","logoUrl":"/"},
                      {"channel_id":159,"channel_name":"Query only","logoUrl":"?cache=159"},
                      {"channel_id":160,"channel_name":"Path escape",
                       "logoUrl":"../../elsewhere/160.png"},
                      {"channel_id":161,"channel_name":"Blank","logoUrl":"   "}
                    ]}
                    """.trimIndent(),
                )
            }

            val channels = source(http).channels(session())

            assertEquals(
                listOf(
                    "https://jiotv.catchup.cdn.jio.com/dare_images/images/154.png",
                    "https://jiotv.catchup.cdn.jio.com/logo/155.png",
                    "http://legacy.example/156.png",
                    // Off-host scheme-relative, slash-only, query-only and path escape values
                    // have no verified image under the CDN path, so no CDN URL is invented.
                    null,
                    null,
                    null,
                    null,
                    null,
                ),
                channels.map { it.logoUrl },
            )
        }

    @Test
    fun `channels stays public when the session carries no credentials`() = runBlocking {
        val http = ScriptedHttp { response(200, """{"result":[]}""") }

        val channels = source(http).channels(
            ProviderSession(
                provider = ProviderId.JIOTV,
                credentials = ProviderCredentials.empty(),
                issuedAtEpochMillis = 0,
            ),
        )

        assertTrue(channels.isEmpty())
        val request = http.requests.single()
        assertNull(request.header("ssoToken"))
        assertNull(request.header("accesstoken"))
    }

    @Test
    fun `guide applies the stale server-date correction and maps millisecond epochs`() = runBlocking {
        val http = ScriptedHttp { request ->
            when (request.url.queryParameter("offset")) {
                "2" -> response(
                    200,
                    """
                    {"epg":[{"serverDate":"2026-10-27T00:00:00.000Z",
                             "showname":"Stale row","startEpoch":1,"endEpoch":2}]}
                    """.trimIndent(),
                )
                "3" -> response(
                    200,
                    """
                    {"epg":[
                      {"showname":"Morning News","description":"Bulletin",
                       "startEpoch":1793923200000,"endEpoch":1793926800000},
                      {"showname":"","startEpoch":1793926800000,"endEpoch":1793930400000},
                      {"showname":"Broken","startEpoch":1793930400000,"endEpoch":1793930400000}
                    ]}
                    """.trimIndent(),
                )
                else -> response(500, "{}")
            }
        }

        val channels = listOf(
            tv.own.owntv.providers.catalog.ProviderChannel(
                id = "sl154",
                name = "Sony SAB",
                guideId = "154",
            ),
        )
        val programmes = source(http).guide(session(), channels, LocalDate.parse("2026-10-30"))

        assertEquals(2, http.requests.size)
        assertEquals(
            listOf("2", "3"),
            http.requests.map { it.url.queryParameter("offset") },
        )
        assertTrue(http.requests.all { it.url.queryParameter("channel_id") == "154" })
        assertTrue(http.requests.all { it.header("User-Agent") == "okhttp/4.12.0" })
        assertTrue(http.requests.all { it.header("ssoToken") == null })

        val programme = programmes.single()
        assertEquals("sl154", programme.channelId)
        assertEquals("Morning News", programme.title)
        assertEquals(1793923200000L, programme.startMillis)
        assertEquals(1793926800000L, programme.endMillis)
        assertEquals("Bulletin", programme.description)
    }

    @Test
    fun `guide falls back to the first response when the corrected retry fails`() = runBlocking {
        val http = ScriptedHttp { request ->
            if (request.url.queryParameter("offset") == "0") {
                response(
                    200,
                    """
                    {"epg":[{"serverDate":"2026-10-01T00:00:00.000Z",
                             "showname":"Original","startEpoch":10,"endEpoch":20}]}
                    """.trimIndent(),
                )
            } else {
                throw java.io.IOException("synthetic retry failure")
            }
        }

        val channels = listOf(
            tv.own.owntv.providers.catalog.ProviderChannel(id = "154", name = "Sony SAB"),
        )
        val programmes = source(http).guide(session(), channels, LocalDate.parse("2026-10-28"))

        assertEquals(listOf("Original"), programmes.map { it.title })
        assertEquals(listOf("0", "27"), http.requests.map { it.url.queryParameter("offset") })
    }

    @Test
    fun `guide falls back to the first response when the corrected retry is not JSON`() = runBlocking {
        val http = ScriptedHttp { request ->
            if (request.url.queryParameter("offset") == "0") {
                response(
                    200,
                    """
                    {"epg":[{"serverDate":"2026-10-01T00:00:00.000Z",
                             "showname":"Original","startEpoch":10,"endEpoch":20}]}
                    """.trimIndent(),
                )
            } else {
                // HTTP 200 with a body that is not the guide's JSON: the correction read itself
                // succeeded, but parsing the corrected response fails.
                response(200, "not json")
            }
        }

        val channels = listOf(
            ProviderChannel(id = "154", name = "Sony SAB"),
        )
        val programmes = source(http).guide(session(), channels, LocalDate.parse("2026-10-28"))

        assertEquals(listOf("Original"), programmes.map { it.title })
        assertEquals(listOf("0", "27"), http.requests.map { it.url.queryParameter("offset") })
    }

    @Test
    fun `guide returns an empty list for a supported provider with no programmes`() = runBlocking {
        val http = ScriptedHttp { response(200, """{"epg":[{"serverDate":"2026-10-28T00:00:00Z"}]}""") }

        val channels = listOf(
            tv.own.owntv.providers.catalog.ProviderChannel(id = "154", name = "Sony SAB"),
        )
        val programmes = source(http).guide(session(), channels, LocalDate.parse("2026-10-28"))

        assertTrue(programmes.isEmpty())
    }

    @Test
    fun `guide keeps successful siblings when a channel read fails`() = runBlocking {
        val http = ScriptedHttp { request ->
            when (request.url.queryParameter("channel_id")) {
                // An HTTP refusal and a body that is not the guide's JSON must both stay local to
                // their own channel.
                "154" -> response(500, "{}")
                "156" -> response(200, "not json")
                else -> response(
                    200,
                    """{"epg":[{"showname":"Good row","startEpoch":100,"endEpoch":200}]}""",
                )
            }
        }
        val channels = listOf(
            ProviderChannel(id = "c154", name = "Refused", guideId = "154"),
            ProviderChannel(id = "c155", name = "Good", guideId = "155"),
            ProviderChannel(id = "c156", name = "Bad JSON", guideId = "156"),
        )

        val programmes = source(http).guide(session(), channels, LocalDate.parse("2026-10-28"))

        assertEquals(listOf("c155"), programmes.map { it.channelId })
        assertEquals(listOf("Good row"), programmes.map { it.title })
    }

    @Test
    fun `guide fails when every attempted channel failed`() = runBlocking {
        val http = ScriptedHttp { response(500, "{}") }
        val channels = listOf(
            ProviderChannel(id = "c154", name = "One", guideId = "154"),
            ProviderChannel(id = "c155", name = "Two", guideId = "155"),
        )

        try {
            source(http).guide(session(), channels, LocalDate.parse("2026-10-28"))
            fail("expected an IOException")
        } catch (_: IOException) {
            // A guide load error is the wanted outcome; no partial empty list is returned.
        }
    }

    @Test
    fun `guide returns empty when no channel has an upstream guide id`() = runBlocking {
        val http = ScriptedHttp { response(500, "{}") }
        val channels = listOf(ProviderChannel(id = "c154", name = "Skipped", guideId = null))

        val programmes = source(http).guide(session(), channels, LocalDate.parse("2026-10-28"))

        assertTrue(programmes.isEmpty())
        assertTrue(http.requests.isEmpty())
    }

    @Test
    fun `guide propagates cancellation instead of returning a partial result`() = runBlocking {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val completed = AtomicReference<List<ProviderProgramme>?>(null)
        val http = ScriptedHttp { request ->
            if (request.url.queryParameter("channel_id") == "154") {
                started.countDown()
                release.await(5, TimeUnit.SECONDS)
            }
            response(
                200,
                """{"epg":[{"showname":"Row","startEpoch":100,"endEpoch":200}]}""",
            )
        }
        val channels = listOf(
            ProviderChannel(id = "c154", name = "Slow", guideId = "154"),
            ProviderChannel(id = "c155", name = "Fast", guideId = "155"),
        )

        val job = launch(Dispatchers.IO) {
            completed.set(source(http).guide(session(), channels, LocalDate.parse("2026-10-28")))
        }
        assertTrue(started.await(5, TimeUnit.SECONDS))
        job.cancel()
        release.countDown()
        job.join()

        assertTrue(job.isCancelled)
        assertNull(completed.get())
    }

    private companion object {
        val FIXED_NOW_MILLIS: Long = Instant.parse("2026-10-28T10:00:00Z").toEpochMilli()

        val JIO_CREDENTIALS = mapOf(
            "ssoToken" to "sso-token",
            "crm" to "crm-1",
            "uniqueId" to "unique-1",
            "accessToken" to "access-token",
        )
    }
}
