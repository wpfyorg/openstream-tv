package tv.own.owntv.providers.fastway

import java.io.IOException
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.util.Collections
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONObject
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

class FastwayCatalogSourceTest {

    private class ScriptedHttp(private val respond: (Request) -> Response) : Interceptor {
        val requests: MutableList<Request> = Collections.synchronizedList(mutableListOf<Request>())

        override fun intercept(chain: Interceptor.Chain): Response {
            val request = chain.request()
            requests += request
            return respond(request)
        }
    }

    private fun response(body: String, code: Int = 200): Response = Response.Builder()
        .request(Request.Builder().url("https://example.invalid/").build())
        .protocol(Protocol.HTTP_1_1)
        .code(code)
        .message("test")
        .body(body.toResponseBody("application/json".toMediaType()))
        .build()

    private fun envelope(vararg rows: String): Response =
        response("""{"status_code":0,"response_object":[${rows.joinToString(",")}]}""")

    private fun source(http: ScriptedHttp): FastwayCatalogSource =
        FastwayCatalogSource(CatalogHttp(OkHttpClient.Builder().addInterceptor(http).build()))

    private fun session(token: String = "fixture-token"): ProviderSession = ProviderSession(
        provider = ProviderId.FASTWAY,
        credentials = ProviderCredentials.of(mapOf("access_token" to token)),
        issuedAtEpochMillis = 0,
    )

    private fun Request.bodyText(): String = body?.let { body ->
        Buffer().also { body.writeTo(it) }.readUtf8()
    }.orEmpty()

    @Test
    fun `channels keeps subscribed live rows and sends the account auth header`() = runBlocking {
        val http = ScriptedHttp { request ->
            when (request.url.encodedPath) {
                "/apiv2/channels/genre" -> envelope(
                    """{"id":5,"name":"SPORTS"}""",
                    """{"id":8,"name":"MOVIES"}""",
                    """{"id":9,"name":"Favorites"}""",
                    """{"id":10,"name":"RADIO"}""",
                )
                "/apiv2/channels/list" -> envelope(
                    """{"id":1,"genre_id":5,"channel_number":2,"title":"Z Sports",
                        "icon_url":"https://cdn.example/1.png","stream_url":"http://cdn.example/1",
                        "channel_mode":"live"}""",
                    """{"id":2,"genre_id":8,"channel_number":1,"title":"A Movie",
                        "stream_url":"http://cdn.example/2","channel_mode":"LIVE"}""",
                    """{"id":3,"genre_id":10,"channel_number":3,"title":"Radio One",
                        "stream_url":"http://cdn.example/3","channel_mode":"live"}""",
                    """{"id":4,"genre_id":9,"channel_number":4,"title":"Favourites",
                        "stream_url":"http://cdn.example/4","channel_mode":"live"}""",
                    """{"id":5,"genre_id":5,"channel_number":5,"title":"No Stream",
                        "stream_url":"","channel_mode":"live"}""",
                    """{"id":6,"genre_id":5,"channel_number":6,"title":"On Demand",
                        "stream_url":"http://cdn.example/6","channel_mode":"vod"}""",
                    """{"id":7,"genre_id":5,"channel_number":7,"title":"Unsubscribed",
                        "stream_url":"http://cdn.example/7","channel_mode":"live"}""",
                )
                "/apiv2/channels/sublist" -> envelope(
                    """{"id":1}""",
                    """{"id":2}""",
                    """{"id":3}""",
                    """{"id":4}""",
                    """{"id":5}""",
                    """{"id":6}""",
                )
                else -> response("{}", 404)
            }
        }

        val channels = source(http).channels(session())

        assertEquals(listOf("fw_2", "fw_1"), channels.map { it.id })
        assertEquals(listOf("A Movie", "Z Sports"), channels.map { it.name })
        assertEquals(listOf("Movies", "Sports"), channels.map { it.category })
        assertEquals(listOf(1, 2), channels.map { it.number })
        assertEquals("https://cdn.example/1.png", channels.last().logoUrl)
        assertEquals("fw_1", channels.last().guideId)

        assertEquals(3, http.requests.size)
        assertTrue(http.requests.all { it.header("auth") == "auth=fixture-token" })
        assertEquals(
            listOf("GET", "POST", "GET"),
            http.requests.map { it.method },
        )
        assertEquals(
            "platform=2",
            http.requests.last().url.query,
        )
        assertEquals("", http.requests[1].bodyText())
    }

