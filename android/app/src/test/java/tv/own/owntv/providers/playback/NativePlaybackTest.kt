package tv.own.owntv.providers.playback

import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.providers.ProviderCredentials
import tv.own.owntv.providers.ProviderId
import tv.own.owntv.providers.ProviderSession

/**
 * The playback contract is the one place provider URLs, headers and licence material cross the
 * provider boundary. These tests pin the sanitised rendering and the default "no refresh" contract.
 */
class NativePlaybackTest {

    private fun session(provider: ProviderId = ProviderId.JIOTV) = ProviderSession(
        provider = provider,
        credentials = ProviderCredentials.of(mapOf("accessToken" to "synthetic-token")),
        issuedAtEpochMillis = 1_000,
    )

    @Test
    fun `a playback never renders its manifest URL, headers or licence URL`() {
        val playback = NativePlayback(
            manifestUrl = "https://cdn.example.test/live/master.m3u8?token=secret-manifest-query".toHttpUrl(),
            protocol = PlaybackProtocol.DASH,
            headers = mapOf("Authorization" to "Bearer secret-manifest-header"),
            drm = PlaybackDrm(
                scheme = PlaybackDrmScheme.WIDEVINE,
                licenseUrl = "https://drm.example.test/license?asset=secret-license-query".toHttpUrl(),
                headers = mapOf("X-License-Key" to "secret-license-header"),
            ),
        )

        val rendered = playback.toString()

        assertEquals(
            "NativePlayback(protocol=DASH, headers=1, key=null, drm=" +
                "PlaybackDrm(scheme=WIDEVINE, headers=1), manifestUrl=<redacted>)",
            rendered,
        )
        listOf(
            "cdn.example.test",
            "secret-manifest-query",
            "secret-manifest-header",
            "Authorization",
            "drm.example.test",
            "secret-license-query",
            "secret-license-header",
            "X-License-Key",
        ).forEach { secret -> assertFalse("rendered playback leaked $secret", rendered.contains(secret)) }
    }

    @Test
    fun `a dry playback keeps optional headers and DRM empty`() {
        val playback = NativePlayback(
            manifestUrl = "https://cdn.example.test/live/master.m3u8".toHttpUrl(),
            protocol = PlaybackProtocol.HLS,
        )

        assertTrue(playback.headers.isEmpty())
        assertNull(playback.key)
        assertNull(playback.drm)
        assertEquals(
            "NativePlayback(protocol=HLS, headers=0, key=null, drm=null, manifestUrl=<redacted>)",
            playback.toString(),
        )
    }

    @Test
    fun `an HLS key request never renders its key URL or header values`() {
        val playback = NativePlayback(
            manifestUrl = "https://cdn.example.test/live/master.m3u8?token=secret-manifest-query".toHttpUrl(),
            protocol = PlaybackProtocol.HLS,
            headers = mapOf("User-Agent" to "player-agent"),
            key = PlaybackKeyRequest(
                keyUrl = "https://tv.media.jio.com/key.pkey?token=secret-key-query".toHttpUrl(),
                headers = mapOf("ssotoken" to "secret-key-header"),
            ),
        )

        val rendered = playback.toString()

        listOf(
            "tv.media.jio.com",
            "secret-key-query",
            "secret-key-header",
            "ssotoken",
        ).forEach { secret -> assertFalse("rendered playback leaked $secret", rendered.contains(secret)) }
        assertFalse(requireNotNull(playback.key).toString().contains("secret-key-header"))
        assertFalse(requireNotNull(playback.key).toString().contains("tv.media.jio.com"))
    }

    @Test
    fun `a resolved playback carries its producing revision without rendering the stream`() {
        val result = ResolvedNativePlayback(
            playback = NativePlayback(
                manifestUrl = "https://cdn.example.test/live/master.m3u8?token=secret".toHttpUrl(),
                protocol = PlaybackProtocol.HLS,
                headers = mapOf("Authorization" to "Bearer secret"),
            ),
            revision = 9,
        )

        assertEquals(9, result.revision)
        assertFalse(result.toString().contains("cdn.example.test"))
        assertFalse(result.toString().contains("secret"))
    }

    @Test
    fun `a resolution exception carries only its fixed reason`() {
        val failure = PlaybackResolutionException(PlaybackFailure.UNAUTHORIZED)

        assertEquals(PlaybackFailure.UNAUTHORIZED, failure.reason)
        assertEquals("playback resolution failed: UNAUTHORIZED", failure.message)
        assertNull(failure.cause)
    }

    @Test
    fun `a source without a refresh flow reports that it cannot refresh`() {
        val source = object : ProviderPlaybackSource {
            override val provider: ProviderId = ProviderId.VZY

            override suspend fun resolve(session: ProviderSession, channelId: String): NativePlayback =
                NativePlayback(
                    manifestUrl = "https://cdn.example.test/live/$channelId.m3u8".toHttpUrl(),
                    protocol = PlaybackProtocol.HLS,
                )
        }

        kotlinx.coroutines.runBlocking {
            assertNull(source.refresh(session(ProviderId.VZY)))
        }
    }
}
