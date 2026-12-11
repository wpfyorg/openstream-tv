package tv.own.owntv.features.playback

import android.net.Uri
import android.net.SyntheticUri
import androidx.media3.common.C
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.TransferListener
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.hls.playlist.HlsMediaPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsMultivariantPlaylist
import androidx.media3.exoplayer.source.LoadEventInfo
import androidx.media3.exoplayer.source.MediaLoadData
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy.FallbackOptions
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy.LoadErrorInfo
import androidx.media3.exoplayer.upstream.ParsingLoadable
import com.sun.net.httpserver.Headers
import com.sun.net.httpserver.HttpServer
import java.io.ByteArrayInputStream
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicReference
import okhttp3.CookieJar
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import tv.own.owntv.providers.playback.NativePlayback
import tv.own.owntv.providers.playback.PlaybackDrm
import tv.own.owntv.providers.playback.PlaybackDrmScheme
import tv.own.owntv.providers.playback.PlaybackKeyRequest
import tv.own.owntv.providers.playback.PlaybackProtocol

/**
 * The native live player hands provider material to Media3 in two separate channels: origin-scoped
 * media headers on the manifest/segment data source, and licence headers on the MediaItem's DRM
 * configuration. These tests pin that split, the exact URL/query preservation, and the sanitized
 * error classification used by the lifecycle.
 */
class NativePlaybackPlanTest {

    @Test
    fun `media clear guard calls ExoPlayer only when a source was assigned`() {
        val guard = NativePlayerMediaClearGuard()
        var clearCalls = 0

        guard.clearIfNeeded { clearCalls++ }
        assertEquals(0, clearCalls)

        guard.mediaAssigned()
        guard.clearIfNeeded { clearCalls++ }
        assertEquals(1, clearCalls)

        guard.clearIfNeeded { clearCalls++ }
        assertEquals(1, clearCalls)

        guard.mediaAssigned()
        guard.clearIfNeeded { clearCalls++ }
        assertEquals(2, clearCalls)
    }

    private fun playback(
        protocol: PlaybackProtocol = PlaybackProtocol.HLS,
        key: PlaybackKeyRequest? = null,
        drm: PlaybackDrm? = null,
    ) = NativePlayback(
        manifestUrl = "https://media.example.test:8443/live/master.m3u8?token=manifest-query".toHttpUrl(),
        protocol = protocol,
        headers = mapOf(
            "User-Agent" to "player-agent",
            "Cookie" to "__hdnea__=media-cookie",
        ),
        key = key,
        drm = drm,
    )

    @Test
    fun `consecutive tunes reuse only clean transport resources not key or license policy`() {
        val policy = PlaybackHeaderPolicy.forPlayback(playback())
        val first = keyTransport(policy)
        val next = keyTransport(policy)
        val license = licenseTransport(null)
        assertSame(first.connectionPool, next.connectionPool)
        assertSame(license.connectionPool, licenseTransport(null).connectionPool)
        assertFalse(next.connectionPool === license.connectionPool)
        assertFalse(first.networkInterceptors.single() === next.networkInterceptors.single())
        assertTrue(next.interceptors.isEmpty())
        assertSame(CookieJar.NO_COOKIES, next.cookieJar)
        assertNull(next.cache)
        assertFalse(next.followRedirects)
    }

    @Test
    fun `media headers are sent only to the exact manifest origin`() {
        val policy = PlaybackHeaderPolicy.forPlayback(playback())
        val manifest = "https://media.example.test:8443/live/master.m3u8?token=manifest-query".toHttpUrl()

        assertEquals(playback().headers, policy.headersFor(manifest))
        assertEquals(
            playback().headers,
            policy.headersFor("https://media.example.test:8443/live/segment-1.ts?token=manifest-query".toHttpUrl()),
        )
        // Different host, scheme or port is a different origin and gets no credential.
        assertTrue(policy.headersFor("https://cdn.example.test:8443/live/segment-1.ts".toHttpUrl()).isEmpty())
        assertTrue(policy.headersFor("http://media.example.test:8443/live/master.m3u8".toHttpUrl()).isEmpty())
        assertTrue(policy.headersFor("https://media.example.test/live/master.m3u8".toHttpUrl()).isEmpty())
    }

    @Test
    fun `applying the policy preserves the required URL and query of an allowed request`() {
        val policy = PlaybackHeaderPolicy.forPlayback(playback())
        val segment = "https://media.example.test:8443/live/segment-1.ts?token=segment-query&expires=42"
            .toHttpUrl()
        val request = Request.Builder().url(segment).build()

        val applied = policy.applyStrictlyTo(request)

        assertEquals(segment.toString(), applied.url.toString())
        assertEquals("player-agent", applied.header("User-Agent"))
        assertEquals("__hdnea__=media-cookie", applied.header("Cookie"))
    }

    @Test
    fun `an out-of-origin request loses media credentials and keeps its URL`() {
        val policy = PlaybackHeaderPolicy.forPlayback(playback())
        val redirected = "https://redirect.example.test/live/master.m3u8?token=redirect-query".toHttpUrl()

        val applied = policy.applyStrictlyTo(Request.Builder().url(redirected).build())

        assertEquals(redirected.toString(), applied.url.toString())
        assertNull(applied.header("User-Agent"))
        assertNull(applied.header("Cookie"))
    }

