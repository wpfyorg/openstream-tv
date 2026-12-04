package tv.own.owntv.providers.vzy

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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import tv.own.owntv.providers.ProviderCredentials
import tv.own.owntv.providers.ProviderId
import tv.own.owntv.providers.ProviderSession
import tv.own.owntv.providers.catalog.CatalogHttp
import tv.own.owntv.providers.playback.PlaybackFailure
import tv.own.owntv.providers.playback.PlaybackProtocol
import tv.own.owntv.providers.playback.PlaybackResolutionException

/**
 * Drives [VzyPlaybackSource] through an offline interceptor. Session values and Kaltura assets are
 * synthetic: no anonymous session is requested and no provider route is contacted.
 */
class VzyPlaybackSourceTest {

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

    private fun response(
        request: Request,
        body: String,
        code: Int = 200,
    ): Response = Response.Builder()
        .request(request)
        .protocol(Protocol.HTTP_1_1)
        .code(code)
        .message("OK")
        .body(body.toResponseBody("application/json".toMediaType()))
        .build()

    private fun source(provider: FakeProvider): VzyPlaybackSource = VzyPlaybackSource(
        CatalogHttp(
            OkHttpClient.Builder()
                .addInterceptor(provider)
                .callTimeout(5, TimeUnit.SECONDS)
                .build(),
        ),
    )

    private fun session(
        ks: String = "anonymous-ks",
        serviceBase: String = DEFAULT_SERVICE,
        expiresAtEpochMillis: Long? = null,
    ): ProviderSession = ProviderSession(
        provider = ProviderId.VZY,
        credentials = ProviderCredentials.of(
            mapOf(
                "ks" to ks,
                "udid" to "ATV_0123456789abcdef",
                "epgCollectionId" to "366801",
                "serviceBase" to serviceBase,
            ),
        ),
        issuedAtEpochMillis = 0,
        expiresAtEpochMillis = expiresAtEpochMillis,
    )

    private fun asset(
        id: Long,
        entitlement: String = "Free",
        files: List<String>,
    ): JSONObject = JSONObject()
        .put("id", id)
        .put(
            "metas",
            JSONObject().put("EntitlementType", JSONObject().put("value", entitlement)),
        )
        .put("mediaFiles", JSONArray(files.map { JSONObject().put("url", it) }))

    private fun assetEnvelope(asset: JSONObject): String =
        """{"result":$asset}"""

    private fun failureFor(block: suspend () -> Unit): PlaybackResolutionException {
        try {
            runBlocking { block() }
        } catch (failure: PlaybackResolutionException) {
            return failure
        }
        fail("expected a PlaybackResolutionException")
        throw AssertionError("unreachable")
    }

    @Test
    fun `resolves a free HLS manifest and preserves its query`() = runBlocking {
        val manifest = "https://cdn.example/hls_fta/live.m3u8?token=fixture-token&expires=123"
        val provider = FakeProvider { recorded ->
            response(recorded.request, assetEnvelope(asset(42, files = listOf(manifest))))
        }

        val playback = source(provider).resolve(session(), "vzy_42")

        assertEquals(PlaybackProtocol.HLS, playback.protocol)
        assertEquals(manifest, playback.manifestUrl.toString())
        assertEquals("okhttp/4.12.0", playback.headers["User-Agent"])
        assertEquals("*/*", playback.headers["Accept"])
        assertNull(playback.drm)

        val request = provider.requests.single()
        assertEquals("POST", request.request.method)
        assertEquals("5093.dsp1.ott.kaltura.com", request.request.url.host)
        assertEquals("/api_v3/service/asset/action/get", request.request.url.encodedPath)
        assertEquals("okhttp/4.12.0", request.request.header("User-Agent"))
        assertEquals("application/json", request.request.header("Content-Type"))
        val body = JSONObject(request.body)
        assertEquals(42L, body.getLong("id"))
        assertEquals("MEDIA", body.getString("assetReferenceType"))
        assertEquals("anonymous-ks", body.getString("ks"))
        assertEquals("11.0.2.1", body.getString("apiVersion"))

        // The contract redacts the manifest and headers from the rendered object.
        assertFalse(playback.toString().contains("cdn.example"))
        assertFalse(playback.toString().contains("fixture-token"))
    }

    @Test
    fun `prefers HLS when the asset also offers DASH`() = runBlocking {
        val provider = FakeProvider { recorded ->
            response(
                recorded.request,
                assetEnvelope(
                    asset(
                        42,
                        files = listOf(
                            "https://cdn.example/dash_fta/live.mpd?sig=dash",
                            "https://cdn.example/hls_fta/live.m3u8?sig=hls",
                        ),
                    ),
                ),
            )
        }

        val playback = source(provider).resolve(session(), "vzy_42")

        assertEquals(PlaybackProtocol.HLS, playback.protocol)
        assertEquals(
            "https://cdn.example/hls_fta/live.m3u8?sig=hls",
            playback.manifestUrl.toString(),
        )
    }

    @Test
    fun `falls back to DASH when no HLS rendition exists`() = runBlocking {
        val provider = FakeProvider { recorded ->
            response(
                recorded.request,
                assetEnvelope(
                    asset(42, files = listOf("https://cdn.example/dash_fta/live.mpd?sig=dash")),
                ),
            )
        }

        val playback = source(provider).resolve(session(), "vzy_42")

        assertEquals(PlaybackProtocol.DASH, playback.protocol)
        assertEquals(
            "https://cdn.example/dash_fta/live.mpd?sig=dash",
            playback.manifestUrl.toString(),
        )
    }

