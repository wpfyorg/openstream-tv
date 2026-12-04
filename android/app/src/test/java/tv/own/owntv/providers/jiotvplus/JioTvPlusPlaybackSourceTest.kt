package tv.own.owntv.providers.jiotvplus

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
import tv.own.owntv.providers.playback.PlaybackDrmScheme
import tv.own.owntv.providers.playback.PlaybackFailure
import tv.own.owntv.providers.playback.PlaybackProtocol
import tv.own.owntv.providers.playback.PlaybackResolutionException

/**
 * Synthetic fixtures for the TV+ playback/refresh wire shapes verified in `src/extras.rs`,
 * `src/extras_state.rs` and `src/dash.rs`. No provider is contacted and no value is a credential.
 */
class JioTvPlusPlaybackSourceTest {

    private class RecordedRequest(val request: Request, val body: String)

    private class FakeProvider : Interceptor {
        val requests: MutableList<RecordedRequest> = Collections.synchronizedList(mutableListOf())
        private val replies = ArrayDeque<(Request) -> Response>()

        fun reply(code: Int, body: String) {
            replies += { request -> response(request, code, body) }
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
    private val source = JioTvPlusPlaybackSource(
        http = CatalogHttp(OkHttpClient.Builder().addInterceptor(provider).build()),
        clock = { now },
    )

    private fun session(
        credentials: Map<String, String> = PLUS_CREDENTIALS,
    ): ProviderSession = ProviderSession(
        provider = ProviderId.JIOTV_PLUS,
        credentials = ProviderCredentials.of(credentials),
        issuedAtEpochMillis = now - 60_000L,
        expiresAtEpochMillis = now + 3_600_000L,
    )

    private fun resolveFailure(
        session: ProviderSession = session(),
        channelId: String = "ex_101",
    ): PlaybackFailure {
        try {
            runBlocking { source.resolve(session, channelId) }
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
    fun `hls resolution strips the ex prefix and posts the verified device body`() = runBlocking {
        provider.reply(
            200,
            """
            {"code":200,"data":{"contentId":"101",
             "m3u8":{"auto":"https://cdn.invalid/live.m3u8?foo=bar"},
             "mpd":{},"keyURL":""}}
            """.trimIndent(),
        )

        val playback = source.resolve(session(), " ex_101 ")

        assertEquals(PlaybackProtocol.HLS, playback.protocol)
        assertEquals("https://cdn.invalid/live.m3u8?foo=bar", playback.manifestUrl.toString())
        assertNull(playback.drm)
        assertEquals("JioTV.Plus/6.0.8 (Linux;Android 12) AndroidXMedia3/1.4.1",
            playback.headers["User-Agent"])
        assertTrue(playback.headers.keys.none { it.equals("ssotoken", ignoreCase = true) })
        assertTrue(playback.headers.keys.none { it.equals("x-accesstoken", ignoreCase = true) })
        val keyRequest = requireNotNull(playback.key) { "expected an HLS key request" }
        assertEquals("https://tv.media.jio.com/key.pkey", keyRequest.keyUrl.toString())
        assertEquals("sso-secret", keyRequest.headers["ssotoken"])
        assertEquals("access-secret", keyRequest.headers["accesstoken"])
        assertEquals("230203144000", keyRequest.headers["srno"])
        assertEquals("101", keyRequest.headers["channelId"])
        assertEquals("subscriber-secret", keyRequest.headers["subscriberid"])
        assertEquals("subscriber-secret", keyRequest.headers["crmid"])
        assertEquals("unique-account-secret", keyRequest.headers["uniqueId"])
        assertEquals("device-android", keyRequest.headers["deviceId"])
        assertEquals("NzNiMDhlYzQyNjJm", keyRequest.headers["appkey"])
        assertEquals("tvYR7NSNn7rymo3F", keyRequest.headers["usergroup"])
        assertEquals("android", keyRequest.headers["os"])
        assertEquals("phone", keyRequest.headers["devicetype"])
        assertEquals("422", keyRequest.headers["versionCode"])
        assertTrue(playback.headers.keys.none { it.equals("accesstoken", ignoreCase = true) })

        val recorded = provider.requests.single()
        assertEquals("POST", recorded.request.method)
        assertEquals("api-jiotvplus.media.jio.com", recorded.request.url.host)
        assertEquals("/playback/v2/101", recorded.request.url.encodedPath)
        assertEquals("37ca682625d7", recorded.request.header("x-apisignatures"))
        assertEquals("ce1eb674jdkc", recorded.request.header("x-feature-code"))
        assertEquals("androidtv", recorded.request.header("x-platform"))
        assertEquals("Player", recorded.request.header("x-page"))
        assertEquals("9876543210", recorded.request.header("rmn"))
        assertEquals("device-android", recorded.request.header("deviceId"))
        assertEquals("sso-secret", recorded.request.header("ssotoken"))
        assertEquals("user-secret", recorded.request.header("uniqueid"))
        assertEquals("subscriber-secret", recorded.request.header("subId"))
        assertEquals("access-secret", recorded.request.header("x-accesstoken"))
        assertTrue(recorded.body.contains("\"bitrateProfile\":\"xhdpi\""))
        assertTrue(recorded.body.contains("\"model\":\"AFTKA\""))
        assertTrue(recorded.body.contains("\"manufacturer\":\"Amazon\""))
        assertTrue(recorded.body.contains("\"osVersion\":\"9\""))
        assertTrue(recorded.body.contains("\"serialNo\":\"device-android\""))
        assertTrue(recorded.body.contains("\"is4kSupport\":true"))
        assertTrue(recorded.body.contains("\"hevcSupport\":true"))
    }

    @Test
    fun `an empty hdnea parameter is replaced by the valid family token`() = runBlocking {
        provider.reply(
            200,
            """
            {"code":200,"data":{"contentId":"101",
             "m3u8":{"auto":"https://cdn.invalid/auto.m3u8?hdnea=",
                     "high":"https://cdn.invalid/high.m3u8?hdnea=token-plus"},
             "mpd":{},"keyURL":""}}
            """.trimIndent(),
        )

        val playback = source.resolve(session(), "ex_101")

        assertEquals(PlaybackProtocol.HLS, playback.protocol)
        assertEquals("https://cdn.invalid/auto.m3u8?hdnea=token-plus",
            playback.manifestUrl.toString())
        assertEquals("__hdnea__=token-plus", playback.headers["Cookie"])
        assertEquals("__hdnea__=token-plus", playback.key?.headers?.get("Cookie"))
    }

    @Test
    fun `dash with a provider key becomes widevine with the live license headers`() = runBlocking {
        provider.reply(
            200,
            """
            {"code":200,"data":{"contentId":"101",
             "m3u8":{},"mpd":{"auto":"https://cdn.invalid/live.mpd"},
             "keyURL":"https://license.invalid/widevine?content=101"}}
            """.trimIndent(),
        )

        val playback = source.resolve(session(), "ex_101")

        assertEquals(PlaybackProtocol.DASH, playback.protocol)
        val drm = requireNotNull(playback.drm) { "expected DRM" }
        assertEquals(PlaybackDrmScheme.WIDEVINE, drm.scheme)
        assertEquals("https://license.invalid/widevine?content=101", drm.licenseUrl.toString())
        assertEquals("sso-secret", drm.headers["ssotoken"])
        assertEquals("device-android", drm.headers["deviceid"])
        assertEquals("user-secret", drm.headers["uniqueid"])
        assertEquals("subscriber-secret", drm.headers["subscriberid"])
        assertEquals("subscriber-secret", drm.headers["crmid"])
        assertEquals("101", drm.headers["channelid"])
        assertEquals("6008", drm.headers["versionCode"])
        assertEquals("tv", drm.headers["devicetype"])
        assertEquals("", drm.headers["playbackToken"])
        assertTrue(playback.headers.keys.none { it.equals("ssotoken", ignoreCase = true) })
        assertEquals("JioTV.Plus/6.0.8 (Linux;Android 12) AndroidXMedia3/1.4.1",
            playback.headers["User-Agent"])
    }

    @Test
    fun `playback url fallback selects dash and rejects other formats`() {
        provider.reply(
            200,
            """
            {"code":200,"data":{"contentId":"101","m3u8":{},"mpd":{},
             "playbackUrl":"https://cdn.invalid/file.mpd"}}
            """.trimIndent(),
        )
        assertEquals(PlaybackProtocol.DASH, runBlocking { source.resolve(session(), "ex_101") }.protocol)

        provider.reply(
            200,
            """
            {"code":200,"data":{"contentId":"101","m3u8":{},"mpd":{},
             "playbackUrl":"https://cdn.invalid/file.mp4"}}
            """.trimIndent(),
        )
        assertEquals(PlaybackFailure.UNSUPPORTED, resolveFailure())
    }

    @Test
    fun `fallback format inference uses the path and preserves the query`() = runBlocking {
        provider.reply(
            200,
            """
            {"code":200,"data":{"contentId":"101","m3u8":{},"mpd":{},
             "playbackUrl":"https://cdn.invalid/live.mpd?name=preview.m3u8",
             "keyURL":"https://license.invalid/widevine?content=101"}}
            """.trimIndent(),
        )

        val dash = source.resolve(session(), "ex_101")

        assertEquals(PlaybackProtocol.DASH, dash.protocol)
        assertEquals(
            "https://cdn.invalid/live.mpd?name=preview.m3u8",
            dash.manifestUrl.toString(),
        )
        assertEquals(PlaybackDrmScheme.WIDEVINE, requireNotNull(dash.drm).scheme)

        provider.reply(
            200,
            """
            {"code":200,"data":{"contentId":"101","m3u8":{},"mpd":{},
             "playbackUrl":"https://cdn.invalid/live.m3u8?profile=old.mpd"}}
            """.trimIndent(),
        )

        val hls = source.resolve(session(), "ex_101")

        assertEquals(PlaybackProtocol.HLS, hls.protocol)
        assertEquals(
            "https://cdn.invalid/live.m3u8?profile=old.mpd",
            hls.manifestUrl.toString(),
        )
        assertNull(hls.drm)
    }

    @Test
    fun `http and body refusals map to unauthorized and server trouble to unavailable`() {
        provider.reply(401, """{"code":401}""")
        assertEquals(PlaybackFailure.UNAUTHORIZED, resolveFailure())

        provider.reply(200, """{"code":401,"message":"synthetic"}""")
        assertEquals(PlaybackFailure.UNAUTHORIZED, resolveFailure())

        provider.reply(503, """{"message":"synthetic"}""")
        assertEquals(PlaybackFailure.UNAVAILABLE, resolveFailure())

        provider.reply(200, "not json")
        assertEquals(PlaybackFailure.UNAVAILABLE, resolveFailure())
    }

    @Test
    fun `a catalogue-only session cannot resolve playback and never reaches the network`() {
        val catalogueOnly = session(PLUS_CREDENTIALS - "deviceAndroidId" - "deviceModel")

        assertEquals(PlaybackFailure.UNAUTHORIZED, resolveFailure(catalogueOnly))
        assertTrue(provider.requests.isEmpty())
    }

    @Test
    fun `refresh uses the verified token service and preserves the device identity`() = runBlocking {
        provider.reply(
            200,
            """{"authToken":"${jwt(1_800_000_000)}","refreshToken":"refresh-new"}""",
        )

        val refreshed = source.refresh(session())

        assertEquals(jwt(1_800_000_000), refreshed?.credentials?.value("authToken"))
        assertEquals("refresh-new", refreshed?.credentials?.value("refreshToken"))
        assertEquals("device-android", refreshed?.credentials?.value("deviceAndroidId"))
        assertEquals("sso-secret", refreshed?.credentials?.value("ssoToken"))
        assertEquals(1_800_000_000_000L, refreshed?.expiresAtEpochMillis)

        val recorded = provider.requests.single()
        assertEquals("auth.media.jio.com", recorded.request.url.host)
        assertEquals("/tokenservice/apis/v1.1/refreshtoken", recorded.request.url.encodedPath)
        assertEquals("access-secret", recorded.request.header("accesstoken"))
        assertEquals("androidtv", recorded.request.header("x-platform"))
        assertEquals("android", recorded.request.header("os"))
        assertEquals("tv", recorded.request.header("devicetype"))
        assertTrue(recorded.body.contains("\"refreshToken\":\"refresh-secret\""))
        assertTrue(recorded.body.contains("\"appName\":\"RJIL_JioTVPlus\""))
        assertTrue(recorded.body.contains("\"deviceId\":\"device-android\""))
    }

    @Test
    fun `a catalogue-only session is never refreshed`() = runBlocking {
        val catalogueOnly = session(
            PLUS_CREDENTIALS - "refreshToken" - "deviceAndroidId",
        )

        assertNull(source.refresh(catalogueOnly))
        assertTrue(provider.requests.isEmpty())
    }

    @Test
    fun `native playback never renders its url or headers`() = runBlocking {
        provider.reply(
            200,
            """
            {"code":200,"data":{"contentId":"101",
             "mpd":{"auto":"https://cdn.invalid/live.mpd"},
             "keyURL":"https://license.invalid/widevine?token=license"}}
            """.trimIndent(),
        )

        val playback = source.resolve(session(), "ex_101")
        val description = playback.toString()
        assertFalse(description.contains("cdn.invalid"))
        assertFalse(description.contains("license.invalid"))
        assertFalse(description.contains("access-secret"))
        assertFalse(description.contains("sso-secret"))
        val drm = requireNotNull(playback.drm)
        assertFalse(drm.toString().contains("license.invalid"))
        assertFalse(drm.toString().contains("sso-secret"))
    }

    @Test
    fun `an hls key request never renders its endpoint or account headers`() = runBlocking {
        provider.reply(
            200,
            """
            {"code":200,"data":{"contentId":"101",
             "m3u8":{"auto":"https://cdn.invalid/live.m3u8?hdnea=stream-secret"},
             "mpd":{},"keyURL":""}}
            """.trimIndent(),
        )

        val playback = source.resolve(session(), "ex_101")
        val key = requireNotNull(playback.key)

        listOf(playback.toString(), key.toString()).forEach { rendered ->
            assertFalse(rendered.contains("tv.media.jio.com"))
            assertFalse(rendered.contains("key.pkey"))
            assertFalse(rendered.contains("access-secret"))
            assertFalse(rendered.contains("sso-secret"))
            assertFalse(rendered.contains("subscriber-secret"))
            assertFalse(rendered.contains("stream-secret"))
            assertFalse(rendered.contains("ssotoken"))
        }
    }

    private companion object {
        val PLUS_CREDENTIALS = mapOf(
            "number" to "9876543210",
            "ssoToken" to "sso-secret",
            "subscriberId" to "subscriber-secret",
            "unique" to "unique-account-secret",
            "userId" to "user-secret",
            "authToken" to "access-secret",
            "refreshToken" to "refresh-secret",
            "deviceAndroidId" to "device-android",
            "deviceModel" to "AFTKA",
            "deviceManufacturer" to "Amazon",
            "deviceOsVersion" to "9",
        )
    }
}
