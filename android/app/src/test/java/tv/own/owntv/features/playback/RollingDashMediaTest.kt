package tv.own.owntv.features.playback

import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test
import tv.own.owntv.providers.playback.NativePlayback
import tv.own.owntv.providers.playback.PlaybackProtocol

class RollingDashMediaTest {
    private val initial = NativePlayback("https://cdn.invalid/live/master.mpd?s=one".toHttpUrl(), PlaybackProtocol.DASH,
        headers = mapOf("Cookie" to "__hdnea__=one"), renewMediaUrlOnDenial = true)
    private val fresh = initial.copy(manifestUrl = "https://cdn.invalid/live/master.mpd?s=two".toHttpUrl(), headers = mapOf("Cookie" to "__hdnea__=two"))
    private fun req(url: String) = Request.Builder().url(url).build()

    @Test fun `normal MPD reload uses renewed URL and captures a path scoped CDN cookie for chunks`() {
        var now = 0L
        val rolling = RollingDashMedia(initial) { now }; var asks = 0
        val seen = mutableListOf<Request>()
        val client = OkHttpClient.Builder().addInterceptor(rolling.manifests { if (rolling.tryStartRefresh()) asks++ }).addInterceptor(rolling.media()).addInterceptor {
            val request = it.request(); seen += request
            val wire = Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("ok")
                .header("Set-Cookie", "__hdnea__=cdn; Path=/live; Secure").build()
            wire.newBuilder().networkResponse(wire).body("fixture".toResponseBody()).build()
        }.build()
        fun reload(url: String = initial.manifestUrl.toString()) = client.newCall(req(url)).execute().close()
        reload(); assertEquals(0, asks)
        now += 46_000; reload(); reload(); assertEquals(1, asks)
        assertTrue(rolling.update(fresh)); reload()
        assertEquals(fresh.manifestUrl, seen.last().url); assertEquals("__hdnea__=two", seen.last().header("Cookie"))
        assertEquals("__hdnea__=cdn", rolling.authorize(req("https://cdn.invalid/live/1.m4s")).header("Cookie"))
        assertEquals("__hdnea__=two", rolling.authorize(req("https://cdn.invalid/else/1.m4s")).header("Cookie"))
        assertNull(rolling.authorize(req("https://redirect.invalid/live/1.m4s").newBuilder().header("Cookie", "old").build()).header("Cookie"))
        val third = fresh.copy(manifestUrl = "https://cdn.invalid/live/master.mpd?s=three".toHttpUrl())
        assertTrue(rolling.update(third))
        reload(fresh.manifestUrl.toString()) // Media3 retained the previous response URI
        assertEquals(third.manifestUrl, seen.last().url)
        val unissued = "https://cdn.invalid/live/master.mpd?s=unissued"
        reload(unissued); assertEquals(unissued, seen.last().url.toString())
    }

    @Test fun `MPD query credentials are preserved without a conflicting cookie credential`() {
        val rolling = RollingDashMedia(initial)
        val request = req("https://cdn.invalid/live/master.mpd?hdnea=query-token")
        assertEquals("https://cdn.invalid/live/master.mpd?hdnea=query-token", rolling.authorize(request).url.toString())
        assertNull(rolling.authorize(request).header("Cookie"))
        val consistent = initial.copy(headers = mapOf("Cookie" to "__hdnea__=query-token"))
        assertTrue(rolling.update(consistent))
        assertEquals("__hdnea__=query-token", rolling.authorize(request).header("Cookie"))
    }

    @Test fun `a rejected refresh request does not consume the refresh interval`() {
        var now = 0L
        val rolling = RollingDashMedia(initial) { now }
        var accept = false
        var asks = 0
        val client = OkHttpClient.Builder()
            .addInterceptor(rolling.manifests { asks++; if (accept) assertTrue(rolling.tryStartRefresh()) })
            .addInterceptor { chain ->
                val response = Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                    .code(200).message("ok").build()
                response.newBuilder().networkResponse(response).body("fixture".toResponseBody()).build()
            }.build()
        now = 46_000L
        repeat(2) { client.newCall(req(initial.manifestUrl.toString())).execute().close() }
        assertEquals(2, asks)
        accept = true
        client.newCall(req(initial.manifestUrl.toString())).execute().close()
        client.newCall(req(initial.manifestUrl.toString())).execute().close()
        assertEquals(3, asks)
    }

    @Test fun `manifest URL and cookie remain paired when renewal lands after snapshot`() {
        var now = 0L
        val rolling = RollingDashMedia(initial) { now }
        val seen = mutableListOf<Request>()
        val nextGeneration = OkHttpClient.Builder()
            .addInterceptor(rolling.manifests {})
            .addInterceptor { chain ->
                val response = Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                    .code(200).message("ok").header("Set-Cookie", "__hdnea__=new-cdn; Path=/live; Secure").build()
                response.newBuilder().networkResponse(response).body("fixture".toResponseBody()).build()
            }.build()
        val client = OkHttpClient.Builder()
            .addInterceptor(rolling.manifests {
                assertTrue(rolling.tryStartRefresh())
                assertTrue(rolling.update(fresh))
                nextGeneration.newCall(req(fresh.manifestUrl.toString())).execute().close()
            })
            .addInterceptor(rolling.media())
            .addInterceptor { chain ->
                seen += chain.request()
                val response = Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                    .code(200).message("ok").build()
                response.newBuilder().networkResponse(response).body("fixture".toResponseBody()).build()
            }.build()
        now = 46_000L
        client.newCall(req(initial.manifestUrl.toString())).execute().close()
        assertEquals(initial.manifestUrl, seen.single().url)
        assertEquals("__hdnea__=one", seen.single().header("Cookie"))
        assertEquals("__hdnea__=new-cdn", rolling.authorize(req("https://cdn.invalid/live/1.m4s")).header("Cookie"))
    }

    @Test fun `incompatible and closed transports never adopt new media credentials`() {
        val rolling = RollingDashMedia(initial)
        for (url in listOf("http://cdn.invalid/live/master.mpd", "https://other.invalid/live/master.mpd", "https://cdn.invalid/other.mpd")) {
            assertFalse(rolling.update(fresh.copy(manifestUrl = url.toHttpUrl())))
        }
        assertFalse(rolling.update(fresh.copy(headers = mapOf("Authorization" to "fixture"))))
        assertFalse(rolling.update(fresh.copy(protocol = PlaybackProtocol.HLS)))
        rolling.close(); assertFalse(rolling.update(fresh)); assertNull(rolling.authorize(req(initial.manifestUrl.toString())).header("Cookie"))
    }
}