    @Test
    fun `detects the rendition format from the path not the query`() = runBlocking {
        val provider = FakeProvider { recorded ->
            response(
                recorded.request,
                assetEnvelope(
                    asset(
                        42,
                        files = listOf(
                            "https://cdn.example/dash_fta/live.mpd?profile=old.m3u8",
                            "https://cdn.example/hls_fta/live.m3u8?profile=old.mpd",
                        ),
                    ),
                ),
            )
        }

        val playback = source(provider).resolve(session(), "vzy_42")

        assertEquals(PlaybackProtocol.HLS, playback.protocol)
        assertEquals(
            "https://cdn.example/hls_fta/live.m3u8?profile=old.mpd",
            playback.manifestUrl.toString(),
        )
    }

    @Test
    fun `keeps a dash rendition whose query names an m3u8`() = runBlocking {
        val manifest = "https://cdn.example/dash_fta/live.mpd?profile=old.m3u8&sig=dash"
        val provider = FakeProvider { recorded ->
            response(recorded.request, assetEnvelope(asset(42, files = listOf(manifest))))
        }

        val playback = source(provider).resolve(session(), "vzy_42")

        assertEquals(PlaybackProtocol.DASH, playback.protocol)
        assertEquals(manifest, playback.manifestUrl.toString())
    }

    @Test
    fun `refuses a premium asset instead of resolving it`() {
        val provider = FakeProvider { recorded ->
            response(
                recorded.request,
                assetEnvelope(
                    asset(
                        42,
                        entitlement = "Premium",
                        files = listOf("https://cdn.example/hls_fta/premium.m3u8"),
                    ),
                ),
            )
        }

        val failure = failureFor { source(provider).resolve(session(), "vzy_42") }

        assertEquals(PlaybackFailure.UNAUTHORIZED, failure.reason)
        assertFalse(failure.message.orEmpty().contains("cdn.example"))
        assertFalse(failure.message.orEmpty().contains("anonymous-ks"))
    }

    @Test
    fun `refuses an expired session before making a request`() {
        val provider = FakeProvider { recorded ->
            response(recorded.request, """{"result":{}}""")
        }

        val failure = failureFor {
            source(provider).resolve(session(expiresAtEpochMillis = 1), "vzy_42")
        }

        assertEquals(PlaybackFailure.UNAUTHORIZED, failure.reason)
        assertTrue(provider.requests.isEmpty())
    }

    @Test
    fun `refuses without a Kaltura session before making a request`() {
        val provider = FakeProvider { recorded ->
            response(recorded.request, """{"result":{}}""")
        }

        val failure = failureFor { source(provider).resolve(session(ks = ""), "vzy_42") }

        assertEquals(PlaybackFailure.UNAUTHORIZED, failure.reason)
        assertTrue(provider.requests.isEmpty())
    }

    @Test
    fun `maps an invalid Kaltura session to unauthorized`() {
        val provider = FakeProvider { recorded ->
            response(
                recorded.request,
                """{"result":{"error":{"code":"INVALID_KS","message":"invalid session"}}}""",
            )
        }

        val failure = failureFor { source(provider).resolve(session(), "vzy_42") }

        assertEquals(PlaybackFailure.UNAUTHORIZED, failure.reason)
    }

    @Test
    fun `maps the numeric Kaltura expired session code to unauthorized`() {
        val provider = FakeProvider { recorded ->
            response(
                recorded.request,
                """{"result":{"error":{"code":"500016","message":"session expired"}}}""",
            )
        }

        val failure = failureFor { source(provider).resolve(session(), "vzy_42") }

        assertEquals(PlaybackFailure.UNAUTHORIZED, failure.reason)
    }

    @Test
    fun `keeps other numeric Kaltura errors unavailable`() {
        val provider = FakeProvider { recorded ->
            response(
                recorded.request,
                """{"result":{"error":{"code":"500011","message":"provider trouble"}}}""",
            )
        }

        val failure = failureFor { source(provider).resolve(session(), "vzy_42") }

        assertEquals(PlaybackFailure.UNAVAILABLE, failure.reason)
    }

    @Test
    fun `maps an HTTP denial to unauthorized`() {
        val provider = FakeProvider { recorded ->
            response(recorded.request, "{}", code = 403)
        }

        val failure = failureFor { source(provider).resolve(session(), "vzy_42") }

        assertEquals(PlaybackFailure.UNAUTHORIZED, failure.reason)
    }

    @Test
    fun `fails unsupported when a free asset has no playable manifest`() {
        val provider = FakeProvider { recorded ->
            response(
                recorded.request,
                assetEnvelope(asset(42, files = listOf("https://cdn.example/poster.png"))),
            )
        }

        val failure = failureFor { source(provider).resolve(session(), "vzy_42") }

        assertEquals(PlaybackFailure.UNSUPPORTED, failure.reason)
    }

    @Test
    fun `falls back to the compiled Kaltura base for a non-provider service base`() = runBlocking {
        val provider = FakeProvider { recorded ->
            response(
                recorded.request,
                assetEnvelope(asset(42, files = listOf("https://cdn.example/hls_fta/live.m3u8"))),
            )
        }

        source(provider).resolve(
            session(serviceBase = "https://collector.example.com/api_v3/service/"),
            "vzy_42",
        )

        val request = provider.requests.single().request
        assertEquals("https://5093.dsp1.ott.kaltura.com/api_v3/service/asset/action/get", request.url.toString())
        assertEquals("anonymous-ks", JSONObject(provider.requests.single().body).getString("ks"))
    }

    @Test
    fun `keeps the session when the anonymous flow offers no refresh`() = runBlocking {
        val provider = FakeProvider { recorded ->
            response(recorded.request, """{"result":{}}""")
        }

        assertNull(source(provider).refresh(session()))
        assertTrue(provider.requests.isEmpty())
    }

    private companion object {
        const val DEFAULT_SERVICE = "https://5093.dsp1.ott.kaltura.com/api_v3/service/"
    }
}
