package tv.own.owntv.features.addons

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.HttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Offline, deterministic tests for the combined add-on channel collection at its integration seam:
 * a synthetic [AddonSource] serving several installed manifests. No real endpoint, stream URL or
 * credential appears anywhere in this file; every id and name is a synthetic fixture.
 */
class AddonCombinedChannelsTest {

    private class Call(val installId: String, val catalogId: String, val skip: Int?) {
        override fun toString(): String = "Call($installId, $catalogId, skip=$skip)"
    }

    private class FakeSource : AddonSource {
        val calls = mutableListOf<Call>()
        val failInstalls = mutableSetOf<String>()
        val gates = mutableMapOf<String, CompletableDeferred<Unit>>()
        val requestStarted = mutableMapOf<String, CompletableDeferred<Unit>>()
        var pagesFor: (installId: String, catalogId: String, skip: Int?) -> List<AddonMetaPreview> =
            { _, _, _ -> emptyList() }

        override suspend fun fetchManifest(url: HttpUrl): AddonManifest =
            throw UnsupportedOperationException()

        override suspend fun fetchCatalog(
            entry: AddonEntry,
            catalog: AddonCatalog,
            search: String?,
            skip: Int?,
            genre: String?,
        ): List<AddonMetaPreview> {
            requestStarted[entry.manifest.id]?.complete(Unit)
            gates[entry.manifest.id]?.await()
            calls += Call(entry.manifest.id, catalog.id, skip)
            if (entry.manifest.id in failInstalls) throw AddonException(AddonFailure.NETWORK)
            return pagesFor(entry.manifest.id, catalog.id, skip)
        }

        override suspend fun fetchMeta(entry: AddonEntry, type: String, id: String): AddonMeta? =
            throw UnsupportedOperationException()

        override suspend fun fetchStreams(entry: AddonEntry, type: String, id: String): List<AddonStream> =
            throw UnsupportedOperationException()
    }

    private fun preview(id: String, name: String, type: String = "tv"): AddonMetaPreview =
        AddonMetaPreview(id, type, name, null, null, null, null, emptyList())

    private fun bridgeManifest(
        id: String,
        name: String,
        catalogs: List<AddonCatalog>,
    ): AddonManifest = AddonManifest(
        id = id,
        version = "1.0.0",
        name = name,
        description = null,
        types = listOf("tv"),
        resources = listOf(
            AddonResource("catalog", listOf("tv", "other"), listOf("cnc:")),
            AddonResource("meta", listOf("tv", "other"), listOf("cnc:")),
            AddonResource("stream", listOf("tv", "other"), listOf("cnc:")),
        ),
        catalogs = catalogs,
        logo = null,
        background = null,
        behaviorHints = AddonBehaviorHints(),
    )

    private fun tvCatalog(
        id: String,
        skip: Boolean = true,
        requiredSearch: Boolean = false,
        requiredGenre: Boolean = false,
    ): AddonCatalog = AddonCatalog(
        type = "tv",
        id = id,
        name = id,
        extras = buildList {
            if (skip) add(AddonExtra("skip", isRequired = false, options = emptyList()))
            if (requiredSearch) add(AddonExtra("search", isRequired = true, options = emptyList()))
            if (requiredGenre) add(AddonExtra("genre", isRequired = true, options = listOf("News")))
        },
    )

    private fun entry(url: String, manifest: AddonManifest): AddonEntry =
        AddonEntry(url = url, manifest = manifest, addedAtEpochMillis = 0L)

    private fun bridgeEntry(profile: String, manifest: AddonManifest): AddonEntry =
        entry("https://bridge.example/u/$profile/manifest.json", manifest)

