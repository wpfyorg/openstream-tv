package tv.own.owntv.features.playback

import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Exercises both interceptor stages without network I/O or real provider cookies. */
class HlsPlaylistCookiesTest {
    private class Reply(
        val status: Int = 200,
        val cookie: String? = null,
        val location: String? = null,
        val redirected: Boolean = false,
    )

    private class Fixture(val answer: (Request, Int) -> Reply) {
        var now = System.currentTimeMillis()
        val requests = mutableListOf<Request>()
        private val origin = "https://playlist.fixture.invalid".toHttpUrl()
        private val cookies = HlsPlaylistCookies(PlaybackOrigin.of(origin)) { now }
        private val media = PlaybackHeaderPolicy(PlaybackOrigin.of(origin), mapOf("Cookie" to "__hdnea__=original"))
        private val client = OkHttpClient.Builder()
            .addInterceptor(cookies.captureAndRetry())
            .addInterceptor(media.interceptor())
            .addInterceptor(cookies.applyReplacement())
            .addInterceptor { chain ->
                val request = chain.request()
                requests += request
                val reply = answer(request, requests.size)
                val wire = Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                    .code(reply.status).message("fixture").apply {
                        reply.cookie?.let { header("Set-Cookie", it) }
                        reply.location?.let { header("Location", it) }
                    }.build()
                wire.newBuilder().networkResponse(wire).body("fixture".toResponseBody()).apply {
                    if (reply.redirected) priorResponse(wire.newBuilder().code(302).build())
                }.build()
            }.build()

        fun invalidate() = cookies.invalidate()
        fun logical(requested: okhttp3.HttpUrl, wire: okhttp3.HttpUrl) = cookies.logicalHttpUrlFor(requested, wire)

        fun load(url: String): Pair<Int, String?> = client.newCall(Request.Builder().url(url).build()).execute().use {
            it.code to it.header("Location")
        }
    }

    private val selected = "https://playlist.fixture.invalid/live/variant.m3u8?quality=high&__hdnea__=original&keep=yes"
    private val rotation = "__hdnea__=rotated; Path=/live; Secure"

    @Test
    fun `a refusal with a replacement cookie retries once preserving other parameters`() {
        val f = Fixture { _, attempt -> if (attempt == 1) Reply(403, rotation) else Reply() }
        assertEquals(200 to null, f.load(selected))
        assertEquals(2, f.requests.size)
        assertEquals("__hdnea__=original", f.requests[0].header("Cookie"))
        assertEquals("__hdnea__=rotated", f.requests[1].header("Cookie"))
        val url = f.requests[1].url
        assertEquals("/live/variant.m3u8", url.encodedPath)
        assertEquals("quality=high&keep=yes", url.encodedQuery)
    }

    @Test
    fun `a verified replacement preserves the logical playlist query for Media3 parsing`() {
        val f = Fixture { _, attempt -> if (attempt == 1) Reply(403, rotation) else Reply() }
        f.load(selected)
        val wire = f.requests.last().url
        assertEquals("quality=high&keep=yes", wire.encodedQuery)
        assertEquals(selected.toHttpUrl(), f.logical(selected.toHttpUrl(), wire))
        assertNull(f.logical(wire, wire))
        assertNull(f.logical(selected.replace("=original", "=other").toHttpUrl(), wire))
    }

    @Test
    fun `a successful replacement is reused only by that exact playlist and expires locally`() {
        val f = Fixture { _, attempt -> if (attempt == 1) Reply(cookie = rotation) else Reply() }
        val other = selected.replace("variant.m3u8", "other.m3u8")
        val otherQuery = selected.replace("quality=high", "quality=low")
        val foreign = selected.replace("playlist.fixture.invalid", "elsewhere.fixture.invalid")
        for (url in listOf(selected, other, otherQuery, foreign, selected)) f.load(url)
        f.now += 60_000
        f.load(selected)
        assertEquals(
            listOf("__hdnea__=original", "__hdnea__=original", "__hdnea__=original", null,
                "__hdnea__=rotated", "__hdnea__=original"),
            f.requests.map { it.header("Cookie") },
        )
    }

