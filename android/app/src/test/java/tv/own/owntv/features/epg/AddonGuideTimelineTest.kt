package tv.own.owntv.features.epg

import java.time.Instant
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import tv.own.owntv.core.database.entity.ChannelEntity
import tv.own.owntv.features.addons.AddonChannelFacets
import tv.own.owntv.features.addons.AddonChannelMatch
import tv.own.owntv.features.addons.AddonChannelProvenance
import tv.own.owntv.features.addons.AddonCombinedCollection
import tv.own.owntv.features.addons.AddonCombinedRow
import tv.own.owntv.features.addons.AddonCombinedStatus
import tv.own.owntv.features.addons.AddonGuideGeneration
import tv.own.owntv.features.addons.AddonGuideProgramme
import tv.own.owntv.features.addons.AddonLivePlaylist
import tv.own.owntv.features.addons.AddonPlaylistSnapshot
import tv.own.owntv.features.addons.AddonPresetGuideCache
import tv.own.owntv.features.addons.AddonPresetKey
import tv.own.owntv.features.addons.addonSchedulesFor
import tv.own.owntv.features.addons.guideBindingHash

class AddonGuideTimelineTest {
    @get:Rule val temporary = TemporaryFolder()

    private val now = Instant.parse("2026-12-08T07:30:00Z").toEpochMilli()
    private val windowStart = now - ADDON_GUIDE_WINDOW_PAST_MS
    private val windowEnd = now + ADDON_GUIDE_FORWARD_MS

    @Test fun `known add-on row renders its schedule and an unbound row has no information`() = runBlocking {
        val playlist = playlist(
            row("Guided", mapOf("preset-a" to "Exact.Guided")),
            row("Unknown"),
            row("Other preset", mapOf("preset-b" to "B.Other")),
        )
        var scheduleReads = 0
        var candidates: Map<Long, Map<String, String>> = emptyMap()
        val timeline = checkNotNull(
            loadAddonGuideTimeline(
                profile = 14L,
                query = "",
                windowStart = windowStart,
                windowEnd = windowEnd,
                now = now,
                loadPlaylist = { playlist },
                loadSchedules = { _, wanted, _, _, _ ->
                    scheduleReads++
                    candidates = wanted
                    mapOf(
                        playlist.channels[0].id to listOf(
                            AddonGuideProgramme("Exact.Guided", now - 30 * MIN, now + 30 * MIN, "Synthetic now"),
                            AddonGuideProgramme("Exact.Guided", now + 30 * MIN, now + 60 * MIN, "Synthetic next"),
                        ),
                    )
                },
            ),
        )

        assertEquals(1, scheduleReads)
        // One batch for the whole Guide, not one read per row.
        assertEquals(setOf(playlist.channels[0].id, playlist.channels[2].id), candidates.keys)
        assertEquals(mapOf("preset-a" to "Exact.Guided"), candidates[playlist.channels[0].id])
        assertEquals(listOf("Synthetic now", "Synthetic next"), timeline.programmes(playlist.channels[0]).map { it.title })
        assertTrue(timeline.programmes(playlist.channels[1]).isEmpty())
        assertFalse(timeline.schedules.containsKey(playlist.channels[1].id))
        // No invented EPG id and no provider source id for any cell.
        assertTrue(timeline.programmes(playlist.channels[0]).all { it.sourceId == 0L && it.epgChannelId.isEmpty() && it.id < 0L })
    }

    @Test fun `empty preset result leaves rows honest with no synthetic programme`() = runBlocking {
        val playlist = playlist(row("Guided", mapOf("preset-a" to "Exact.Guided")), row("Unknown"))
        val timeline = checkNotNull(
            loadAddonGuideTimeline(
                profile = 14L,
                query = "",
                windowStart = windowStart,
                windowEnd = windowEnd,
                now = now,
                loadPlaylist = { playlist },
                // The importer may have matched IDs but published nothing in this window.
                loadSchedules = { _, _, _, _, _ -> emptyMap() },
            ),
        )
        assertEquals(2, timeline.channels.size)
        assertTrue(timeline.programmes(playlist.channels[0]).isEmpty())
        assertTrue(timeline.programmes(playlist.channels[1]).isEmpty())
        assertTrue(timeline.schedules.isEmpty())
    }

