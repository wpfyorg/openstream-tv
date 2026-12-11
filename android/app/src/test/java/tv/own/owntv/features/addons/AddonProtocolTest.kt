package tv.own.owntv.features.addons

import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AddonProtocolTest {

    private fun fixture(name: String): String =
        checkNotNull(javaClass.getResource("/addons/$name")) { "fixture $name" }.readText()

    private fun manifest(): AddonManifest = AddonJson.parseManifest(fixture("manifest-tv.json"))

    @Test
    fun `manifest parses the tv and other catalog shapes with advertised extras`() {
        val manifest = manifest()
        assertEquals("org.openstream.synthetic.tv", manifest.id)
        assertEquals("Synthetic TV", manifest.name)
        assertEquals(listOf("tv", "movie"), manifest.types)
        assertEquals(2, manifest.catalogs.size)
        val live = manifest.catalogs.first { it.type == "tv" }
        assertEquals("live", live.id)
        assertTrue(live.supportsSearch)
        assertTrue(live.supportsSkip)
        val films = manifest.catalogs.first { it.type == "movie" }
        assertFalse(films.supportsSearch)
        assertTrue(films.supportsSkip)
        assertTrue(manifest.resourceFor("stream", "tv", "synth:channel:one") != null)
        assertTrue(manifest.resourceFor("stream", "movie", "synth:movie:one") != null)
        assertNull(manifest.resourceFor("stream", "movie", "tt0000001"))
    }

    @Test
    fun `Bridge family ids parse up to their own bounded ceiling`() {
        val longId = AddonLimits.BRIDGE_ID_PREFIX + "A".repeat(3_656)
        val catalog = AddonJson.parseCatalog("""{"metas":[{"id":"$longId","type":"tv","name":"France 24"}]}""", "tv")
        assertEquals(longId, catalog.single().id)
        val meta = AddonJson.parseMeta(
            """{"meta":{"id":"$longId","type":"tv","name":"France 24","videos":[{"id":"$longId","title":"Live"}]}}""",
            "tv",
        )
        assertEquals(longId, meta?.id)
        assertEquals(longId, meta?.videos?.single()?.id)
        assertEquals(longId, AddonJson.parseMeta(
            """{"meta":{"id":"$longId","type":"series","name":"S","behaviorHints":{"defaultVideoId":"$longId"}}}""",
            "series",
        )?.behaviorHints?.defaultVideoId)

        // The family ceiling is hard: one character past it is invalid data.
        val overFamily = AddonLimits.BRIDGE_ID_PREFIX + "A".repeat(AddonLimits.MAX_CONTENT_ID_BRIDGE - AddonLimits.BRIDGE_ID_PREFIX.length + 1)
        val familyFailure = runCatching {
            AddonJson.parseCatalog("""{"metas":[{"id":"$overFamily","type":"tv"}]}""", "tv")
        }.exceptionOrNull()
        assertTrue(familyFailure is AddonException)
        assertEquals(AddonFailure.INVALID_DATA, (familyFailure as AddonException).failure)

        // Ids outside the family keep the ordinary protocol ceiling, unchanged.
        val plain = "x".repeat(AddonLimits.MAX_CONTENT_ID + 1)
        val plainFailure = runCatching {
            AddonJson.parseCatalog("""{"metas":[{"id":"$plain","type":"tv"}]}""", "tv")
        }.exceptionOrNull()
        assertTrue(plainFailure is AddonException)
        val atCeiling = "x".repeat(AddonLimits.MAX_CONTENT_ID)
        assertEquals(atCeiling, AddonJson.parseCatalog("""{"metas":[{"id":"$atCeiling","type":"tv"}]}""", "tv").single().id)
    }

    @Test
    fun `long Bridge ids require path-safe syntax and never become display names`() {
        val longId = AddonLimits.BRIDGE_ID_PREFIX + "Z".repeat(3_620) + "_a-9="
        val row = AddonJson.parseCatalog("""{"metas":[{"id":"$longId","type":"tv"}]}""", "tv").single()
        assertEquals(longId, row.id)
        assertFalse(row.name.contains(AddonLimits.BRIDGE_ID_PREFIX))
        val malformed = longId.dropLast(1) + "%"
        val failure = runCatching {
            AddonJson.parseCatalog("""{"metas":[{"id":"$malformed","type":"tv"}]}""", "tv")
        }.exceptionOrNull()
        assertTrue(failure is AddonException)
        assertEquals(AddonFailure.INVALID_DATA, (failure as AddonException).failure)
    }

    @Test
    fun `long Bridge ids build an exact bounded stream route`() {
        val manifest = AddonUrls.validateManifest("https://bridge.example/u/profile/manifest.json")
        val id = AddonLimits.BRIDGE_ID_PREFIX + "A".repeat(3_656)
        val url = AddonUrls.resource(manifest, "stream", "tv", id)
        // The id stays one opaque path segment: the family prefix's colon and base64url alphabet
        // are path-safe, so the route is the id verbatim plus the short resource prefix, and it
        // fits the existing URL ceiling without widening anything.
        assertEquals("https://bridge.example/u/profile/stream/tv/$id.json", url.toString())
        assertTrue(url.toString().length <= AddonLimits.MAX_URL)
        // Characters outside the path-segment set are percent-encoded, never sent raw.
        assertEquals(
            "https://bridge.example/u/profile/stream/tv/cnc:a%23b%20c.json",
            AddonUrls.resource(manifest, "stream", "tv", "cnc:a#b c").toString(),
        )
    }

    @Test
    fun `a route whose encoded form exceeds the URL ceiling is refused`() {
        val manifest = AddonUrls.validateManifest("https://bridge.example/u/profile/manifest.json")
        // '#' must be percent-encoded (three characters each): thousands of them blow past the
        // 4,096-character URL ceiling even though the id itself is inside the family bound.
        val overEncoded = AddonLimits.BRIDGE_ID_PREFIX + "#".repeat(3_836)
        val encodedFailure = runCatching { AddonUrls.resource(manifest, "stream", "tv", overEncoded) }.exceptionOrNull()
        assertTrue(encodedFailure is AddonException)
        assertEquals(AddonFailure.INVALID_DATA, (encodedFailure as AddonException).failure)
        // A deep base path alone pushes a maximum-length id over the same ceiling.
        val deep = AddonUrls.validateManifest("https://bridge.example/u/" + "p".repeat(600) + "/manifest.json")
        val longId = AddonLimits.BRIDGE_ID_PREFIX + "A".repeat(3_656)
        assertTrue(runCatching { AddonUrls.resource(deep, "stream", "tv", longId) }.exceptionOrNull() is AddonException)
        // Traversal segments are still refused outright.
        assertTrue(runCatching { AddonUrls.resource(manifest, "stream", "tv", "..") }.exceptionOrNull() is AddonException)
    }

    @Test
    fun `tv catalog previews parse with the requested type`() {
        val items = AddonJson.parseCatalog(fixture("catalog-tv.json"), requestedType = "tv")
        assertEquals(2, items.size)
        assertEquals("synth:channel:one", items[0].id)
        assertEquals("tv", items[0].type)
        assertEquals("Synthetic One", items[0].name)
        assertEquals(listOf("News"), items[0].genres)
    }

    @Test
    fun `other catalog previews keep their own type`() {
        val items = AddonJson.parseCatalog(fixture("catalog-other.json"), requestedType = "other")
        assertEquals(1, items.size)
        assertEquals("movie", items[0].type)
        assertEquals("poster", items[0].posterShape)
    }

    @Test
    fun `tv meta carries scheduled videos`() {
        val meta = AddonJson.parseMeta(fixture("meta-tv.json"))
        assertEquals("tv", meta.type)
        assertTrue(meta.behaviorHints.isLive)
        assertTrue(meta.behaviorHints.hasScheduledVideos)
        assertEquals(1, meta.videos.size)
        assertEquals("2026-01-01T18:00:00.000Z", meta.videos.single().startTime)
        assertEquals("2026-01-01T18:30:00.000Z", meta.videos.single().endTime)
    }

    @Test
    fun `series meta parses episode identities`() {
        val meta = AddonJson.parseMeta(fixture("meta-series.json"))
        assertEquals("series", meta.type)
        assertEquals(listOf(1, 2), meta.videos.map { it.episode })
        assertEquals(1, meta.videos.first().season)
    }

    @Test
    fun `streams separate direct HTTP choices from unsupported ones`() {
        val streams = AddonJson.parseStreams(fixture("streams.json"))
        assertEquals(5, streams.size)
        assertTrue(streams[0].playable)
        assertEquals("https://media.example/synthetic/stream.m3u8", streams[0].url.toString())
        assertEquals(AddonUnsupported.TORRENT, streams[1].unsupported)
        assertEquals(AddonUnsupported.EXTERNAL, streams[2].unsupported)
        assertEquals(AddonUnsupported.YOUTUBE, streams[3].unsupported)
        assertEquals(AddonUnsupported.HEADERS, streams[4].unsupported)
        assertFalse(streams[1].playable)
        assertFalse(streams[0].toString().contains("media.example"))
    }

    @Test
    fun `stream URLs with credentials or non HTTP schemes are not playable`() {
        assertNull(AddonUrls.validateStream("https://user:pass@media.example/a.m3u8"))
        assertNull(AddonUrls.validateStream("file:///sdcard/a.m3u8"))
        assertNull(AddonUrls.validateStream("javascript:alert(1)"))
        assertTrue(AddonUrls.validateStream("http://192.0.2.10/a.mp4") != null)
    }

    @Test
    fun `manifest URLs preserve opaque base path segments and reject credentials`() {
        val manifest = AddonUrls.validateManifest("https://addon.example/opaque/token/seg/manifest.json")
        assertEquals(
            "https://addon.example/opaque/token/seg/catalog/tv/live.json",
            AddonUrls.resource(manifest, "catalog", "tv", "live").toString(),
        )
        assertEquals(
            "https://addon.example/opaque/token/seg/stream/tv/synth:channel:one.json",
            AddonUrls.resource(manifest, "stream", "tv", "synth:channel:one").toString(),
        )
    }

    @Test
    fun `catalog extra args are one encoded path segment and honour advertised support`() {
        val manifest = AddonUrls.validateManifest("https://addon.example/a/manifest.json")
        val catalog = manifest().catalogs.first { it.type == "tv" }
        val url = AddonUrls.resource(
            manifest,
            "catalog",
            catalog.type,
            catalog.id,
            AddonUrls.catalogExtras(catalog, "big bunny", 100),
        )
        assertEquals("/a/catalog/tv/live/search=big%20bunny&skip=100.json", url.encodedPath)

        val film = manifest().catalogs.first { it.type == "movie" }
        val filmUrl = AddonUrls.resource(
            manifest,
            "catalog",
            film.type,
            film.id,
            AddonUrls.catalogExtras(film, "ignored", 200),
        )
        assertEquals("/a/catalog/movie/films/skip=200.json", filmUrl.encodedPath)
    }

    @Test
    fun `catalog offsets respect advertised skip and preserve exact filter values`() {
        val noSkip = AddonCatalog("movie", "films", "Films", emptyList())
        assertTrue(runCatching { AddonUrls.catalogExtras(noSkip, null, 1) }.exceptionOrNull() is AddonException)
        val withSkip = noSkip.copy(extras = listOf(AddonExtra("skip", false, emptyList())))
        assertEquals("0", AddonUrls.catalogExtras(withSkip, null, 0)["skip"])
        assertEquals(125, AddonUrls.nextOffset(100, 25, withSkip))
        assertNull(AddonUrls.nextOffset(100, 0, withSkip))
        assertTrue(runCatching { AddonUrls.nextOffset(0, 1, noSkip) }.exceptionOrNull() is AddonException)
        val genreCatalog = noSkip.copy(extras = listOf(AddonExtra("genre", false, listOf(" News "))))
        assertEquals(" News ", AddonUrls.catalogExtras(genreCatalog, null, null, " News ")["genre"])
        assertEquals("genre=%20News%20.json", AddonUrls.resource(
            AddonUrls.validateManifest("https://addon.example/manifest.json"),
            "catalog", "movie", "films", AddonUrls.catalogExtras(genreCatalog, null, null, " News "),
        ).encodedPath.substringAfter("/films/"))
    }

    @Test
    fun `advertised catalog schedule chooses only listed offsets and preserves their wire spelling`() {
        val catalog = AddonCatalog("movie", "films", "Films", listOf(
            AddonExtra("skip", false, listOf("200", "0", "050", "not-an-offset")),
        ))
        assertFalse(AddonUrls.catalogExtras(catalog, null, null).containsKey("skip"))
        assertEquals(50, AddonUrls.nextOffset(0, 100, catalog))
        assertEquals("050", AddonUrls.catalogExtras(catalog, null, 50)["skip"])
        assertEquals(200, AddonUrls.nextOffset(50, 10, catalog))
        assertNull(AddonUrls.nextOffset(200, 75, catalog))
        assertNull(AddonUrls.nextOffset(50, 0, catalog))
        val unadvertised = runCatching { AddonUrls.catalogExtras(catalog, null, 100) }.exceptionOrNull() as AddonException
        assertEquals(AddonFailure.NOT_SUPPORTED, unadvertised.failure)

        val beyondLimit = catalog.copy(extras = listOf(AddonExtra("skip", true, listOf("5000000000"))))
        assertEquals("0", AddonUrls.catalogExtras(beyondLimit, null, null)["skip"])
        val capped = runCatching { AddonUrls.nextOffset(0, 1, beyondLimit) }.exceptionOrNull() as AddonException
        assertEquals(AddonFailure.LIMIT, capped.failure)
    }

    @Test
    fun `encoded opaque base segments survive resource construction`() {
        val manifest = AddonUrls.validateManifest("https://addon.example/opaque/a%3Db/manifest.json")
        assertEquals(
            "/opaque/a%3Db/catalog/movie/list.json",
            AddonUrls.resource(manifest, "catalog", "movie", "list").encodedPath,
        )
    }

    @Test
    fun `dot segments cannot escape the resource path`() {
        val manifest = AddonUrls.validateManifest("https://addon.example/manifest.json")
        listOf("..", ".").forEach { segment ->
            val typeFailure = runCatching { AddonUrls.resource(manifest, "meta", segment, "id") }.exceptionOrNull()
            assertTrue(typeFailure is AddonException)
            val idFailure = runCatching { AddonUrls.resource(manifest, "meta", "movie", segment) }.exceptionOrNull()
            assertTrue(idFailure is AddonException)
        }
    }

    @Test
    fun `manifest and stored resource prefixes keep exact wire text`() {
        val manifest = AddonJson.parseManifest(
            """{
                "id": "fixture.addon", "version": "1", "name": "Fixture", "types": ["movie"],
                "idPrefixes": [" local:"],
                "resources": ["stream", {"name": "meta", "idPrefixes": ["local: "]}]
            }""".trimIndent(),
        )
        val entry = AddonEntry("https://addon.example/manifest.json", manifest, 0)
        val restored = AddonJson.decodeEntries(AddonJson.encodeEntries(listOf(entry))).single().manifest
        for (state in listOf(manifest, restored)) {
            assertTrue(state.resourceFor("stream", "movie", " local:42") != null)
            assertNull(state.resourceFor("stream", "movie", "local:42"))
            assertTrue(state.resourceFor("meta", "movie", "local: 42") != null)
            assertNull(state.resourceFor("meta", "movie", "local:42"))
        }
    }

    @Test
    fun `a typed resource without idPrefixes serves every id`() {
        val manifest = AddonJson.parseManifest(
            """
            {
              "id": "org.openstream.synthetic.prefix",
              "version": "1.0.0",
              "name": "Synthetic Prefix",
              "types": ["movie"],
              "idPrefixes": ["synth"],
              "resources": [{ "name": "stream", "types": ["movie"] }],
              "catalogs": []
            }
            """.trimIndent(),
        )
        assertTrue(manifest.resourceFor("stream", "movie", "synth:1") != null)
        assertTrue(manifest.resourceFor("stream", "movie", "tt0000001") != null)
    }

    @Test
    fun `resource ids containing slashes stay inside one path segment`() {
        val manifest = AddonUrls.validateManifest("https://addon.example/manifest.json")
        val url = AddonUrls.resource(manifest, "meta", "series", "synth/series/one")
        assertEquals("/meta/series/synth%2Fseries%2Fone.json", url.encodedPath)
    }

    @Test
    fun `invalid manifests are rejected without echoing the URL`() {
        val bad = listOf(
            "not a url",
            "https://user:pass@addon.example/manifest.json",
            "https://addon.example/addon.json",
            "ftp://addon.example/manifest.json",
        )
        bad.forEach { raw ->
            val failure = runCatching { AddonUrls.validateManifest(raw) }.exceptionOrNull()
            assertTrue(failure is AddonException)
            assertEquals(AddonFailure.INVALID_URL, (failure as AddonException).failure)
            assertFalse(failure.message.orEmpty().contains("user"))
        }
    }

    @Test
    fun `strict streaming validation consumes strings and enforces catalog limits`() {
        AddonJson.validateJsonDepth("""{"value":"escaped\ncontrol"}""")
        assertTrue(runCatching { AddonJson.validateJsonDepth("""{"metas":[{},{}]}""", maxMetas = 1) }.exceptionOrNull() is AddonException)
        val unescaped = "{\"value\":\"bad\ncontrol\"}"
        assertTrue(runCatching { AddonJson.validateJsonDepth(unescaped) }.exceptionOrNull() is AddonException)
    }

    @Test
    fun `bounded parsing rejects oversized arrays and strings`() {
        val tooMany = (0..AddonLimits.MAX_CATALOG_ITEMS).joinToString(",") {
            """{"id":"synth:$it","type":"movie","name":"Item $it"}"""
        }
        val failure = runCatching { AddonJson.parseCatalog("""{"metas":[$tooMany]}""") }.exceptionOrNull()
        assertTrue(failure is AddonException)
        assertEquals(AddonFailure.TOO_LARGE, (failure as AddonException).failure)

        val longName = "x".repeat(AddonLimits.MAX_DESCRIPTION + 1)
        val longFailure = runCatching {
            AddonJson.parseCatalog("""{"metas":[{"id":"synth:1","type":"movie","name":"$longName"}]}""")
        }.exceptionOrNull()
        assertTrue(longFailure is AddonException)
    }

    @Test
    fun `opaque ids and option values survive parsing and stored routes`() {
        val manifest = AddonJson.parseManifest(
            """{"id":" addon.id ","version":"1","name":" Name ","types":["movie"],"resources":["catalog"],"catalogs":[{"type":"movie","id":" films ","extra":[{"name":"genre","options":[" Drama "]}]}]}""",
        )
        assertEquals(" addon.id ", manifest.id)
        assertEquals(" films ", manifest.catalogs.single().id)
        assertEquals(" Drama ", manifest.catalogs.single().genres.single())
        val saved = AddonEntry("https://addon.example/manifest.json", manifest, 0)
        assertEquals(manifest, AddonJson.decodeEntries(AddonJson.encodeEntries(listOf(saved))).single().manifest)
    }

    @Test
    fun `stored snapshots reject duplicate exact manifest identities before encoding`() {
        val entry = AddonEntry("https://addon.example/manifest.json", manifest(), 0)
        val otherUrl = entry.copy(url = "https://another.example/manifest.json")
        val duplicate = runCatching { AddonJson.encodeEntries(listOf(entry, otherUrl)) }.exceptionOrNull() as AddonException
        assertEquals(AddonFailure.INVALID_DATA, duplicate.failure)

        val distinct = otherUrl.copy(manifest = otherUrl.manifest.copy(id = "${entry.manifest.id} "))
        val expected = listOf(entry, distinct)
        assertEquals(expected, AddonJson.decodeEntries(AddonJson.encodeEntries(expected)))
    }

    @Test
    fun `optional bad stream labels do not discard otherwise playable choices`() {
        val streams = AddonJson.parseStreams(
            """{"streams":[
                {"name":"First","url":"https://media.example/first.m3u8"},
                {"name":"${"x".repeat(301)}","title":42,"url":"https://media.example/second.m3u8"},
                {"name":"Unsafe URL","url":"file:///example.m3u8"}
            ]}""".trimIndent(),
        )
        assertEquals(3, streams.size)
        assertTrue(streams[0].playable)
        assertEquals("First", streams[0].name)
        assertTrue(streams[1].playable)
        assertNull(streams[1].name)
        assertNull(streams[1].title)
        assertFalse(streams[2].playable)
        assertEquals(AddonUnsupported.INVALID_URL, streams[2].unsupported)
    }

    @Test
    fun `stored snapshots reject excess entries and excess UTF-8 bytes`() {
        val entry = AddonEntry("https://addon.example/manifest.json", manifest(), 0)
        val countError = runCatching {
            AddonJson.encodeEntries(List(AddonLimits.MAX_ADDONS + 1) { entry })
        }.exceptionOrNull() as AddonException
        assertEquals(AddonFailure.TOO_LARGE, countError.failure)

        // Each string is below its character limit, but its multibyte text makes the full
        // snapshot exceed the byte budget while remaining within the entry count.
        val description = "文".repeat(AddonLimits.MAX_DESCRIPTION)
        val choices = List(15) { "文".repeat(110) + it }
        val catalog = entry.manifest.catalogs.first().copy(extras = listOf(AddonExtra("genre", false, choices)))
        val entries = List(AddonLimits.MAX_ADDONS) {
            entry.copy(manifest = entry.manifest.copy(id = "fixture:$it", description = description, catalogs = listOf(catalog)))
        }
        val byteError = runCatching { AddonJson.encodeEntries(entries) }.exceptionOrNull() as AddonException
        assertEquals(AddonFailure.TOO_LARGE, byteError.failure)
        val oversizeInput = "文".repeat((AddonLimits.MAX_STORED_ENTRIES_BYTES / 3 + 1).toInt())
        val decodeError = runCatching { AddonJson.decodeEntries(oversizeInput) }.exceptionOrNull() as AddonException
        assertEquals(AddonFailure.TOO_LARGE, decodeError.failure)
    }

    @Test
    fun `stored entries round trip`() {
        val entry = AddonEntry(
            url = "https://addon.example/opaque/token/manifest.json",
            manifest = manifest(),
            addedAtEpochMillis = 123,
        )
        val decoded = AddonJson.decodeEntries(AddonJson.encodeEntries(listOf(entry)))
        assertEquals(1, decoded.size)
        assertEquals(entry.url, decoded.single().url)
        assertEquals(entry.manifest, decoded.single().manifest)
    }

    @Test
    fun `invalid artwork is dropped without rejecting the response`() {
        val meta = AddonJson.parseMeta(
            """
            {
              "meta": {
                "id": "synth:movie:one",
                "type": "movie",
                "name": "Synthetic Film",
                "poster": "data:image/png;base64,AAAA",
                "background": "/relative.jpg"
              }
            }
            """.trimIndent(),
        )
        assertNull(meta.poster)
        assertNull(meta.background)
        assertEquals("Synthetic Film", meta.name)
    }

    @Test
    fun `a direct HTTPS stream may declare a root referer and user agent`() {
        val stream = AddonJson.parseStreams(
            """
            {"streams":[{
              "url":"https://media.example/watch.m3u8?token=synthetic",
              "behaviorHints":{"proxyHeaders":{"request":{
                "rEfErEr":"https://public.example/",
                "User-Agent":"Synthetic Browser/1"
              },"response":{}}}
            }]}
            """.trimIndent(),
        ).single()

        assertTrue(stream.playable)
        assertEquals("Synthetic Browser/1", stream.mediaHeaders.userAgent)
        assertEquals("https://public.example/", stream.mediaHeaders.referer.toString())
        assertFalse(stream.toString().contains("token=synthetic"))
        assertFalse(stream.mediaHeaders.toString().contains("public.example"))
    }

    @Test
    fun `unsafe or incomplete proxy header sets are never partially accepted`() {
        val proxyHints = listOf(
            """{"request":{"User-Agent":"Safe","Cookie":"synthetic=1"}}""",
            """{"request":{"Authorization":"Bearer synthetic"}}""",
            """{"request":{"Origin":"https://public.example"}}""",
            """{"request":{"Referer":"https://user:pass@public.example/"}}""",
            """{"request":{"Referer":"https://public.example/private"}}""",
            """{"request":{"Referer":"https://public.example/?token=synthetic"}}""",
            """{"request":{"Referer":"https://public.example/#private"}}""",
            """{"request":{"Referer":"http://public.example/"}}""",
            """{"request":{"User-Agent":"inject\r\nUnsafe: header"}}""",
            """{"request":{"User-Agent":"first","user-agent":"second"}}""",
            """{"request":{"User-Agent":42}}""",
            """{"request":{"User-Agent":"Safe"},"response":{"Set-Cookie":"synthetic=1"}}""",
            """{"request":"not a header object"}""",
        )
        for (proxyHeaders in proxyHints) {
            val s = AddonJson.parseStreams(
                """{"streams":[{"url":"https://media.example/watch.m3u8","behaviorHints":{"proxyHeaders":$proxyHeaders}}]}""",
            ).single()
            assertEquals(AddonUnsupported.HEADERS, s.unsupported)
            assertFalse(s.playable)
            assertNull(s.mediaHeaders.userAgent)
            assertNull(s.mediaHeaders.referer)
        }
        val cleartext = AddonJson.parseStreams(
            """{"streams":[{"url":"http://media.example/watch.m3u8","behaviorHints":{"proxyHeaders":{"request":{"User-Agent":"Safe"}}}}]}""",
        ).single()
        assertEquals(AddonUnsupported.HEADERS, cleartext.unsupported)
    }

    @Test
    fun `one invalid stream URL is represented instead of rejecting the list`() {
        val longUrl = "https://media.example/" + "x".repeat(AddonLimits.MAX_URL)
        val streams = AddonJson.parseStreams(
            """{"streams":[{"url":"$longUrl"},{"url":"https://media.example/ok.mp4"}]}""",
        )
        assertEquals(2, streams.size)
        assertEquals(AddonUnsupported.INVALID_URL, streams[0].unsupported)
        assertTrue(streams[1].playable)
    }

    @Test
    fun `long video lists are truncated rather than rejected`() {
        val videos = (0 until AddonLimits.MAX_VIDEOS + 1).joinToString(",") {
            """{"id":"synth:ep:$it","title":"Episode $it"}"""
        }
        val meta = AddonJson.parseMeta(
            """{"meta":{"id":"synth:series:long","type":"series","name":"Long","videos":[$videos]}}""",
        )
        assertEquals(AddonLimits.MAX_VIDEOS, meta.videos.size)
        assertEquals("synth:ep:0", meta.videos.first().id)
    }

    @Test
    fun `meta type falls back to the requested catalogue type`() {
        val meta = AddonJson.parseMeta(
            """{"meta":{"id":"synth:other:one","name":"Synthetic"}}""",
            requestedType = "series",
        )
        assertEquals("series", meta.type)
    }

    @Test
    fun `manifest query strings are not copied to resource requests`() {
        val manifest = AddonUrls.validateManifest("https://addon.example/opaque/manifest.json?token=synthetic")
        val url = AddonUrls.resource(manifest, "catalog", "movie", "list")
        assertEquals(null, url.query)
        assertEquals("/opaque/catalog/movie/list.json", url.encodedPath)
    }

    @Test
    fun `manifest fragments are rejected`() {
        val failure = runCatching {
            AddonUrls.validateManifest("https://addon.example/manifest.json#synthetic")
        }.exceptionOrNull()
        assertTrue(failure is AddonException)
        assertEquals(AddonFailure.INVALID_URL, (failure as AddonException).failure)
    }

    @Test
    fun `short string resources inherit manifest types and prefixes`() {
        val manifest = AddonJson.parseManifest(
            """
            {
              "id": "org.openstream.synthetic.short",
              "version": "1.0.0",
              "name": "Synthetic Short",
              "types": ["movie"],
              "idPrefixes": ["synth"],
              "resources": ["stream"],
              "catalogs": []
            }
            """.trimIndent(),
        )
        assertTrue(manifest.resourceFor("stream", "movie", "synth:1") != null)
        assertNull(manifest.resourceFor("stream", "movie", "tt0000001"))
    }

    @Test
    fun `array wrapped meta responses are accepted`() {
        val meta = AddonJson.parseMeta("""{"meta":[{"id":"synth:movie:one","type":"movie","name":"Synthetic"}]}""")
        assertEquals("synth:movie:one", meta.id)
        assertEquals("movie", meta.type)
    }

    @Test
    fun `usenet and unknown stream choices are represented, not played`() {
        val streams = AddonJson.parseStreams(
            """
            {"streams":[
              {"nzbUrl":"https://example.invalid/synthetic.nzb"},
              {"name":"Mystery"}
            ]}
            """.trimIndent(),
        )
        assertEquals(AddonUnsupported.USENET, streams[0].unsupported)
        assertEquals(AddonUnsupported.OTHER, streams[1].unsupported)
        assertTrue(streams.none { it.playable })
    }

    @Test
    fun `long or malformed catalog filter options do not reject the manifest`() {
        // Malformed entries sit inside the first 50, so the test fails if any of them is fatal
        // rather than skipped. The valid tail proves a >50 option list is accepted and capped.
        val longOption = "x".repeat(121)
        val validOptions = (0 until AddonLimits.MAX_EXTRA_OPTIONS + 10).joinToString(",") { "\"Option $it\"" }
        val manifest = AddonJson.parseManifest(
            """
            {
              "id": "org.openstream.synthetic.options",
              "version": "1.0.0",
              "name": "Synthetic Options",
              "types": ["movie"],
              "resources": ["catalog"],
              "catalogs": [
                {
                  "type": "movie",
                  "id": "films",
                  "extra": [
                    { "name": "genre", "options": [42, "", "   ", "$longOption", $validOptions] }
                  ]
                }
              ]
            }
            """.trimIndent(),
        )
        val optionsRead = manifest.catalogs.single().extras.single().options
        assertEquals(AddonLimits.MAX_EXTRA_OPTIONS - 4, optionsRead.size)
        assertEquals("Option 0", optionsRead.first())
        assertEquals("Option 45", optionsRead.last())
    }

    @Test
    fun `non numeric season and episode are absent instead of zero`() {
        val meta = AddonJson.parseMeta(
            """
            {
              "meta": {
                "id": "synth:series:one",
                "type": "series",
                "name": "Synthetic Series",
                "videos": [
                  { "id": "synth:ep:1", "title": "String season", "season": "1", "episode": "2" },
                  { "id": "synth:ep:2", "title": "Blank episode", "season": 1, "episode": "" }
                ]
              }
            }
            """.trimIndent(),
        )
        assertNull(meta.videos[0].season)
        assertNull(meta.videos[0].episode)
        assertEquals(1, meta.videos[1].season)
        assertNull(meta.videos[1].episode)
    }

    @Test
    fun `an empty url beside a torrent identity is still a torrent`() {
        val streams = AddonJson.parseStreams(
            """
            {"streams":[
              {"url":"   ","infoHash":"0000000000000000000000000000000000000000"},
              {"url":null,"externalUrl":"https://example.com/watch"},
              {"url":42,"ytId":"dQw4w9WgXcQ"}
            ]}
            """.trimIndent(),
        )
        assertEquals(AddonUnsupported.TORRENT, streams[0].unsupported)
        assertEquals(AddonUnsupported.EXTERNAL, streams[1].unsupported)
        assertEquals(AddonUnsupported.INVALID_URL, streams[2].unsupported)
        assertTrue(streams.none { it.playable })
    }

    @Test
    fun `typed resource without idPrefixes matches every id but string form inherits`() {
        val manifest = AddonJson.parseManifest(
            """
            {
              "id": "org.openstream.synthetic.resources",
              "version": "1.0.0",
              "name": "Synthetic Resources",
              "types": ["movie"],
              "idPrefixes": ["tt"],
              "resources": [
                { "name": "stream", "types": ["movie"] },
                { "name": "meta", "types": ["movie"], "idPrefixes": ["local:"] },
                "catalog"
              ],
              "catalogs": []
            }
            """.trimIndent(),
        )
        assertTrue(manifest.resourceFor("stream", "movie", "local:42") != null)
        assertTrue(manifest.resourceFor("meta", "movie", "local:42") != null)
        assertNull(manifest.resourceFor("meta", "movie", "tt42"))
        assertTrue(manifest.resourceFor("catalog", "movie", "tt42") != null)
        assertNull(manifest.resourceFor("catalog", "movie", "anything"))
    }

    @Test
    fun `stream URL length is checked after canonicalization`() {
        val raw = "https://addon.example/" + "é".repeat(1_400) + ".m3u8"
        assertTrue(raw.length < AddonLimits.MAX_URL)
        assertNull(AddonUrls.validateStream(raw))
    }

    @Test
    fun `restored missing catalog name uses the same bounded fallback as a fetched manifest`() {
        val longId = "x".repeat(201)
        val snapshot = """
            {"version":1,"addons":[{"url":"https://addon.example/manifest.json","addedAt":0,
              "manifest":{"id":"org.synthetic.long","version":"1","name":"Synthetic",
                "types":["movie"],"resources":[{"name":"catalog","types":[],"idPrefixes":[]}],
                "catalogs":[{"type":"movie","id":"$longId","extras":[]}],
                "behaviorHints":{}}}]}
        """.trimIndent()
        val decoded = AddonJson.decodeEntries(snapshot)
        assertEquals(200, decoded.single().manifest.catalogs.single().name.length)
        assertEquals(decoded, AddonJson.decodeEntries(AddonJson.encodeEntries(decoded)))
        assertEquals(longId, decoded.single().manifest.catalogs.single().id)
    }

    @Test
    fun `canonical manifest URL must fit the length ceiling even when the raw text does not`() {
        val raw = "https://addon.example/" + "é".repeat(1_400) + "/manifest.json"
        assertTrue(raw.length < AddonLimits.MAX_URL)
        val failure = runCatching { AddonUrls.validateManifest(raw) }.exceptionOrNull()
        assertTrue(failure is AddonException)
        assertEquals(AddonFailure.INVALID_URL, (failure as AddonException).failure)
    }

    @Test
    fun `deeply nested JSON is rejected before the recursive parser can exhaust the stack`() {
        val depth = AddonLimits.MAX_JSON_DEPTH + 2
        val nested = "[".repeat(depth) + "0" + "]".repeat(depth)
        val failure = runCatching {
            AddonJson.parseCatalog("""{"metas":[],"ignored":$nested}""")
        }.exceptionOrNull()
        assertTrue(failure is AddonException)
        assertEquals(AddonFailure.TOO_LARGE, (failure as AddonException).failure)
    }

    @Test
    fun `a catalog requiring a filter this app cannot set is marked unsupported`() {
        val manifest = AddonJson.parseManifest(
            """
            {
              "id": "org.openstream.synthetic.filter",
              "version": "1.0.0",
              "name": "Synthetic Filter",
              "types": ["movie"],
              "resources": ["catalog"],
              "catalogs": [
                { "type": "movie", "id": "genre", "extra": [{ "name": "genre", "isRequired": true }] },
                { "type": "movie", "id": "skip", "extra": [{ "name": "skip", "isRequired": true }] }
              ]
            }
            """.trimIndent(),
        )
        assertEquals("genre", manifest.catalogs[0].unsupportedRequiredExtra)
        assertNull(manifest.catalogs[1].unsupportedRequiredExtra)
        assertEquals(
            mapOf("skip" to "0"),
            AddonUrls.catalogExtras(manifest.catalogs[1], search = null, skip = null),
        )
    }

    @Test
    fun `percent-encoded manifest filenames are rejected`() {
        listOf(
            "https://addon.example/setup/%6danifest.json",
            "https://addon.example/setup/manifest%2Ejson",
        ).forEach { raw ->
            val failure = runCatching { AddonUrls.validateManifest(raw) }.exceptionOrNull()
            assertTrue(failure is AddonException)
            assertEquals(AddonFailure.INVALID_URL, (failure as AddonException).failure)
        }
    }

    @Test
    fun `empty path segments in the manifest base are preserved`() {
        val manifest = AddonUrls.validateManifest("https://addon.example/setup//manifest.json")
        assertEquals(
            "/setup//catalog/movie/list.json",
            AddonUrls.resource(manifest, "catalog", "movie", "list").encodedPath,
        )
    }

    @Test
    fun `manifest-level stream request path is the documented shape`() {
        val manifest = "https://addon.example/manifest.json".toHttpUrl()
        assertEquals(
            "/stream/movie/tt1254207.json",
            AddonUrls.resource(manifest, "stream", "movie", "tt1254207").encodedPath,
        )
        assertEquals(
            "/meta/series/tt0108778.json",
            AddonUrls.resource(manifest, "meta", "series", "tt0108778").encodedPath,
        )
    }
}
