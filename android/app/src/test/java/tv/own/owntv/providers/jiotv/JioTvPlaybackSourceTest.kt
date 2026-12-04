package tv.own.owntv.providers.jiotv

import java.io.IOException
import java.util.Base64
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
import tv.own.owntv.providers.playback.NativePlayback
import tv.own.owntv.providers.playback.PlaybackDrmScheme
import tv.own.owntv.providers.playback.PlaybackFailure
import tv.own.owntv.providers.playback.PlaybackProtocol
import tv.own.owntv.providers.playback.PlaybackResolutionException

/**
 * Synthetic fixtures for the JioTV playback/refresh wire shapes verified in `src/television.rs`
 * and `src/login.rs`. No provider is contacted and no value is a real credential.
 */
class JioTvPlaybackSourceTest {

    private class RecordedRequest(val request: Request, val body: String)

    private class FakeProvider : Interceptor {
        val requests: MutableList<RecordedRequest> = Collections.synchronizedList(mutableListOf())
        private val replies = ArrayDeque<(Request) -> Response>()

        fun reply(code: Int, body: String) {
            replies += { request -> response(request, code, body) }
        }

        fun fail() {
            replies += { throw IOException("synthetic network failure") }
        }

        override fun intercept(chain: Interceptor.Chain): Response {
            val request = chain.request()
            val buffer = Buffer()
            request.body?.writeTo(buffer)
            requests += RecordedRequest(request, buffer.readUtf8())
            return replies.removeFirst().invoke(request)
        }

        private fun response(request: Request, code: Int, body: String): Response =
            Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(code)
                .message("synthetic")
                .body(body.toResponseBody("application/json".toMediaType()))
                .build()
    }

    private val provider = FakeProvider()
    private val now = 1_700_000_000_000L
    private val source = JioTvPlaybackSource(
        http = CatalogHttp(OkHttpClient.Builder().addInterceptor(provider).build()),
        clock = { now },
    )

    private fun session(
        credentials: Map<String, String> = JIO_CREDENTIALS,
    ): ProviderSession = ProviderSession(
        provider = ProviderId.JIOTV,
        credentials = ProviderCredentials.of(credentials),
        issuedAtEpochMillis = now - 60_000L,
        expiresAtEpochMillis = now + 3_600_000L,
    )

    private fun resolveFailure(channelId: String = "154"): PlaybackFailure {
        try {
            runBlocking { source.resolve(session(), channelId) }
        } catch (failure: PlaybackResolutionException) {
            return failure.reason
        }
        fail("expected PlaybackResolutionException")
        throw AssertionError("unreachable")
    }

    private fun jwt(expSeconds: Long): String {
        fun encode(value: String): String =
            Base64.getUrlEncoder().withoutPadding()
                .encodeToString(value.toByteArray(Charsets.UTF_8))
        return "eyJhbGciOiJIUzI1NiJ9." + encode("{\"exp\":$expSeconds}") + ".signature"
    }

