package tv.own.owntv.features.playback

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.VideoSize
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import com.sun.net.httpserver.Headers
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicReference
import okhttp3.CookieJar
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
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
        server.start()
        try {
            val port = server.address.port
            val request = key(
                keyUrl = "http://127.0.0.1:$port/key.pkey",
                headers = mapOf("ssotoken" to "key-credential"),
            )
            val mediaFallback = PlaybackHeaderPolicy(
                origin = PlaybackOrigin.of(request.keyUrl),
                headers = mapOf("Cookie" to "media-cookie"),
            )
            val client = keyTransport(PlaybackHeaderPolicy.forKey(request), mediaFallback)

            client.newCall(
                Request.Builder().url("http://127.0.0.1:$port/key.pkey").build(),
            ).execute().use { assertEquals(200, it.code) }
            assertEquals("key-credential", keyPath.get().getFirst("ssotoken"))

            // A different path on the same origin is not the key endpoint and gets no key header.
            client.newCall(
                Request.Builder()
                    .url("http://127.0.0.1:$port/segment")
                    .header("ssotoken", "stale-key-credential")
                    .build(),
            ).execute().use { assertEquals(200, it.code) }
            assertNull(otherPath.get().getFirst("ssotoken"))
            assertEquals("media-cookie", otherPath.get().getFirst("Cookie"))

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

    private class FakeDataSource(private val name: String) : DataSource {
        override fun addTransferListener(transferListener: TransferListener) = Unit

        override fun open(dataSpec: DataSpec): Long = 0L

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int = -1

        override fun getUri(): Uri? = null

        override fun close() = Unit

        override fun toString(): String = "FakeDataSource($name)"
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
        tracker.clear()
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
    fun `network, DRM and unsupported failures keep their sanitized categories`() {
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