    @Test
    fun `three installs collect into one combined list with an honest complete status`() = runBlocking {
        val source = FakeSource()
        source.pagesFor = { installId, _, skip ->
            if (skip != null) {
                emptyList()
            } else {
                when (installId) {
                    "install.a" -> listOf(preview("cnc:one", "France 24"))
                    "install.b" -> listOf(preview("cnc:one", "France 24"))
                    else -> listOf(preview("cnc:two", "Star Sports 1"))
                }
            }
        }
        val entries = listOf(
            bridgeEntry("profile-a", bridgeManifest("install.a", "Source A", listOf(tvCatalog("tv.all")))),
            bridgeEntry("profile-b", bridgeManifest("install.b", "Source B", listOf(tvCatalog("tv.all")))),
            bridgeEntry("profile-c", bridgeManifest("install.c", "Source C", listOf(tvCatalog("tv.all")))),
        )
        val result = collectCombinedChannels(source, entries)
        assertEquals(2, result.groups.size)
        val merged = result.groups.single { it.name == "France 24" }
        assertEquals(AddonChannelMatch.SOURCE_IDENTITY, merged.matchedBy)
        assertEquals(2, merged.members.size)
        assertEquals("install.a", merged.provenance.installId)
        val solo = result.groups.single { it.name == "Star Sports 1" }
        assertEquals(AddonChannelMatch.UNIQUE, solo.matchedBy)
        assertEquals(
            AddonCombinedStatus(complete = 3, unpageable = 0, capped = 0, failed = 0, routeLimited = 0,
                searchOnly = 0, unsupported = 0, contributingInstalls = 3, installedWithTv = 3),
            result.status,
        )
        assertTrue(result.status.isComplete)
        // Each catalogue was paged to its observable end: a first page then an empty one.
        assertEquals(
            listOf(null, 1, null, 1, null, 1),
            source.calls.sortedBy { it.installId }.map { it.skip },
        )
    }

    @Test
    fun `process keeps exact install catalog and item IDs in the cached playback locator`() = runBlocking {
        val installId = "install.a "
        val catalogId = " tv.all"
        val itemId = "cnc:exact "
        val installed = bridgeEntry("profile-a", bridgeManifest(installId, "A", listOf(tvCatalog(catalogId))))
        val source = FakeSource().apply {
            pagesFor = { _, _, skip -> if (skip == null) listOf(preview(itemId, "Exact source")) else emptyList() }
        }
        val processed = collectCombinedChannels(source, listOf(installed), processAll = true)
        val snapshot = AddonPlaylistSnapshot(7, 1234, addonPlaylistBindings(listOf(installed)), processed)
        val read = AddonPlaylistCacheCodec.decode(AddonPlaylistCacheCodec.encode(snapshot))
        assertEquals(setOf(installId), read.installBindings.keys)
        val projection = AddonLivePlaylist.project(read, listOf(installed))
        val choice = projection.rows.values.single().sources.single()
        assertEquals(installId, choice.provenance.installId)
        assertEquals(catalogId, choice.provenance.catalogId)
        assertEquals(itemId, choice.itemId)
    }

    @Test
    fun `process excludes unresolvable routes before dedupe but keeps an eligible alternative`() = runBlocking {
        val manifest = bridgeManifest("install.a", "A", listOf(tvCatalog("tv.all")))
        val entries = listOf(
            bridgeEntry("a", manifest.copy(resources = manifest.resources.filterNot { it.name == "stream" })),
            bridgeEntry("b", manifest.copy(id = "install.b", resources = listOf(
                AddonResource("stream", listOf("tv"), listOf("cnc:eligible")),
            ))),
        )
        val source = FakeSource().apply {
            pagesFor = { _, _, skip -> when (skip) {
                null -> listOf(preview("cnc:unsupported", "No route"))
                1 -> listOf(preview("cnc:eligible", "Has a route"))
                else -> emptyList()
            } }
        }
        val result = collectCombinedChannels(source, entries, processAll = true)
        val row = result.groups.single()
        assertEquals("Has a route", row.name)
        assertEquals(listOf("install.b"), row.members.map { it.installId })
        assertEquals(2, result.status.routeLimited)
        assertFalse(result.status.isComplete)
        // FakeSource rejects every stream fetch: this check must remain metadata-only.
    }

    @Test
    fun `same-Bridge rows with divergent names stay separate`() = runBlocking {
        val source = FakeSource()
        source.pagesFor = { installId, _, skip ->
            if (skip != null) {
                emptyList()
            } else {
                listOf(
                    preview(
                        id = "cnc:one",
                        name = if (installId == "install.a") "France 24" else "France 24 English",
                    ),
                )
            }
        }
        val entries = listOf(
            bridgeEntry("profile-a", bridgeManifest("install.a", "Source A", listOf(tvCatalog("tv.all")))),
            bridgeEntry("profile-b", bridgeManifest("install.b", "Source B", listOf(tvCatalog("tv.all")))),
        )
        val result = collectCombinedChannels(source, entries)
        assertEquals(2, result.groups.size)
        assertTrue(result.groups.all { it.matchedBy == AddonChannelMatch.UNIQUE })
        assertTrue(result.groups.all { it.members.size == 1 })
    }