    @Test
    fun `hls resolution posts the verified form and keeps credentials off media`() = runBlocking {
        provider.reply(
            200,
            """
            {"code":200,"result":"","isDRM":false,
             "bitrates":{"auto":"https://cdn.invalid/auto.m3u8?foo=bar",
                         "high":"https://cdn.invalid/high.m3u8"},
             "mpd":{}}
            """.trimIndent(),
        )

        val playback = source.resolve(session(), " 154 ")

        assertEquals(PlaybackProtocol.HLS, playback.protocol)
        assertEquals("https://cdn.invalid/auto.m3u8?foo=bar", playback.manifestUrl.toString())
        assertNull(playback.drm)
        assertEquals("plaYtv/7.1.8 (Linux;Android 8.1.0) ExoPlayerLib/2.11.7",
            playback.headers["User-Agent"])
        assertTrue(playback.headers.keys.none { it.equals("ssotoken", ignoreCase = true) })
        assertTrue(playback.headers.keys.none { it.equals("accessToken", ignoreCase = true) })
        val keyRequest = requireNotNull(playback.key) { "expected an HLS key request" }
        assertEquals("https://tv.media.jio.com/key.pkey", keyRequest.keyUrl.toString())
        assertEquals("sso-secret", keyRequest.headers["ssotoken"])
        assertEquals("access-secret", keyRequest.headers["accessToken"])
        assertEquals("crm-secret", keyRequest.headers["crmid"])
        assertEquals("device-secret", keyRequest.headers["deviceId"])
        assertEquals("154", keyRequest.headers["channelId"])
        assertEquals("230203144000", keyRequest.headers["srno"])
        assertEquals("application/x-www-form-urlencoded", keyRequest.headers["Content-Type"])
        assertEquals("plaYtv/7.1.8 (Linux;Android 8.1.0) ExoPlayerLib/2.11.7",
            keyRequest.headers["User-Agent"])

        val recorded = provider.requests.single()
        assertEquals("POST", recorded.request.method)
        assertEquals("jiotvapi.media.jio.com", recorded.request.url.host)
        assertEquals("/playback/apis/v1.1/geturl", recorded.request.url.encodedPath)
        assertEquals("6", recorded.request.url.queryParameter("langId"))
        assertEquals("access-secret", recorded.request.header("accessToken"))
        assertEquals("crm-secret", recorded.request.header("crmid"))
        assertEquals("device-secret", recorded.request.header("deviceId"))
        assertTrue(recorded.body.contains("channel_id=154"))
        assertTrue(recorded.body.contains("stream_type=Seek"))
        assertTrue(recorded.body.contains("begin=20231114T221320"))
        assertTrue(recorded.body.contains("srno=20231114"))
    }

    @Test
    fun `an m3u8-only response selects the hls map`() = runBlocking {
        provider.reply(
            200,
            """
            {"code":200,"isDRM":false,
             "m3u8":{"auto":"https://cdn.invalid/m3u8-only.m3u8?foo=bar"}}
            """.trimIndent(),
        )

        val playback = source.resolve(session(), "154")

        assertEquals(PlaybackProtocol.HLS, playback.protocol)
        assertEquals("https://cdn.invalid/m3u8-only.m3u8?foo=bar",
            playback.manifestUrl.toString())
        assertNull(playback.drm)
    }

    @Test
    fun `a dash result is the fallback when mpd bitrates are empty`() = runBlocking {
        provider.reply(
            200,
            """
            {"code":200,"isDRM":false,"result":"https://cdn.invalid/result-only.mpd",
             "mpd":{}}
            """.trimIndent(),
        )

        val playback = source.resolve(session(), "154")

        assertEquals(PlaybackProtocol.DASH, playback.protocol)
        assertEquals("https://cdn.invalid/result-only.mpd", playback.manifestUrl.toString())
        assertNull(playback.drm)
    }

    @Test
    fun `format inference ignores an m3u8 query on a dash result`() = runBlocking {
        provider.reply(
            200,
            """
            {"code":200,"isDRM":true,"result":"https://cdn.invalid/live.mpd?name=preview.m3u8",
             "mpd":{"key":"https://license.invalid/widevine?content=154"}}
            """.trimIndent(),
        )

        val playback = source.resolve(session(), "154")

        assertEquals(PlaybackProtocol.DASH, playback.protocol)
        assertEquals(
            "https://cdn.invalid/live.mpd?name=preview.m3u8",
            playback.manifestUrl.toString(),
        )
        assertEquals(PlaybackDrmScheme.WIDEVINE, requireNotNull(playback.drm).scheme)
    }

    @Test
    fun `format inference ignores an mpd query on an hls result`() = runBlocking {
        provider.reply(
            200,
            """
            {"code":200,"isDRM":false,"result":"https://cdn.invalid/live.m3u8?profile=old.mpd",
             "mpd":{}}
            """.trimIndent(),
        )

        val playback = source.resolve(session(), "154")

        assertEquals(PlaybackProtocol.HLS, playback.protocol)
        assertEquals(
            "https://cdn.invalid/live.m3u8?profile=old.mpd",
            playback.manifestUrl.toString(),
        )
    }