    @Test
    fun `channels refuses to call upstream without an access token`() = runBlocking {
        val http = ScriptedHttp { response("{}", 500) }

        try {
            source(http).channels(
                ProviderSession(
                    provider = ProviderId.FASTWAY,
                    credentials = ProviderCredentials.empty(),
                    issuedAtEpochMillis = 0,
                ),
            )
            fail("expected an IOException")
        } catch (_: IOException) {
            assertTrue(http.requests.isEmpty())
        }
    }

    @Test
    fun `guide batches epg numbers by one hundred`() = runBlocking {
        val http = ScriptedHttp { request ->
            if (request.url.encodedPath == "/apiv2/channels/epg/") {
                envelope()
            } else {
                response("{}", 404)
            }
        }
        val channels = (1..101).map { number ->
            ProviderChannel(id = "fw_$number", name = "Channel $number", number = number)
        }

        source(http).guide(session(), channels, LocalDate.parse("2026-10-28"))

        assertEquals(2, http.requests.size)
        val batches = http.requests.map { request ->
            JSONObject(request.bodyText()).getJSONArray("number")
        }
        assertEquals(listOf(100, 1), batches.map { it.length() })
        assertEquals(101, batches[1].getInt(0))
        val firstBody = JSONObject(http.requests.first().bodyText())
        assertEquals(5.5, firstBody.getDouble("device_timezone"), 0.0)
        assertEquals(2, firstBody.getInt("timeshift"))
    }

    @Test
    fun `guide maps IST epochs to milliseconds and keeps only the requested IST day`() = runBlocking {
        val requested = LocalDate.parse("2026-10-28")
        val morningStart = istSeconds("2026-10-28T06:00:00")
        val morningEnd = istSeconds("2026-10-28T07:00:00")
        val utcStart = LocalDateTime.parse("2026-10-28T00:30:00")
            .toEpochSecond(ZoneOffset.UTC)
        val utcEnd = LocalDateTime.parse("2026-10-28T01:30:00")
            .toEpochSecond(ZoneOffset.UTC)
        val http = ScriptedHttp { request ->
            if (request.url.encodedPath != "/apiv2/channels/epg/") {
                response("{}", 404)
            } else {
                envelope(
                    """{"number":5,"title":"Morning News","description":"Bulletin",
                        "programstart":"2026-10-28 06:00:00",
                        "programend":"2026-10-28 07:00:00"}""",
                    """{"number":"5","title":"Morning News","description":"Bulletin",
                        "programStart":"2026-10-28 06:00:00",
                        "programEnd":"2026-10-28 07:00:00"}""",
                    """{"number":5,"title":"Next Day","programstart":"2026-10-29 06:00:00",
                        "programend":"2026-10-29 07:00:00"}""",
                    """{"number":5,"title":"Broken","programstart":"2026-10-28 08:00:00",
                        "programend":"2026-10-28 08:00:00"}""",
                    """{"number":5,"title":"   ","programstart":"2026-10-28 09:00:00",
                        "programend":"2026-10-28 10:00:00"}""",
                    """{"number":6,"title":"UTC Show",
                        "programstart":"2026-10-28T00:30:00Z",
                        "programend":"2026-10-28T01:30:00Z"}""",
                )
            }
        }
        val channels = listOf(
            ProviderChannel(id = "fw_1", name = "One", number = 5),
            ProviderChannel(id = "fw_2", name = "Two", number = 6),
        )

        val programmes = source(http).guide(session(), channels, requested)

        assertEquals(2, programmes.size)
        val byChannel = programmes.groupBy { it.channelId }
        val morning = byChannel.getValue("fw_1").single()
        assertEquals("Morning News", morning.title)
        assertEquals("Bulletin", morning.description)
        assertEquals(morningStart * 1000L, morning.startMillis)
        assertEquals(morningEnd * 1000L, morning.endMillis)
        val utc = byChannel.getValue("fw_2").single()
        assertEquals("UTC Show", utc.title)
        assertNull(utc.description)
        assertEquals(utcStart * 1000L, utc.startMillis)
        assertEquals(utcEnd * 1000L, utc.endMillis)
    }

