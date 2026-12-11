package tv.own.owntv.features.addons

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class AddonChannelDataTest {
    private val json = """
        {
          "schema":1,"release":1,"registryRevision":"0000000000000000000000000000000000000000","reviewedOn":"2026-12-08",
          "presets":[{"id":"pub-in","name":"India guide","country":"IN","url":"https://example.org/india.xml.gz","website":"https://example.org/"}],
          "channels":[
            {"channel":"Synthetic.in","feed":"HD","country":"IN","languages":["hin","eng"],
             "aliases":["Synthetic 1 Hindi HD","Chaîne synthétique HD"],"guide":{"pub-in":"Case.Sensitive"}}
          ]
        }
    """.trimIndent()

    @Test fun `exact aliases retain language region and edition qualifiers`() {
        val pack = AddonChannelData.parse(json)
        val match = pack.match("synthetic\u00a01   HINDI HD")
        assertEquals("HD", match?.feed)
        assertEquals("IN", match?.country)
        assertEquals(setOf("hin", "eng"), match?.languages)
        assertEquals("Case.Sensitive", match?.guide?.get("pub-in"))
        assertEquals(match, pack.match("Chai\u0302ne synthétique HD"))
        listOf("Synthetic 1", "Synthetic 1 HD", "Synthetic 1 Hindi HD +1",
            "Synthetic 1 Hindi SD", "Synthetic 1 Hindi HD East", "Synthetic 1 Bengali HD").forEach {
            assertNull(it, pack.match(it))
        }
    }

    @Test fun `duplicate aliases or reused source-specific EPG IDs reject the publication`() {
        val collision = json.replace(
            "\"Chaîne synthétique HD\"", "\"synthetic 1 HINDI HD\"",
        )
        assertTrue(runCatching { AddonChannelData.parse(collision) }.isFailure)
        val extraFeed = """
             ,{"channel":"Synthetic.in","feed":"SD","country":"IN","languages":["hin"],
               "aliases":["Synthetic 1 Hindi SD"],"guide":{"pub-in":"Case.Sensitive"}}
        """
        val duplicateGuide = json.substringBeforeLast(']') + extraFeed + "]}"
        val valid = duplicateGuide.replaceFirst("Case.Sensitive", "Another.Feed")
        assertTrue(runCatching { AddonChannelData.parse(duplicateGuide) }.isFailure)
        assertEquals("SD", AddonChannelData.parse(valid).match("Synthetic 1 Hindi SD")?.feed)
    }

    @Test fun `unrecognized pack schema and private or credential carrying presets are rejected`() {
        for (url in listOf("https://127.0.0.1/x", "http://example.org/x",
            "https://name:secret@example.org/x", "https://example.org/x?key=synthetic")) {
            assertTrue(runCatching { AddonChannelData.parse(json.replace("https://example.org/india.xml.gz", url)) }.isFailure)
        }
        assertTrue(runCatching { AddonChannelData.parse(json.replace("\"schema\":1", "\"schema\":9")) }.isFailure)
        assertTrue(runCatching { AddonChannelData.parse(json + " ".repeat(AddonChannelData.MAX_BYTES)) }.isFailure)
    }

    @Test fun `bundled publication is valid and distinguishes programme-feed coverage`() {
        val data = AddonChannelData.parse(File("src/main/assets/openstream/addon-channel-data.json").readText())
        assertEquals(setOf("epg-pw-in", "epgshare-in"), data.presets.map { it.id }.toSet())
        assertEquals("ZeeTamil.in", data.match("Zee Tamil HD")?.channel)
        assertNull(data.match("Zee Tamil HD APAC"))
        assertNull(data.match("France 24"))
        assertEquals(setOf("eng"), data.match("France 24 English HD")?.languages)
        assertEquals("577091", data.match("Zee Tamil HD")?.guide?.get("epg-pw-in"))
        assertNull(data.match("Zee Tamil HD")?.guide?.get("epgshare-in"))
        assertTrue(data.match("Zee Tamil HD")?.publicLogo?.endsWith(".png") == true)
        // Generated public editions are exact, multi-feed brands stay ambiguous, and a
        // generated row never invents a guide binding.
        assertNull(data.match("Aaj Tak"))
        assertEquals(setOf(AddonLiveTopic.NEWS), data.match("Aaj Tak HD")?.categories)
        assertNull(data.match("Aaj Tak HD")?.guide?.takeIf { it.isNotEmpty() })
        assertEquals(setOf("hin"), data.match("Aaj Tak HD")?.languages)
        assertEquals(setOf(AddonLiveTopic.NEWS), data.match("France 24 English HD")?.categories)
        assertNull(data.match("France 24 English HD")?.guide?.takeIf { it.isNotEmpty() })
    }

    @Test fun `reviewed logo references require a known credential-free image origin`() {
        val accepted = "https://jiotvimages.cdn.jio.com/dare_images/images/example.png"
        fun withLogo(url: String) = json.replace("\"feed\":\"HD\"", "\"feed\":\"HD\",\"logo\":\"$url\"")
        assertEquals(accepted, AddonChannelData.parse(withLogo(accepted)).match("Synthetic 1 Hindi HD")?.publicLogo)
        for (url in listOf(
            accepted + "?token=synthetic", accepted + "#fragment",
            accepted.replace("dare_images/images", "other"),
            accepted.replace("jiotvimages.cdn.jio.com", "example.org"),
            accepted.replace("https://", "https://user@"),
            accepted.replace(".png", ".svg"),
        )) {
            assertTrue(runCatching { AddonChannelData.parse(withLogo(url)) }.isFailure)
        }
    }

    @Test fun `public topics never use connector names and verified editions take precedence`() {
        assertEquals(emptySet<AddonLiveTopic>(), AddonLiveTopic.classify(
            null, setOf("Devs Choice", "Live TV", "Sports TV", "Connector – News"), false,
        ))
        assertEquals(setOf(AddonLiveTopic.NEWS, AddonLiveTopic.MUSIC), AddonLiveTopic.classify(
            null, setOf("  NEWS ", "Music", "A provider"), false,
        ))
        val star = AddonFeedMetadata("StarPlus.in", "HD", "IN", setOf("hin"), emptyMap(),
            categories = setOf(AddonLiveTopic.ENTERTAINMENT))
        assertEquals(setOf(AddonLiveTopic.ENTERTAINMENT), AddonLiveTopic.classify(star, setOf("News"), false))
        assertTrue(AddonLiveTopic.classify(star, setOf("News"), true).isEmpty())
        // A verified public edition with no canonical category is honestly Unclassified;
        // an advertised catalogue label is not a genre fact for that edition.
        val uncategorised = star.copy(categories = emptySet(), channel = "Unknown.in")
        assertTrue(AddonLiveTopic.classify(uncategorised, setOf("Music"), false).isEmpty())
        // Event rows never borrow a broadcaster edition's topic, guide or artwork.
        assertTrue(AddonLiveTopic.classify(star, setOf("News"), false, AddonChannelKind.EVENT).isEmpty())
    }

    @Test fun `filters OR within facets AND between them and keep unknown explicit`() {
        val sample = AddonChannelFacets(setOf("Sports", "News"), setOf("IN"), setOf("hin", "eng"))
        val unknown = AddonChannelFacets(setOf("News"))
        val broad = AddonLiveFilters(setOf("Local", "News"), setOf("FR", "IN"), setOf("eng"))
        assertTrue(broad.includes(sample))
        assertFalse(broad.includes(unknown))
        assertFalse(broad.copy(languages = setOf("fra")).includes(sample))
        assertTrue(AddonLiveFilters(countries = setOf(UNKNOWN_FACET)).includes(unknown))
        assertFalse(AddonLiveFilters(countries = setOf(UNKNOWN_FACET)).includes(sample))
        assertTrue(AddonLiveFilters().includes(unknown))
    }

    @Test fun `projection matches offline and does not let conflicting rows acquire metadata`() {
        val pack = AddonChannelData.parse(json)
        val locator = AddonChannelProvenance("example", "tv", "all", "tv", "opaque")
        val group = AddonChannelGroup("Synthetic 1 Hindi HD", AddonChannelKind.TV, AddonChannelMatch.UNIQUE, locator, listOf(locator))
        val status = AddonCombinedStatus(1, 0, 0, 0, 0, 0, 0, 1, 1)
        val original = AddonPlaylistSnapshot(8, 100, emptyMap(), AddonCombinedCollection(listOf(group), status))
        val projected = AddonLivePlaylist.project(original, emptyList(), pack)
        val row = projected.channels.single()
        assertEquals(setOf("IN"), projected.facets.getValue(row.id).countries)
        assertNull(row.epgChannelId)
        assertEquals("", row.streamUrl)
        val conflicting = original.copy(collection = AddonCombinedCollection(listOf(group.copy(conflicted = true)), status))
        val result = AddonLivePlaylist.project(conflicting, emptyList(), pack)
        assertEquals(row.id, result.channels.single().id)
        assertTrue(result.facets.getValue(row.id).guide.isEmpty())
        assertEquals(setOf(UNKNOWN_FACET), result.options().countries)
        assertEquals(setOf(AddonLiveTopic.UNCLASSIFIED), projected.topicOptions())
        assertEquals(listOf(row), projected.filtered("synthetic", AddonLiveFilters(), AddonLiveTopic.UNCLASSIFIED))
        assertTrue(projected.filtered("synthetic", AddonLiveFilters(), AddonLiveTopic.NEWS).isEmpty())
    }

    @Test fun `guide join requires an activated source and exact case-sensitive XMLTV ID`() {
        val now = 500L
        val matches = addonSchedulesFor(
            mapOf(-15L to mapOf("picked" to "Specific.1"), -16L to emptyMap()),
            listOf("unapproved", "picked"),
            mapOf(
                "unapproved" to guide(programme("Specific.1", 400L, 700L, "Wrong source")),
                "picked" to guide(
                    programme("specific.1", 400L, 700L, "Wrong ID"),
                    programme("Specific.1", 400L, now, "Just expired"),
                    programme("Specific.1", now, 650L, "Matching"),
                    programme("Specific.1", 650L, 900L, "Later"),
                ),
            ),
            now, nextWindowMs = 500L,
        )
        val entries = matches.getValue(-15L)
        assertEquals(setOf(-15L), matches.keys)
        assertEquals("Matching", entries.addonNowNext(now)?.now?.title)
        assertEquals("Later", entries.addonNowNext(now)?.next?.title)
        assertNull(entries.addonNowNext(900L))
    }

    @Test fun `priority is tried only among approved guide sources with data`() {
        val now = 500L
        val keys = mapOf("first" to "Specific.1", "second" to "Specific.1")
        val top = guide(programme("Specific.1", 510L, 600L, "Gap"))
        val later = guide(programme("Specific.1", 400L, 600L, "Airing"))
        val result = addonSchedulesFor(mapOf(-15L to keys), listOf("first", "second"),
            mapOf("first" to top, "second" to later), now, nextWindowMs = 500L)
        assertEquals("Airing", result[-15L]?.addonNowNext(now)?.now?.title)
    }

    @Test fun `only bounded HTTPS catalogue artwork is eligible for volatile Live display`() {
        assertNull(addonLiveArtwork("http://example.org/logo.png", "https://example.org/a?token=synthetic"))
        assertEquals("https://example.org/poster.png", addonLiveArtwork(null, "https://example.org/poster.png"))
        assertNull(addonLiveArtwork("https://user@example.org/logo.png"))
    }

    @Test fun `schema two carries public provenance canonical categories and ISO 639-3 only`() {
        val source = """
            "source":{"name":"iptv-org/database","revision":"0000000000000000000000000000000000000000",
            "license":"Unlicense","channelsSha256":"${"0".repeat(64)}","feedsSha256":"${"1".repeat(64)}"}
        """.trimIndent()
        val packJson = json
            .replace("\"schema\":1", "\"schema\":2")
            .replace("\"reviewedOn\"", "$source,\"reviewedOn\"")
            .replace("\"languages\":[\"hin\",\"eng\"]", "\"languages\":[\"hin\"],\"categories\":[\"news\",\"business\"]")
        val pack = AddonChannelData.parse(packJson)
        assertEquals(setOf(AddonLiveTopic.NEWS, AddonLiveTopic.BUSINESS),
            pack.match("Synthetic 1 Hindi HD")?.categories)
        // Schema 1 stays readable for the previously stored last-good pack.
        assertTrue(AddonChannelData.parse(json).match("Synthetic 1 Hindi HD")?.categories?.isEmpty() == true)
        assertTrue(runCatching { AddonChannelData.parse(packJson.replace("[\"news\",\"business\"]", "[\"general\"]")) }.isFailure)
        assertTrue(runCatching { AddonChannelData.parse(packJson.replace("\"hin\"", "\"fre\"")) }.isFailure)
        assertTrue(runCatching { AddonChannelData.parse(packJson.replace("\"hin\"", "\"und\"")) }.isFailure)
        assertTrue(runCatching { AddonChannelData.parse(packJson.replace(source, "")) }.isFailure)
        assertTrue(runCatching { AddonChannelData.parse(packJson.replace("\"license\":\"Unlicense\"", "\"license\":\"Unknown\"")) }.isFailure)
    }

    @Test fun `malformed or stale local packs fall back to the bundled seed`() {
        val seed = AddonChannelData.parse(json.replace("\"release\":1", "\"release\":2"))
        assertNull(decodeAddonChannelData("{not json".toByteArray(Charsets.UTF_8)))
        assertNull(decodeAddonChannelData(ByteArray(AddonChannelData.MAX_BYTES + 1)))
        assertNull(decodeAddonChannelData(byteArrayOf(0x1f, 0x8b.toByte(), 0, 0)))
        assertSame(seed, lastGoodAddonChannelData(seed, null))
        // A cached pack at the same or an older release never displaces the seed.
        assertSame(seed, lastGoodAddonChannelData(seed, AddonChannelData.parse(json)))
        assertSame(seed, lastGoodAddonChannelData(
            seed, AddonChannelData.parse(json.replace("\"release\":1", "\"release\":2")),
        ))
        val higher = AddonChannelData.parse(json.replace("\"release\":1", "\"release\":3"))
        assertEquals(3L, lastGoodAddonChannelData(seed, higher).release)
    }

    @Test fun `gzip framed packs are inflated within the same byte ceiling`() {
        val gzip = java.io.ByteArrayOutputStream().also { sink ->
            java.util.zip.GZIPOutputStream(sink).use { it.write(json.toByteArray(Charsets.UTF_8)) }
        }.toByteArray()
        assertEquals("HD", AddonChannelData.parse(gzip).match("Synthetic 1 Hindi HD")?.feed)
        val bomb = java.io.ByteArrayOutputStream().also { sink ->
            java.util.zip.GZIPOutputStream(sink).use { it.write(ByteArray(AddonChannelData.MAX_BYTES + 1) { ' '.code.toByte() }) }
        }.toByteArray()
        assertTrue(runCatching { AddonChannelData.parse(bomb) }.isFailure)
        assertTrue(runCatching { AddonChannelData.parse(ByteArray(AddonChannelData.MAX_BYTES + 1)) }.isFailure)
    }

    @Test fun `event rows stay playable but never inherit broadcaster metadata`() {
        val pack = AddonChannelData.parse(json)
        val locator = AddonChannelProvenance("example", "tv", "all", "tv", "opaque")
        val group = AddonChannelGroup("Synthetic 1 Hindi HD", AddonChannelKind.EVENT,
            AddonChannelMatch.UNIQUE, locator, listOf(locator))
        val status = AddonCombinedStatus(1, 0, 0, 0, 0, 0, 0, 1, 1)
        val snapshot = AddonPlaylistSnapshot(8, 100, emptyMap(), AddonCombinedCollection(listOf(group), status))
        val projected = AddonLivePlaylist.project(snapshot, emptyList(), pack)
        val row = projected.channels.single()
        assertEquals("", row.streamUrl)
        assertNull(row.logoUrl)
        assertTrue(projected.facets.getValue(row.id).languages.isEmpty())
        assertTrue(projected.facets.getValue(row.id).guide.isEmpty())
        assertEquals(setOf(UNKNOWN_FACET), projected.options().languages)
        assertEquals(setOf(AddonLiveTopic.UNCLASSIFIED), projected.topicOptions())
        assertEquals(listOf(row), projected.filtered("synthetic", AddonLiveFilters(), AddonLiveTopic.UNCLASSIFIED))
    }

    private fun programme(key: String, start: Long, stop: Long, title: String) =
        AddonGuideProgramme(key, start, stop, title)

    private fun guide(vararg programmes: AddonGuideProgramme) =
        AddonGuideGeneration("test-consent", guideBindingHash(setOf("Specific.1")), 123L, programmes.toList())
}