    @Test fun `a local partial name search puts real listings first without dropping blank editions`() = runBlocking {
        val playlist = playlist(row("Star east"), row("Other"), row("Star HD", mapOf("preset" to "Exact.HD")), row("Star west"))
        val hd = playlist.channels[2]
        val timeline = checkNotNull(loadAddonGuideTimeline(14L, " star ", windowStart, windowEnd, now,
            loadPlaylist = { playlist }, loadSchedules = { _, _, _, _, _ ->
                mapOf(hd.id to listOf(AddonGuideProgramme("Exact.HD", now - MIN, now + MIN, "Airing")))
            }))
        assertEquals(listOf("Star HD", "Star east", "Star west"), timeline.channels.map { it.name })
        assertEquals(setOf(hd.id), timeline.schedules.keys)
    }

    @Test fun `cached guide still lights the same rows after a restart`() = runBlocking {
        val key = AddonPresetKey(14L, "preset-a")
        val claims = setOf("Exact.Guided")
        val hash = guideBindingHash(claims)
        val generation = AddonGuideGeneration(
            "authorization", hash, now,
            listOf(AddonGuideProgramme("Exact.Guided", now - 10 * MIN, now + 50 * MIN, "From disk")),
        )
        val dir = temporary.newFolder()
        assertTrue(AddonPresetGuideCache(dir).replace(key, generation))

        val playlist = playlist(row("Guided", mapOf(key.preset to "Exact.Guided")))
        // A fresh cache instance is the cold-start read: no object state survives except the snapshot.
        val restarted = AddonPresetGuideCache(dir)
        val timeline = checkNotNull(
            loadAddonGuideTimeline(
                profile = 14L,
                query = "",
                windowStart = windowStart,
                windowEnd = windowEnd,
                now = now,
                loadPlaylist = { playlist },
                loadSchedules = { _, candidates, scheduleNow, nextWindow, windowStart ->
                    val stored = checkNotNull(restarted.read(key, "authorization", hash))
                    addonSchedulesFor(candidates, listOf(key.preset), mapOf(key.preset to stored), scheduleNow, nextWindow, windowStart)
                },
            ),
        )
        assertEquals(listOf("From disk"), timeline.programmes(playlist.channels[0]).map { it.title })
    }

    @Test fun `late source re-scope replaces every previous add-on row`() = runBlocking {
        val first = playlist(row("First", mapOf("preset-a" to "A.One")))
        val second = playlist(row("Second", mapOf("preset-a" to "A.Two")))
        val firstTimeline = checkNotNull(timeline(first, "First title"))
        val secondTimeline = checkNotNull(timeline(second, "Second title"))
        val cache = AddonGuideCache()

        cache.replace(firstTimeline)
        assertEquals(listOf("First title"), cache.programmes(first.channels[0]).map { it.title })
        assertTrue(cache.programmes(second.channels[0]).isEmpty())

        // Source switch back to a provider: nothing from the add-on projection answers a later row.
        cache.replace(null)
        assertTrue(cache.programmes(first.channels[0]).isEmpty())

        cache.replace(secondTimeline)
        assertTrue(cache.programmes(first.channels[0]).isEmpty())
        assertEquals(listOf("Second title"), cache.programmes(second.channels[0]).map { it.title })
    }

    @Test fun `channel and query bounds are enforced before any schedule work`() = runBlocking {
        val playlist = playlist(
            row("Alpha one"), row("Alpha two"), row("Beta one"), row("Alpha three"),
        )
        var loads = 0
        val timeline = checkNotNull(
            loadAddonGuideTimeline(
                profile = 14L,
                query = "alpha",
                windowStart = windowStart,
                windowEnd = windowEnd,
                now = now,
                maxChannels = 2,
                loadPlaylist = { playlist },
                loadSchedules = { _, _, _, _, _ -> loads++; emptyMap() },
            ),
        )
        assertEquals(listOf("Alpha one", "Alpha two"), timeline.channels.map { it.name })
        // No bound rows carry a guide binding here, so the reader is not asked at all.
        assertEquals(0, loads)
    }

    @Test fun `guide reader retains programmes that ended inside the requested lookback`() {
        val playlist = playlist(row("Guided", mapOf("preset-a" to "Exact.Guided")))
        val channel = playlist.channels.single()
        val generation = AddonGuideGeneration(
            "authorization", guideBindingHash(setOf("Exact.Guided")), now,
            listOf(AddonGuideProgramme("Exact.Guided", now - 90 * MIN, now - 30 * MIN, "Recently ended")),
        )
        val rows = addonSchedulesFor(
            mapOf(channel.id to mapOf("preset-a" to "Exact.Guided")), listOf("preset-a"),
            mapOf("preset-a" to generation), now, windowEnd - now, windowStart,
        )
        assertEquals(listOf("Recently ended"), rows[channel.id]?.map { it.title })
    }