    @Test
    fun `guide keeps a programme crossing midnight when another starts on the requested day`() =
        runBlocking {
            val requested = LocalDate.parse("2026-10-28")
            val http = ScriptedHttp { request ->
                if (request.url.encodedPath != "/apiv2/channels/epg/") {
                    response("{}", 404)
                } else {
                    envelope(
                        """{"number":5,"title":"Late Film",
                            "programstart":"2026-10-27 23:00:00",
                            "programend":"2026-10-28 01:00:00"}""",
                        """{"number":5,"title":"Early Show",
                            "programstart":"2026-10-28 01:00:00",
                            "programend":"2026-10-28 02:00:00"}""",
                        """{"number":5,"title":"Previous Day",
                            "programstart":"2026-10-27 22:00:00",
                            "programend":"2026-10-27 23:00:00"}""",
                        """{"number":5,"title":"Next Day",
                            "programstart":"2026-10-29 00:00:00",
                            "programend":"2026-10-29 01:00:00"}""",
                    )
                }
            }
            val channels = listOf(ProviderChannel(id = "fw_5", name = "Five", number = 5))

            val programmes = source(http).guide(session(), channels, requested)

            // Start-date filtering would drop Late Film as soon as Early Show matched, leaving the
            // current programme missing at 00:30. The requested IST day overlaps both.
            assertEquals(listOf("Late Film", "Early Show"), programmes.map { it.title })
        }

    @Test
    fun `guide drops a channel response when nothing overlaps the requested IST day`() =
        runBlocking {
            val requested = LocalDate.parse("2026-10-28")
            val http = ScriptedHttp { request ->
                if (request.url.encodedPath != "/apiv2/channels/epg/") {
                    response("{}", 404)
                } else {
                    envelope(
                        """{"number":5,"title":"Previous Day",
                            "programstart":"2026-10-27 22:00:00",
                            "programend":"2026-10-27 23:00:00"}""",
                        """{"number":5,"title":"Next Day",
                            "programstart":"2026-10-29 00:00:00",
                            "programend":"2026-10-29 01:00:00"}""",
                    )
                }
            }
            val channels = listOf(ProviderChannel(id = "fw_5", name = "Five", number = 5))

            val programmes = source(http).guide(session(), channels, requested)

            // There is no fallback to the whole response: off-day entries must not leak into the
            // requested guide day.
            assertTrue(programmes.isEmpty())
        }

    @Test
    fun `guide keeps overlaps per channel and drops a channel with no coverage`() = runBlocking {
        val requested = LocalDate.parse("2026-10-28")
        val http = ScriptedHttp { request ->
            if (request.url.encodedPath != "/apiv2/channels/epg/") {
                response("{}", 404)
            } else {
                envelope(
                    """{"number":5,"title":"On Day",
                        "programstart":"2026-10-28 06:00:00",
                        "programend":"2026-10-28 07:00:00"}""",
                    """{"number":6,"title":"Previous Day",
                        "programstart":"2026-10-27 22:00:00",
                        "programend":"2026-10-27 23:00:00"}""",
                    """{"number":6,"title":"Next Day",
                        "programstart":"2026-10-29 00:00:00",
                        "programend":"2026-10-29 01:00:00"}""",
                )
            }
        }
        val channels = listOf(
            ProviderChannel(id = "fw_5", name = "Five", number = 5),
            ProviderChannel(id = "fw_6", name = "Six", number = 6),
        )

        val programmes = source(http).guide(session(), channels, requested)

        assertEquals(listOf("On Day"), programmes.map { it.title })
        assertEquals(listOf("fw_5"), programmes.map { it.channelId })
    }

    @Test
    fun `programme timestamps without a zone are IST and keep explicit offsets`() {
        val ist = istSeconds("2026-10-28T15:00:00")
        assertEquals(ist, parseFastwayEpochSeconds("2026-10-28 15:00:00"))
        assertEquals(ist, parseFastwayEpochSeconds("2026-10-28T15:00:00+05:30"))
        assertEquals(
            LocalDateTime.parse("2026-10-28T09:30:00").toEpochSecond(ZoneOffset.UTC),
            parseFastwayEpochSeconds("2026-10-28T09:30:00Z"),
        )
        assertNull(parseFastwayEpochSeconds("not a date"))
        assertNull(parseFastwayEpochSeconds(""))
    }

    private fun istSeconds(value: String): Long =
        LocalDateTime.parse(value).toEpochSecond(ZoneOffset.ofHoursMinutes(5, 30))
}
