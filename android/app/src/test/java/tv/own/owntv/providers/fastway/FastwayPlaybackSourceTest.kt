package tv.own.owntv.providers.fastway

import java.util.Base64
import java.util.Collections
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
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
import tv.own.owntv.providers.playback.PlaybackDrmScheme
import tv.own.owntv.providers.playback.PlaybackFailure
import tv.own.owntv.providers.playback.PlaybackProtocol
import tv.own.owntv.providers.playback.PlaybackResolutionException

/**
 * Drives [FastwayPlaybackSource] through an offline interceptor. Every catalogue row, token and
 * CDN URL is synthetic; no Fastway or PallyCon endpoint is contacted.
 */
class FastwayPlaybackSourceTest {

    private class ScriptedHttp(private val respond: (Request) -> Response) : Interceptor {
        val requests: MutableList<Request> = Collections.synchronizedList(mutableListOf<Request>())

        override fun intercept(chain: Interceptor.Chain): Response {
            val request = chain.request()
            requests += request
            return respond(request)
        }
    }

    private fun response(
        body: String,
        code: Int = 200,
    ): Response = Response.Builder()
        .request(Request.Builder().url("https://example.invalid/").build())
        .protocol(Protocol.HTTP_1_1)
        .code(code)
        .message("test")
        .body(body.toResponseBody("application/json".toMediaType()))
        .build()

    private fun envelope(vararg rows: String): Response =
        response("""{"status_code":0,"response_object":[${rows.joinToString(",")}]}""")

    private fun source(http: ScriptedHttp): FastwayPlaybackSource {
        val client = OkHttpClient.Builder().addInterceptor(http).callTimeout(5, TimeUnit.SECONDS).build()
        return FastwayPlaybackSource(CatalogHttp(client), FastwayAdapter(client, clock = { 1234L }))
    }

    private fun session(token: String = "fixture-token"): ProviderSession = ProviderSession(
        provider = ProviderId.FASTWAY,
        credentials = ProviderCredentials.of(mapOf("access_token" to token)),
        issuedAtEpochMillis = 0,
    )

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
    fun `resolves a clear channel as DASH with the Fastway player agent`() = runBlocking {
        val manifest = "http://cdn.example:8081/live/index.mpd?token=fixture-token"
        val http = ScriptedHttp { request ->
            when (request.url.encodedPath) {
                "/apiv2/channels/list" -> envelope(
                    """{"id":7,"stream_url":"$manifest","channel_mode":"live"}""",
                )
                "/apiv2/channels/sublist" -> envelope("""{"id":7}""")
                "/apiv2/channels/genre" -> envelope()
                else -> response("{}", 404)
            }
        }

        val playback = source(http).resolve(session(), "fw_7")

        assertEquals(PlaybackProtocol.DASH, playback.protocol)
        assertEquals(manifest, playback.manifestUrl.toString())
        assertEquals(
            "UlkaExoPlayer/2.13.3 (Linux;Android 14) ExoPlayerLib/2.13.3",
            playback.headers["User-Agent"],
        )
        assertNull(playback.drm)

        assertEquals(3, http.requests.size)
        assertEquals("POST", http.requests[0].method)
        assertEquals("/apiv2/channels/list", http.requests[0].url.encodedPath)
        assertEquals("GET", http.requests[1].method)
        assertEquals("/apiv2/channels/sublist", http.requests[1].url.encodedPath)
        assertEquals("platform=2", http.requests[1].url.query)
        assertEquals("GET", http.requests[2].method)
        assertEquals("/apiv2/channels/genre", http.requests[2].url.encodedPath)
        assertTrue(http.requests.all { it.header("auth") == "auth=fixture-token" })

        // The contract redacts the manifest and headers from the rendered object.
        assertFalse(playback.toString().contains("cdn.example"))
        assertFalse(playback.toString().contains("fixture-token"))
    }

