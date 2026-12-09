package tv.own.owntv.features.addons

import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import okhttp3.CookieJar
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.BufferedSource
import okio.ForwardingSource
import okio.buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.providers.catalog.CatalogHttp

class AddonTransportTest {

    private class Fixture(private val body: String, private val status: Int = 200) : Interceptor {
        val urls = mutableListOf<okhttp3.HttpUrl>()
        val headers = mutableListOf<Set<String>>()
        val calls = AtomicInteger()

        override fun intercept(chain: Interceptor.Chain): Response {
            calls.incrementAndGet()
            urls += chain.request().url
            headers += chain.request().headers.names()
            return Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(status)
                .message("synthetic")
                .body(body.toResponseBody("application/json".toMediaType()))
                .build()
        }
    }

    private fun transport(fixture: Fixture): AddonTransport {
        val client = OkHttpClient.Builder()
            .addInterceptor(fixture)
            .build()
        return AddonTransport(CatalogHttp(addonHttpClient(client)))
    }

    private fun entry(url: String = "https://addon.example/opaque/token/manifest.json"): AddonEntry =
        AddonEntry(
            url = url,
            manifest = AddonJson.parseManifest(
                checkNotNull(javaClass.getResource("/addons/manifest-tv.json")).readText(),
            ),
            addedAtEpochMillis = 0,
        )

    @Test fun `catalog requests use the documented shape and never carry provider auth`() = runBlocking {
        val fixture = Fixture(checkNotNull(javaClass.getResource("/addons/catalog-tv.json")).readText())
        val transport = transport(fixture)
        val manifest = entry().manifest
        val catalog = manifest.catalogs.first { it.type == "tv" }
        val items = transport.fetchCatalog(entry(), catalog, search = "big bunny", skip = 100)
        assertEquals(2, items.size)
        assertEquals("/opaque/token/catalog/tv/live/search=big%20bunny&skip=100.json", fixture.urls.single().encodedPath)
        assertTrue(fixture.headers.single().none { it.equals("Authorization", ignoreCase = true) })
        assertTrue(fixture.headers.single().none { it.equals("Cookie", ignoreCase = true) })
    }

    @Test fun `meta and stream requests are only sent when the manifest advertises them`() = runBlocking {
        val meta = Fixture(checkNotNull(javaClass.getResource("/addons/meta-tv.json")).readText())
        val streams = Fixture(checkNotNull(javaClass.getResource("/addons/streams.json")).readText())
        val transport = AddonTransport(
            CatalogHttp(
                OkHttpClient.Builder().addInterceptor { chain ->
                    val fixture = if (chain.request().url.encodedPath.endsWith("/meta/tv/synth:channel:one.json")) meta else streams
                    fixture.intercept(chain)
                }.build(),
            ),
        )
        val parsedMeta = transport.fetchMeta(entry(), "tv", "synth:channel:one")
        assertEquals("Synthetic One", parsedMeta?.name)
        val choices = transport.fetchStreams(entry(), "tv", "synth:channel:one")
        assertEquals(5, choices.size)
        assertEquals(2, meta.calls.get() + streams.calls.get())

        // An id the manifest does not prefix must never reach the add-on.
        val unavailable = transport.fetchStreams(entry(), "movie", "tt0000001")
        assertEquals(emptyList<AddonStream>(), unavailable)
        assertEquals(2, meta.calls.get() + streams.calls.get())
    }

    @Test fun `a redirected API response is refused rather than followed`() = runBlocking {
        val fixture = object : Interceptor {
            val calls = AtomicInteger()
            override fun intercept(chain: Interceptor.Chain): Response {
                calls.incrementAndGet()
                return Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(302)
                    .message("synthetic")
                    .header("Location", "https://elsewhere.example/manifest.json")
                    .body("".toResponseBody("application/json".toMediaType()))
                    .build()
            }
        }
        val transport = AddonTransport(CatalogHttp(addonHttpClient(OkHttpClient.Builder().addInterceptor(fixture).build())))
        val failure = runCatching { transport.fetchManifest(AddonUrls.validateManifest("https://addon.example/manifest.json")) }
            .exceptionOrNull()
        assertTrue(failure is AddonException)
        assertEquals(AddonFailure.NETWORK, (failure as AddonException).failure)
        assertEquals(1, fixture.calls.get())
    }

