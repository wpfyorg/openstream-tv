package tv.own.owntv.providers.tataplay

import java.util.Base64
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.providers.ProviderAccount
import tv.own.owntv.providers.ProviderCredentials
import tv.own.owntv.providers.ProviderId
import tv.own.owntv.providers.ProviderLoginResult
import tv.own.owntv.providers.ProviderSession
import tv.own.owntv.providers.catalog.CatalogHttp
import tv.own.owntv.providers.catalog.ProviderChannel

/**
 * Drives [TataPlayCatalogSource] offline. The hierarchy fixture mirrors the recovered
 * `LIT_LIVETV` shape: rails of `contentList`, numeric ids, and an optional metadata block.
 */
class TataPlayCatalogSourceTest {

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

    private fun session(withDevice: Boolean = false): ProviderSession = ProviderSession(
        provider = ProviderId.TATA_PLAY,
        credentials = ProviderCredentials.of(
            buildMap {
                put("access_token", "access-token")
                put("refresh_token", "refresh-token")
                put("subscriber_id", "subscriber-1")
                put("sid", "sid-1")
                if (withDevice) put("device_id", "device-1")
            },
        ),
    )

    /** A login JWT offering exactly one playable LIT subscriber, as the login endpoint returns. */
    private fun jwtWithLitRef(): String {
        val payload = JSONObject()
            .put(
                "refIds",
                JSONArray().put(
                    JSONObject()
                        .put("refId", "lit-1")
                        .put("services", JSONArray().put("LIT"))
                        .put("accountServiceType", "LIT")
                        .put("nativeName", "Primary"),
                ),
            )
            .toString()
        val encoded = Base64.getUrlEncoder().withoutPadding()
            .encodeToString(payload.toByteArray(Charsets.UTF_8))
        return "e30.$encoded.sig"
    }

    @Test
    fun `channels flatten rails, dedupe upstream ids and map metadata`() = runBlocking {
        val provider = FakeProvider {
            response(
                it,
                """
                {"data":[
                  {"railId":1,"contentList":[
                    {"id":1918,"channelName":"Star Plus","logo":"https://img.example/star.png",
                     "primaryGenre":"Entertainment","channelNumber":"12","hdChannel":true},
                    {"id":1914,"channelName":"Zee TV","channelPosterImage":"https://img.example/zee.png",
                     "genres":["Movies","Hindi"],"channelNumber":13}
                  ]},
                  {"railId":2,"contentList":[
                    {"id":1918,"channelName":"A duplicate that must lose"},
                    {"id":40,"channelName":"Sony SAB"}
                  ]}
                ]}
                """.trimIndent(),
            )
        }
        val source = TataPlayCatalogSource(CatalogHttp(http(provider)))
        val channels = source.channels(session())

        assertEquals(listOf("tp_40", "tp_1918", "tp_1914"), channels.map { it.id })
        assertEquals(
            ProviderChannel(
                id = "tp_1918",
                name = "Star Plus",
                category = "Entertainment",
                logoUrl = "https://img.example/star.png",
                guideId = "1918",
                number = 12,
            ),
            channels[1],
        )
        assertEquals("Movies", channels[2].category)
        assertEquals("https://img.example/zee.png", channels[2].logoUrl)
        assertEquals(13, channels[2].number)
        assertNull(channels[0].category)
        assertNull(channels[0].logoUrl)

        val request = provider.requests.single()
        assertEquals("tm.tapi.videoready.tv", request.url.host)
        assertEquals(
            "/homescreen/pub/api/v1/lit/hierarchy/LIT_LIVETV",
            request.url.encodedPath,
        )
        assertEquals("eng", request.url.queryParameter("locale"))
        assertEquals("1.0.10", request.header("appVersion"))
        assertEquals("STV", request.header("platform"))
        assertEquals("bearer access-token", request.header("Authorization"))
        assertEquals("sid-1", request.header("sid"))
        assertEquals("sid-1", request.header("x-authenticated-userid"))
        assertEquals("sid-1", request.header("profileId"))
        assertNull(request.header("deviceId"))
    }