    @Test
    fun `resolves a protected channel with the PallyCon Widevine license`() = runBlocking {
        val http = ScriptedHttp { request ->
            when {
                request.url.encodedPath == "/apiv2/channels/list" -> envelope(
                    """{"id":7,"stream_url":"http://cdn.example/live/index.mpd",
                        "channel_mode":"live","encryption_url":"CID 7+1"}""",
                )
                request.url.encodedPath == "/apiv2/channels/sublist" -> envelope("""{"id":7}""")
                request.url.encodedPath == "/apiv2/channels/genre" -> envelope()
                request.url.encodedPath == "/apiv2/pallycon/TokenIssueV3" ->
                    response("""{"error_code":1,"response_object":[{"base64Token":"license-token"}]}""")
                else -> response("{}", 404)
            }
        }

        val playback = source(http).resolve(session(), "fw_7")

        assertEquals(PlaybackProtocol.DASH, playback.protocol)
        val drm = playback.drm ?: throw AssertionError("expected a DRM license")
        assertEquals(PlaybackDrmScheme.WIDEVINE, drm.scheme)
        assertEquals(
            "https://license.pallycon.com/ri/licenseManager.do",
            drm.licenseUrl.toString(),
        )
        assertEquals("license-token", drm.headers["pallycon-customdata-v2"])
        assertEquals(
            "ExoPlayerSample/2.13.3 (Linux;Android 14) ExoPlayerLib/2.13.3",
            drm.headers["User-Agent"],
        )
        assertEquals("application/octet-stream", drm.headers["Content-Type"])
        val meta = JSONObject(
            String(
                Base64.getDecoder().decode(drm.headers.getValue("pallycon-client-meta")),
                Charsets.UTF_8,
            ),
        ).getJSONObject("device_info")
        assertEquals("", meta.getString("device_id"))
        assertEquals("AFTKA", meta.getString("device_model"))
        assertEquals("14(34)", meta.getString("os_version"))

        val tokenRequest = http.requests.last()
        assertEquals("/apiv2/pallycon/TokenIssueV3", tokenRequest.url.encodedPath)
        assertEquals("CID 7+1", tokenRequest.url.queryParameter("contentId"))
        assertEquals("auth=fixture-token", tokenRequest.header("auth"))

        assertFalse(playback.toString().contains("license-token"))
        assertFalse(playback.toString().contains("pallycon.com"))
    }

    @Test
    fun `refuses a channel outside the subscribed list`() {
        val http = ScriptedHttp { request ->
            when (request.url.encodedPath) {
                "/apiv2/channels/list" -> envelope(
                    """{"id":7,"stream_url":"http://cdn.example/live/index.mpd",
                        "channel_mode":"live"}""",
                )
                "/apiv2/channels/sublist" -> envelope()
                else -> response("{}", 404)
            }
        }

        val failure = failureFor { source(http).resolve(session(), "fw_7") }

        assertEquals(PlaybackFailure.CHANNEL_DENIED, failure.reason)
        assertFalse(http.requests.any { it.url.encodedPath.contains("pallycon") })
    }

    @Test
    fun `a fractional subscription id is never truncated onto an integer channel`() {
        val http = ScriptedHttp { request ->
            when (request.url.encodedPath) {
                "/apiv2/channels/list" -> envelope(
                    """{"id":42,"stream_url":"http://cdn.example/live/index.mpd",
                        "channel_mode":"live"}""",
                )
                "/apiv2/channels/sublist" -> envelope("""{"id":42.5}""")
                else -> response("{}", 404)
            }
        }

        val failure = failureFor { source(http).resolve(session(), "fw_42") }

        assertEquals(PlaybackFailure.CHANNEL_DENIED, failure.reason)
    }

    @Test
    fun `a subscription row with a string integer id still matches`() = runBlocking {
        val manifest = "http://cdn.example/live/index.mpd"
        val http = ScriptedHttp { request ->
            when (request.url.encodedPath) {
                "/apiv2/channels/list" -> envelope(
                    """{"id":42,"stream_url":"$manifest","channel_mode":"live"}""",
                )
                "/apiv2/channels/sublist" -> envelope("""{"id":"42"}""")
                "/apiv2/channels/genre" -> envelope()
                else -> response("{}", 404)
            }
        }

        val playback = source(http).resolve(session(), "fw_42")

        assertEquals(PlaybackProtocol.DASH, playback.protocol)
        assertEquals(manifest, playback.manifestUrl.toString())
    }