    @Test fun `a catalog that requires search is not requested without one`() = runBlocking {
        val fixture = Fixture(checkNotNull(javaClass.getResource("/addons/catalog-tv.json")).readText())
        val transport = transport(fixture)
        val catalog = entry().manifest.catalogs.first { it.type == "tv" }
            .copy(extras = listOf(AddonExtra("search", isRequired = true, options = emptyList())))
        val items = transport.fetchCatalog(entry(), catalog, search = null, skip = null)
        assertEquals(emptyList<AddonMetaPreview>(), items)
        assertEquals(0, fixture.calls.get())
    }

    @Test fun `a long Bridge id requests its exact bounded stream route`() = runBlocking {
        val fixture = Fixture(checkNotNull(javaClass.getResource("/addons/streams.json")).readText())
        val transport = transport(fixture)
        val longId = AddonLimits.BRIDGE_ID_PREFIX + "A".repeat(3_656)
        val base = entry("https://bridge.example/u/profile/manifest.json")
        val bridged = base.copy(
            manifest = base.manifest.copy(
                resources = base.manifest.resources.map { resource ->
                    if (resource.name == "stream") resource.copy(idPrefixes = listOf(AddonLimits.BRIDGE_ID_PREFIX)) else resource
                },
            ),
        )
        val choices = transport.fetchStreams(bridged, "tv", longId)
        assertEquals(5, choices.size)
        // The tuned route is exactly the preflighted construction: the id verbatim in one path
        // segment, under the existing URL ceiling, with nothing decoded or wrapped.
        assertEquals("https://bridge.example/u/profile/stream/tv/$longId.json", fixture.urls.single().toString())
    }

    @Test fun `an HTTP error maps to a sanitized network failure`() = runBlocking {
        val transport = transport(Fixture("{}", status = 500))
        val failure = runCatching {
            transport.fetchManifest(AddonUrls.validateManifest("https://addon.example/manifest.json"))
        }.exceptionOrNull()
        assertTrue(failure is AddonException)
        assertEquals(AddonFailure.NETWORK, (failure as AddonException).failure)
    }

    @Test fun `HTTP 401 and 403 classify as an opaque authorization denial`() = runBlocking {
        // Real Response objects with synthetic status codes flow through the same OkHttp and
        // CatalogHttp stack a live denial would; no realm, header or body is consulted anywhere.
        for (status in listOf(401, 403)) {
            val transport = transport(Fixture("{}", status = status))
            val catalog = entry().manifest.catalogs.first { it.type == "tv" }
            val catalogFailure = runCatching {
                transport.fetchCatalog(entry(), catalog, search = null, skip = null)
            }.exceptionOrNull() as AddonException
            assertEquals(AddonFailure.AUTHORIZATION, catalogFailure.failure)
            val streamFailure = runCatching {
                transport.fetchStreams(entry(), "tv", "synth:channel:one")
            }.exceptionOrNull() as AddonException
            assertEquals(AddonFailure.AUTHORIZATION, streamFailure.failure)
        }
    }

    @Test fun `an ordinary 404 stays the opaque network failure`() = runBlocking {
        val transport = transport(Fixture("{}", status = 404))
        val catalog = entry().manifest.catalogs.first { it.type == "tv" }
        val catalogFailure = runCatching {
            transport.fetchCatalog(entry(), catalog, search = null, skip = null)
        }.exceptionOrNull() as AddonException
        assertEquals(AddonFailure.NETWORK, catalogFailure.failure)
        val streamFailure = runCatching {
            transport.fetchStreams(entry(), "tv", "synth:channel:one")
        }.exceptionOrNull() as AddonException
        assertEquals(AddonFailure.NETWORK, streamFailure.failure)
    }