    @Test
    fun `channels accept a root-level rail array`() = runBlocking {
        val provider = FakeProvider {
            response(
                it,
                """
                [
                  {"railId":1,"contentList":[
                    {"id":1918,"channelName":"Star Plus","logo":"https://img.example/star.png",
                     "primaryGenre":"Entertainment","channelNumber":12}
                  ]},
                  {"railId":2,"contentList":[
                    {"id":1918,"channelName":"A duplicate that must lose"},
                    {"id":40,"channelName":"Sony SAB"}
                  ]}
                ]
                """.trimIndent(),
            )
        }
        val source = TataPlayCatalogSource(CatalogHttp(http(provider)))
        val channels = source.channels(session())

        assertEquals(listOf("tp_40", "tp_1918"), channels.map { it.id })
        assertEquals("Star Plus", channels[1].name)
        assertEquals("Entertainment", channels[1].category)
        assertEquals("https://img.example/star.png", channels[1].logoUrl)
        assertEquals(12, channels[1].number)
        assertEquals(1, provider.requests.size)
    }

    @Test
    fun `a session device id is forwarded when present`() = runBlocking {
        val provider = FakeProvider { response(it, """{"data":[]}""") }
        val source = TataPlayCatalogSource(CatalogHttp(http(provider)))
        source.channels(session(withDevice = true))

        assertEquals("device-1", provider.requests.single().header("deviceId"))
    }

    /**
     * Across the two boundaries this provider owns: the synthetic device id that verification binds
     * in `device_details` is carried by the session, and is the only id the authenticated catalogue
     * presents — matching the Rust client's persisted `Device`. Two independent interceptors, no
     * network.
     */
    @Test
    fun `the device id the login bound is the device id the catalogue presents`() = runBlocking {
        val verifyBody = JSONObject()
            .put(
                "data",
                JSONObject()
                    .put("accessToken", "access-value")
                    .put("subscriberId", "sub-1")
                    .put("userDetails", JSONObject().put("sid", "sid-1")),
            )
            .toString()
        val challengeBody = JSONObject()
            .put("data", JSONObject().put("jwtToken", jwtWithLitRef()))
            .toString()
        val loginProvider = FakeProvider { request ->
            if (request.url.encodedPath.endsWith("/signin/generate/otp")) {
                response(request, challengeBody)
            } else {
                response(request, verifyBody)
            }
        }
        val adapter = TataPlayAdapter(
            client = OkHttpClient.Builder().addInterceptor(loginProvider).build(),
        )
        val send = adapter.requestOtp("9876543210") as ProviderLoginResult.Continue
        val select = adapter.selectAccount(send.continuation, ProviderAccount("lit-1"))
            as ProviderLoginResult.Continue
        val session =
            (adapter.verifyOtp(select.continuation, "123456") as ProviderLoginResult.Authenticated)
                .session

        val bound = session.credentials.value("device_id").orEmpty()
        assertTrue(bound.isNotEmpty())
        // The identity announced with the OTP request is the one verification bound.
        assertEquals(bound, loginProvider.requests.first().header("deviceId"))

        val catalogProvider = FakeProvider { response(it, """{"data":[]}""") }
        TataPlayCatalogSource(CatalogHttp(http(catalogProvider))).channels(session)

        assertEquals(bound, catalogProvider.requests.single().header("deviceId"))
    }

    @Test
    fun `guide is explicitly unsupported without an upstream request`() = runBlocking {
        val provider = FakeProvider { response(it, """{"data":[]}""") }
        val source = TataPlayCatalogSource(CatalogHttp(http(provider)))

        val guide = source.guide(
            session(),
            listOf(ProviderChannel(id = "tp_1918", name = "Star Plus", guideId = "1918")),
            java.time.LocalDate.of(2026, 12, 4),
        )

        assertNull(guide)
        assertEquals(0, provider.requests.size)
    }
}