    @Test
    fun `rows from different origins or without the family id stay separate`() = runBlocking {
        val source = FakeSource()
        source.pagesFor = { installId, _, skip ->
            if (skip != null) {
                emptyList()
            } else {
                when (installId) {
                    "install.same" -> listOf(preview("cnc:one", "France 24"))
                    "install.otherorigin" -> listOf(preview("cnc:one", "France 24"))
                    else -> listOf(preview("plain:one", "France 24"))
                }
            }
        }
        val entries = listOf(
            bridgeEntry("profile-a", bridgeManifest("install.same", "Same origin", listOf(tvCatalog("tv.all")))),
            entry(
                "https://other.example/u/profile-b/manifest.json",
                bridgeManifest("install.otherorigin", "Other origin", listOf(tvCatalog("tv.all"))),
            ),
            // Same origin but its ids do not use the family prefix, so no token is verified.
            bridgeEntry("profile-c", bridgeManifest("install.plain", "Plain ids", listOf(tvCatalog("tv.all"))).let { m ->
                m.copy(resources = m.resources.map { it.copy(idPrefixes = listOf("plain:")) })
            }),
        )
        val result = collectCombinedChannels(source, entries)
        assertEquals(3, result.groups.size)
        assertTrue(result.groups.all { it.members.size == 1 })
    }

    @Test
    fun `one install listing an item in two catalogues collapses to one channel`() = runBlocking {
        val source = FakeSource()
        source.pagesFor = { installId, catalogId, skip ->
            if (skip != null) {
                emptyList()
            } else {
                when (catalogId) {
                    "tv.all" -> listOf(preview("cnc:one", "France 24"))
                    "tv.news" -> listOf(preview("cnc:one", "France 24"))
                    else -> emptyList()
                }
            }
        }
        val entries = listOf(
            bridgeEntry(
                "profile-a",
                bridgeManifest("install.a", "Source A", listOf(tvCatalog("tv.all"), tvCatalog("tv.news"))),
            ),
        )
        val result = collectCombinedChannels(source, entries)
        assertEquals(1, result.groups.size)
        val group = result.groups.single()
        assertEquals(2, group.members.size)
        assertEquals(AddonChannelMatch.UNIQUE, group.matchedBy)
        // The chosen row is the deterministic provenance minimum, whichever order pages arrived in.
        assertEquals("tv.all", group.provenance.catalogId)
    }

    @Test
    fun `other-typed rows keep their original request route verbatim`() = runBlocking {
        val source = FakeSource()
        source.pagesFor = { installId, catalogId, skip ->
            if (skip != null) {
                emptyList()
            } else if (installId == "install.other") {
                listOf(preview("cnc:one", "France 24", type = "other"))
            } else {
                listOf(preview("cnc:one", "France 24", type = "tv"))
            }
        }
        val entries = listOf(
            bridgeEntry("profile-a", bridgeManifest("install.tv", "TV route", listOf(tvCatalog("tv.all")))),
            bridgeEntry("profile-b", bridgeManifest("install.other", "Other route", listOf(tvCatalog("tv.all")))),
        )
        val result = collectCombinedChannels(source, entries)
        // The two rows share an opaque id but not an original item route type, so they stay separate
        // and each group preserves the route it was read from.
        assertEquals(2, result.groups.size)
        assertEquals("other", result.groups.single { it.provenance.installId == "install.other" }.provenance.itemType)
        assertEquals("tv", result.groups.single { it.provenance.installId == "install.tv" }.provenance.itemType)
    }