    @Test
    fun `resolves the live duplicate the catalogue exposes instead of the first matching row`() =
        runBlocking {
            val liveManifest = "http://cdn.example/live/index.mpd"
            val http = ScriptedHttp { request ->
                when (request.url.encodedPath) {
                    "/apiv2/channels/list" -> envelope(
                        """{"id":42,"stream_url":"http://cdn.example/ondemand/index.mpd",
                            "channel_mode":"vod"}""",
                        """{"id":42,"stream_url":"$liveManifest","channel_mode":"live"}""",
                    )
                    "/apiv2/channels/sublist" -> envelope("""{"id":42}""")
                    "/apiv2/channels/genre" -> envelope()
                    else -> response("{}", 404)
                }
            }

            val playback = source(http).resolve(session(), "fw_42")

            assertEquals(liveManifest, playback.manifestUrl.toString())
        }

    @Test
    fun `uses the last eligible duplicate in feed order like the catalogue`() = runBlocking {
        val first = "http://cdn.example/first/index.mpd"
        val second = "http://cdn.example/second/index.mpd"
        val http = ScriptedHttp { request ->
            when (request.url.encodedPath) {
                "/apiv2/channels/list" -> envelope(
                    """{"id":42,"stream_url":"$first","channel_mode":"live"}""",
                    """{"id":42,"stream_url":"$second","channel_mode":"live"}""",
                )
                "/apiv2/channels/sublist" -> envelope("""{"id":42}""")
                "/apiv2/channels/genre" -> envelope()
                else -> response("{}", 404)
            }
        }

        val playback = source(http).resolve(session(), "fw_42")

        assertEquals(second, playback.manifestUrl.toString())
    }

    @Test
    fun `skips a later whitespace-only stream duplicate the catalogue hides`() = runBlocking {
        val playable = "http://cdn.example/tv/index.mpd"
        val http = ScriptedHttp { request ->
            when (request.url.encodedPath) {
                "/apiv2/channels/list" -> envelope(
                    """{"id":42,"stream_url":"$playable","channel_mode":"live"}""",
                    """{"id":42,"stream_url":"   ","channel_mode":"live"}""",
                )
                "/apiv2/channels/sublist" -> envelope("""{"id":42}""")
                "/apiv2/channels/genre" -> envelope()
                else -> response("{}", 404)
            }
        }

        val playback = source(http).resolve(session(), "fw_42")

        assertEquals(playable, playback.manifestUrl.toString())
    }

    @Test
    fun `skips a later radio duplicate the catalogue hides`() = runBlocking {
        val playable = "http://cdn.example/tv/index.mpd"
        val radio = "http://cdn.example/radio/index.mpd"
        val http = ScriptedHttp { request ->
            when (request.url.encodedPath) {
                "/apiv2/channels/list" -> envelope(
                    """{"id":42,"genre_id":5,"stream_url":"$playable","channel_mode":"live"}""",
                    """{"id":42,"genre_id":9,"stream_url":"$radio","channel_mode":"live"}""",
                )
                "/apiv2/channels/sublist" -> envelope("""{"id":42}""")
                "/apiv2/channels/genre" -> envelope("""{"id":9,"name":"Radio"}""")
                else -> response("{}", 404)
            }
        }

        val playback = source(http).resolve(session(), "fw_42")

        assertEquals(playable, playback.manifestUrl.toString())
    }

    @Test
    fun `skips a later Favorites-id duplicate the catalogue hides`() = runBlocking {
        val playable = "http://cdn.example/tv/index.mpd"
        val favorites = "http://cdn.example/favorites/index.mpd"
        val http = ScriptedHttp { request ->
            when (request.url.encodedPath) {
                "/apiv2/channels/list" -> envelope(
                    """{"id":42,"genre_id":5,"stream_url":"$playable","channel_mode":"live"}""",
                    """{"id":42,"genre_id":666,"stream_url":"$favorites","channel_mode":"live"}""",
                )
                "/apiv2/channels/sublist" -> envelope("""{"id":42}""")
                "/apiv2/channels/genre" -> envelope()
                else -> response("{}", 404)
            }
        }

        val playback = source(http).resolve(session(), "fw_42")

        assertEquals(playable, playback.manifestUrl.toString())
    }