    @Test
    fun `a single hdnea token is propagated and sent as the media cookie`() = runBlocking {
        provider.reply(
            200,
            """
            {"code":200,"isDRM":false,
             "bitrates":{"auto":"https://cdn.invalid/auto.m3u8",
                         "high":"https://cdn.invalid/high.m3u8?hdnea=token-one"}}
            """.trimIndent(),
        )

        val playback = source.resolve(session(), "154")

        assertEquals("https://cdn.invalid/auto.m3u8?hdnea=token-one",
            playback.manifestUrl.toString())
        assertEquals("__hdnea__=token-one", playback.headers["Cookie"])
        assertEquals("__hdnea__=token-one", playback.key?.headers?.get("Cookie"))
    }

    @Test
    fun `an empty hdnea parameter does not hide a valid family token`() = runBlocking {
        provider.reply(
            200,
            """
            {"code":200,"isDRM":false,
             "bitrates":{"auto":"https://cdn.invalid/auto.m3u8?hdnea=",
                         "high":"https://cdn.invalid/high.m3u8?hdnea=token-two"}}
            """.trimIndent(),
        )

        val playback = source.resolve(session(), "154")

        assertEquals("https://cdn.invalid/auto.m3u8?hdnea=token-two",
            playback.manifestUrl.toString())
        assertEquals("__hdnea__=token-two", playback.headers["Cookie"])
    }

    @Test
    fun `an empty hdnea parameter alone creates no media cookie`() = runBlocking {
        provider.reply(
            200,
            """
            {"code":200,"isDRM":false,
             "bitrates":{"auto":"https://cdn.invalid/auto.m3u8?hdnea="}}
            """.trimIndent(),
        )

        val playback = source.resolve(session(), "154")

        assertNull(playback.headers["Cookie"])
        assertTrue(playback.manifestUrl.queryParameter("hdnea").isNullOrEmpty())
    }

    @Test
    fun `dash with a provider license becomes widevine with separate license headers`() = runBlocking {
        provider.reply(
            200,
            """
            {"code":200,"isDRM":true,
             "mpd":{"auto":"https://cdn.invalid/live.mpd?token=manifest",
                    "key":"https://license.invalid/widevine?content=154"}}
            """.trimIndent(),
        )

        val playback = source.resolve(session(), "154")

        assertEquals(PlaybackProtocol.DASH, playback.protocol)
        assertEquals("https://cdn.invalid/live.mpd?token=manifest",
            playback.manifestUrl.toString())
        val drm = requireNotNull(playback.drm) { "expected DRM" }
        assertEquals(PlaybackDrmScheme.WIDEVINE, drm.scheme)
        assertEquals("https://license.invalid/widevine?content=154", drm.licenseUrl.toString())
        assertEquals("access-secret", drm.headers["accesstoken"])
        assertEquals("sso-secret", drm.headers["ssotoken"])
        assertEquals("device-secret", drm.headers["deviceId"])
        assertEquals("154", drm.headers["channelid"])
        assertEquals("application/octet-stream", drm.headers["Content-Type"])
        assertEquals("2311142213000", drm.headers["srno"])
        assertTrue(playback.headers.keys.none { it.equals("ssotoken", ignoreCase = true) })
        assertEquals("plaYtv/7.1.8 (Linux;Android 8.1.0) ExoPlayerLib/2.11.7",
            playback.headers["User-Agent"])
    }

    @Test
    fun `dash that claims drm without a license is unsupported rather than clear`() {
        provider.reply(
            200,
            """{"code":200,"isDRM":true,"mpd":{"auto":"https://cdn.invalid/live.mpd"}}""",
        )

        assertEquals(PlaybackFailure.UNSUPPORTED, resolveFailure())
    }

    @Test
    fun `http refusal is unauthorized and a server failure is unavailable`() {
        provider.reply(401, """{"code":401}""")
        assertEquals(PlaybackFailure.UNAUTHORIZED, resolveFailure())

        provider.reply(503, """{"message":"synthetic"}""")
        assertEquals(PlaybackFailure.UNAVAILABLE, resolveFailure())
    }

    @Test
    fun `malformed and empty responses are unavailable`() {
        provider.reply(200, "not json")
        assertEquals(PlaybackFailure.UNAVAILABLE, resolveFailure())

        provider.reply(200, """{"code":200}""")
        assertEquals(PlaybackFailure.UNAVAILABLE, resolveFailure())
    }