    @Test
    fun `a source that ignores skip is read once more and reported unpageable`() = runBlocking {
        val source = FakeSource()
        val bulk = (0 until 150).map { preview("cnc:bulk:$it", "Bulk $it") }
        val small = (0 until 30).map { preview("cnc:small:$it", "Small $it") }
        source.pagesFor = { installId, _, skip ->
            when (installId) {
                // Pages properly in bounded pages, ending with a short page.
                "install.paged" -> when {
                    skip == null -> small.take(20)
                    skip == 20 -> small.drop(20)
                    else -> emptyList()
                }
                // Returns its whole set no matter what skip is sent.
                else -> bulk
            }
        }
        val entries = listOf(
            bridgeEntry("profile-a", bridgeManifest("install.paged", "Paged", listOf(tvCatalog("tv.all")))),
            bridgeEntry("profile-b", bridgeManifest("install.bulk", "Bulk", listOf(tvCatalog("tv.all")))),
        )
        val result = collectCombinedChannels(source, entries)
        assertTrue(result.status.isComplete.not())
        assertEquals(1, result.status.complete)
        assertEquals(1, result.status.unpageable)
        // The ignoring source was asked once more, then stopped on the repeated fingerprint.
        assertEquals(listOf(null, 150, null, 20, 30), source.calls.sortedBy { it.installId }.map { it.skip })
        assertEquals(150 + 30, result.groups.size)
    }

    @Test
    fun `a nonempty final advertised page is not proof of catalogue exhaustion`() = runBlocking {
        val source = FakeSource()
        source.pagesFor = { _, _, skip ->
            val id = skip ?: 0
            listOf(preview("cnc:step:$id", "Scheduled $id"))
        }
        val catalog = tvCatalog("tv.all").copy(extras = listOf(AddonExtra("skip", false, listOf("0", "50", "200"))))
        val entries = listOf(bridgeEntry("profile-a", bridgeManifest("install.paged", "Paged", listOf(catalog))))
        val result = collectCombinedChannels(source, entries)
        assertEquals(listOf(null, 50, 200), source.calls.map { it.skip })
        assertEquals(3, result.groups.size)
        assertEquals(1, result.status.unpageable)
        assertFalse(result.status.isComplete)
    }

    @Test
    fun `mixed-type pages advance by the raw page length and miss no TV rows`() = runBlocking {
        val source = FakeSource()
        source.pagesFor = { _, _, skip ->
            when (skip) {
                null -> listOf(
                    preview("cnc:tv:a", "TV A"),
                    preview("m:movie:1", "Movie", type = "movie"),
                    preview("cnc:tv:b", "TV B"),
                    preview("m:movie:2", "Movie", type = "movie"),
                )
                4 -> listOf(preview("cnc:tv:c", "TV C"), preview("cnc:tv:d", "TV D"))
                else -> emptyList()
            }
        }
        val entries = listOf(
            bridgeEntry("profile-a", bridgeManifest("install.a", "Source A", listOf(tvCatalog("tv.all")))),
        )
        val result = collectCombinedChannels(source, entries)
        assertEquals(4, result.groups.size)
        assertTrue(result.groups.all { it.name.startsWith("TV ") })
        assertEquals(1, result.status.complete)
        assertTrue(result.status.isComplete)
        // skip advanced by the raw page length (4), not the TV-filtered count (2), so the third
        // page was reachable instead of skipping over rows c and d.
        assertEquals(listOf(null, 4, 6), source.calls.map { it.skip })
    }

    @Test
    fun `a page of only unsupported rows is not a completion`() = runBlocking {
        val source = FakeSource()
        source.pagesFor = { _, _, skip ->
            when (skip) {
                null -> listOf(preview("m:movie:1", "Movie", type = "movie"), preview("m:movie:2", "Movie", type = "movie"))
                2 -> listOf(preview("cnc:tv:one", "TV One"))
                else -> emptyList()
            }
        }
        val entries = listOf(
            bridgeEntry("profile-a", bridgeManifest("install.a", "Source A", listOf(tvCatalog("tv.all")))),
        )
        val result = collectCombinedChannels(source, entries)
        assertEquals(1, result.groups.size)
        assertEquals("TV One", result.groups.single().name)
        assertEquals(1, result.status.complete)
        assertTrue(result.status.isComplete)
        assertEquals(listOf(null, 2, 3), source.calls.map { it.skip })
    }

