package tv.own.owntv.features.addons

import java.io.File
import java.security.SecureRandom
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import okhttp3.HttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import tv.own.owntv.providers.AesGcmSessionCipher
import tv.own.owntv.providers.SessionKeyLookup
import tv.own.owntv.providers.SessionKeyProvider

class AddonsViewModelTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private val key: SecretKey = KeyGenerator.getInstance("AES").apply { init(256, SecureRandom()) }.generateKey()

    private class FixedKeys(private val key: SecretKey) : SessionKeyProvider {
        override fun lookupKey(): SessionKeyLookup = SessionKeyLookup.Usable(key)
        override fun keyForEncryption(): SecretKey = key
    }

    private class FakeSource : AddonSource {
        var manifest: AddonManifest = run {
            val base = AddonJson.parseManifest(
                checkNotNull(javaClass.getResource("/addons/manifest-tv.json")?.readText()),
            )
            base.copy(
                catalogs = base.catalogs + AddonCatalog("series", "shows", "Synthetic Shows", emptyList()),
            )
        }
        val streamCalls = mutableListOf<Pair<String, String>>()
        val catalogSkips = mutableListOf<Int?>()
        val catalogGenres = mutableListOf<String?>()
        val catalogSources = mutableListOf<String>()
        var lastSearch: String? = null
        var failMeta = false
        var defaultVideoId: String? = null
        var tvVideos: List<AddonVideo> = emptyList()
        var replyStreams: List<AddonStream>? = null
        var pageForSkip: (Int?) -> List<AddonMetaPreview> = { skip -> previewPage(skip) }
        var preserveCatalogTypes = false
        var manifestGate: CompletableDeferred<Unit>? = null

        override suspend fun fetchManifest(url: HttpUrl): AddonManifest {
            manifestGate?.await()
            return manifest
        }

        override suspend fun fetchCatalog(
            entry: AddonEntry,
            catalog: AddonCatalog,
            search: String?,
            skip: Int?,
            genre: String?,
        ): List<AddonMetaPreview> {
            catalogSkips += skip
            catalogGenres += genre
            catalogSources += entry.manifest.id
            lastSearch = search
            val page = pageForSkip(skip)
            return if (preserveCatalogTypes) page else page.map { it.copy(type = catalog.type) }
        }

        override suspend fun fetchMeta(entry: AddonEntry, type: String, id: String): AddonMeta? {
            if (failMeta) throw AddonException(AddonFailure.INVALID_DATA)
            return AddonMeta(
                id = id,
                type = type,
                name = "Synthetic $type",
                poster = null,
                background = null,
                logo = null,
                description = null,
                releaseInfo = null,
                runtime = null,
                genres = emptyList(),
                videos = when (type) {
                    "series", "other" -> listOf(
                        AddonVideo("synth:ep:1", "Episode 1", 1, 1, null, null, null, null, true, null, null),
                    )
                    "tv" -> tvVideos
                    else -> emptyList()
                },
                behaviorHints = AddonBehaviorHints(defaultVideoId = defaultVideoId),
            )
        }

        override suspend fun fetchStreams(entry: AddonEntry, type: String, id: String): List<AddonStream> {
            streamCalls += type to id
            return replyStreams ?: listOf(
                AddonStream(
                    name = "Direct",
                    title = "Synthetic",
                    description = null,
                    url = AddonUrls.validateStream("https://media.example/synthetic.mp4"),
                    unsupported = null,
                    filename = null,
                    videoSize = null,
                ),
            )
        }

        private companion object {
            fun previewPage(skip: Int?): List<AddonMetaPreview> = when (skip) {
                null -> (0 until 2).map { preview("synth:item:$it") }
                else -> (skip until skip + 2).map { preview("synth:item:$it") }
            }

            fun preview(id: String): AddonMetaPreview = AddonMetaPreview(
                id = id,
                type = "movie",
                name = id,
                poster = null,
                posterShape = null,
                releaseInfo = null,
                description = null,
                genres = emptyList(),
            )
        }
    }

    private fun viewModel(source: FakeSource = FakeSource(), filter: AddonBrowseSection? = null): AddonsViewModel {
        val library = AddonLibrary(
            store = EncryptedAddonStore(
                File(temporaryFolder.newFolder(), "addons_v1.bin"),
                AesGcmSessionCipher(FixedKeys(key)),
            ),
            source = source,
            io = Dispatchers.Unconfined,
        )
        val vm = AddonsViewModel(library, source, CoroutineScope(Dispatchers.Unconfined), browseSection = filter)
        vm.reloadLibrary()
        vm.install("https://addon.example/opaque/manifest.json")
        return vm
    }

    @Test fun `tv opens streams by the channel id`() {
        val source = FakeSource()
        val vm = viewModel(source)
        vm.openAddon(source.manifest.id)
        val catalog = source.manifest.catalogs.first { it.type == "tv" }
        vm.openCatalog(catalog)
        vm.openItem(source.manifest.catalogs.first { it.type == "tv" }.let {
            AddonMetaPreview("synth:channel:one", "tv", "Channel", null, null, null, null, emptyList())
        })
        assertEquals(listOf("tv" to "synth:channel:one"), source.streamCalls)
    }

    @Test fun `series waits for an episode`() {
        val source = FakeSource()
        val vm = viewModel(source)
        vm.openAddon(source.manifest.id)
        vm.openCatalog(source.manifest.catalogs.first { it.type == "series" })
        vm.openItem(AddonMetaPreview("synth:series:one", "series", "Series", null, null, null, null, emptyList()))
        assertTrue(source.streamCalls.isEmpty())
        vm.selectVideo(AddonVideo("synth:ep:1", "Episode 1", 1, 1, null, null, null, null, true, null, null))
        assertEquals(listOf("series" to "synth:ep:1"), source.streamCalls)
    }

    @Test fun `defaultVideoId selects that video without an episode press`() {
        val source = FakeSource().apply { defaultVideoId = "synth:ep:1" }
        val vm = viewModel(source)
        vm.openAddon(source.manifest.id)
        vm.openCatalog(source.manifest.catalogs.first { it.type == "series" })
        vm.openItem(AddonMetaPreview("synth:series:one", "series", "Series", null, null, null, null, emptyList()))
        assertEquals("synth:ep:1", vm.state.value.selectedVideo?.id)
        assertEquals(listOf("series" to "synth:ep:1"), source.streamCalls)
    }

    @Test fun `tv with scheduled videos still streams by the channel id`() {
        val source = FakeSource().apply {
            tvVideos = listOf(AddonVideo("synth:programme:1", "Bulletin", null, null, null, null, null, null, true, null, null))
        }
        val vm = viewModel(source)
        vm.openAddon(source.manifest.id)
        vm.openCatalog(source.manifest.catalogs.first { it.type == "tv" })
        vm.openItem(AddonMetaPreview("synth:channel:one", "tv", "Channel", null, null, null, null, emptyList()))
        assertEquals(1, vm.state.value.videos.size)
        assertEquals(listOf("tv" to "synth:channel:one"), source.streamCalls)
    }

    @Test fun `defaultVideoId auto-selects a series episode`() {
        val source = FakeSource().apply { defaultVideoId = "synth:ep:1" }
        val vm = viewModel(source)
        vm.openAddon(source.manifest.id)
        vm.openCatalog(source.manifest.catalogs.first { it.type == "series" })
        vm.openItem(AddonMetaPreview("synth:series:one", "series", "Series", null, null, null, null, emptyList()))
        assertEquals("synth:ep:1", vm.state.value.selectedVideo?.id)
        assertEquals(listOf("series" to "synth:ep:1"), source.streamCalls)
    }

    @Test fun `tv scheduled videos still stream by the channel id`() {
        val source = FakeSource().apply {
            tvVideos = listOf(AddonVideo("synth:programme:1", "Programme", null, null, null, null, null, null, true, null, null))
        }
        val vm = viewModel(source)
        vm.openAddon(source.manifest.id)
        vm.openCatalog(source.manifest.catalogs.first { it.type == "tv" })
        vm.openItem(AddonMetaPreview("synth:channel:one", "tv", "Channel", null, null, null, null, emptyList()))
        assertEquals(listOf("tv" to "synth:channel:one"), source.streamCalls)
        assertEquals(1, vm.state.value.videos.size)
    }

    @Test fun `meta failure still requests streams from the catalogue id`() {
        val source = FakeSource().apply { failMeta = true }
        val vm = viewModel(source)
        vm.openAddon(source.manifest.id)
        vm.openCatalog(source.manifest.catalogs.first { it.type == "movie" })
        vm.openItem(AddonMetaPreview("synth:movie:one", "movie", "Movie", null, null, null, null, emptyList()))
        assertEquals(AddonFailure.INVALID_DATA, vm.state.value.detailFailure)
        assertEquals(listOf("movie" to "synth:movie:one"), source.streamCalls)
    }

    @Test fun `load more advances by the returned page size`() {
        val source = FakeSource()
        val vm = viewModel(source)
        vm.openAddon(source.manifest.id)
        vm.openCatalog(source.manifest.catalogs.first { it.type == "movie" })
        assertEquals(listOf<Int?>(null), source.catalogSkips)
        assertTrue(vm.loadMore())
        assertEquals(listOf(null, 2), source.catalogSkips)
        assertEquals(4, vm.state.value.catalogItems.size)
    }

    @Test fun `load more follows advertised steps and disappears at their end`() {
        val source = FakeSource().apply {
            manifest = manifest.copy(catalogs = manifest.catalogs.map { catalog ->
                if (catalog.type == "movie") {
                    catalog.copy(extras = catalog.extras.filterNot { it.name == "skip" } +
                        AddonExtra("skip", false, listOf("0", "50", "200")))
                } else catalog
            })
        }
        val vm = viewModel(source)
        vm.openAddon(source.manifest.id)
        vm.openCatalog(source.manifest.catalogs.first { it.type == "movie" })
        assertEquals(50, vm.state.value.catalogNextSkip)
        assertTrue(vm.loadMore())
        assertEquals(200, vm.state.value.catalogNextSkip)
        assertTrue(vm.loadMore())
        assertNull(vm.state.value.catalogNextSkip)
        assertFalse(vm.loadMore())
        assertEquals(listOf(null, 50, 200), source.catalogSkips)
        assertEquals(6, vm.state.value.catalogItems.size)
    }

    @Test fun `load more reports no start without advertised skip`() {
        val source = FakeSource()
        val vm = viewModel(source)
        vm.openAddon(source.manifest.id)
        vm.openCatalog(source.manifest.catalogs.first { it.type == "series" })
        assertEquals(listOf<Int?>(null), source.catalogSkips)
        assertFalse(vm.loadMore())
        assertEquals(listOf<Int?>(null), source.catalogSkips)
        assertFalse(vm.state.value.catalogLoading)
    }

    @Test fun `search resets paging and sends the query`() {
        val source = FakeSource()
        val vm = viewModel(source)
        vm.openAddon(source.manifest.id)
        vm.openCatalog(source.manifest.catalogs.first { it.type == "tv" })
        vm.loadMore()
        vm.searchCatalog("synthetic news")
        assertEquals("synthetic news", source.lastSearch)
        assertEquals(listOf(null, 2, null), source.catalogSkips)
        assertEquals(2, vm.state.value.catalogNextSkip)
        assertEquals(2, vm.state.value.catalogItems.size)
    }

    @Test fun `the TV browser filters catalogues and keeps identically named catalog ids scoped to each install`() {
        val source = FakeSource()
        val vm = viewModel(source, filter = AddonBrowseSection.TV)
        val firstId = source.manifest.id
        source.manifest = source.manifest.copy(id = "second.bridge.install")
        vm.install("https://second.example/opaque/manifest.json")
        val tv = source.manifest.catalogs.first { it.type == "tv" }
        vm.openAddon(firstId)
        assertTrue(vm.state.value.catalogs.all { it.type == "tv" })
        vm.openCatalog(source.manifest.catalogs.first { it.type == "series" })
        assertTrue(source.catalogSources.isEmpty())
        vm.openCatalog(tv)
        vm.openItem(AddonMetaPreview("synth:movie:one", "movie", "Movie", null, null, null, null, emptyList()))
        assertTrue(source.streamCalls.isEmpty())
        vm.back()
        vm.back()
        vm.openAddon(source.manifest.id)
        vm.openCatalog(tv)
        assertEquals(listOf(firstId, source.manifest.id), source.catalogSources)
    }

    @Test fun `TV route supports other stream resources and starts Auto only once`() {
        val source = FakeSource()
        val direct = AddonStream("Backup", null, null, AddonUrls.validateStream("https://media.example/live.m3u8"), null, null, null)
        source.replyStreams = listOf(
            direct.copy(name = "Support", url = null, unsupported = AddonUnsupported.EXTERNAL),
            direct,
            direct.copy(name = "Auto"),
        )
        val vm = viewModel(source, filter = AddonBrowseSection.TV)
        vm.openAddon(source.manifest.id)
        vm.openCatalog(source.manifest.catalogs.first { it.type == "tv" })
        vm.openItem(AddonMetaPreview("synth:other:channel", "other", "Public channel", null, null, null, null, emptyList()))
        assertEquals(listOf("other" to "synth:other:channel"), source.streamCalls)
        assertTrue(vm.state.value.videos.isEmpty())
        assertEquals("Auto", vm.consumeAutoPlay()?.name)
        assertNull(vm.consumeAutoPlay())
        assertEquals(3, vm.state.value.streams.size)
        vm.back()
        assertFalse(vm.state.value.autoPlayPending)
    }

    @Test fun `entertainment combines movie series and other without rewriting the add-on protocol type`() {
        val source = FakeSource()
        source.manifest = source.manifest.copy(
            catalogs = source.manifest.catalogs + AddonCatalog("other", "mixed", "Mixed", emptyList()),
        )
        val vm = viewModel(source, filter = AddonBrowseSection.ENTERTAINMENT)
        vm.openAddon(source.manifest.id)
        assertEquals(setOf("movie", "series", "other"), vm.state.value.catalogs.map { it.type }.toSet())
        vm.openCatalog(source.manifest.catalogs.first { it.type == "other" })
        vm.openItem(vm.state.value.catalogItems.first())
        assertTrue(source.streamCalls.isEmpty())
        val episode = vm.state.value.videos.single()
        assertEquals(1, episode.season)
        vm.selectVideo(episode)
        assertEquals(listOf("other" to episode.id), source.streamCalls)
    }

    @Test fun `genre selection waits for required input and carries the filter into search and skip`() {
        val source = FakeSource()
        source.manifest = source.manifest.copy(catalogs = source.manifest.catalogs.map { catalog ->
            if (catalog.type == "tv") catalog.copy(extras = catalog.extras + AddonExtra("genre", true, listOf("News")))
            else catalog
        })
        val vm = viewModel(source)
        vm.openAddon(source.manifest.id)
        vm.openCatalog(source.manifest.catalogs.first { it.type == "tv" })
        assertTrue(source.catalogGenres.isEmpty())
        assertFalse(vm.state.value.catalogLoading)
        vm.selectGenre("Unadvertised")
        assertTrue(source.catalogGenres.isEmpty())
        vm.selectGenre("News")
        assertEquals(listOf("News"), source.catalogGenres)
        vm.searchCatalog("local news")
        assertEquals("local news", source.lastSearch)
        assertTrue(vm.loadMore())
        assertEquals(listOf("News", "News", "News"), source.catalogGenres)
        assertEquals(listOf(null, null, 2), source.catalogSkips)
    }

    @Test fun `a 1694 item feed uses bounded local windows without refetching or retaining old searches`() {
        val source = FakeSource().apply {
            pageForSkip = { (0 until 1_694).map { AddonMetaPreview("synth:tv:$it", "tv", "Channel $it", null, null, null, null, emptyList()) } }
        }
        val vm = viewModel(source, filter = AddonBrowseSection.TV)
        vm.openAddon(source.manifest.id)
        vm.openCatalog(source.manifest.catalogs.first { it.type == "tv" })
        assertEquals(AddonCatalogWindow(0, 1_694), vm.state.value.catalogWindow)
        assertEquals(AddonLimits.PAGE_SIZE, vm.state.value.catalogItems.size)
        while (vm.moveCatalogWindow(forward = true)) Unit
        assertEquals("synth:tv:1693", vm.state.value.catalogItems.last().id)
        assertEquals(listOf<Int?>(null), source.catalogSkips)
        source.pageForSkip = { emptyList() }
        // Local window navigation does not fetch. Explicit remote paging uses the raw offset.
        assertTrue(vm.loadMore())
        assertEquals(listOf(null, 1_694), source.catalogSkips)
        assertFalse(vm.loadMore())
        assertTrue(vm.moveCatalogWindow(forward = false))
        vm.searchCatalog("narrow result")
        assertNull(vm.state.value.catalogWindow)
        assertFalse(vm.moveCatalogWindow(forward = true))
        vm.closeBrowser()
        assertEquals(AddonRoute.Library, vm.state.value.route)
    }

    @Test fun `a remote page containing only filtered rows does not end paging`() {
        fun item(id: String, type: String) = AddonMetaPreview(id, type, id, null, null, null, null, emptyList())
        val source = FakeSource().apply {
            preserveCatalogTypes = true
            pageForSkip = { skip ->
                when (skip) {
                    null -> listOf(item("synth:tv:one", "tv"))
                    1 -> listOf(item("synth:movie:two", "movie"))
                    2 -> listOf(item("synth:tv:three", "tv"))
                    else -> emptyList()
                }
            }
        }
        val vm = viewModel(source, filter = AddonBrowseSection.TV)
        vm.openAddon(source.manifest.id)
        vm.openCatalog(source.manifest.catalogs.first { it.type == "tv" })
        assertTrue(vm.loadMore())
        assertEquals(listOf("synth:tv:one"), vm.state.value.catalogItems.map { it.id })
        assertTrue(vm.loadMore())
        assertEquals(listOf(null, 1, 2), source.catalogSkips)
        assertEquals(listOf("synth:tv:one", "synth:tv:three"), vm.state.value.catalogItems.map { it.id })
    }

    @Test fun `raw page progress survives filtered and duplicate visible rows`() {
        fun item(id: String, type: String) = AddonMetaPreview(id, type, id, null, null, null, null, emptyList())
        val source = FakeSource().apply {
            preserveCatalogTypes = true
            pageForSkip = { skip ->
                when (skip) {
                    null -> listOf(item("raw:tv:a", "tv"), item("raw:movie:x", "movie"))
                    2 -> listOf(item("raw:tv:a", "tv"), item("raw:movie:y", "movie"))
                    4 -> listOf(item("raw:tv:b", "tv"))
                    else -> emptyList()
                }
            }
        }
        val vm = viewModel(source, filter = AddonBrowseSection.TV)
        vm.openAddon(source.manifest.id)
        vm.openCatalog(source.manifest.catalogs.first { it.type == "tv" })
        assertEquals(listOf("raw:tv:a"), vm.state.value.catalogItems.map { it.id })
        assertTrue(vm.loadMore())
        assertEquals(4, vm.state.value.catalogNextSkip)
        assertTrue(vm.loadMore())
        assertEquals(listOf("raw:tv:a", "raw:tv:b"), vm.state.value.catalogItems.map { it.id })
        assertEquals(listOf(null, 2, 4), source.catalogSkips)
    }

    @Test fun `catalogue navigation is blocked during manifest refresh`() {
        val source = FakeSource()
        val vm = viewModel(source)
        val addonId = source.manifest.id
        vm.openAddon(addonId)
        val gate = CompletableDeferred<Unit>()
        source.manifestGate = gate
        vm.refresh(addonId)
        vm.openCatalog(source.manifest.catalogs.first { it.type == "tv" })
        assertEquals(AddonRoute.Catalogs(addonId), vm.state.value.route)
        gate.complete(Unit)
        source.manifestGate = null
        vm.openCatalog(source.manifest.catalogs.first { it.type == "tv" })
        assertTrue(vm.state.value.route is AddonRoute.Items)
    }

    @Test fun `back walks detail to items to catalogs to library`() {
        val source = FakeSource()
        val vm = viewModel(source)
        vm.openAddon(source.manifest.id)
        val movieCatalog = source.manifest.catalogs.first { it.type == "movie" }
        vm.openCatalog(movieCatalog)
        vm.openItem(AddonMetaPreview("synth:movie:one", "movie", "Movie", null, null, null, null, emptyList()))
        vm.back()
        assertTrue(vm.state.value.route is AddonRoute.Items)
        vm.back()
        assertTrue(vm.state.value.route is AddonRoute.Catalogs)
        vm.back()
        assertEquals(AddonRoute.Library, vm.state.value.route)
    }

    @Test fun `remove from catalogs returns to the library`() {
        val source = FakeSource()
        val vm = viewModel(source)
        vm.openAddon(source.manifest.id)
        vm.remove(source.manifest.id)
        assertEquals(AddonRoute.Library, vm.state.value.route)
        assertTrue(vm.state.value.addons.isEmpty())
    }

    @Test fun `cancel work releases a busy install`() {
        val source = FakeSource().apply { manifestGate = CompletableDeferred() }
        val vm = viewModel(source)
        // The gate is still closed, so the install is in flight.
        assertTrue(vm.state.value.busy)
        vm.cancelWork()
        assertFalse(vm.state.value.busy)
        assertFalse(vm.state.value.loading)
        assertNull(vm.state.value.failure)
    }

    // ---- Combined add-on channel list ----

    /** A synthetic multi-install source: manifests by URL, pages and streams by install. */
    private class MultiSource : AddonSource {
        val manifestsByUrl = mutableMapOf<String, AddonManifest>()
        val catalogCalls = mutableListOf<Triple<String, String, Int?>>()
        val streamCalls = mutableListOf<Triple<String, String, String>>()
        var pages: (installId: String, catalogId: String, skip: Int?) -> List<AddonMetaPreview> =
            { _, _, _ -> emptyList() }
        var streamsFor: (installId: String, type: String, id: String) -> List<AddonStream> =
            { _, _, _ -> emptyList() }

        override suspend fun fetchManifest(url: HttpUrl): AddonManifest =
            manifestsByUrl[url.toString()] ?: throw AddonException(AddonFailure.INVALID_URL)

        override suspend fun fetchCatalog(
            entry: AddonEntry,
            catalog: AddonCatalog,
            search: String?,
            skip: Int?,
            genre: String?,
        ): List<AddonMetaPreview> {
            catalogCalls += Triple(entry.manifest.id, catalog.id, skip)
            return pages(entry.manifest.id, catalog.id, skip)
        }

        override suspend fun fetchMeta(entry: AddonEntry, type: String, id: String): AddonMeta? = null

        override suspend fun fetchStreams(entry: AddonEntry, type: String, id: String): List<AddonStream> {
            streamCalls += Triple(entry.manifest.id, type, id)
            return streamsFor(entry.manifest.id, type, id)
        }
    }

    private fun tvCatalog(id: String): AddonCatalog = AddonCatalog(
        type = "tv",
        id = id,
        name = id,
        extras = listOf(AddonExtra("skip", isRequired = false, options = emptyList())),
    )

    private fun bridgeManifest(
        id: String,
        name: String,
        catalogs: List<AddonCatalog> = listOf(tvCatalog("tv.all")),
    ): AddonManifest = AddonManifest(
        id = id,
        version = "1.0.0",
        name = name,
        description = null,
        types = listOf("tv"),
        resources = listOf(
            AddonResource("catalog", listOf("tv", "other"), listOf("cnc:")),
            AddonResource("stream", listOf("tv", "other"), listOf("cnc:")),
        ),
        catalogs = catalogs,
        logo = null,
        background = null,
        behaviorHints = AddonBehaviorHints(),
    )

    private fun combinedPreview(id: String, name: String, type: String = "tv"): AddonMetaPreview =
        AddonMetaPreview(id, type, name, null, null, null, null, emptyList())

    private fun playableStream(name: String? = "Direct"): AddonStream = AddonStream(
        name = name,
        title = null,
        description = null,
        url = AddonUrls.validateStream("https://media.example/live.m3u8"),
        unsupported = null,
        filename = null,
        videoSize = null,
    )

    private fun combinedViewModel(
        source: MultiSource,
        installs: List<Pair<String, AddonManifest>>,
    ): AddonsViewModel {
        val library = AddonLibrary(
            store = EncryptedAddonStore(
                File(temporaryFolder.newFolder(), "addons_v1.bin"),
                AesGcmSessionCipher(FixedKeys(key)),
            ),
            source = source,
            io = Dispatchers.Unconfined,
        )
        val vm = AddonsViewModel(library, source, CoroutineScope(Dispatchers.Unconfined), browseSection = AddonBrowseSection.TV)
        vm.reloadLibrary()
        installs.forEach { (profile, manifest) ->
            val url = "https://bridge.example/u/$profile/manifest.json"
            source.manifestsByUrl[url] = manifest
            vm.install(url)
        }
        return vm
    }

    private fun twoBridgeInstalls(
        pages: (installId: String, catalogId: String, skip: Int?) -> List<AddonMetaPreview>,
    ): Pair<MultiSource, AddonsViewModel> {
        val source = MultiSource().apply { this.pages = pages }
        val vm = combinedViewModel(
            source,
            listOf(
                "profile-a" to bridgeManifest("install.a", "Source A"),
                "profile-b" to bridgeManifest("install.b", "Source B"),
            ),
        )
        return source to vm
    }

    @Test fun `the combined list opens with proven rows, windows and local search`() {
        val (source, vm) = twoBridgeInstalls { installId, _, skip ->
            if (skip != null) {
                emptyList()
            } else {
                when (installId) {
                    "install.a" -> listOf(combinedPreview("cnc:one", "France 24"), combinedPreview("cnc:a:two", "Source A Only")) +
                        (0 until 150).map { combinedPreview("cnc:a:row:$it", "Row $it") }
                    else -> listOf(combinedPreview("cnc:one", "France 24"))
                }
            }
        }
        vm.openCombined()
        val state = vm.state.value
        assertEquals(AddonRoute.CombinedChannels, state.route)
        assertFalse(state.combinedLoading)
        assertTrue(state.combinedStatus!!.isComplete)
        assertEquals(152, state.combinedTotal)
        // One bounded 100-item window is visible, exactly like a single source's catalogue.
        assertEquals(AddonLimits.PAGE_SIZE, state.combined.size)
        assertTrue(vm.moveCombinedWindow(forward = true))
        assertEquals(52, vm.state.value.combined.size)
        assertTrue(vm.moveCombinedWindow(forward = false))
        assertEquals(AddonLimits.PAGE_SIZE, vm.state.value.combined.size)
        val merged = state.combined.single { it.name == "France 24" }
        assertEquals(listOf("Source A", "Source B"), merged.sources.map { it.sourceName })
        assertEquals(AddonChannelMatch.SOURCE_IDENTITY, merged.matchedBy)
        // Local search filters the session snapshot without another catalogue request.
        val callsBefore = source.catalogCalls.size
        vm.searchCombined("france")
        assertEquals(1, vm.state.value.combinedTotal)
        assertEquals("France 24", vm.state.value.combined.single().name)
        vm.searchCombined("")
        assertEquals(152, vm.state.value.combinedTotal)
        assertEquals(callsBefore, source.catalogCalls.size)
        vm.back()
        assertEquals(AddonRoute.Library, vm.state.value.route)
    }

    @Test fun `combined tuning is lazy, plays once and back never relaunches Auto`() {
        val (source, vm) = twoBridgeInstalls { installId, _, skip ->
            if (skip != null) {
                emptyList()
            } else {
                listOf(combinedPreview("cnc:one", "France 24"))
            }
        }
        source.streamsFor = { _, _, _ -> listOf(playableStream("Auto")) }
        vm.openCombined()
        // Browsing collected rows only: no stream route was resolved per catalogue row.
        assertTrue(source.streamCalls.isEmpty())
        val row = vm.state.value.combined.single()
        vm.openCombinedChannel(row)
        // Auto resolved the chosen provenance's original route, once.
        assertEquals(listOf(Triple("install.a", "tv", "cnc:one")), source.streamCalls)
        val played = vm.consumeCombinedPlay()
        assertEquals("Auto", played?.name)
        assertNull(vm.consumeCombinedPlay())
        vm.back()
        assertEquals(AddonRoute.CombinedChannels, vm.state.value.route)
        assertNull(vm.state.value.combinedPlay)
        // Back did not relaunch Auto: no second stream request happened.
        assertEquals(1, source.streamCalls.size)
    }

    @Test fun `Auto falls back to a proven alternate only without a supported choice`() {
        val (source, vm) = twoBridgeInstalls { _, _, skip ->
            if (skip != null) emptyList() else listOf(combinedPreview("cnc:one", "France 24"))
        }
        source.streamsFor = { installId, _, _ ->
            if (installId == "install.a") emptyList() else listOf(playableStream())
        }
        vm.openCombined()
        vm.openCombinedChannel(vm.state.value.combined.single())
        assertEquals(
            listOf(Triple("install.a", "tv", "cnc:one"), Triple("install.b", "tv", "cnc:one")),
            source.streamCalls,
        )
        assertEquals("Direct", vm.consumeCombinedPlay()?.name)
    }

    @Test fun `Auto stops at the first source with a supported choice`() {
        val (source, vm) = twoBridgeInstalls { _, _, skip ->
            if (skip != null) emptyList() else listOf(combinedPreview("cnc:one", "France 24"))
        }
        source.streamsFor = { _, _, _ -> listOf(playableStream()) }
        vm.openCombined()
        vm.openCombinedChannel(vm.state.value.combined.single())
        assertEquals(listOf(Triple("install.a", "tv", "cnc:one")), source.streamCalls)
    }

    @Test fun `manual alternates stay reachable when Auto finds nothing`() {
        val (source, vm) = twoBridgeInstalls { _, _, skip ->
            if (skip != null) emptyList() else listOf(combinedPreview("cnc:one", "France 24"))
        }
        var answer = emptyList<AddonStream>()
        source.streamsFor = { _, _, _ -> answer }
        vm.openCombined()
        val row = vm.state.value.combined.single()
        vm.openCombinedChannel(row)
        // Auto tried every proven member and honestly reported that nothing is playable.
        assertEquals(2, source.streamCalls.size)
        assertTrue(vm.state.value.combinedNoStreams)
        assertNull(vm.state.value.combinedPlay)
        // A manual press of the surviving alternate resolves only that source's route.
        val alternate = row.sources.single { it.provenance.installId == "install.b" }
        answer = listOf(playableStream())
        vm.chooseCombinedSource(alternate)
        assertEquals(Triple("install.b", "tv", "cnc:one"), source.streamCalls.last())
        assertEquals("Direct", vm.consumeCombinedPlay()?.name)
    }

    @Test fun `a source removed mid-session is handled cleanly`() {
        val (source, vm) = twoBridgeInstalls { installId, _, skip ->
            if (skip != null) {
                emptyList()
            } else {
                when (installId) {
                    "install.a" -> listOf(combinedPreview("cnc:one", "France 24"), combinedPreview("cnc:a:solo", "Only On A"))
                    else -> listOf(combinedPreview("cnc:one", "France 24"))
                }
            }
        }
        source.streamsFor = { _, _, _ -> listOf(playableStream()) }
        vm.openCombined()
        vm.remove("install.a")
        // The merged channel still tunes through its remaining proven source.
        val merged = vm.state.value.combined.single { it.name == "France 24" }
        vm.openCombinedChannel(merged)
        assertEquals(AddonRoute.CombinedChannel(merged.key, "France 24"), vm.state.value.route)
        assertEquals(listOf(Triple("install.b", "tv", "cnc:one")), source.streamCalls)
        vm.back()
        // A channel whose every source is gone is reported instead of navigated to.
        val solo = vm.state.value.combined.single { it.name == "Only On A" }
        vm.openCombinedChannel(solo)
        assertEquals(AddonRoute.CombinedChannels, vm.state.value.route)
        assertEquals(AddonFailure.INVALID_DATA, vm.state.value.combinedFailure)
        assertEquals(1, source.streamCalls.size)
    }

    @Test fun `search-only sources yield an empty partial list without failing`() {
        val source = MultiSource()
        val manifest = bridgeManifest("install.a", "Source A").copy(
            catalogs = listOf(
                AddonCatalog(
                    "tv",
                    "tv.find",
                    "Find",
                    listOf(AddonExtra("search", isRequired = true, options = emptyList())),
                ),
            ),
        )
        val vm = combinedViewModel(source, listOf("profile-a" to manifest))
        vm.openCombined()
        val state = vm.state.value
        assertEquals(AddonRoute.CombinedChannels, state.route)
        assertTrue(state.combined.isEmpty())
        assertNull(state.combinedFailure)
        assertEquals(1, state.combinedStatus!!.searchOnly)
        assertFalse(state.combinedStatus!!.isComplete)
    }

    @Test fun `an authorization denial stops Auto without opening an alternate`() {
        val (source, vm) = twoBridgeInstalls { _, _, skip ->
            if (skip != null) emptyList() else listOf(combinedPreview("cnc:one", "France 24"))
        }
        source.streamsFor = { installId, _, _ ->
            if (installId == "install.a") throw AddonException(AddonFailure.AUTHORIZATION) else listOf(playableStream())
        }
        vm.openCombined()
        val row = vm.state.value.combined.single()
        vm.openCombinedChannel(row)
        // The denial is terminal for the Auto pass: the proven alternate was not queried.
        assertEquals(listOf(Triple("install.a", "tv", "cnc:one")), source.streamCalls)
        assertEquals(AddonFailure.AUTHORIZATION, vm.state.value.combinedResolveFailure)
        assertNull(vm.state.value.combinedPlay)
        assertFalse(vm.state.value.combinedNoStreams)
        // The user-confirmed manual row for the alternate stays reachable and plays on press.
        val alternate = row.sources.single { it.provenance.installId == "install.b" }
        vm.chooseCombinedSource(alternate)
        assertEquals(Triple("install.b", "tv", "cnc:one"), source.streamCalls.last())
        assertEquals("Direct", vm.consumeCombinedPlay()?.name)
    }

    @Test fun `ordinary unavailability keeps the bounded Auto fallback`() {
        val (source, vm) = twoBridgeInstalls { _, _, skip ->
            if (skip != null) emptyList() else listOf(combinedPreview("cnc:one", "France 24"))
        }
        source.streamsFor = { installId, _, _ ->
            if (installId == "install.a") throw AddonException(AddonFailure.NETWORK) else listOf(playableStream())
        }
        vm.openCombined()
        vm.openCombinedChannel(vm.state.value.combined.single())
        assertEquals(
            listOf(Triple("install.a", "tv", "cnc:one"), Triple("install.b", "tv", "cnc:one")),
            source.streamCalls,
        )
        assertEquals("Direct", vm.consumeCombinedPlay()?.name)
        assertNull(vm.state.value.combinedResolveFailure)
    }

    @Test fun `one install's repeated route is exposed and tried once`() {
        val source = MultiSource().apply {
            pages = { _, catalogId, skip ->
                if (skip != null) {
                    emptyList()
                } else {
                    // The same item route is listed by install A in two catalogues.
                    listOf(combinedPreview("cnc:one", "France 24"))
                }
            }
        }
        val vm = combinedViewModel(
            source,
            listOf(
                "profile-a" to bridgeManifest(
                    "install.a",
                    "Source A",
                    listOf(tvCatalog("tv.all"), tvCatalog("tv.news")),
                ),
                "profile-b" to bridgeManifest("install.b", "Source B"),
            ),
        )
        source.streamsFor = { _, _, _ -> listOf(playableStream()) }
        vm.openCombined()
        val row = vm.state.value.combined.single { it.name == "France 24" }
        // Full provenance of both catalogue listings is retained for diagnostics...
        assertEquals(3, row.members.size)
        // ...but one manual/Auto choice exists per actual request route: no duplicate buttons.
        assertEquals(2, row.sources.size)
        assertEquals(1, row.sources.count { it.provenance.installId == "install.a" })
        vm.openCombinedChannel(row)
        // Auto tried install A's route exactly once, even though two members carry it.
        assertEquals(listOf(Triple("install.a", "tv", "cnc:one")), source.streamCalls)
        assertEquals("Direct", vm.consumeCombinedPlay()?.name)
    }

    @Test fun `long Bridge ids tune verbatim on Auto and manual choices`() {
        val longId = "cnc:" + "A".repeat(3_656)
        val (source, vm) = twoBridgeInstalls { _, _, skip ->
            if (skip != null) emptyList() else listOf(combinedPreview(longId, "France 24"))
        }
        source.streamsFor = { _, _, _ -> listOf(playableStream()) }
        vm.openCombined()
        val row = vm.state.value.combined.single()
        // The full opaque id reached collection and the merged row unchanged.
        assertEquals(longId, row.chosen.itemId)
        vm.openCombinedChannel(row)
        assertEquals(listOf(Triple("install.a", "tv", longId)), source.streamCalls)
        assertEquals("Direct", vm.consumeCombinedPlay()?.name)
        // A manual choice of the other source tunes the same opaque id verbatim on its own route.
        val alternate = row.sources.single { it.provenance.installId == "install.b" }
        vm.chooseCombinedSource(alternate)
        assertEquals(listOf(Triple("install.a", "tv", longId), Triple("install.b", "tv", longId)), source.streamCalls)
        assertEquals("Direct", vm.consumeCombinedPlay()?.name)
    }

    @Test fun `the combined list is not offered outside the TV section`() {
        val source = MultiSource()
        val library = AddonLibrary(
            store = EncryptedAddonStore(
                File(temporaryFolder.newFolder(), "addons_v1.bin"),
                AesGcmSessionCipher(FixedKeys(key)),
            ),
            source = source,
            io = Dispatchers.Unconfined,
        )
        val vm = AddonsViewModel(library, source, CoroutineScope(Dispatchers.Unconfined), browseSection = AddonBrowseSection.ENTERTAINMENT)
        vm.reloadLibrary()
        vm.openCombined()
        assertEquals(AddonRoute.Library, vm.state.value.route)
        assertFalse(vm.state.value.combinedLoading)
    }
}