    @Test fun `a manifest over the byte ceiling is rejected`() = runBlocking {
        val oversized = "{\"id\":\"" + "x".repeat((AddonLimits.MAX_MANIFEST_BYTES + 10).toInt()) + "\"}"
        val transport = transport(Fixture(oversized))
        val failure = runCatching { transport.fetchManifest(AddonUrls.validateManifest("https://addon.example/manifest.json")) }
            .exceptionOrNull()
        assertTrue(failure is AddonException)
        assertEquals(AddonFailure.TOO_LARGE, (failure as AddonException).failure)
    }

    @Test fun `the media url guard rejects a credentialed destination`() {
        val client = OkHttpClient.Builder()
            .addInterceptor(AddonMediaUrlGuard)
            .addInterceptor { chain ->
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("synthetic")
                    .body("{}".toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()
        val failure = runCatching {
            client.newCall(Request.Builder().url("https://user:pass@media.example/a.m3u8").build()).execute()
        }.exceptionOrNull()
        assertTrue(failure is IOException)
    }

    @Test fun `at most two add-on reads run at once`() = runBlocking {
        val active = AtomicInteger()
        val peak = AtomicInteger()
        val manifest = checkNotNull(javaClass.getResource("/addons/manifest-tv.json")).readText()
        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val now = active.incrementAndGet()
                peak.updateAndGet { maxOf(it, now) }
                Thread.sleep(60)
                active.decrementAndGet()
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("synthetic")
                    .body(manifest.toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()
        val transport = AddonTransport(CatalogHttp(addonHttpClient(client)))
        coroutineScope {
            (0 until 4).map {
                async(Dispatchers.IO) {
                    transport.fetchManifest(AddonUrls.validateManifest("https://addon.example/manifest.json"))
                }
            }.awaitAll()
        }
        assertTrue(peak.get() <= 2)
    }

    @Test fun `media URLs with credentials or non HTTP schemes are refused`() {
        assertTrue(isAllowedMediaUrl("https://media.example/a.m3u8".toHttpUrl()))
        assertTrue(isAllowedMediaUrl("http://192.0.2.10/a.mp4".toHttpUrl()))
        assertFalse(isAllowedMediaUrl("https://user:pass@media.example/a.m3u8".toHttpUrl()))
    }

    private fun redirectClient(location: String, onCall: () -> Unit = {}): OkHttpClient {
        var calls = 0
        return OkHttpClient.Builder()
            .followRedirects(false)
            .followSslRedirects(false)
            .addInterceptor(AddonMediaRedirectGuard)
            .addInterceptor { chain ->
                calls++
                onCall()
                if (calls == 1) {
                    Response.Builder()
                        .request(chain.request())
                        .protocol(Protocol.HTTP_1_1)
                        .code(302)
                        .message("synthetic")
                        .header("Location", location)
                        .body("".toResponseBody("application/json".toMediaType()))
                        .build()
                } else {
                    Response.Builder()
                        .request(chain.request())
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("synthetic")
                        .body("{}".toResponseBody("application/json".toMediaType()))
                        .build()
                }
            }
            .build()
    }

    @Test fun `the add-on clients are cookie-free, no-redirect and have no stream call timeout`() {
        val base = OkHttpClient.Builder()
            .callTimeout(15, java.util.concurrent.TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .cookieJar(object : CookieJar {
                override fun saveFromResponse(url: okhttp3.HttpUrl, cookies: List<okhttp3.Cookie>) = Unit
                override fun loadForRequest(url: okhttp3.HttpUrl): List<okhttp3.Cookie> = emptyList()
            })
            .build()
        val api = addonHttpClient(base)
        assertTrue(api.cookieJar === CookieJar.NO_COOKIES)
        assertFalse(api.followRedirects)
        assertFalse(api.followSslRedirects)

        val media = addonMediaClient(base)
        assertTrue(media.cookieJar === CookieJar.NO_COOKIES)
        assertFalse(media.followRedirects)
        assertFalse(media.followSslRedirects)
        assertEquals(0, media.callTimeoutMillis)
        assertEquals(null, media.cache)
        assertEquals(okhttp3.Authenticator.NONE, media.authenticator)
        assertEquals(null, api.cache)
        assertEquals(okhttp3.Authenticator.NONE, api.authenticator)
    }

    @Test fun `media redirects with credentials or an HTTPS downgrade are refused before the next hop`() {
        var credentialCalls = 0
        val credential = redirectClient("https://user:pass@media.example/next.m3u8") { credentialCalls++ }
        val credentialFailure = runCatching {
            credential.newCall(Request.Builder().url("https://media.example/start.m3u8").build()).execute()
        }.exceptionOrNull()
        assertTrue(credentialFailure != null)
        assertEquals(1, credentialCalls)

        var downgradeCalls = 0
        val downgrade = redirectClient("http://media.example/next.m3u8") { downgradeCalls++ }
        val downgradeFailure = runCatching {
            downgrade.newCall(Request.Builder().url("https://media.example/start.m3u8").build()).execute()
        }.exceptionOrNull()
        assertTrue(downgradeFailure != null)
        assertEquals(1, downgradeCalls)
    }

    @Test fun `a valid redirect is followed without forwarding credentials`() {
        val seen = mutableListOf<Request>()
        val client = OkHttpClient.Builder()
            .followRedirects(false)
            .followSslRedirects(false)
            .addInterceptor(AddonMediaRedirectGuard)
            .addInterceptor { chain ->
                seen += chain.request()
                if (seen.size == 1) {
                    Response.Builder()
                        .request(chain.request())
                        .protocol(Protocol.HTTP_1_1)
                        .code(302)
                        .message("synthetic")
                        .header("Location", "https://media.example/next.m3u8")
                        .body("".toResponseBody("application/json".toMediaType()))
                        .build()
                } else {
                    Response.Builder()
                        .request(chain.request())
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("synthetic")
                        .body("{}".toResponseBody("application/json".toMediaType()))
                        .build()
                }
            }
            .build()
        client.newCall(
            Request.Builder()
                .url("https://media.example/start.m3u8")
                .header("Authorization", "Bearer synthetic")
                .header("Cookie", "synthetic=1")
                .build(),
        ).execute().close()
        assertEquals(2, seen.size)
        assertEquals(null, seen[1].header("Authorization"))
        assertEquals(null, seen[1].header("Cookie"))
    }

    @Test fun `playback hints stay on the exact media origin even across a redirect chain`() {
        val start = "https://media.example/root.m3u8"
        val stream = AddonJson.parseStreams(
            """{"streams":[{"url":"$start","behaviorHints":{"proxyHeaders":{"request":{
                "referer":"https://public.example/", "user-agent":"Synthetic Browser/1"
            }}}}]}""",
        ).single()
        val seen = mutableListOf<Request>()
        val redirects = listOf(
            "https://media.example/variant.m3u8",
            "https://media.example:8443/cross-port.m3u8",
            "https://other.example/cross-host.m3u8",
        )
        val client = addonMediaClient(OkHttpClient(), stream.mediaHeaders).newBuilder()
            .addInterceptor { chain ->
                val request = chain.request()
                val redirect = redirects.getOrNull(seen.size)
                seen += request
                Response.Builder()
                    .request(request)
                    .protocol(Protocol.HTTP_1_1)
                    .code(if (redirect == null) 200 else 302)
                    .message("synthetic")
                    .apply { if (redirect != null) header("Location", redirect) }
                    .body("".toResponseBody())
                    .build()
            }
            .build()
        client.newCall(
            Request.Builder()
                .url(start)
                .header("Range", "bytes=0-4095")
                .header("Cookie", "synthetic=1")
                .header("Authorization", "Bearer synthetic")
                .build(),
        ).execute().close()
        assertEquals(4, seen.size)
        assertEquals(listOf("Synthetic Browser/1", "Synthetic Browser/1", null, null), seen.map { it.header("User-Agent") })
        assertEquals(listOf("https://public.example/", "https://public.example/", null, null), seen.map { it.header("Referer") })
        assertTrue(seen.all { it.header("Cookie") == null && it.header("Authorization") == null })
        assertTrue(seen.all { it.header("Range") == "bytes=0-4095" })
    }

    @Test fun `the media redirect guard stops after five hops`() {
        var calls = 0
        val client = OkHttpClient.Builder()
            .followRedirects(false)
            .followSslRedirects(false)
            .addInterceptor(AddonMediaRedirectGuard)
            .addInterceptor { chain ->
                calls++
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(302)
                    .message("synthetic")
                    .header("Location", "https://media.example/loop.m3u8")
                    .body("".toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()
        val response = client.newCall(
            Request.Builder().url("https://media.example/start.m3u8").build(),
        ).execute()
        assertEquals(302, response.code)
        response.close()
        assertEquals(6, calls)
    }

    @Test fun `at most two add-on reads are in flight`() = runBlocking {
        val fixtureBody = checkNotNull(javaClass.getResource("/addons/manifest-tv.json")).readText()
        val active = AtomicInteger()
        val maximum = AtomicInteger()
        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val now = active.incrementAndGet()
                maximum.updateAndGet { maxOf(it, now) }
                Thread.sleep(40)
                active.decrementAndGet()
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("synthetic")
                    .body(fixtureBody.toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()
        val transport = AddonTransport(CatalogHttp(addonHttpClient(client)))
        coroutineScope {
            (1..4).map { index ->
                async(Dispatchers.IO) {
                    transport.fetchManifest(AddonUrls.validateManifest("https://addon.example/$index/manifest.json"))
                }
            }.awaitAll()
        }
        assertTrue(maximum.get() <= 2)
    }

    @Test fun `a catalog requiring a filter the app cannot set is never requested`() = runBlocking {
        val fixture = Fixture(checkNotNull(javaClass.getResource("/addons/catalog-tv.json")).readText())
        val transport = transport(fixture)
        val catalog = entry().manifest.catalogs.first { it.type == "tv" }
            .copy(extras = listOf(AddonExtra("year", isRequired = true, options = listOf("2025"))))
        val failure = runCatching { transport.fetchCatalog(entry(), catalog, search = null, skip = null) }
            .exceptionOrNull()
        assertTrue(failure is AddonException)
        assertEquals(AddonFailure.NOT_SUPPORTED, (failure as AddonException).failure)
        assertEquals(0, fixture.calls.get())
    }

    @Test fun `a large bridge response stays bounded and genre is sent exactly once in the encoded path`() = runBlocking {
        val longId = "x".repeat(584)
        val items = (0 until 1_694).joinToString(",") { index ->
            val id = if (index == 123) longId else "channel:$index"
            """{"type":"tv","id":"$id","name":"Channel $index"}"""
        }
        val fixture = Fixture("""{"metas":[$items]}""")
        val transport = transport(fixture)
        val entry = entry()
        val catalog = entry.manifest.catalogs.first { it.type == "tv" }.copy(
            extras = listOf(AddonExtra("genre", true, listOf("News & Weather")), AddonExtra("skip", false, emptyList())),
        )
        assertTrue(transport.fetchCatalog(entry, catalog, search = null, skip = null).isEmpty())
        assertEquals(0, fixture.calls.get())
        val invalid = runCatching {
            transport.fetchCatalog(entry, catalog, search = null, skip = null, genre = "Unknown")
        }.exceptionOrNull()
        assertEquals(AddonFailure.NOT_SUPPORTED, (invalid as? AddonException)?.failure)
        assertEquals(0, fixture.calls.get())
        val response = transport.fetchCatalog(entry, catalog, search = null, skip = 20, genre = "News & Weather")
        assertEquals(1_694, response.size)
        assertEquals(longId, response[123].id)
        assertEquals("channel:1693", response.last().id)
        assertTrue(fixture.urls.single().encodedPath.endsWith("/catalog/tv/live/genre=News%20%26%20Weather&skip=20.json"))
    }

    @Test fun `artwork has a finite call deadline and stays credential free`() {
        val image = addonImageClient(OkHttpClient.Builder().build())
        assertEquals(30_000, image.callTimeoutMillis)
        assertTrue(image.cookieJar === CookieJar.NO_COOKIES)
        assertFalse(image.followRedirects)
    }

    @Test fun `an extensionless stream probe recognises HLS and DASH`() = runBlocking {
        fun client(body: String): OkHttpClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("synthetic")
                    .body(body.toResponseBody("application/octet-stream".toMediaType()))
                    .build()
            }
            .build()
        assertEquals(
            androidx.media3.common.MimeTypes.APPLICATION_M3U8,
            probeMediaMimeType(client("#EXTM3U\n#EXT-X-VERSION:3\n"), "https://media.example/live".toHttpUrl()),
        )
        assertEquals(
            androidx.media3.common.MimeTypes.APPLICATION_MPD,
            probeMediaMimeType(
                client("""<?xml version="1.0"?><MPD xmlns="urn:mpeg:dash:schema:mpd:2011"></MPD>"""),
                "https://media.example/live".toHttpUrl(),
            ),
        )
        assertEquals(null, AddonMediaFormats.sniff("not a playlist"))
    }

    @Test fun `an extensionless stream probe reads across chunks before sniffing`() = runBlocking {
        val text = """<?xml version="1.0"?><MPD xmlns="urn:mpeg:dash:schema:mpd:2011"></MPD>"""
        val chunked = object : ResponseBody() {
            override fun contentType() = "application/xml".toMediaType()
            override fun contentLength() = text.toByteArray().size.toLong()
            override fun source(): BufferedSource {
                val upstream = Buffer().writeUtf8(text)
                return object : ForwardingSource(upstream) {
                    override fun read(sink: Buffer, byteCount: Long): Long =
                        super.read(sink, minOf(byteCount, 8L))
                }.buffer()
            }
        }
        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("synthetic")
                    .body(chunked)
                    .build()
            }
            .build()
        assertEquals(
            androidx.media3.common.MimeTypes.APPLICATION_MPD,
            probeMediaMimeType(client, "https://media.example/live".toHttpUrl()),
        )
    }

    @Test fun `the media guard rejects a URL with embedded credentials`() {
        val client = OkHttpClient.Builder()
            .addInterceptor(AddonMediaUrlGuard)
            .addInterceptor { chain ->
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("synthetic")
                    .body("{}".toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()
        val failure = runCatching {
            client.newCall(Request.Builder().url("https://user:pass@media.example/a.mp4").build()).execute()
        }.exceptionOrNull()
        assertTrue(failure != null)
    }

    @Test fun `the credential guard removes authorization and cookie headers`() {
        val client = OkHttpClient.Builder()
            .addInterceptor(AddonCredentialGuard)
            .addInterceptor { chain ->
                val request = chain.request()
                assertFalse(request.header("Authorization") != null)
                assertFalse(request.header("Cookie") != null)
                Response.Builder()
                    .request(request)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("synthetic")
                    .body("{}".toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()
        val response = client.newCall(
            Request.Builder()
                .url("https://addon.example/manifest.json")
                .header("Authorization", "Bearer synthetic")
                .header("Cookie", "synthetic=1")
                .build(),
        ).execute()
        response.close()
    }
}