    @Test fun `expired listing does not outrank a programme that is on air`() {
        val expired = AddonGuideGeneration(
            "authorization-a", guideBindingHash(setOf("A")), now,
            listOf(AddonGuideProgramme("A", now - 90 * MIN, now - 30 * MIN, "Expired")),
        )
        val live = AddonGuideGeneration(
            "authorization-b", guideBindingHash(setOf("B")), now,
            listOf(AddonGuideProgramme("B", now - 10 * MIN, now + 20 * MIN, "On air")),
        )
        val candidates = mapOf(-1L to mapOf("first" to "A", "second" to "B"))
        val generations = mapOf("first" to expired, "second" to live)

        assertEquals(
            listOf("On air"),
            addonSchedulesFor(candidates, listOf("first", "second"), generations, now, 0, windowStart)[-1L]?.map { it.title },
        )
        assertEquals(
            listOf("Expired"),
            addonSchedulesFor(candidates, listOf("first"), generations, now, 0, windowStart)[-1L]?.map { it.title },
        )
    }

    @Test fun `programme mapping clips the window and rejects invalid intervals`() {
        val rows = addonGuideProgrammes(
            1L,
            listOf(
                AddonGuideProgramme("c", now - MIN, now + MIN, "Live now"),
                AddonGuideProgramme("c", now + 10 * MIN, now + 10 * MIN, "Zero length"),
                AddonGuideProgramme("c", windowEnd + MIN, windowEnd + 2 * MIN, "Outside"),
            ),
            windowStart,
            windowEnd,
        )
        assertEquals(listOf("Live now"), rows.map { it.title })
    }

    @Test fun `add-on rows never drive the preview pane`() {
        assertFalse(guideEffectivePreview(addonScope = true, previewEnabled = true, livePreview = true, guidePreview = true))
        assertTrue(guideEffectivePreview(addonScope = false, previewEnabled = true, livePreview = true, guidePreview = true))
        assertFalse(guideEffectivePreview(addonScope = false, previewEnabled = true, livePreview = false, guidePreview = true))
    }

    private suspend fun timeline(playlist: AddonLivePlaylist, title: String): AddonGuideTimeline? =
        loadAddonGuideTimeline(
            profile = 14L,
            query = "",
            windowStart = windowStart,
            windowEnd = windowEnd,
            now = now,
            loadPlaylist = { playlist },
            loadSchedules = { _, _, _, _, _ ->
                mapOf(playlist.channels[0].id to listOf(AddonGuideProgramme("c", now - MIN, now + MIN, title)))
            },
        )

    private fun row(name: String, guide: Map<String, String> = emptyMap()) = name to guide

    private fun playlist(vararg rows: Pair<String, Map<String, String>>): AddonLivePlaylist {
        val provenance = AddonChannelProvenance("install", "tv", "catalog", "tv", "item")
        val channels = rows.mapIndexed { index, (name, _) ->
            ChannelEntity(
                id = -1_000_000L - (name.hashCode().toLong() and 0x7fff_ffffL),
                sourceId = 0L,
                categoryId = null,
                name = name,
                logoUrl = null,
                streamUrl = "",
                epgChannelId = null,
                number = null,
                remoteId = null,
                sortOrder = index,
                providerName = null,
                contentHash = name.hashCode(),
            )
        }
        val facets = rows.mapIndexed { index, (_, guide) ->
            channels[index].id to AddonChannelFacets(guide = guide)
        }.toMap()
        val combined = rows.mapIndexed { index, (name, _) ->
            channels[index].id to AddonCombinedRow(
                name = name,
                matchedBy = AddonChannelMatch.UNIQUE,
                chosen = provenance,
                members = listOf(provenance),
                sources = emptyList(),
            )
        }.toMap()
        val status = AddonCombinedStatus(0, 0, 0, 0, 0, 0, 0, 0, 0)
        val snapshot = AddonPlaylistSnapshot(
            profileId = 14L,
            updatedAtMs = now,
            installBindings = emptyMap(),
            collection = AddonCombinedCollection(emptyList(), status),
        )
        return AddonLivePlaylist(
            snapshot = snapshot,
            rows = combined,
            channels = channels,
            facets = facets,
            dataRelease = 1L,
            topics = channels.associate { it.id to emptySet() },
        )
    }

    private companion object {
        const val MIN = 60_000L
    }
}