    @Test
    fun `replacement is associated with the exact token-stripped reload route`() {
        val f = Fixture { _, _ -> Reply(cookie = rotation) }
        f.load(selected)
        val reload = selected.replace("&__hdnea__=original", "")
        f.load(reload)
        assertEquals("__hdnea__=rotated", f.requests.last().header("Cookie"))
        assertEquals("quality=high&keep=yes", f.requests.last().url.encodedQuery)
    }

    @Test
    fun `a denied replacement is evicted when no new cookie is offered`() {
        val f = Fixture { _, attempt -> if (attempt == 1) Reply(cookie = rotation) else Reply(403) }
        assertEquals(200, f.load(selected).first)
        assertEquals(403, f.load(selected).first)
        assertEquals(403, f.load(selected).first)
        assertEquals(
            listOf("__hdnea__=original", "__hdnea__=rotated", "__hdnea__=original", "__hdnea__=original"),
            f.requests.map { it.header("Cookie") },
        )
    }

    @Test
    fun `a denied cached cookie on an unsigned reload cannot replay a signed URL`() {
        val f = Fixture { _, attempt -> if (attempt == 1) Reply(cookie = rotation) else Reply(403) }
        assertEquals(200, f.load(selected).first)
        val reload = selected.replace("&__hdnea__=original", "")
        assertEquals(403, f.load(reload).first)
        assertEquals(2, f.requests.size)
    }

    @Test
    fun `an invalidated tune cannot use a cached replacement or retry with a new one`() {
        val f = Fixture { _, attempt -> if (attempt == 1) Reply(cookie = rotation) else Reply(403, rotation) }
        assertEquals(200, f.load(selected).first)
        f.invalidate()
        assertEquals(403, f.load(selected).first)
        assertEquals(2, f.requests.size)
        assertEquals("__hdnea__=original", f.requests.last().header("Cookie"))
        assertEquals(selected, f.requests.last().url.toString())
    }

    @Test
    fun `absent identical invalid or redirected cookies cannot trigger a retry`() {
        for (reply in listOf(
            Reply(403), Reply(403, "__hdnea__=original; Path=/live; Secure"),
            Reply(403, "__hdnea__=rotated; Path=/unrelated; Secure"),
            Reply(403, "__hdnea__=rotated; Max-Age=0; Path=/live; Secure"),
            Reply(403, rotation, redirected = true),
        )) {
            val f = Fixture { _, _ -> reply }
            assertEquals(403, f.load(selected).first)
            assertEquals(1, f.requests.size)
        }
    }

    @Test
    fun `a rejected cached replacement retries the untouched signed URL only without a successor`() {
        val f = Fixture { request, attempt ->
            when {
                attempt == 1 -> Reply(cookie = rotation)
                request.url.queryParameter("__hdnea__") == null -> Reply(403)
                else -> Reply(403)
            }
        }
        f.load(selected) // learn a replacement
        assertEquals(403, f.load(selected).first)
        assertEquals(3, f.requests.size)
        assertEquals("__hdnea__=rotated", f.requests[1].header("Cookie"))
        assertEquals("quality=high&keep=yes", f.requests[1].url.encodedQuery)
        // Cached replacement was refused; the only fallback is the exact untouched signed URL.
        assertEquals(selected, f.requests[2].url.toString())
        assertEquals("__hdnea__=original", f.requests[2].header("Cookie"))
    }

    @Test
    fun `another refusal does not retry again and a rotated request cannot redirect`() {
        val refused = Fixture { _, attempt -> Reply(403, if (attempt == 1) rotation else rotation.replace("rotated", "next")) }
        assertEquals(403, refused.load(selected).first)
        assertEquals(2, refused.requests.size)

        val redirected = Fixture { _, attempt ->
            if (attempt == 1) Reply(403, rotation) else Reply(302, location = "https://elsewhere.fixture.invalid/live.m3u8")
        }
        val (status, location) = redirected.load(selected)
        assertEquals(302, status)
        assertNull(location)
        assertEquals(2, redirected.requests.size)
    }
}
