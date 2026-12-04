package tv.own.owntv.providers.playbox

import java.io.IOException
import java.time.LocalDate
import java.util.Collections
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

class PlayboxTvCatalogSourceTest {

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

    private fun source(http: ScriptedHttp): PlayboxTvCatalogSource =
        PlayboxTvCatalogSource(CatalogHttp(OkHttpClient.Builder().addInterceptor(http).build()))

    private fun session(token: String = "fixture-token"): ProviderSession = ProviderSession(
        provider = ProviderId.PLAYBOX_TV,
        credentials = ProviderCredentials.of(mapOf("token" to token)),
        issuedAtEpochMillis = 0,
    )

    @Test
    fun `channels walks page rows then legacy lists and maps canonical ids`() = runBlocking {
        val http = ScriptedHttp {
            response(
                """
                {"statusCode":200,"page":{"body":{"rows":[
                  {"items":[
                    {"id":"abc","name":"Name A","text":{"title":"Title A"},
                     "media":{"thumbnail":"https://cdn.example/a.png","poster":"poster-a"},
                     "channelNumber":101},
                    {"id":"def","name":"Name B","media":{"poster":"https://cdn.example/b.png"}},
                    {"id":"bad/id","name":"Rejected"}
                  ]}
                ]}},
                "livetv":[
                  {"id":"abc","name":"Duplicate A"},
                  {"id":"ghi","name":"Legacy G","channelNumber":5}
                ],
                "data":[
                  {"id":"jkl","name":"Data J"},
                  {"id":"ghi","name":"Duplicate G"}
                ]}
                """.trimIndent(),
            )
        }

        val channels = source(http).channels(session())

        assertEquals(listOf("pb_abc", "pb_def", "pb_ghi", "pb_jkl"), channels.map { it.id })
        assertEquals(listOf("Title A", "Name B", "Legacy G", "Data J"), channels.map { it.name })
        assertEquals("https://cdn.example/a.png", channels[0].logoUrl)
        assertEquals("https://cdn.example/b.png", channels[1].logoUrl)
        assertNull(channels[0].category)
        assertEquals(101, channels[0].number)
        assertNull(channels[1].number)
        assertEquals(5, channels[2].number)
        assertTrue(channels.all { it.guideId == it.id })

        val request = http.requests.single()
        assertEquals(
            "https://da1scxjqfmdtz.cloudfront.net/" +
                "v3/page/livetv2?langs=hi&identifier=1&countryCode=in",
            request.url.toString(),
        )
        assertEquals("26ltmN6aCCcIVAmUDcEm8gYkTSmS9vIaxdJ11P30", request.header("X-API-Key"))
        assertNull(request.header("Authorization"))
    }

    @Test
    fun `channels requires a signed-in session without calling the catalogue`() = runBlocking {
        val http = ScriptedHttp { response("{}") }

        try {
            source(http).channels(
                ProviderSession(
                    provider = ProviderId.PLAYBOX_TV,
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
    fun `guide is explicitly unsupported`() = runBlocking {
        val http = ScriptedHttp { response("{}") }

        val guide = source(http).guide(
            session(),
            listOf(ProviderChannel(id = "pb_abc", name = "Title A")),
            LocalDate.parse("2026-10-28"),
        )

        assertNull(guide)
        assertTrue(http.requests.isEmpty())
    }
}