    @Test
    fun `invalid rows do not end a catalogue`() = runBlocking {
        val source = FakeSource()
        source.pagesFor = { _, _, skip ->
            when (skip) {
                null -> listOf(preview("cnc:bad\u0007id", "Broken Row"))
                1 -> listOf(preview("cnc:tv:one", "TV One"))
                else -> emptyList()
            }
        }
        val entries = listOf(
            bridgeEntry("profile-a", bridgeManifest("install.a", "Source A", listOf(tvCatalog("tv.all")))),
        )
        val result = collectCombinedChannels(source, entries)
        // The unusable first page was not mistaken for the catalogue's end: the valid TV row on
        // the next page is still collected.
        assertEquals(1, result.groups.size)
        assertEquals("TV One", result.groups.single().name)
        assertEquals(1, result.status.routeLimited)
        assertFalse(result.status.isComplete)
        assertEquals(listOf(null, 1, 2), source.calls.map { it.skip })
    }

    @Test
    fun `excluded catalogues keep a mixed install's status partial`() = runBlocking {
        val source = FakeSource()
        source.pagesFor = { _, _, skip ->
            if (skip != null) {
                emptyList()
            } else {
                listOf(preview("cnc:one", "France 24"))
            }
        }
        val entries = listOf(
            bridgeEntry(
                "profile-a",
                bridgeManifest(
                    "install.a",
                    "Source A",
                    listOf(
                        tvCatalog("tv.all"),
                        tvCatalog("tv.find", skip = false, requiredSearch = true),
                    ),
                ),
            ),
        )
        val result = collectCombinedChannels(source, entries)
        // The install's readable catalogue completed, but its search-only catalogue is counted
        // too, so the list is honestly partial and the excluded catalogue is not silent.
        assertEquals(1, result.groups.size)
        assertEquals(1, result.status.complete)
        assertEquals(1, result.status.searchOnly)
        assertFalse(result.status.isComplete)
        assertTrue(source.calls.none { it.catalogId == "tv.find" })
    }

    @Test
    fun `long Bridge ids collect, merge across three installs and keep their exact route`() = runBlocking {
        val longId = "cnc:" + "A".repeat(3_656)
        val source = FakeSource()
        source.pagesFor = { _, _, skip ->
            if (skip != null) {
                emptyList()
            } else {
                listOf(preview(longId, "France 24"))
            }
        }
        val entries = listOf(
            bridgeEntry("profile-a", bridgeManifest("install.a", "Source A", listOf(tvCatalog("tv.all")))),
            bridgeEntry("profile-b", bridgeManifest("install.b", "Source B", listOf(tvCatalog("tv.all")))),
            bridgeEntry("profile-c", bridgeManifest("install.c", "Source C", listOf(tvCatalog("tv.all")))),
        )
        val result = collectCombinedChannels(source, entries)
        // One row for one channel: the identical opaque id, name and verified deployment merged the
        // three installs' copies, and every kept row passed the route preflight.
        assertEquals(1, result.groups.size)
        val group = result.groups.single()
        assertEquals(AddonChannelMatch.SOURCE_IDENTITY, group.matchedBy)
        assertEquals(3, group.members.size)
        assertEquals(longId, group.provenance.itemId)
        assertTrue(result.status.isComplete)
        assertEquals(3, result.status.complete)
    }

    @Test
    fun `rows whose route cannot be built are dropped and keep the source partial`() = runBlocking {
        val longId = "cnc:" + "A".repeat(3_656)
        val overEncoded = "cnc:" + "#".repeat(3_836)
        val source = FakeSource()
        source.pagesFor = { installId, _, skip ->
            if (skip != null) {
                emptyList()
            } else if (installId == "install.a") {
                // One keepable row, one over-encoded id and one traversal id: the latter two have
                // no buildable route and must never reach the combined list.
                listOf(
                    preview(longId, "France 24"),
                    preview(overEncoded, "Over Encoded"),
                    preview(".", "Traversal"),
                )
            } else {
                listOf(preview(longId, "France 24"))
            }
        }
        val entries = listOf(
            bridgeEntry("profile-a", bridgeManifest("install.a", "Source A", listOf(tvCatalog("tv.all")))),
            entry(
                // A base path deep enough that even a valid long id's stream route exceeds the
                // URL ceiling, so the whole row is dropped for this install.
                "https://bridge.example/u/" + "p".repeat(600) + "/manifest.json",
                bridgeManifest("install.deep", "Deep Base", listOf(tvCatalog("tv.all"))),
            ),
        )
        val result = collectCombinedChannels(source, entries)
        // Only the keepable row survived, from the install whose route fits; neither install may
        // claim completeness after dropping eligible rows.
        assertEquals(1, result.groups.size)
        assertEquals(longId, result.groups.single().provenance.itemId)
        assertEquals("install.a", result.groups.single().provenance.installId)
        assertEquals(0, result.status.complete)
        assertEquals(2, result.status.routeLimited)
        assertFalse(result.status.isComplete)
    }