    @Test
    fun `reports a malformed subscription list as unavailable rather than unauthorized`() {
        val http = ScriptedHttp { request ->
            when (request.url.encodedPath) {
                "/apiv2/channels/list" -> envelope(
                    """{"id":7,"stream_url":"http://cdn.example/live/index.mpd",
                        "channel_mode":"live"}""",
                )
                "/apiv2/channels/sublist" ->
                    response("""{"status_code":0,"response_object":{}}""")
                else -> response("{}", 404)
            }
        }

        val failure = failureFor { source(http).resolve(session(), "fw_7") }

        assertEquals(PlaybackFailure.UNAVAILABLE, failure.reason)
        assertFalse(http.requests.any { it.url.encodedPath.contains("pallycon") })
    }

    @Test
    fun `reports a subscription envelope without a list as unavailable`() {
        val http = ScriptedHttp { request ->
            when (request.url.encodedPath) {
                "/apiv2/channels/list" -> envelope(
                    """{"id":7,"stream_url":"http://cdn.example/live/index.mpd",
                        "channel_mode":"live"}""",
                )
                "/apiv2/channels/sublist" -> response("""{"status_code":0}""")
                else -> response("{}", 404)
            }
        }

        val failure = failureFor { source(http).resolve(session(), "fw_7") }

        assertEquals(PlaybackFailure.UNAVAILABLE, failure.reason)
    }

    @Test
    fun `reports non-object subscription rows as an unreadable list`() {
        val http = ScriptedHttp { request ->
            when (request.url.encodedPath) {
                "/apiv2/channels/list" -> envelope(
                    """{"id":7,"stream_url":"http://cdn.example/live/index.mpd",
                        "channel_mode":"live"}""",
                )
                "/apiv2/channels/sublist" ->
                    response("""{"status_code":0,"response_object":[42]}""")
                else -> response("{}", 404)
            }
        }

        val failure = failureFor { source(http).resolve(session(), "fw_7") }

        assertEquals(PlaybackFailure.UNAVAILABLE, failure.reason)
    }

    @Test
    fun `maps a rejected access token to unauthorized`() {
        val http = ScriptedHttp {
            response("""{"status_code":888,"error_description":"BAD_TOKEN","response_object":[]}""")
        }

        val failure = failureFor { source(http).resolve(session(), "fw_7") }

        assertEquals(PlaybackFailure.UNAUTHORIZED, failure.reason)
        assertEquals(1, http.requests.size)
    }

    @Test
    fun `refuses without an access token before making a request`() {
        val http = ScriptedHttp { response("{}", 500) }

        val failure = failureFor {
            source(http).resolve(
                ProviderSession(
                    provider = ProviderId.FASTWAY,
                    credentials = ProviderCredentials.empty(),
                    issuedAtEpochMillis = 0,
                ),
                "fw_7",
            )
        }

        assertEquals(PlaybackFailure.UNAUTHORIZED, failure.reason)
        assertTrue(http.requests.isEmpty())
    }

    @Test
    fun `treats a row without a stream URL as unsupported`() {
        val http = ScriptedHttp { request ->
            when (request.url.encodedPath) {
                "/apiv2/channels/list" -> envelope(
                    """{"id":7,"stream_url":"","channel_mode":"live"}""",
                )
                "/apiv2/channels/sublist" -> envelope("""{"id":7}""")
                "/apiv2/channels/genre" -> envelope()
                else -> response("{}", 404)
            }
        }

        val failure = failureFor { source(http).resolve(session(), "fw_7") }

        assertEquals(PlaybackFailure.UNSUPPORTED, failure.reason)
    }