    @Test
    fun `missing access token never reaches the network`() {
        val missing = session(JIO_CREDENTIALS - "accessToken")

        assertEquals(PlaybackFailure.UNAUTHORIZED, resolveFailureWith(missing))
        assertTrue(provider.requests.isEmpty())
    }

    @Test
    fun `refresh uses the verified endpoint and updates only its own session`() = runBlocking {
        provider.reply(200, """{"authToken":"${jwt(1_800_000_000)}"}""")

        val refreshed = source.refresh(session())

        assertEquals(jwt(1_800_000_000), refreshed?.credentials?.value("accessToken"))
        assertEquals((now / 1000L).toString(),
            refreshed?.credentials?.value("lastTokenRefreshTime"))
        assertEquals(1_800_000_000_000L, refreshed?.expiresAtEpochMillis)
        assertEquals("sso-secret", refreshed?.credentials?.value("ssoToken"))

        val recorded = provider.requests.single()
        assertEquals("auth.media.jio.com", recorded.request.url.host)
        assertEquals("/tokenservice/apis/v1/refreshtoken", recorded.request.url.encodedPath)
        assertEquals("6", recorded.request.url.queryParameter("langId"))
        assertEquals("access-secret", recorded.request.header("accesstoken"))
        assertEquals("phone", recorded.request.header("devicetype"))
        assertTrue(recorded.body.contains("\"deviceId\":\"device-secret\""))
        assertTrue(recorded.body.contains("\"refreshToken\":\"refresh-secret\""))
    }

    @Test
    fun `a catalogue-only session is never refreshed`() = runBlocking {
        val catalogueOnly = session(JIO_CREDENTIALS - "refreshToken" - "deviceId")

        assertNull(source.refresh(catalogueOnly))
        assertTrue(provider.requests.isEmpty())
    }

    @Test
    fun `native playback never renders its url or headers`() = runBlocking {
        provider.reply(
            200,
            """
            {"code":200,"isDRM":true,
             "mpd":{"auto":"https://cdn.invalid/live.mpd?token=manifest",
                    "key":"https://license.invalid/widevine?token=license"}}
            """.trimIndent(),
        )

        val playback = source.resolve(session(), "154")
        val description = playback.toString()
        assertFalse(description.contains("cdn.invalid"))
        assertFalse(description.contains("license.invalid"))
        assertFalse(description.contains("access-secret"))
        assertFalse(description.contains("sso-secret"))
        assertFalse(description.contains("Cookie"))
        val drm = requireNotNull(playback.drm)
        assertFalse(drm.toString().contains("license.invalid"))
        assertFalse(drm.toString().contains("sso-secret"))
    }

    @Test
    fun `an hls key request never renders its endpoint or account headers`() = runBlocking {
        provider.reply(
            200,
            """
            {"code":200,"isDRM":false,
             "bitrates":{"auto":"https://cdn.invalid/auto.m3u8?hdnea=stream-secret"}}
            """.trimIndent(),
        )

        val playback = source.resolve(session(), "154")
        val key = requireNotNull(playback.key)

        listOf(playback.toString(), key.toString()).forEach { rendered ->
            assertFalse(rendered.contains("tv.media.jio.com"))
            assertFalse(rendered.contains("key.pkey"))
            assertFalse(rendered.contains("sso-secret"))
            assertFalse(rendered.contains("access-secret"))
            assertFalse(rendered.contains("stream-secret"))
            assertFalse(rendered.contains("ssotoken"))
        }
    }

    private fun resolveFailureWith(session: ProviderSession): PlaybackFailure {
        try {
            runBlocking { source.resolve(session, "154") }
        } catch (failure: PlaybackResolutionException) {
            return failure.reason
        }
        fail("expected PlaybackResolutionException")
        throw AssertionError("unreachable")
    }

    private companion object {
        val JIO_CREDENTIALS = mapOf(
            "accessToken" to "access-secret",
            "refreshToken" to "refresh-secret",
            "ssoToken" to "sso-secret",
            "crm" to "crm-secret",
            "uniqueId" to "unique-secret",
            "deviceId" to "device-secret",
            "lastTokenRefreshTime" to "1699999999",
        )
    }
}