    @Test
    fun `shared catalogues of one deployment are read before unique ones`() = runBlocking {
        val source = FakeSource()
        source.pagesFor = { _, catalogId, skip ->
            if (skip != null) {
                emptyList()
            } else {
                when (catalogId) {
                    // The shared catalogue carries the channel both installs publish; the unique
                    // catalogues (whose ids sort before it) carry install-only rows.
                    "tv.zzz" -> listOf(preview("cnc:one", "France 24"))
                    "tv.aaa" -> listOf(preview("cnc:a:one", "A One"))
                    "tv.bbb" -> listOf(preview("cnc:a:two", "A Two"))
                    "tv.ccc" -> listOf(preview("cnc:a:three", "A Three"))
                    else -> listOf(preview("cnc:b:one", "B One"))
                }
            }
        }
        val entries = listOf(
            bridgeEntry(
                "profile-a",
                bridgeManifest(
                    "install.a",
                    "Source A",
                    // Five enumerable catalogues: three unique ids sort before the shared one, so a
                    // plain id order would drop the shared catalogue at the per-install cap.
                    listOf(
                        tvCatalog("tv.aaa"),
                        tvCatalog("tv.bbb"),
                        tvCatalog("tv.ccc"),
                        tvCatalog("tv.ddd"),
                        tvCatalog("tv.zzz"),
                    ),
                ),
            ),
            bridgeEntry(
                "profile-b",
                bridgeManifest("install.b", "Source B", listOf(tvCatalog("tv.zzz"))),
            ),
        )
        val result = collectCombinedChannels(source, entries)
        // The shared catalogue was read first for both installs (interleaved), then the unique
        // ones; the fifth unique catalogue was dropped at the cap instead of the shared one.
        assertEquals(
            listOf(
                "install.a" to "tv.zzz",
                "install.b" to "tv.zzz",
                "install.a" to "tv.aaa",
                "install.a" to "tv.bbb",
                "install.a" to "tv.ccc",
            ),
            source.calls.filter { it.skip == null }.map { it.installId to it.catalogId },
        )
        assertTrue(source.calls.none { it.catalogId == "tv.ddd" })
        // The shared channel merged across the two installs of the deployment.
        assertEquals(AddonChannelMatch.SOURCE_IDENTITY, result.groups.single { it.name == "France 24" }.matchedBy)
        assertEquals(4, result.groups.size)
        assertEquals(1, result.status.capped)
        assertFalse(result.status.isComplete)
    }

    @Test
    fun `a reordered duplicate page ends the read unpageable`() = runBlocking {
        val source = FakeSource()
        val page = (0 until 40).map { preview("cnc:row:$it", "Row $it") }
        source.pagesFor = { _, _, skip -> if (skip == null) page else page.reversed() }
        val entries = listOf(
            bridgeEntry("profile-a", bridgeManifest("install.a", "Source A", listOf(tvCatalog("tv.all")))),
        )
        val result = collectCombinedChannels(source, entries)
        assertEquals(40, result.groups.size)
        assertEquals(1, result.status.unpageable)
        assertFalse(result.status.isComplete)
    }

    @Test
    fun `the candidate budget water-fills across installs and caps a bulk source`() = runBlocking {
        val source = FakeSource()
        val bulkA = (0 until 1_694).map { preview("cnc:a:$it", "A $it") }
        val bulkB = (0 until 900).map { preview("cnc:b:$it", "B $it") }
        source.pagesFor = { installId, _, _ ->
            if (installId == "install.a") bulkA else bulkB
        }
        val entries = listOf(
            bridgeEntry("profile-a", bridgeManifest("install.a", "Source A", listOf(tvCatalog("tv.all")))),
            bridgeEntry("profile-b", bridgeManifest("install.b", "Source B", listOf(tvCatalog("tv.all")))),
        )
        val result = collectCombinedChannels(source, entries)
        // The quick preview keeps its original bound, independent of the Process action.
        assertEquals(AddonCombinedLimits.QUICK_CANDIDATES, result.groups.size)
        assertEquals(2, result.status.capped)
        assertFalse(result.status.isComplete)
        // Both installs progressed: every group carries provenance, and both installs are present.
        val installIds = result.groups.flatMap { it.members }.map { it.installId }.toSet()
        assertEquals(setOf("install.a", "install.b"), installIds)
        // Each bulk source was read once: the budget stopped it before a second page.
        assertEquals(listOf(null, null), source.calls.sortedBy { it.installId }.map { it.skip })
    }

