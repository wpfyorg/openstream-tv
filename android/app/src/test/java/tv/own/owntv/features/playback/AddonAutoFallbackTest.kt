package tv.own.owntv.features.playback

import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import tv.own.owntv.features.addons.AddonStream

class AddonAutoFallbackTest {
    private fun stream(path: String, userAgent: String? = null) : AddonStream {
        val url = "https://media.example.test/$path".toHttpUrl()
        val headers = userAgent?.let {
            tv.own.owntv.features.addons.AddonMediaHeaders.parse(
                org.json.JSONObject().put("request", org.json.JSONObject().put("User-Agent", it)), url,
            )
        } ?: tv.own.owntv.features.addons.AddonMediaHeaders.empty
        return AddonStream(
            name = null, title = null, description = null,
            url = url, unsupported = null, filename = null, videoSize = null, mediaHeaders = headers,
        )
    }

    @Test
    fun `retryable player failure resolves only the next advertised candidate`() = runBlocking {
        val first = stream("one.m3u8")
        val second = stream("two.m3u8")
        var requests = 0
        val cursor = AddonAutoFallback({
            when (requests++) {
                0 -> first
                1 -> { delay(200); second }
                else -> null
            }
        }, automatic = true)

        assertSame(first, cursor.first())
        assertEquals("an unrelated delayed source has not been requested", 1, requests)
        val fallback = cursor.afterFailure(AddonPlaybackFailure.NETWORK, stillCurrent = true)
        assertSame(second, fallback)
        assertEquals(2, requests)
        // No more attempt after the second candidate; a successful second attempt needs no advance.
        assertNull(cursor.afterFailure(AddonPlaybackFailure.HTTP, stillCurrent = true))
    }

    @Test
    fun `exhausted and duplicate links do not cause another attempt`() = runBlocking {
        val first = stream("one.m3u8")
        val candidates = listOf(first, stream("one.m3u8"))
        var index = 0
        val cursor = AddonAutoFallback({ candidates.getOrNull(index++) }, automatic = true)
        assertSame(first, cursor.first())
        assertNull(cursor.afterFailure(AddonPlaybackFailure.HTTP, stillCurrent = true))
        assertEquals(3, index)
    }

    @Test
    fun `same URL with different scoped playback headers remains a distinct request`() = runBlocking {
        val plain = stream("same.m3u8", "Agent One")
        val alternate = stream("same.m3u8", "Agent Two")
        var index = 0
        val cursor = AddonAutoFallback({ listOf(plain, alternate).getOrNull(index++) }, automatic = true)
        assertSame(plain, cursor.first())
        assertSame(alternate, cursor.afterFailure(AddonPlaybackFailure.HTTP, stillCurrent = true))
        assertEquals(2, index)
    }

    @Test
    fun `auth drm and ambiguous failures never advance`() = runBlocking {
        for (reason in listOf(AddonPlaybackFailure.AUTHORIZATION, AddonPlaybackFailure.DRM, AddonPlaybackFailure.UNKNOWN)) {
            var requests = 0
            val cursor = AddonAutoFallback({ stream("candidate-${requests++}") }, automatic = true)
            assertTrue(cursor.first() != null)
            assertNull("$reason", cursor.afterFailure(reason, stillCurrent = true))
            assertEquals(1, requests)
        }
    }

    @Test
    fun `manual choice remains selected after a retryable failure`() = runBlocking {
        val first = stream("manual.m3u8")
        var requests = 0
        val cursor = AddonAutoFallback({ if (requests++ == 0) first else stream("other.m3u8") }, automatic = false)
        assertSame(first, cursor.first())
        assertNull(cursor.afterFailure(AddonPlaybackFailure.NETWORK, stillCurrent = true))
        assertEquals(1, requests)
    }

    @Test
    fun `stale tune or switched profile cannot advance`() = runBlocking {
        for (stillCurrent in listOf(false, true)) {
            var requests = 0
            val cursor = AddonAutoFallback({ stream("candidate-${requests++}") }, automatic = true)
            assertTrue(cursor.first() != null)
            assertNull(cursor.afterFailure(AddonPlaybackFailure.NETWORK, stillCurrent = false))
            // Cancellation is never classified as retryable, including while current.
            assertNull(cursor.afterFailure(AddonPlaybackFailure.CANCELLED, stillCurrent = stillCurrent))
            assertEquals(1, requests)
        }
    }
}