    @Test
    fun `a cross-origin redirect drops inherited tune headers but keeps base client headers`() {
        val target = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val origin = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val firstHop = AtomicReference<Headers>()
        val redirectedHop = AtomicReference<Headers>()

        target.createContext("/segment") { exchange ->
            redirectedHop.set(exchange.requestHeaders)
            val body = "ok".toByteArray()
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        origin.createContext("/master.m3u8") { exchange ->
            firstHop.set(exchange.requestHeaders)
            exchange.responseHeaders.add(
                "Location",
                "http://127.0.0.1:${target.address.port}/segment",
            )
            exchange.sendResponseHeaders(302, -1)
            exchange.close()
        }
        try {
            target.start()
            origin.start()
            val playback = NativePlayback(
                manifestUrl = "http://127.0.0.1:${origin.address.port}/master.m3u8".toHttpUrl(),
                protocol = PlaybackProtocol.HLS,
                headers = mapOf(
                    "User-Agent" to "player-agent",
                    "Cookie" to "__hdnea__=media-cookie",
                ),
            )
            val mediaClient = OkHttpClient.Builder()
                // Application-level headers exist before the redirect is built. OkHttp 5.5.0 builds
                // a follow-up request from the application-level request (response.request is the
                // request RetryAndFollowUpInterceptor is trying), not from the previous hop's
                // network request, so the network interceptor must strip the tune's keys on the
                // redirected hop rather than merely not re-add them. Seeding a Cookie here makes
                // hop 2 inherit it, so the assertion below fails unless the policy removes it.
                .addInterceptor { chain ->
                    chain.proceed(
                        chain.request().newBuilder()
                            .header("X-Base-Client", "base-value")
                            .header("Cookie", "base-client-cookie")
                            .build(),
                    )
                }
                .addNetworkInterceptor(PlaybackHeaderPolicy.forPlayback(playback).interceptor())
                .build()

            mediaClient.newCall(Request.Builder().url(playback.manifestUrl).build()).execute().use {
                assertEquals(200, it.code)
            }

            // Hop 1 is the manifest origin: the tune's headers replace any inherited defaults.
            assertEquals("player-agent", firstHop.get().getFirst("User-Agent"))
            assertEquals("__hdnea__=media-cookie", firstHop.get().getFirst("Cookie"))
            // Hop 2 inherits the application-level headers OkHttp keeps across a redirect, so the
            // cross-origin policy must remove the tune's keys instead of only skipping re-adds.
            assertNull(redirectedHop.get().getFirst("User-Agent"))
            assertNull(redirectedHop.get().getFirst("Cookie"))
            assertEquals("base-value", redirectedHop.get().getFirst("X-Base-Client"))
        } finally {
            origin.stop(0)
            target.stop(0)
        }
    }

    @Test
    fun `HLS maps to the Media3 HLS mime and keeps key and licence headers separate`() {
        val key = PlaybackKeyRequest(
            keyUrl = "https://tv.media.jio.com/key.pkey?token=key-query".toHttpUrl(),
            headers = mapOf("ssotoken" to "key-credential"),
        )
        val drm = PlaybackDrm(
            scheme = PlaybackDrmScheme.WIDEVINE,
            licenseUrl = "https://drm.example.test/license?asset=license-query".toHttpUrl(),
            headers = mapOf("X-License-Key" to "licence-credential"),
        )

        val request = nativeMediaRequest(playback(key = key, drm = drm))

        assertEquals(MimeTypes.APPLICATION_M3U8, request.mimeType)
        assertNull(request.diagnosticProvider)
        assertEquals("https://media.example.test:8443/live/master.m3u8?token=manifest-query", request.manifestUrl)
        assertEquals(playback().headers, request.mediaHeaders)
        assertEquals("https://tv.media.jio.com/key.pkey?token=key-query", request.key?.keyUrl.toString())
        assertEquals(mapOf("ssotoken" to "key-credential"), request.key?.headers)
        assertEquals(PlaybackDrmScheme.WIDEVINE, request.drm?.scheme)
        assertEquals("https://drm.example.test/license?asset=license-query", request.drm?.licenseUrl)
        assertEquals(mapOf("X-License-Key" to "licence-credential"), request.drm?.headers)
        // A manifest/segment request never sees a key or licence credential, and neither key nor
        // licence request sees the media cookie.
        assertFalse(request.mediaHeaders.containsKey("ssotoken"))
        assertFalse(request.mediaHeaders.containsKey("X-License-Key"))
        assertFalse(request.key?.headers?.containsKey("Cookie") ?: true)
        assertFalse(request.drm?.headers?.containsKey("Cookie") ?: true)
    }

    @Test
    fun `DASH maps to the Media3 DASH mime and an unprotected tune has no DRM`() {
        val request = nativeMediaRequest(playback(protocol = PlaybackProtocol.DASH))

        assertEquals(MimeTypes.APPLICATION_MPD, request.mimeType)
        assertNull(request.diagnosticProvider)
        assertNull(request.drm)
    }

    private fun licence(
        headers: Map<String, String> = mapOf(
            "X-License-Key" to "licence-credential",
            "Cookie" to "media-cookie",
        ),
    ) = NativeDrmRequest(
        scheme = PlaybackDrmScheme.WIDEVINE,
        licenseUrl = "https://drm.example.test:9443/license?asset=license-query",
        headers = headers,
    )

    @Test
    fun `licence headers are scoped to the exact resolved licence origin`() {
        val policy = PlaybackHeaderPolicy.forLicense(licence())
        val origin = "https://drm.example.test:9443"

        assertEquals(licence().headers, policy.headersFor("$origin/license?asset=license-query".toHttpUrl()))
        assertEquals(licence().headers, policy.headersFor("$origin/license/refresh".toHttpUrl()))
        assertTrue(policy.headersFor("https://drm.example.test:9444/license".toHttpUrl()).isEmpty())
        assertTrue(policy.headersFor("http://drm.example.test:9443/license".toHttpUrl()).isEmpty())
        assertTrue(policy.headersFor("https://drm.example.test/license".toHttpUrl()).isEmpty())
        assertTrue(policy.headersFor("https://provisioning.example.test/device".toHttpUrl()).isEmpty())
    }

    @Test
    fun `a provisioning request on another origin loses the licence header, not the rest`() {
        val provisioning = Request.Builder()
            .url("https://provisioning.example.test/device?challenge=device-query")
            .header("X-License-Key", "licence-credential")
            .header("Cookie", "media-cookie")
            .header("User-Agent", "device-agent")
            .build()

        val applied = PlaybackHeaderPolicy.forLicense(licence()).applyStrictlyTo(provisioning)

        assertNull(applied.header("X-License-Key"))
        assertNull(applied.header("Cookie"))
        assertEquals("device-agent", applied.header("User-Agent"))
        assertEquals(provisioning.url.toString(), applied.url.toString())
    }

    private fun key(
        keyUrl: String = "https://tv.media.jio.com/key.pkey?token=key-query",
        headers: Map<String, String> = mapOf(
            "ssotoken" to "key-credential",
            "Cookie" to "__hdnea__=key-cookie",
        ),
    ) = NativeKeyRequest(keyUrl = keyUrl.toHttpUrl(), headers = headers)

    @Test
    fun `key headers are scoped to the exact key origin and path`() {
        val policy = PlaybackHeaderPolicy.forKey(key())
        val origin = "https://tv.media.jio.com"

        assertEquals(key().headers, policy.headersFor("$origin/key.pkey".toHttpUrl()))
        assertEquals(key().headers, policy.headersFor("$origin/key.pkey?token=other".toHttpUrl()))
        // The same origin is not enough: another path, a nested path, a different port or scheme,
        // and another host all lose the key headers.
        assertTrue(policy.headersFor("$origin/other.pkey".toHttpUrl()).isEmpty())
        assertTrue(policy.headersFor("$origin/key.pkey/extra".toHttpUrl()).isEmpty())
        assertTrue(policy.headersFor("$origin/live/key.pkey".toHttpUrl()).isEmpty())
        assertTrue(policy.headersFor("https://tv.media.jio.com:8443/key.pkey".toHttpUrl()).isEmpty())
        assertTrue(policy.headersFor("http://tv.media.jio.com/key.pkey".toHttpUrl()).isEmpty())
        assertTrue(policy.headersFor("https://cdn.example.test/key.pkey".toHttpUrl()).isEmpty())
    }

    @Test
    fun `key and media header sets stay separate`() {
        val mediaPolicy = PlaybackHeaderPolicy.forPlayback(playback())
        val keyPolicy = PlaybackHeaderPolicy.forKey(key())

        val mediaHop = mediaPolicy.applyStrictlyTo(
            Request.Builder().url(playback().manifestUrl).build(),
        )
        assertEquals("player-agent", mediaHop.header("User-Agent"))
        assertEquals("__hdnea__=media-cookie", mediaHop.header("Cookie"))
        assertNull(mediaHop.header("ssotoken"))

        val keyHop = keyPolicy.applyStrictlyTo(Request.Builder().url(key().keyUrl).build())
        assertEquals("key-credential", keyHop.header("ssotoken"))
        assertEquals("__hdnea__=key-cookie", keyHop.header("Cookie"))
        assertNull(keyHop.header("X-License-Key"))
    }

    @Test
    fun `the key transport uses the exact key path and refuses redirects`() {
        val keyPath = AtomicReference<Headers>()
        val otherPath = AtomicReference<Headers>()
        val otherOriginPath = AtomicReference<Headers>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/key.pkey") { exchange ->
            keyPath.set(exchange.requestHeaders)
            val body = "key".toByteArray()
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.createContext("/segment") { exchange ->
            otherPath.set(exchange.requestHeaders)
            val body = "ok".toByteArray()
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.createContext("/redirect") { exchange ->
            exchange.responseHeaders.add("Location", "/segment")
            exchange.sendResponseHeaders(302, -1)
            exchange.close()
        }
        val otherOriginServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        otherOriginServer.createContext("/key.pkey") { exchange ->
            otherOriginPath.set(exchange.requestHeaders)
            val body = "key".toByteArray()
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.start()
        otherOriginServer.start()
        try {
            val port = server.address.port
            val request = key(
                keyUrl = "http://127.0.0.1:$port/key.pkey",
                headers = mapOf(
                    "ssotoken" to "key-credential",
                    "Cookie" to "__hdnea__=root-manifest-token",
                ),
            )
            val mediaFallback = PlaybackHeaderPolicy(
                origin = PlaybackOrigin.of(request.keyUrl),
                headers = mapOf("Cookie" to "media-cookie"),
            )
            val keyPolicy = PlaybackHeaderPolicy.forKey(request)
            val nonJioTvPlusClient = keyTransport(keyPolicy, mediaFallback)
            nonJioTvPlusClient.newCall(
                Request.Builder()
                    .url("http://127.0.0.1:$port/key.pkey?hdnea=non-opted-in-token")
                    .build(),
            ).execute().use { assertEquals(200, it.code) }
            assertEquals("__hdnea__=root-manifest-token", keyPath.get().getFirst("Cookie"))

            val client = keyTransport(keyPolicy, mediaFallback, allowKeyUriHdnea = true)

            client.newCall(
                Request.Builder()
                    .url("http://127.0.0.1:$port/key.pkey?hdnea=key-uri-token")
                    .build(),
            ).execute().use { assertEquals(200, it.code) }
            assertEquals("key-credential", keyPath.get().getFirst("ssotoken"))
            assertEquals("__hdnea__=key-uri-token", keyPath.get().getFirst("Cookie"))

            // An unsafe decoded cookie value is ignored and leaves the scoped root cookie intact.
            client.newCall(
                Request.Builder()
                    .url("http://127.0.0.1:$port/key.pkey?hdnea=bad%3Bcookie")
                    .build(),
            ).execute().use { assertEquals(200, it.code) }
            assertEquals("__hdnea__=root-manifest-token", keyPath.get().getFirst("Cookie"))

            // A different path on the same origin is not the key endpoint and gets no key header.
            client.newCall(
                Request.Builder()
                    .url("http://127.0.0.1:$port/segment?hdnea=unmatched-key-token")
                    .header("ssotoken", "stale-key-credential")
                    .build(),
            ).execute().use { assertEquals(200, it.code) }
            assertNull(otherPath.get().getFirst("ssotoken"))
            assertEquals("media-cookie", otherPath.get().getFirst("Cookie"))
            assertFalse(otherPath.get().getFirst("Cookie").contains("unmatched-key-token"))

            // The same path on another host is outside the key endpoint's pinned origin.
            client.newCall(
                Request.Builder()
                    .url("http://127.0.0.1:${otherOriginServer.address.port}/key.pkey?hdnea=other-origin-token")
                    .build(),
            ).execute().use { assertEquals(200, it.code) }
            assertNull(otherOriginPath.get().getFirst("ssotoken"))
            assertNull(otherOriginPath.get().getFirst("Cookie"))

            // OkHttp refuses the redirect and the Location is stripped before Media3 can follow it.
            client.newCall(
                Request.Builder().url("http://127.0.0.1:$port/redirect").build(),
            ).execute().use {
                assertEquals(302, it.code)
                assertNull(it.header("Location"))
            }
            assertFalse(client.followRedirects)
            assertFalse(client.followSslRedirects)
        } finally {
            server.stop(0)
            otherOriginServer.stop(0)
        }
    }

    @Test
    fun `AES key refusal diagnostics expose only identity target profile and cookie source facts`() {
        val rootCookie = "__hdnea__=root-manifest-fixture"
        val keyCookie = "key-uri-fixture"
        val privateIdentity = "external-identity-fixture"
        val keyRequest = key(
            keyUrl = "https://tv.media.jio.com/key.pkey",
            headers = mapOf("channelId" to privateIdentity, "Cookie" to rootCookie),
        )
        val keyPolicy = PlaybackHeaderPolicy.forKey(keyRequest)
        val mediaPolicy = PlaybackHeaderPolicy(
            origin = PlaybackOrigin.of(keyRequest.keyUrl),
            headers = mapOf("Cookie" to rootCookie),
        )

        val matching = hlsKeyFailureDiagnostics(
            SyntheticUri("https://tv.media.jio.com/key.pkey?__hdnea__=$keyCookie"),
            keyRequest,
            keyPolicy,
            mediaPolicy,
            allowKeyUriHdnea = true,
        )
        val matchingMessage = hlsFailureMessage(HlsDataSourceStage.AES_KEY, 403, matching)
        assertEquals(
            "hls stage=aes_key status=403 request_parse_valid=true " +
                "key_scheme_match=true key_host_match=true key_port_match=true key_path_match=true " +
                "external_identity_present=true key_target_matches=true alternate_path_authorized=false " +
                "key_headers_present=true " +
                "key_profile=key cookie_source=key_uri",
            matchingMessage,
        )
        listOf(rootCookie, keyCookie, privateIdentity, "tv.media.jio.com", "key.pkey").forEach {
            assertFalse(matchingMessage.contains(it))
        }

        val unmatched = hlsKeyFailureDiagnostics(
            SyntheticUri("https://tv.media.jio.com/other?hdnea=$keyCookie"),
            keyRequest.copy(headers = mapOf("Cookie" to rootCookie)),
            keyPolicy,
            mediaPolicy,
        )
        assertFalse(unmatched.externalIdentityPresent)
        assertFalse(unmatched.keyTargetMatches)
        assertTrue(unmatched.requestParseValid)
        assertTrue(unmatched.keySchemeMatches)
        assertTrue(unmatched.keyHostMatches)
        assertTrue(unmatched.keyPortMatches)
        assertFalse(unmatched.keyPathMatches)
        assertFalse(unmatched.keyHeadersPresent)
        assertEquals(HlsKeyHeaderProfile.MEDIA_FALLBACK, unmatched.headerProfile)
        assertEquals(HlsKeyCookieSource.ROOT_MANIFEST, unmatched.cookieSource)
        val unmatchedMessage = hlsFailureMessage(HlsDataSourceStage.AES_KEY, 403, unmatched)
        assertFalse(unmatchedMessage.contains(keyCookie))
        assertFalse(unmatchedMessage.contains(rootCookie))
    }

    @Test
    fun `AES key matcher diagnostics separate endpoint components parse failures and empty headers`() {
        val request = key(
            keyUrl = "https://tv.media.jio.com/key.pkey",
            headers = mapOf("channelId" to "private-external-id"),
        )
        val policy = PlaybackHeaderPolicy.forKey(request)
        val mediaPolicy = PlaybackHeaderPolicy(
            origin = PlaybackOrigin.of("https://unrelated.fixture.invalid/root.m3u8".toHttpUrl()),
            headers = emptyMap(),
        )

        fun diagnostics(value: String, keyPolicy: PlaybackHeaderPolicy = policy) =
            hlsKeyFailureDiagnostics(
                SyntheticUri(value),
                request,
                keyPolicy,
                mediaPolicy,
            )

        val schemeMismatch = diagnostics("http://tv.media.jio.com:443/key.pkey")
        assertTrue(schemeMismatch.requestParseValid)
        assertFalse(schemeMismatch.keySchemeMatches)
        assertTrue(schemeMismatch.keyHostMatches)
        assertTrue(schemeMismatch.keyPortMatches)
        assertTrue(schemeMismatch.keyPathMatches)

        val hostMismatch = diagnostics("https://other.fixture.invalid/key.pkey")
        assertFalse(hostMismatch.keyHostMatches)
        assertTrue(hostMismatch.keySchemeMatches)
        assertTrue(hostMismatch.keyPortMatches)
        assertTrue(hostMismatch.keyPathMatches)

        val portMismatch = diagnostics("https://tv.media.jio.com:444/key.pkey")
        assertTrue(portMismatch.keySchemeMatches)
        assertTrue(portMismatch.keyHostMatches)
        assertFalse(portMismatch.keyPortMatches)
        assertTrue(portMismatch.keyPathMatches)

        val invalid = diagnostics("://not-a-url")
        assertFalse(invalid.requestParseValid)
        assertFalse(invalid.keySchemeMatches)
        assertFalse(invalid.keyHostMatches)
        assertFalse(invalid.keyPortMatches)
        assertFalse(invalid.keyPathMatches)
        val invalidMessage = hlsFailureMessage(HlsDataSourceStage.AES_KEY, 403, invalid)
        assertFalse(invalidMessage.contains("not-a-url"))
        assertFalse(invalidMessage.contains("fixture"))

        val emptyHeaderPolicy = PlaybackHeaderPolicy.forKey(request.copy(headers = emptyMap()))
        val emptyHeaders = diagnostics("https://tv.media.jio.com/key.pkey", emptyHeaderPolicy)
        assertTrue(emptyHeaders.requestParseValid)
        assertFalse(emptyHeaders.keyTargetMatches)
        assertFalse(emptyHeaders.keyHeadersPresent)
        assertEquals(HlsKeyHeaderProfile.NONE, emptyHeaders.headerProfile)
    }

    @Test
    @androidx.annotation.OptIn(UnstableApi::class)
    fun `JioTV plus key intent is learned only from trusted Media3 parsed playlist provenance`() {
        val keyRequest = key(
            keyUrl = "https://tv.media.jio.com/key.pkey",
            headers = mapOf("ssotoken" to "synthetic-key-credential"),
        )
        val keyPolicy = PlaybackHeaderPolicy.forKey(keyRequest)
        val trustedRoot = "https://playlist.fixture.invalid/live/root.m3u8"
        val redirectedPlaylist = "https://cdn.fixture.invalid/live/root.m3u8"
        val selectedKey = "https://tv.media.jio.com/key/selected.pkey?key-token=private"
        val variantManifest = """
            #EXTM3U
            #EXT-X-TARGETDURATION:6
            #EXT-X-KEY:METHOD=AES-128,URI="$selectedKey"
            #EXTINF:6.0,
            segment.ts
            #EXT-X-ENDLIST
        """.trimIndent()
        val masterManifest = """
            #EXTM3U
            #EXT-X-STREAM-INF:BANDWIDTH=1000000,CODECS="avc1.640028,mp4a.40.2"
            variant/index.m3u8
        """.trimIndent()

        fun parsed(
            authorization: HlsKeyUriAuthorization,
            requested: String,
            resolved: String,
            manifest: String,
            parent: androidx.media3.exoplayer.hls.playlist.HlsPlaylist? = null,
            mediaParent: androidx.media3.exoplayer.hls.playlist.HlsMediaPlaylist? = null,
            exchanges: List<Pair<String, Int>> = listOf(requested to 200),
            logicalPlaylistUri: ((Uri, Uri) -> Uri?)? = null,
        ): androidx.media3.exoplayer.hls.playlist.HlsPlaylist {
            val source = NativeHlsDataSourceFactory(
                media = DataSource.Factory {
                    ResolvedUriDataSource(SyntheticUri(resolved)) {
                        exchanges.forEach { (url, status) -> observeFixtureExchange(authorization, url, status) }
                    }
                },
                key = DataSource.Factory { FakeDataSource("key") },
                keyUriAuthorization = authorization,
                logicalPlaylistUri = logicalPlaylistUri,
            ).createDataSource(C.DATA_TYPE_MANIFEST)
            source.open(DataSpec(SyntheticUri(requested)))
            return try {
                val factory = authorization.parserFactory()
                val parser = if (
                    parent is androidx.media3.exoplayer.hls.playlist.HlsMultivariantPlaylist || mediaParent != null
                ) {
                    factory.createPlaylistParser(
                        parent as? androidx.media3.exoplayer.hls.playlist.HlsMultivariantPlaylist
                            ?: androidx.media3.exoplayer.hls.playlist.HlsMultivariantPlaylist.EMPTY,
                        mediaParent,
                    )
                } else {
                    factory.createPlaylistParser()
                }
                parser.parse(
                    requireNotNull(source.uri),
                    ByteArrayInputStream(manifest.toByteArray(Charsets.UTF_8)),
                )
            } finally {
                source.close()
            }
        }

        val authorization = HlsKeyUriAuthorization(
            trustedTuneOrigin = PlaybackOrigin.of(trustedRoot.toHttpUrl()),
            keyPolicy = keyPolicy,
        )
        val parsedMaster = parsed(authorization, trustedRoot, trustedRoot, masterManifest)
        assertFalse(authorization.authorizes(selectedKey.toHttpUrl()))
        val trustedVariant = "https://playlist.fixture.invalid/live/variant/index.m3u8"
        val mediaPlaylist = parsed(
            authorization,
            trustedVariant,
            trustedVariant,
            variantManifest,
            parent = parsedMaster,
        )
            as androidx.media3.exoplayer.hls.playlist.HlsMediaPlaylist
        assertEquals(trustedVariant, mediaPlaylist.baseUri)
        assertEquals(selectedKey, mediaPlaylist.segments.first().fullSegmentEncryptionKeyUri)
        assertTrue(authorization.authorizes(selectedKey.toHttpUrl()))
        assertFalse(
            authorization.authorizes("https://tv.media.jio.com/key/selected.pkey?other=private".toHttpUrl()),
        )

        // Use a separate tune to test media verdict eviction without changing the proofs required
        // by the other controls below. Media3 passes the advertised variant's previous snapshot.
        val churnAuth = HlsKeyUriAuthorization(PlaybackOrigin.of(trustedRoot.toHttpUrl()), keyPolicy)
        val churnMaster = parsed(churnAuth, trustedRoot, trustedRoot, masterManifest)
        fun reloadManifest(sequence: Int, keyUri: String) = """
            #EXTM3U
            #EXT-X-TARGETDURATION:6
            #EXT-X-MEDIA-SEQUENCE:$sequence
            #EXT-X-KEY:METHOD=AES-128,URI="$keyUri"
            #EXTINF:6.0,
            segment-$sequence.ts
        """.trimIndent()
        var previous: androidx.media3.exoplayer.hls.playlist.HlsMediaPlaylist? = null
        repeat(70) { sequence ->
            val currentKey = "https://tv.media.jio.com/key/churn-$sequence.pkey"
            previous = parsed(
                churnAuth, trustedVariant, trustedVariant, reloadManifest(sequence, currentKey),
                parent = churnMaster, mediaParent = previous,
            ) as androidx.media3.exoplayer.hls.playlist.HlsMediaPlaylist
        }
        val alternateAfterChurn = "https://tv.media.jio.com/key/alternate-after-churn.pkey"
        val latest = parsed(
            churnAuth, trustedVariant, trustedVariant, reloadManifest(70, alternateAfterChurn),
            parent = churnMaster, mediaParent = previous,
        ) as androidx.media3.exoplayer.hls.playlist.HlsMediaPlaylist
        assertTrue(churnAuth.authorizes(alternateAfterChurn.toHttpUrl()))

        // Media3 tracks one previous snapshot per advertised rendition. Churning B beyond the
        // bounded snapshot history must not evict A's current positive verdict or its copy proof.
        val perRenditionAuth = HlsKeyUriAuthorization(PlaybackOrigin.of(trustedRoot.toHttpUrl()), keyPolicy)
        val twoRenditionManifest = """
            #EXTM3U
            #EXT-X-STREAM-INF:BANDWIDTH=1000000,CODECS="avc1.640028,mp4a.40.2"
            rendition-a.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=2000000,CODECS="avc1.640028,mp4a.40.2"
            rendition-b.m3u8
        """.trimIndent()
        val twoRenditionMaster = parsed(perRenditionAuth, trustedRoot, trustedRoot, twoRenditionManifest)
        val renditionA = "https://playlist.fixture.invalid/live/rendition-a.m3u8"
        val renditionB = "https://playlist.fixture.invalid/live/rendition-b.m3u8"
        val a0Key = "https://tv.media.jio.com/key/a0.pkey"
        val a0Manifest = reloadManifest(100, a0Key)
        val a0 = parsed(
            perRenditionAuth, renditionA, renditionA, a0Manifest, parent = twoRenditionMaster,
        ) as androidx.media3.exoplayer.hls.playlist.HlsMediaPlaylist
        // An unchanged, verified response is not a provenance failure. An equal-rank response
        // that changes the key, or an older response with ENDLIST, is discarded by the tracker.
        parsed(perRenditionAuth, renditionA, renditionA, a0Manifest, parent = twoRenditionMaster, mediaParent = a0)
        val equalKey = "https://tv.media.jio.com/key/a-equal-rank.pkey"
        val equal = parsed(
            perRenditionAuth, renditionA, renditionA, reloadManifest(100, equalKey),
            parent = twoRenditionMaster, mediaParent = a0,
        ) as androidx.media3.exoplayer.hls.playlist.HlsMediaPlaylist
        assertFalse(equal.isNewerThan(a0))
        assertFalse(perRenditionAuth.authorizes(equalKey.toHttpUrl()))
        val rejectedAKey = "https://tv.media.jio.com/key/a-rejected-before-b-churn.pkey"
        val rejectedA = parsed(
            perRenditionAuth, renditionA, renditionA, reloadManifest(101, rejectedAKey),
            parent = twoRenditionMaster, mediaParent = a0,
            exchanges = listOf(renditionA to 302, renditionA to 200),
        ) as androidx.media3.exoplayer.hls.playlist.HlsMediaPlaylist
        assertFalse(perRenditionAuth.authorizes(rejectedAKey.toHttpUrl()))
        val staleKey = "https://tv.media.jio.com/key/a-stale-endlist.pkey"
        val stale = parsed(
            perRenditionAuth, renditionA, renditionA, reloadManifest(99, staleKey) + "\n#EXT-X-ENDLIST",
            parent = twoRenditionMaster, mediaParent = a0,
        ) as androidx.media3.exoplayer.hls.playlist.HlsMediaPlaylist
        assertTrue(stale.hasEndTag)
        assertFalse(stale.isNewerThan(a0))
        assertFalse(perRenditionAuth.authorizes(staleKey.toHttpUrl()))
        val retainedA = a0.copyWithEndTag()
        assertTrue(retainedA !== a0 && retainedA.hasEndTag)
        var bPrevious: androidx.media3.exoplayer.hls.playlist.HlsMediaPlaylist? = null
        repeat(70) { sequence ->
            val blockingReload = "$renditionB?_HLS_msn=$sequence"
            bPrevious = parsed(
                perRenditionAuth, blockingReload, blockingReload,
                reloadManifest(sequence, "https://tv.media.jio.com/key/b$sequence.pkey"),
                parent = twoRenditionMaster, mediaParent = bPrevious,
            ) as androidx.media3.exoplayer.hls.playlist.HlsMediaPlaylist
        }
        assertTrue(perRenditionAuth.authorizes(a0Key.toHttpUrl()))
        assertTrue(perRenditionAuth.authorizes("https://tv.media.jio.com/key/b69.pkey".toHttpUrl()))
        val aAfterRejectedKey = "https://tv.media.jio.com/key/a-after-rejected.pkey"
        parsed(
            perRenditionAuth, renditionA, renditionA, reloadManifest(102, aAfterRejectedKey),
            parent = twoRenditionMaster,
            mediaParent = rejectedA.copyWith(rejectedA.startTimeUs, rejectedA.discontinuitySequence),
        )
        assertFalse(perRenditionAuth.authorizes(aAfterRejectedKey.toHttpUrl()))
        // Only the prior snapshot's content is retained when Media3 applies the stale ENDLIST.
        val a1Key = "https://tv.media.jio.com/key/a1-after-b-churn.pkey"
        parsed(
            perRenditionAuth, renditionA, renditionA, reloadManifest(103, a1Key),
            parent = twoRenditionMaster, mediaParent = retainedA,
        )
        assertTrue(perRenditionAuth.authorizes(a1Key.toHttpUrl()))

        // A current negative on B is retained independently too, and copying it cannot regain
        // trust through old positive history for B or affect A's separate current proof.
        val bNegativeKey = "https://tv.media.jio.com/key/b-negative.pkey"
        val bNegative = parsed(
            perRenditionAuth, renditionB, renditionB, reloadManifest(70, bNegativeKey),
            parent = twoRenditionMaster, mediaParent = bPrevious,
            exchanges = listOf(renditionB to 302, renditionB to 200),
        ) as androidx.media3.exoplayer.hls.playlist.HlsMediaPlaylist
        assertFalse(perRenditionAuth.authorizes(bNegativeKey.toHttpUrl()))
        val bAfterNegativeKey = "https://tv.media.jio.com/key/b-after-negative.pkey"
        parsed(
            perRenditionAuth, renditionB, renditionB, reloadManifest(71, bAfterNegativeKey),
            parent = twoRenditionMaster,
            mediaParent = bNegative.copyWith(bNegative.startTimeUs, bNegative.discontinuitySequence),
        )
        assertFalse(perRenditionAuth.authorizes(bAfterNegativeKey.toHttpUrl()))
        assertTrue(perRenditionAuth.authorizes(a1Key.toHttpUrl()))

        // A redirected reload cannot establish trust even when the active master remains retained.
        val redirectedKey = "https://tv.media.jio.com/key/redirected-after-churn.pkey"
        val untrusted = parsed(
            churnAuth, trustedVariant, trustedVariant, reloadManifest(71, redirectedKey),
            parent = churnMaster, mediaParent = latest,
            exchanges = listOf(trustedVariant to 302, trustedVariant to 200),
        ) as androidx.media3.exoplayer.hls.playlist.HlsMediaPlaylist
        assertFalse(churnAuth.authorizes(redirectedKey.toHttpUrl()))
        val deniedAfterChurn = "https://tv.media.jio.com/key/denied-after-churn.pkey"
        parsed(
            churnAuth, trustedVariant, trustedVariant, reloadManifest(72, deniedAfterChurn),
            parent = churnMaster, mediaParent = untrusted.copyWith(0L, 0),
        )
        assertFalse(churnAuth.authorizes(deniedAfterChurn.toHttpUrl()))
        assertFalse(authorization.authorizes("https://tv.media.jio.com/key/unlisted.pkey?key-token=private".toHttpUrl()))
        assertFalse(authorization.authorizes("https://other.fixture.invalid/key/selected.pkey?key-token=private".toHttpUrl()))
        assertFalse(authorization.authorizes("http://tv.media.jio.com/key/selected.pkey?key-token=private".toHttpUrl()))
        assertFalse(authorization.authorizes("https://tv.media.jio.com:444/key/selected.pkey?key-token=private".toHttpUrl()))

        // The cookie transport may replace a signed URL with a verified wire URL. Accept that
        // logical URI only when this load observed the successful exchange on the matching wire.
        val signed = "$trustedVariant?__hdnea__=fixture"
        val cookieVerified: (Uri, Uri) -> Uri? = { requested, wire ->
            requested.takeIf { it.toString() == signed && wire.toString() == trustedVariant }
        }
        for ((exchanges, expected) in listOf(
            listOf(signed to 403, trustedVariant to 200) to true,
            listOf(signed to 200) to false,
        )) {
            val cookieAuth = HlsKeyUriAuthorization(PlaybackOrigin.of(trustedRoot.toHttpUrl()), keyPolicy)
            parsed(cookieAuth, signed, trustedVariant, variantManifest, exchanges = exchanges, logicalPlaylistUri = cookieVerified)
            assertEquals(expected, cookieAuth.authorizes(selectedKey.toHttpUrl()))
        }
        val unrelatedWire = HlsKeyUriAuthorization(PlaybackOrigin.of(trustedRoot.toHttpUrl()), keyPolicy)
        parsed(unrelatedWire, signed, trustedVariant, variantManifest, exchanges = listOf(trustedVariant to 200))
        assertFalse(unrelatedWire.authorizes(selectedKey.toHttpUrl()))

        val rotatingKeys = buildString {
            appendLine("#EXTM3U")
            appendLine("#EXT-X-TARGETDURATION:6")
            repeat(257) { index ->
                appendLine("#EXT-X-KEY:METHOD=AES-128,URI=\"https://tv.media.jio.com/key/$index.pkey\"")
                appendLine("#EXTINF:6.0,")
                appendLine("segment-$index.ts")
            }
            appendLine("#EXT-X-ENDLIST")
        }
        // A long snapshot of B can evict A's exact keys without evicting A's snapshot verdict.
        // Only a verified reload on the same rendition can restore those keys, and then only
        // from the previous snapshot Media3 actually retains.
        val keyCacheAuth = HlsKeyUriAuthorization(PlaybackOrigin.of(trustedRoot.toHttpUrl()), keyPolicy)
        val keyCacheMaster = parsed(keyCacheAuth, trustedRoot, trustedRoot, twoRenditionManifest)
        val nextAKey = "https://tv.media.jio.com/key/next-a.pkey"
        val retainedManifest = reloadManifest(100, a0Key) + "\n" + """
            #EXT-X-KEY:METHOD=AES-128,URI="$nextAKey"
            #EXTINF:6.0,
            segment-101.ts
        """.trimIndent()
        val retainedSnapshot = parsed(
            keyCacheAuth, renditionA, renditionA, retainedManifest, parent = keyCacheMaster,
        ) as androidx.media3.exoplayer.hls.playlist.HlsMediaPlaylist
        assertTrue(keyCacheAuth.authorizes(nextAKey.toHttpUrl()))
        val dvrB = rotatingKeys.removeSuffix("#EXT-X-ENDLIST\n")
        val fullB = parsed(
            keyCacheAuth, renditionB, renditionB, dvrB, parent = keyCacheMaster,
        ) as androidx.media3.exoplayer.hls.playlist.HlsMediaPlaylist
        assertFalse(keyCacheAuth.authorizes(nextAKey.toHttpUrl()))
        parsed(
            keyCacheAuth, renditionB, renditionB, dvrB,
            parent = keyCacheMaster, mediaParent = retainedSnapshot,
        )
        assertFalse(keyCacheAuth.authorizes(nextAKey.toHttpUrl()))
        val unchangedA = "$renditionA?_HLS_msn=102"
        parsed(
            keyCacheAuth, unchangedA, unchangedA, retainedManifest,
            parent = keyCacheMaster, mediaParent = retainedSnapshot,
        )
        assertTrue(keyCacheAuth.authorizes(a0Key.toHttpUrl()))
        assertTrue(keyCacheAuth.authorizes(nextAKey.toHttpUrl()))
        val nextBManifest = dvrB.replace("#EXT-X-TARGETDURATION:6", "#EXT-X-TARGETDURATION:6\n#EXT-X-MEDIA-SEQUENCE:1")
        parsed(keyCacheAuth, renditionB, renditionB, nextBManifest, parent = keyCacheMaster, mediaParent = fullB)
        assertFalse(keyCacheAuth.authorizes(nextAKey.toHttpUrl()))
        parsed(
            keyCacheAuth, unchangedA, unchangedA, retainedManifest.replace(nextAKey, equalKey),
            parent = keyCacheMaster, mediaParent = retainedSnapshot,
        )
        assertTrue(keyCacheAuth.authorizes(nextAKey.toHttpUrl()))
        assertFalse(keyCacheAuth.authorizes(equalKey.toHttpUrl()))

        parsed(authorization, trustedVariant, trustedVariant, rotatingKeys)
        assertFalse(authorization.authorizes("https://tv.media.jio.com/key/0.pkey".toHttpUrl()))
        assertTrue(authorization.authorizes("https://tv.media.jio.com/key/256.pkey".toHttpUrl()))
        val currentKeys = """
            #EXTM3U
            #EXT-X-TARGETDURATION:6
            #EXT-X-KEY:METHOD=AES-128,URI="https://tv.media.jio.com/key/1.pkey"
            #EXTINF:6.0,
            segment-1.ts
            #EXT-X-KEY:METHOD=AES-128,URI="https://tv.media.jio.com/key/257.pkey"
            #EXTINF:6.0,
            segment-257.ts
        """.trimIndent()
        parsed(authorization, trustedVariant, trustedVariant, currentKeys, parent = parsedMaster, mediaParent = mediaPlaylist)
        assertTrue(authorization.authorizes("https://tv.media.jio.com/key/1.pkey".toHttpUrl()))
        assertFalse(authorization.authorizes("https://tv.media.jio.com/key/2.pkey".toHttpUrl()))
        assertTrue(authorization.authorizes("https://tv.media.jio.com/key/257.pkey".toHttpUrl()))

        // A playlist redirected away from the tune origin, or requested from another origin,
        // cannot grant key intent even when the final parser URI is otherwise usable.
        val redirected = HlsKeyUriAuthorization(
            trustedTuneOrigin = PlaybackOrigin.of(trustedRoot.toHttpUrl()),
            keyPolicy = keyPolicy,
        )
        parsed(redirected, trustedRoot, redirectedPlaylist, variantManifest)
        assertFalse(redirected.authorizes(selectedKey.toHttpUrl()))
        val sameOriginRedirect = HlsKeyUriAuthorization(
            trustedTuneOrigin = PlaybackOrigin.of(trustedRoot.toHttpUrl()),
            keyPolicy = keyPolicy,
        )
        parsed(
            sameOriginRedirect,
            trustedRoot,
            trustedRoot,
            variantManifest,
            exchanges = listOf(trustedRoot to 302, trustedRoot to 200),
        )
        assertFalse(sameOriginRedirect.authorizes(selectedKey.toHttpUrl()))
        val foreignRequest = HlsKeyUriAuthorization(
            trustedTuneOrigin = PlaybackOrigin.of(trustedRoot.toHttpUrl()),
            keyPolicy = keyPolicy,
        )
        parsed(foreignRequest, redirectedPlaylist, trustedRoot, variantManifest)
        assertFalse(foreignRequest.authorizes(selectedKey.toHttpUrl()))
        val unverifiedMasterAuth = HlsKeyUriAuthorization(
            trustedTuneOrigin = PlaybackOrigin.of(trustedRoot.toHttpUrl()),
            keyPolicy = keyPolicy,
        )
        val unverifiedMaster = parsed(
            unverifiedMasterAuth,
            trustedRoot,
            trustedRoot,
            masterManifest,
            exchanges = listOf(trustedRoot to 302, redirectedPlaylist to 200),
        )
        parsed(
            unverifiedMasterAuth,
            trustedVariant,
            trustedVariant,
            variantManifest,
            parent = unverifiedMaster,
        )
        assertFalse(unverifiedMasterAuth.authorizes(selectedKey.toHttpUrl()))

        val unverifiedMediaAuth = HlsKeyUriAuthorization(
            trustedTuneOrigin = PlaybackOrigin.of(trustedRoot.toHttpUrl()),
            keyPolicy = keyPolicy,
        )
        val unverifiedMedia = parsed(
            unverifiedMediaAuth,
            trustedRoot,
            redirectedPlaylist,
            variantManifest,
            exchanges = listOf(trustedRoot to 302, redirectedPlaylist to 200),
        ) as androidx.media3.exoplayer.hls.playlist.HlsMediaPlaylist
        parsed(
            unverifiedMediaAuth,
            trustedVariant,
            trustedVariant,
            variantManifest,
            mediaParent = unverifiedMedia,
        )
        assertFalse(unverifiedMediaAuth.authorizes(selectedKey.toHttpUrl()))

        val noExchange = HlsKeyUriAuthorization(PlaybackOrigin.of(trustedRoot.toHttpUrl()), keyPolicy)
        val noExchangeSource = NativeHlsDataSourceFactory(
            media = DataSource.Factory { ResolvedUriDataSource(SyntheticUri(trustedRoot)) },
            key = DataSource.Factory { FakeDataSource("key") },
            keyUriAuthorization = noExchange,
        ).createDataSource(C.DATA_TYPE_MANIFEST)
        noExchangeSource.open(DataSpec(SyntheticUri(trustedRoot)))
        noExchange.parserFactory().createPlaylistParser().parse(
            SyntheticUri(trustedRoot),
            ByteArrayInputStream(variantManifest.toByteArray(Charsets.UTF_8)),
        )
        noExchangeSource.close()
        assertFalse(noExchange.authorizes(selectedKey.toHttpUrl()))

        // An explicit parser verdict of false is terminal even if that URI was previously
        // trusted; a stale URI digest must not restore ancestry for newly introduced keys.
        val falseVerdictAuth = HlsKeyUriAuthorization(
            trustedTuneOrigin = PlaybackOrigin.of(trustedRoot.toHttpUrl()),
            keyPolicy = keyPolicy,
        )
        parsed(falseVerdictAuth, trustedRoot, trustedRoot, masterManifest)
        val directRootMedia = "https://playlist.fixture.invalid/live/direct.m3u8"
        // Same shape as Media3's createSingleVariantMultivariantPlaylist, using a test Uri
        // because android.net.Uri.parse has no implementation in this JVM test.
        fun syntheticParent(mediaUri: String) = HlsMultivariantPlaylist(
            "", emptyList(),
            listOf(HlsMultivariantPlaylist.Variant.createMediaPlaylistVariantUrl(SyntheticUri(mediaUri))),
            emptyList(), emptyList(), emptyList(), emptyList(),
            null, null, false, emptyMap(), emptyList(), null,
        )
        val firstDirectKey = "https://tv.media.jio.com/key/first.pkey"
        val firstDirect = parsed(
            falseVerdictAuth, directRootMedia, directRootMedia, reloadManifest(0, firstDirectKey),
        ) as androidx.media3.exoplayer.hls.playlist.HlsMediaPlaylist
        assertTrue(falseVerdictAuth.authorizes(firstDirectKey.toHttpUrl()))
        val syntheticReloadKey = "https://tv.media.jio.com/key/reload.pkey"
        // Media3's copyWith() creates a distinct snapshot object. Identical URI alone is not the
        // proof: the bounded content identity must retain the verified snapshot's provenance.
        val copiedDirect = firstDirect.copyWith(firstDirect.startTimeUs, firstDirect.discontinuitySequence)
        assertTrue(copiedDirect !== firstDirect)
        val firstReload = parsed(
            falseVerdictAuth, "$directRootMedia?_HLS_msn=1", "$directRootMedia?_HLS_msn=1",
            reloadManifest(1, syntheticReloadKey),
            parent = syntheticParent(directRootMedia), mediaParent = copiedDirect,
        ) as androidx.media3.exoplayer.hls.playlist.HlsMediaPlaylist
        assertTrue(falseVerdictAuth.authorizes(syntheticReloadKey.toHttpUrl()))

        // A second verified blocking reload may introduce a different exact key URI. Its parent
        // remains the original direct-root variant, while its wire URI is the prior reload URI.
        val secondReloadUri = "$directRootMedia?_HLS_msn=2&_HLS_part=0"
        val secondReloadKey = "https://tv.media.jio.com/key/reload-second.pkey?key=second"
        parsed(
            falseVerdictAuth, secondReloadUri, secondReloadUri, reloadManifest(2, secondReloadKey),
            parent = syntheticParent(directRootMedia), mediaParent = firstReload,
        )
        assertTrue(falseVerdictAuth.authorizes(secondReloadKey.toHttpUrl()))

        // No unrelated query parameter may be grafted onto the verified direct-root URI.
        val mismatchingQueryKey = "https://tv.media.jio.com/key/query-mismatch.pkey"
        parsed(
            falseVerdictAuth, "$directRootMedia?other=unproven", "$directRootMedia?other=unproven",
            reloadManifest(1, mismatchingQueryKey),
            parent = syntheticParent(directRootMedia), mediaParent = firstDirect,
        )
        assertFalse(falseVerdictAuth.authorizes(mismatchingQueryKey.toHttpUrl()))
        val mismatchedKey = "https://tv.media.jio.com/key/mismatched.pkey"
        parsed(
            falseVerdictAuth, directRootMedia, directRootMedia,
            reloadManifest(1, mismatchedKey),
            parent = syntheticParent(trustedVariant),
            mediaParent = firstDirect,
        )
        assertFalse(falseVerdictAuth.authorizes(mismatchedKey.toHttpUrl()))
        val unverifiedDirectParent = parsed(
            falseVerdictAuth, "https://playlist.fixture.invalid/live/unverified.m3u8",
            "https://playlist.fixture.invalid/live/unverified.m3u8", variantManifest,
            exchanges = listOf(trustedVariant to 302, redirectedPlaylist to 200),
        ) as androidx.media3.exoplayer.hls.playlist.HlsMediaPlaylist
        val noSyntheticTrust = "https://tv.media.jio.com/key/no-synthetic-trust.pkey"
        parsed(
            falseVerdictAuth, directRootMedia, directRootMedia,
            variantManifest.replace(selectedKey, noSyntheticTrust),
            parent = syntheticParent(unverifiedDirectParent.baseUri),
            mediaParent = unverifiedDirectParent,
        )
        assertFalse(falseVerdictAuth.authorizes(noSyntheticTrust.toHttpUrl()))

        // Reuse the URI of a previously trusted media snapshot, but let the actual exchange
        // fail provenance. Its explicit false parser verdict must defeat the URI fallback.
        val staleUriAuth = HlsKeyUriAuthorization(PlaybackOrigin.of(trustedRoot.toHttpUrl()), keyPolicy)
        parsed(staleUriAuth, trustedRoot, trustedRoot, masterManifest)
        val staleUri = "https://playlist.fixture.invalid/live/stale.m3u8"
        parsed(staleUriAuth, staleUri, staleUri, variantManifest.replace(selectedKey, "https://tv.media.jio.com/key/old.pkey"))
        val newKey = "https://tv.media.jio.com/key/new.pkey"
        parsed(
            staleUriAuth, staleUri, staleUri, variantManifest.replace(selectedKey, newKey),
            exchanges = listOf(staleUri to 302, staleUri to 200),
        )
        assertFalse(staleUriAuth.authorizes(newKey.toHttpUrl()))

        // A separate tune has separate proof, and clearing the old tune revokes its proof.
        val nextTune = HlsKeyUriAuthorization(
            trustedTuneOrigin = PlaybackOrigin.of("https://next.fixture.invalid/root.m3u8".toHttpUrl()),
            keyPolicy = keyPolicy,
        )
        authorization.invalidate()
        assertFalse(authorization.authorizes(selectedKey.toHttpUrl()))
        assertFalse(nextTune.authorizes(selectedKey.toHttpUrl()))
    }

    @Test
    @androidx.annotation.OptIn(UnstableApi::class)
    fun `JioTV and JioTV plus HLS defer playlist authorization failures to the controller without retrying`() {
        val uri = SyntheticUri("https://playlist.fixture.invalid/variant.m3u8")
        val spec = DataSpec(uri)
        val load = LoadEventInfo.Builder(1, spec, 1).setUri(uri).build()
        fun failure(status: Int, type: Int) = LoadErrorInfo(
            load,
            MediaLoadData(type),
            HttpDataSource.InvalidResponseCodeException(status, "", null, emptyMap(), spec, ByteArray(0)),
            2,
        )
        val refusals = mutableListOf<Pair<JioHlsLoadErrorPolicy, Int>>()
        val policy = JioHlsLoadErrorPolicy { owner, status -> refusals += owner to status }
        val defaults = DefaultLoadErrorHandlingPolicy()
        for (status in listOf(401, 403)) {
            for (type in listOf(C.DATA_TYPE_MEDIA, C.DATA_TYPE_DRM)) {
                val other = failure(status, type)
                assertEquals(defaults.getRetryDelayMsFor(other), policy.getRetryDelayMsFor(other))
            }
        }
        val transient = failure(503, C.DATA_TYPE_MANIFEST)
        assertEquals(defaults.getRetryDelayMsFor(transient), policy.getRetryDelayMsFor(transient))
        // A usable rendition fallback doesn't trigger the callback; only the retry decision can.
        val allowedFallback = FallbackOptions(1, 0, 2, 0)
        val denied = failure(403, C.DATA_TYPE_MANIFEST)
        val expected = requireNotNull(defaults.getFallbackSelectionFor(allowedFallback, denied))
        val actual = requireNotNull(policy.getFallbackSelectionFor(allowedFallback, denied))
        assertEquals(expected.type, actual.type)
        assertEquals(expected.exclusionDurationMs, actual.exclusionDurationMs)
        assertTrue(refusals.isEmpty())
        assertFalse(policy.isReporting(403))

        for (status in listOf(403, 403, 401)) {
            val refused = failure(status, C.DATA_TYPE_MANIFEST)
            assertTrue(defaults.getRetryDelayMsFor(refused) >= 0)
            assertEquals(C.TIME_UNSET, policy.getRetryDelayMsFor(refused))
        }
        assertEquals(listOf(policy to 403), refusals)
        assertTrue(policy.isReporting(403))
        assertTrue(policy.isReporting(401))
        assertFalse(policy.isReporting(503))
        val nextTune = JioHlsLoadErrorPolicy { owner, status -> refusals += owner to status }
        assertEquals(C.TIME_UNSET, nextTune.getRetryDelayMsFor(failure(401, C.DATA_TYPE_MANIFEST)))
        assertEquals(listOf(policy to 403, nextTune to 401), refusals)
    }

    @Test
    @androidx.annotation.OptIn(UnstableApi::class)
    fun `Media3 queued manifest requests carry key proof across the OkHttp worker boundary`() {
        val root = "https://playlist.fixture.invalid/live/root.m3u8"
        val variant = "https://playlist.fixture.invalid/live/variant.m3u8"
        val selectedKey = "https://key.fixture.invalid/alternate.pkey?grant=fixture".toHttpUrl()
        val keyPolicy = PlaybackHeaderPolicy.forKey(
            key(
                keyUrl = "https://key.fixture.invalid/key.pkey",
                headers = mapOf("ssotoken" to "synthetic-key-credential"),
            ),
        )
        val responses = mapOf(
            root to "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1000000,CODECS=\"avc1.640028,mp4a.40.2\"\nvariant.m3u8\n",
            variant to """
                #EXTM3U
                #EXT-X-TARGETDURATION:6
                #EXT-X-KEY:METHOD=AES-128,URI="$selectedKey"
                #EXTINF:6.0,
                segment.ts
                #EXT-X-ENDLIST
            """.trimIndent(),
        )
        val loaderThread = Thread.currentThread()
        for (tagRequests in listOf(false, true)) {
            val authorization = HlsKeyUriAuthorization(PlaybackOrigin.of(root.toHttpUrl()), keyPolicy)
            val workerThread = AtomicReference<Thread>()
            // Stub the wire response, not the threads, factory, observer, data source, or parser.
            val client = OkHttpClient.Builder()
                .addInterceptor(authorization.provenanceInterceptor())
                .addInterceptor { chain ->
                    workerThread.set(Thread.currentThread())
                    fixtureResponse(chain.request(), 200, responses.getValue(chain.request().url.toString()))
                }
                .build()
            val callFactory = if (tagRequests) authorization.playlistCallFactory(client) else client
            val factory = OkHttpDataSource.Factory(callFactory)
            fun manifestSource(url: String): DataSource = NativeHlsDataSourceFactory(
                media = DataSource.Factory { FakeDataSource("media") },
                key = DataSource.Factory { FakeDataSource("key") },
                keyUriAuthorization = authorization,
                manifest = DataSource.Factory {
                    val delegate = factory.createDataSource()
                    // android.net.Uri.parse is a stub in JVM tests. These fixtures never redirect.
                    object : DataSource by delegate {
                        override fun getUri(): Uri = SyntheticUri(url)
                    }
                },
            ).createDataSource(C.DATA_TYPE_MANIFEST)
            fun spec(url: String): DataSpec = DataSpec.Builder()
                .setUri(SyntheticUri(url))
                // Supply the length directly to avoid android.text.TextUtils stubs in HttpUtil.
                .setLength(responses.getValue(url).toByteArray(Charsets.UTF_8).size.toLong())
                .build()
            try {
                val parserFactory = authorization.parserFactory()
                val master = ParsingLoadable.load(
                    manifestSource(root), parserFactory.createPlaylistParser(), spec(root), C.DATA_TYPE_MANIFEST,
                ) as HlsMultivariantPlaylist
                val media = ParsingLoadable.load(
                    manifestSource(variant), parserFactory.createPlaylistParser(master, null),
                    spec(variant), C.DATA_TYPE_MANIFEST,
                ) as HlsMediaPlaylist
                assertTrue(workerThread.get() != null && workerThread.get() !== loaderThread)
                assertEquals(selectedKey.toString(), media.segments.single().fullSegmentEncryptionKeyUri)
                assertEquals(tagRequests, authorization.authorizes(selectedKey))
                assertFalse(authorization.authorizes(selectedKey.newBuilder().query("grant=other").build()))
            } finally {
                client.dispatcher.executorService.shutdownNow()
            }
        }
    }

    @Test
    @androidx.annotation.OptIn(UnstableApi::class)
    fun `plaintext tune cannot authorize alternate key path through HLS key transport`() {
        val received = AtomicReference<Headers>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            received.set(exchange.requestHeaders)
            val body = "ok".toByteArray()
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.start()
        try {
            val origin = "http://127.0.0.1:${server.address.port}"
            val root = "$origin/root.m3u8"
            val selectedKey = "$origin/key/selected.pkey?key-token=fixture"
            val keyRequest = key(
                keyUrl = "$origin/key.pkey",
                headers = mapOf("ssotoken" to "synthetic-key-credential"),
            )
            val policy = PlaybackHeaderPolicy.forKey(keyRequest)
            val authorization = HlsKeyUriAuthorization(PlaybackOrigin.of(root.toHttpUrl()), policy)
            val manifest = """
                #EXTM3U
                #EXT-X-TARGETDURATION:6
                #EXT-X-KEY:METHOD=AES-128,URI="$selectedKey"
                #EXTINF:6.0,
                segment.ts
                #EXT-X-ENDLIST
            """.trimIndent()
            val playlistDataSource = NativeHlsDataSourceFactory(
                media = DataSource.Factory {
                    ResolvedUriDataSource(SyntheticUri(root)) { observeFixtureExchange(authorization, root, 200) }
                },
                key = DataSource.Factory { FakeDataSource("key") },
                keyUriAuthorization = authorization,
            ).createDataSource(C.DATA_TYPE_MANIFEST)
            playlistDataSource.open(DataSpec(SyntheticUri(root)))
            try {
                authorization.parserFactory().createPlaylistParser().parse(
                    SyntheticUri(root),
                    ByteArrayInputStream(manifest.toByteArray(Charsets.UTF_8)),
                )
            } finally {
                playlistDataSource.close()
            }

            val transport = keyTransport(policy, keyUriAuthorization = authorization)
            keyTransport(policy).newCall(Request.Builder().url(selectedKey).build()).execute().use {
                assertEquals(200, it.code)
            }
            assertNull(received.get()?.getFirst("ssotoken"))
            transport.newCall(Request.Builder().url(selectedKey).build()).execute().use {
                assertEquals(200, it.code)
            }
            assertNull(received.get().getFirst("ssotoken"))

            // Same-origin paths without proof and the old tune after clear are denied.
            transport.newCall(
                Request.Builder().url("$origin/key/unrelated.pkey?key-token=fixture").build(),
            ).execute().use { assertEquals(200, it.code) }
            assertNull(received.get().getFirst("ssotoken"))
            authorization.invalidate()
            transport.newCall(Request.Builder().url(selectedKey).build()).execute().use {
                assertEquals(200, it.code)
            }
            assertNull(received.get().getFirst("ssotoken"))
            assertFalse(transport.followRedirects)
            assertFalse(transport.followSslRedirects)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `HLS data source types match the pinned Media3 runtime`() {
        // Verified against media3-exoplayer 1.11.1: HlsChunkSource builds its manifest, media and
        // encryption sources with createDataSource(C.DATA_TYPE_MANIFEST/MEDIA/DRM); there is no
        // separate key type. If a Media3 bump changes these, the key source routing below and the
        // key headers it carries must be re-verified before the constants move.
        assertEquals(1, C.DATA_TYPE_MEDIA)
        assertEquals(3, C.DATA_TYPE_DRM)
        assertEquals(4, C.DATA_TYPE_MANIFEST)
    }

    @Test
    fun `HLS routes the encryption key data type to the key source`() {
        val mediaDataSource = FakeDataSource("media")
        val keyDataSource = FakeDataSource("key")
        val factory = NativeHlsDataSourceFactory(
            media = DataSource.Factory { mediaDataSource },
            key = DataSource.Factory { keyDataSource },
        )

        assertSame(keyDataSource, factory.createDataSource(C.DATA_TYPE_DRM))
        assertSame(mediaDataSource, factory.createDataSource(C.DATA_TYPE_MEDIA))
        assertSame(mediaDataSource, factory.createDataSource(C.DATA_TYPE_MANIFEST))
    }

    @Test
    fun `JioTV plus HLS factory reports only the refused resource stage and rethrows the same response`() {
        val secretFixture = "credential-shaped-fixture"
        val root = SyntheticUri("https://private.fixture.invalid/root?token=$secretFixture")
        val rootSpec = DataSpec(root)
        val output = mutableListOf<String>()

        fun refused(
            dataType: Int,
            uri: Uri,
            expectedStage: HlsDataSourceStage,
        ): HttpDataSource.InvalidResponseCodeException {
            output.clear()
            val spec = DataSpec(uri)
            val exactFailure = HttpDataSource.InvalidResponseCodeException(
                403,
                "synthetic refusal",
                null,
                emptyMap(),
                spec,
                byteArrayOf(),
            )
            val fake = FakeDataSource("synthetic").apply { failure = exactFailure }
            val factory = NativeHlsDataSourceFactory(
                media = DataSource.Factory { fake },
                key = DataSource.Factory { fake },
                rootManifestUri = root,
                onHttpFailure = { stage, status, _ -> output += hlsFailureMessage(stage, status) },
            )

            val thrown = try {
                factory.createDataSource(dataType).open(spec)
                fail("expected a synthetic HTTP refusal")
                null
            } catch (failure: HttpDataSource.InvalidResponseCodeException) {
                failure
            }
            assertSame(exactFailure, thrown)
            assertEquals(listOf(hlsFailureMessage(expectedStage, 403)), output)
            assertTrue(output.none { it.contains(secretFixture) || it.contains("private.fixture") })
            return exactFailure
        }

        refused(C.DATA_TYPE_MANIFEST, root, HlsDataSourceStage.ROOT_MANIFEST)
        refused(
            C.DATA_TYPE_MANIFEST,
            SyntheticUri("https://private.fixture.invalid/child?token=$secretFixture"),
            HlsDataSourceStage.CHILD_PLAYLIST,
        )
        refused(
            C.DATA_TYPE_MEDIA,
            SyntheticUri("https://private.fixture.invalid/media?token=$secretFixture"),
            HlsDataSourceStage.SEGMENT,
        )
        refused(
            C.DATA_TYPE_DRM,
            SyntheticUri("https://private.fixture.invalid/key?token=$secretFixture"),
            HlsDataSourceStage.AES_KEY,
        )
        refused(99, root, HlsDataSourceStage.UNKNOWN)

        // Classification is based on this request's original URI and data type, not request order.
        val repeatFailure = HttpDataSource.InvalidResponseCodeException(
            403,
            "synthetic refusal",
            null,
            emptyMap(),
            rootSpec,
            byteArrayOf(),
        )
        val repeatedRoot = FakeDataSource("repeat").apply { failure = repeatFailure }
        val repeatedFactory = NativeHlsDataSourceFactory(
            media = DataSource.Factory { repeatedRoot },
            key = DataSource.Factory { repeatedRoot },
            rootManifestUri = root,
            onHttpFailure = { stage, status, _ -> output += hlsFailureMessage(stage, status) },
        )
        output.clear()
        repeat(2) {
            try {
                repeatedFactory.createDataSource(C.DATA_TYPE_MANIFEST).open(rootSpec)
                fail("expected a repeated synthetic root refusal")
            } catch (failure: HttpDataSource.InvalidResponseCodeException) {
                assertSame(repeatFailure, failure)
            }
        }
        assertEquals(
            listOf(
                hlsFailureMessage(HlsDataSourceStage.ROOT_MANIFEST, 403),
                hlsFailureMessage(HlsDataSourceStage.ROOT_MANIFEST, 403),
            ),
            output,
        )
        assertTrue(output.none { it.contains(secretFixture) || it.contains("private.fixture") })

        val successful = FakeDataSource("success")
        val successFactory = NativeHlsDataSourceFactory(
            media = DataSource.Factory { successful },
            key = DataSource.Factory { successful },
            rootManifestUri = root,
            onHttpFailure = { stage, status, _ -> output += hlsFailureMessage(stage, status) },
        )
        output.clear()
        assertEquals(0L, successFactory.createDataSource(C.DATA_TYPE_MANIFEST).open(rootSpec))
        assertTrue(output.isEmpty())
    }

    private class FakeDataSource(private val name: String) : DataSource {
        var failure: HttpDataSource.InvalidResponseCodeException? = null

        override fun addTransferListener(transferListener: TransferListener) = Unit

        override fun open(dataSpec: DataSpec): Long {
            failure?.let { throw it }
            return 0L
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int = -1

        override fun getUri(): Uri? = null

        override fun close() = Unit

        override fun toString(): String = "FakeDataSource($name)"
    }

    private fun observeFixtureExchange(authorization: HlsKeyUriAuthorization, url: String, status: Int) {
        val client = OkHttpClient.Builder()
            .addInterceptor(authorization.provenanceInterceptor())
            .addInterceptor { chain -> fixtureResponse(chain.request(), status, "") }
            .build()
        val call = authorization.playlistCallFactory(client).newCall(Request.Builder().url(url).build())
        call.execute().close()
    }

    private fun fixtureResponse(request: Request, status: Int, body: String): Response = Response.Builder()
        .request(request)
        .protocol(Protocol.HTTP_1_1)
        .code(status)
        .message("fixture")
        .body(body.toResponseBody())
        .build()

    private class ResolvedUriDataSource(
        private val resolvedUri: Uri,
        private val onOpen: () -> Unit = {},
    ) : DataSource {
        override fun addTransferListener(transferListener: TransferListener) = Unit
        override fun open(dataSpec: DataSpec): Long {
            onOpen()
            return 0L
        }
        override fun read(buffer: ByteArray, offset: Int, length: Int): Int = -1
        override fun getUri(): Uri = resolvedUri
        override fun close() = Unit
    }

    @Test
    fun `the licence transport is media-credential free and refuses every redirect`() {
        val protected = licenseTransport(PlaybackHeaderPolicy.forLicense(licence()))

        assertFalse(protected.followRedirects)
        assertFalse(protected.followSslRedirects)
        // Built from scratch, so the app client's cookies, authenticator and interceptors are absent.
        assertEquals(CookieJar.NO_COOKIES, protected.cookieJar)
        assertTrue(protected.interceptors.isEmpty())
        // The strict licence-origin policy is the only interceptor, and even a transport built
        // without a policy keeps redirect containment installed.
        assertEquals(1, protected.networkInterceptors.size)
        assertEquals(1, licenseTransport(null).networkInterceptors.size)
    }

    @Test
    fun `a DRM redirect loses its Location before Media3 can re-post the licence body`() {
        val licenceUrl = "https://drm.example.test:9443/license?asset=license-query".toHttpUrl()
        fun response(code: Int) = Response.Builder()
            .request(Request.Builder().url(licenceUrl).build())
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message("status")
            .header("Location", "https://unvetted.example.test/license")
            .build()

        // DrmUtil.executePost itself follows 307/308 when the data source surfaces Location, even
        // though the transport refuses redirects. The header must never reach it.
        listOf(301, 302, 307, 308).forEach { code ->
            val stripped = response(code).withoutRedirectLocation()
            assertEquals(code, stripped.code)
            assertNull(stripped.header("Location"))
        }
        // A normal answer is untouched: only a redirect could move the request body.
        val ok = response(200).withoutRedirectLocation()
        assertEquals(200, ok.code)
        assertEquals("https://unvetted.example.test/license", ok.header("Location"))
    }

    @Test
    fun `media key and DRM requests render neither URLs nor header values`() {
        val key = PlaybackKeyRequest(
            keyUrl = "https://tv.media.jio.com/key.pkey?token=key-query".toHttpUrl(),
            headers = mapOf("ssotoken" to "key-credential"),
        )
        val drm = PlaybackDrm(
            scheme = PlaybackDrmScheme.WIDEVINE,
            licenseUrl = "https://drm.example.test/license?asset=license-query".toHttpUrl(),
            headers = mapOf("X-License-Key" to "licence-credential"),
        )
        val request = nativeMediaRequest(playback(key = key, drm = drm))

        listOf(request.toString(), request.key.toString(), request.drm.toString()).forEach { rendered ->
            assertFalse(rendered.contains("manifest-query"))
            assertFalse(rendered.contains("key-query"))
            assertFalse(rendered.contains("license-query"))
            assertFalse(rendered.contains("licence-credential"))
            assertFalse(rendered.contains("key-credential"))
            assertFalse(rendered.contains("media-cookie"))
            assertFalse(rendered.contains("media.example.test"))
            assertFalse(rendered.contains("tv.media.jio.com"))
            assertFalse(rendered.contains("drm.example.test"))
        }
    }

    @Test
    fun `ClearKey is preserved as a ClearKey licence request`() {
        val request = nativeMediaRequest(
            playback(
                protocol = PlaybackProtocol.DASH,
                drm = PlaybackDrm(
                    scheme = PlaybackDrmScheme.CLEARKEY,
                    licenseUrl = "https://drm.example.test/clearkey".toHttpUrl(),
                    headers = mapOf("Authorization" to "licence"),
                ),
            ),
        )

        assertEquals(PlaybackDrmScheme.CLEARKEY, request.drm?.scheme)
        assertEquals("https://drm.example.test/clearkey", request.drm?.licenseUrl)
    }

    @Test
    fun `video aspect ratio uses the decoded size and pixel ratio and clears on every tune`() {
        val tracker = VideoAspectRatioTracker()

        tracker.onVideoSize(VideoSize(1920, 1080, 1f))
        assertEquals(16f / 9f, requireNotNull(tracker.ratio.value), 0.0001f)

        // Anamorphic pixels are part of the display ratio, not the coded ratio.
        tracker.onVideoSize(VideoSize(720, 576, 1.25f))
        assertEquals(720f * 1.25f / 576f, requireNotNull(tracker.ratio.value), 0.0001f)

        // A settling or malformed report falls back to the designed bounds instead of collapsing.
        listOf(
            VideoSize(0, 1080, 1f),
            VideoSize(1920, 0, 1f),
            VideoSize(1920, 1080, 0f),
            VideoSize(1920, 1080, -1f),
            VideoSize(1920, 1080, Float.NaN),
            VideoSize(1920, 1080, Float.POSITIVE_INFINITY),
        ).forEach { videoSize ->
            tracker.onVideoSize(videoSize)
            assertNull("expected no ratio for ${videoSize.width}x${videoSize.height}", tracker.ratio.value)
        }

        tracker.onVideoSize(VideoSize(1920, 1080, 1f))
        assertEquals("1080p", tracker.resolution.value)
        tracker.onVideoSize(VideoSize(1280, 720, 1f))
        assertEquals("720p", tracker.resolution.value)
        tracker.clear()
        assertEquals("", tracker.resolution.value)
        assertNull(tracker.ratio.value)
    }

    @Test
    fun `media 401 and 403 are auth denials but a 500 is a plain HTTP failure`() {
        assertEquals(
            NativePlaybackErrorReason.AUTH,
            playbackErrorReason(PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS, 401),
        )
        assertEquals(
            NativePlaybackErrorReason.AUTH,
            playbackErrorReason(PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS, 403),
        )
        assertEquals(
            NativePlaybackErrorReason.HTTP,
            playbackErrorReason(PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS, 500),
        )
    }

    @Test
    fun `a licence 403 stays DRM while a manifest 403 is a media credential denial`() {
        // Media3 keeps the licence POST's HTTP status inside the DRM failure. A licence denial must
        // not start the provider credential recovery a denied manifest is eligible for.
        assertEquals(
            NativePlaybackErrorReason.DRM,
            playbackErrorReason(PlaybackException.ERROR_CODE_DRM_LICENSE_ACQUISITION_FAILED, 403),
        )
        assertEquals(
            NativePlaybackErrorReason.DRM,
            playbackErrorReason(PlaybackException.ERROR_CODE_DRM_UNSPECIFIED, 401),
        )
        assertEquals(
            NativePlaybackErrorReason.AUTH,
            playbackErrorReason(PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS, 403),
        )
    }

    @Test
    fun `playback timing messages contain only an allowlisted stage and monotonic duration`() {
        assertEquals("resolution_ms=12", nativePlaybackDurationMessage(NativePlaybackTiming.RESOLUTION, 12))
        assertEquals("first_frame_ms=0", nativePlaybackDurationMessage(NativePlaybackTiming.FIRST_FRAME, -1))
        assertFalse(nativePlaybackDurationMessage(NativePlaybackTiming.PREPARE_SETUP, 4).contains("http"))
    }

    @Test
    fun `video diagnostics distinguish multiple offers from a single low rendition without metadata`() {
        assertEquals(
            "video_tracks=1080,720,360 available_max=1080 selected=360",
            nativeVideoTracksMessage(listOf(360, 1080, 720, 360, -1), 360),
        )
        assertEquals(
            "video_tracks=360 available_max=360 selected=360",
            nativeVideoTracksMessage(listOf(360), 360),
        )
        assertEquals("video_size=1920x1080", nativeVideoSizeMessage(1920, 1080))
        assertEquals("video_size=0x0", nativeVideoSizeMessage(-1, 0))
        assertFalse(nativeVideoTracksMessage(listOf(720), 720).contains("http"))
    }

    @Test
    fun `network, DRM and unsupported failures keep their sanitized categories`() {
        assertEquals(
            NativePlaybackErrorReason.LIVE_WINDOW,
            playbackErrorReason(PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW, null),
        )
        assertEquals(
            NativePlaybackErrorReason.NETWORK,
            playbackErrorReason(PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT, null),
        )
        assertEquals(
            NativePlaybackErrorReason.DRM,
            playbackErrorReason(PlaybackException.ERROR_CODE_DRM_LICENSE_ACQUISITION_FAILED, null),
        )
        assertEquals(
            NativePlaybackErrorReason.UNSUPPORTED,
            playbackErrorReason(PlaybackException.ERROR_CODE_PARSING_MANIFEST_UNSUPPORTED, null),
        )
        assertEquals(
            NativePlaybackErrorReason.UNKNOWN,
            playbackErrorReason(PlaybackException.ERROR_CODE_UNSPECIFIED, null),
        )
    }
}