    @Test
    fun `Process reads bulk channels and additional catalogues with shared alternates`() = runBlocking {
        val source = FakeSource()
        val bulk = (0 until 1_694).map { preview("cnc:item$it", "Channel $it") }
        val catalogs = (0 until 7).map { tvCatalog("tv.catalog$it") }
        source.pagesFor = { installId, catalogId, skip ->
            when {
                skip != null -> emptyList()
                catalogId == catalogs.first().id -> bulk
                else -> listOf(preview("cnc:$installId:$catalogId", "Other $installId $catalogId"))
            }
        }
        val entries = (1..3).map { i ->
            bridgeEntry("profile-$i", bridgeManifest("install.$i", "Source $i", catalogs))
        }
        val progress = mutableListOf<AddonProcessProgress>()
        val result = collectCombinedChannels(source, entries, processAll = true, onProgress = progress::add)
        assertEquals(1_694 + 18, result.groups.size)
        val shared = result.groups.filter { it.members.size == 3 }
        assertEquals(1_694, shared.size)
        assertEquals(3, result.status.contributingInstalls)
        assertTrue(result.status.isComplete)
        assertEquals(AddonProcessProgress(0, 21), progress.first())
        assertEquals(AddonProcessProgress(21, 21), progress.last())
        assertEquals(21, source.calls.count { it.skip == null })
        assertEquals(listOf("install.1", "install.2", "install.3"), source.calls.filter { it.skip == null }.take(3).map { it.installId })
    }

    @Test
    fun `required-search and unsupported-filter sources contribute nothing and are counted`() = runBlocking {
        val source = FakeSource()
        source.pagesFor = { _, _, skip -> if (skip == null) listOf(preview("cnc:one", "France 24")) else emptyList() }
        val entries = listOf(
            bridgeEntry("profile-a", bridgeManifest("install.a", "Source A", listOf(tvCatalog("tv.all")))),
            bridgeEntry(
                "profile-b",
                bridgeManifest("install.b", "Search only", listOf(tvCatalog("tv.find", skip = false, requiredSearch = true))),
            ),
            bridgeEntry(
                "profile-c",
                bridgeManifest("install.c", "Genre required", listOf(tvCatalog("tv.bygenre", skip = false, requiredGenre = true))),
            ),
        )
        val result = collectCombinedChannels(source, entries)
        assertEquals(1, result.groups.size)
        assertEquals(1, result.status.complete)
        assertEquals(1, result.status.searchOnly)
        assertEquals(1, result.status.unsupported)
        assertFalse(result.status.isComplete)
        assertTrue(source.calls.none { it.installId == "install.b" || it.installId == "install.c" })
    }

    @Test
    fun `a failed source does not stop the others`() = runBlocking {
        val source = FakeSource()
        source.failInstalls += "install.b"
        source.pagesFor = { installId, _, skip ->
            if (skip != null) {
                emptyList()
            } else {
                listOf(preview("cnc:$installId:one", "Channel $installId"))
            }
        }
        val entries = listOf(
            bridgeEntry("profile-a", bridgeManifest("install.a", "Source A", listOf(tvCatalog("tv.all")))),
            bridgeEntry("profile-b", bridgeManifest("install.b", "Source B", listOf(tvCatalog("tv.all")))),
        )
        val result = collectCombinedChannels(source, entries)
        assertEquals(1, result.status.complete)
        assertEquals(1, result.status.failed)
        assertEquals(1, result.status.contributingInstalls)
        assertEquals(2, result.status.installedWithTv)
        assertEquals(1, result.groups.size)
        assertEquals("install.a", result.groups.single().provenance.installId)
    }