    @Test
    fun `reports a channel the provider does not list as unavailable`() {
        val http = ScriptedHttp { response("""{"status_code":0,"response_object":[]}""") }

        val failure = failureFor { source(http).resolve(session(), "fw_7") }

        assertEquals(PlaybackFailure.UNAVAILABLE, failure.reason)
        assertEquals(1, http.requests.size)
    }

    @Test
    fun `maps an HTTP denial to unauthorized and a server error to unavailable`() {
        val denied = ScriptedHttp { response("{}", 401) }
        assertEquals(
            PlaybackFailure.UNAUTHORIZED,
            failureFor { source(denied).resolve(session(), "fw_7") }.reason,
        )

        val broken = ScriptedHttp { response("{}", 500) }
        assertEquals(
            PlaybackFailure.UNAVAILABLE,
            failureFor { source(broken).resolve(session(), "fw_7") }.reason,
        )
    }

    @Test
    fun `refuses a rejected PallyCon token issue`() {
        val http = ScriptedHttp { request ->
            when {
                request.url.encodedPath == "/apiv2/channels/list" -> envelope(
                    """{"id":7,"stream_url":"http://cdn.example/live/index.mpd",
                        "channel_mode":"live","encryption_url":"CID_7"}""",
                )
                request.url.encodedPath == "/apiv2/channels/sublist" -> envelope("""{"id":7}""")
                request.url.encodedPath == "/apiv2/channels/genre" -> envelope()
                request.url.encodedPath == "/apiv2/pallycon/TokenIssueV3" ->
                    response("""{"status_code":888,"error_description":"BAD_TOKEN"}""")
                else -> response("{}", 404)
            }
        }

        val failure = failureFor { source(http).resolve(session(), "fw_7") }

        assertEquals(PlaybackFailure.UNAUTHORIZED, failure.reason)
    }

    @Test
    fun `does not resolve a channel id from another provider`() {
        val http = ScriptedHttp { response("{}", 500) }

        val failure = failureFor { source(http).resolve(session(), "vzy_42") }

        assertEquals(PlaybackFailure.UNAVAILABLE, failure.reason)
        assertTrue(http.requests.isEmpty())
    }

    private fun completeSession() = session().copy(credentials = ProviderCredentials.of(mapOf(
        "username" to "fixture-user", "password" to "fixture-password",
        "device_boxid" to "fixture-box", "device_mac" to "fixture-mac",
        "access_token" to "fixture-token",
    )))

    @Test
    fun `refresh reuses saved device and only posts to the fixed Fastway login`() = runBlocking {
        val http = ScriptedHttp { envelope("""{"access_token":"renewed"}""") }
        val renewed = checkNotNull(source(http).refresh(completeSession()))
        assertEquals("renewed", renewed.credentials.value("access_token"))
        assertEquals("fixture-box", renewed.credentials.value("device_boxid"))
        assertEquals(1234L, renewed.issuedAtEpochMillis)
        assertNull(renewed.expiresAtEpochMillis)
        val request = http.requests.single()
        assertEquals("http://fwlivetvapp.netplus.co.in:8080/apiv2/credentials/loginMini", request.url.toString())
        assertEquals("POST", request.method)
        val buf = okio.Buffer()
        request.body!!.writeTo(buf)
        val body = org.json.JSONObject(buf.readUtf8())
        assertEquals("fixture-mac", body.getString("macaddress"))
        assertTrue(body.getString("auth").contains("boxid=fixture-box;"))
    }

    @Test
    fun `missing device or login does not send any password`() = runBlocking {
        val http = ScriptedHttp { response("{}", 500) }
        assertNull(source(http).refresh(session()))
        assertTrue(http.requests.isEmpty())
    }

    @Test
    fun `a rejected saved login is not retried and outages stay retryable`() = runBlocking {
        val rejected = ScriptedHttp { response("{}", 401) }
        assertNull(source(rejected).refresh(completeSession()))
        assertEquals(1, rejected.requests.size)
        val outage = ScriptedHttp { response("{}", 503) }
        assertEquals(PlaybackFailure.UNAVAILABLE, failureFor { source(outage).refresh(completeSession()) }.reason)
        assertEquals(1, outage.requests.size)
    }
}