    @Test
    fun `a catalogue without advertised skip is honestly unpageable`() = runBlocking {
        val source = FakeSource()
        source.pagesFor = { _, _, _ -> (0 until 120).map { preview("cnc:row:$it", "Row $it") } }
        val entries = listOf(
            bridgeEntry("profile-a", bridgeManifest("install.a", "Source A", listOf(tvCatalog("tv.all", skip = false)))),
        )
        val result = collectCombinedChannels(source, entries)
        assertEquals(120, result.groups.size)
        assertEquals(1, result.status.unpageable)
        assertFalse(result.status.isComplete)
        assertEquals(listOf(null), source.calls.map { it.skip })
    }

    @Test
    fun `cancellation stops the collection between reads`() {
        val source = FakeSource()
        source.gates["install.b"] = CompletableDeferred()
        val entered = CompletableDeferred<Unit>()
        source.requestStarted["install.b"] = entered
        source.pagesFor = { _, _, skip -> if (skip == null) listOf(preview("cnc:one", "France 24")) else emptyList() }
        val entries = listOf(
            bridgeEntry("profile-a", bridgeManifest("install.a", "Source A", listOf(tvCatalog("tv.all")))),
            bridgeEntry("profile-b", bridgeManifest("install.b", "Source B", listOf(tvCatalog("tv.all")))),
        )
        runBlocking {
            val job = CoroutineScope(coroutineContext).launch { collectCombinedChannels(source, entries) }
            withTimeout(3_000) { entered.await() }
            job.cancel()
            job.join()
            assertTrue(job.isCancelled)
            assertTrue(source.calls.none { it.installId == "install.b" })
        }
    }

    @Test
    fun `the deadline caps whatever was not read`() = runBlocking {
        val source = FakeSource()
        val gate = CompletableDeferred<Unit>()
        source.gates["install.a"] = gate
        val entries = listOf(
            bridgeEntry("profile-a", bridgeManifest("install.a", "Source A", listOf(tvCatalog("tv.all")))),
        )
        val result = collectCombinedChannels(source, entries, deadlineMs = 50)
        assertEquals(0, result.groups.size)
        assertEquals(1, result.status.capped)
        assertFalse(result.status.isComplete)
    }

    @Test
    fun `combined rows resolve source names and keep the chosen provenance first`() {
        val groups = AddonChannelDeduper.dedupe(
            listOf(
                AddonChannelCandidate(
                    installId = "install.a",
                    catalogType = "tv",
                    catalogId = "tv.all",
                    itemType = "tv",
                    itemId = "cnc:one",
                    name = "France 24",
                    identityNamespace = "bridge1-x-tv-tv.all-tv",
                ),
                AddonChannelCandidate(
                    installId = "install.b",
                    catalogType = "tv",
                    catalogId = "tv.all",
                    itemType = "tv",
                    itemId = "cnc:one",
                    name = "France 24",
                    identityNamespace = "bridge1-x-tv-tv.all-tv",
                ),
            ),
        )
        val rows = combinedRowsOf(
            groups,
            listOf(
                bridgeEntry("profile-a", bridgeManifest("install.a", "Source A", listOf(tvCatalog("tv.all")))),
                bridgeEntry("profile-b", bridgeManifest("install.b", "Source B", listOf(tvCatalog("tv.all")))),
            ),
        )
        val row = rows.single()
        assertEquals("France 24", row.name)
        assertEquals("install.a", row.chosen.installId)
        assertEquals(listOf("Source A", "Source B"), row.sources.map { it.sourceName })
        assertEquals("tv.all", row.sources.first().provenance.catalogId)
        // Full provenance is retained on the row while one choice is exposed per request route.
        assertEquals(row.members, row.members.sorted())
        assertEquals(2, row.members.size)
        assertEquals(2, row.sources.size)
    }

    @Test
    fun `the combined list is offered once two sources expose a TV catalogue`() {
        val entries = listOf(
            bridgeEntry("profile-a", bridgeManifest("install.a", "Source A", listOf(tvCatalog("tv.all")))),
            bridgeEntry("profile-b", bridgeManifest("install.b", "Source B", listOf(tvCatalog("tv.all")))),
            entry(
                "https://plain.example/manifest.json",
                bridgeManifest("install.plain", "Plain", listOf(AddonCatalog("movie", "films", "Films", emptyList()))),
            ),
        )
        assertTrue(combinedChannelsAvailable(entries))
        assertFalse(combinedChannelsAvailable(entries.drop(1)))
        assertFalse(combinedChannelsAvailable(entries.drop(2)))
    }
}
