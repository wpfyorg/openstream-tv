package tv.own.owntv.features.addons

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Navigation grouping, not protocol rewriting: "other" continues to use its own routes. */
internal enum class AddonBrowseSection {
    TV, ENTERTAINMENT;

    fun accepts(type: String): Boolean = when (this) {
        TV -> type == "tv"
        ENTERTAINMENT -> type == "movie" || type == "series" || type == "other"
    }

    /** A Bridge TV catalogue may return a live item carried on its `other` protocol route. */
    fun acceptsItem(catalogType: String, itemType: String): Boolean =
        accepts(catalogType) && (accepts(itemType) || (this == TV && itemType == "other"))
}

/** Where the add-on surface currently is. Back walks one step up this list. */
internal sealed interface AddonRoute {
    data object Library : AddonRoute

    /** The optional combined live-TV list across every installed source (TV section only). */
    data object CombinedChannels : AddonRoute

    /** One combined channel: Auto plus the proven per-source choices behind it. */
    data class CombinedChannel(val key: String, val title: String) : AddonRoute

    data class Catalogs(val addonId: String) : AddonRoute

    data class Items(
        val addonId: String,
        val catalogType: String,
        val catalogId: String,
        val title: String,
    ) : AddonRoute

    data class Detail(
        val addonId: String,
        val preview: AddonMetaPreview,
        val type: String,
        val id: String,
        val catalogType: String,
        val catalogId: String,
        val catalogTitle: String,
    ) : AddonRoute
}

/** The UI only receives one window from a large response already held in memory. */
internal data class AddonCatalogWindow(val start: Int, val total: Int) {
    val end: Int get() = minOf(start + AddonLimits.PAGE_SIZE, total)
}

/** Everything the add-on screens render, kept in one immutable snapshot. */
internal data class AddonsUiState(
    val loading: Boolean = true,
    val addons: List<AddonEntry> = emptyList(),
    val busy: Boolean = false,
    val failure: AddonFailure? = null,
    val libraryUnreadable: Boolean = false,
    val route: AddonRoute = AddonRoute.Library,
    val catalogs: List<AddonCatalog> = emptyList(),
    val catalogItems: List<AddonMetaPreview> = emptyList(),
    val catalogCanSearch: Boolean = false,
    val catalogGenres: List<String> = emptyList(),
    val catalogGenre: String? = null,
    val catalogRequiresGenre: Boolean = false,
    val catalogRequiresSearch: Boolean = false,
    val catalogWindow: AddonCatalogWindow? = null,
    val catalogSearch: String = "",
    /** The next admitted server offset, independent of the local presentation window. */
    val catalogNextSkip: Int? = null,
    val catalogLoading: Boolean = false,
    val catalogFailure: AddonFailure? = null,
    val detail: AddonMeta? = null,
    val detailPreview: AddonMetaPreview? = null,
    /** Exact type used by stream resolution after combining preview and metadata rules. */
    val detailEffectiveType: String? = null,
    val detailLoading: Boolean = false,
    val detailFailure: AddonFailure? = null,
    val videos: List<AddonVideo> = emptyList(),
    val selectedVideo: AddonVideo? = null,
    val streams: List<AddonStream> = emptyList(),
    val streamsLoading: Boolean = false,
    val streamsFailure: AddonFailure? = null,
    val autoPlayPending: Boolean = false,
    // The optional combined live-TV list, rebuilt per session from capped reads.
    val combined: List<AddonCombinedRow> = emptyList(),
    val combinedTotal: Int = 0,
    val combinedWindow: AddonCatalogWindow? = null,
    val combinedLoading: Boolean = false,
    val combinedFailure: AddonFailure? = null,
    val combinedStatus: AddonCombinedStatus? = null,
    val combinedProgress: AddonProcessProgress? = null,
    val combinedRetainedPrevious: Boolean = false,
    val combinedSearch: String = "",
    val combinedChannel: AddonCombinedRow? = null,
    val combinedResolveLoading: Boolean = false,
    val combinedResolveFailure: AddonFailure? = null,
    val combinedNoStreams: Boolean = false,
    /** One-shot tune target for a combined channel; consumed by the screen, never persisted. */
    val combinedPlay: AddonStream? = null,
)

/**
 * The add-on library and browser. Network work runs in [viewModelScope], so leaving the screen
 * cancels an in-flight manifest/catalog/meta/stream read; each navigation also cancels the previous
 * read so a late answer can never replace the destination the viewer is now looking at.
 */
internal class AddonsViewModel(
    private val library: AddonLibrary,
    private val source: AddonSource,
    /** Tests inject an unconfined scope; production uses the ViewModel's own scope. */
    workScope: CoroutineScope? = null,
    private val browseSection: AddonBrowseSection? = null,
    private val playlists: AddonPlaylistRepository? = null,
) : ViewModel() {

    private val work: CoroutineScope = workScope ?: viewModelScope

    private val _state = MutableStateFlow(AddonsUiState())
    val state: StateFlow<AddonsUiState> = _state.asStateFlow()

    private var loadJob: Job? = null
    private var catalogJob: Job? = null
    private var detailJob: Job? = null
    private var streamsJob: Job? = null
    private var combinedJob: Job? = null
    private var combinedResolveJob: Job? = null
    // Session-only snapshot, discarded on a new query, catalogue, source or browser exit.
    private var localCatalog: List<AddonMetaPreview> = emptyList()
    // Raw identities track remote paging progress even when the section filter hides rows.
    private val localCatalogRawIds = LinkedHashSet<Pair<String, String>>()
    // Session-only combined snapshot; the filtered half backs the visible window.
    private var combinedAll: List<AddonCombinedRow> = emptyList()
    private var combinedWindowList: List<AddonCombinedRow> = emptyList()

    private fun catalogsFor(entry: AddonEntry?): List<AddonCatalog> =
        entry?.manifest?.catalogs.orEmpty().filter { browseSection?.accepts(it.type) != false }

    fun reloadLibrary() {
        // A config-change recomposition must not cancel an in-flight install/remove/refresh:
        // that mutation owns the busy flag and will clear it when it completes.
        if (_state.value.busy) return
        loadJob?.cancel()
        _state.update { it.copy(loading = true, busy = false, failure = null, libraryUnreadable = false) }
        loadJob = work.launch {
            try {
                val entries = library.load()
                _state.update { it.copy(loading = false, addons = entries) }
            } catch (e: AddonException) {
                _state.update {
                    it.copy(loading = false, failure = e.failure, libraryUnreadable = e.failure == AddonFailure.STORAGE)
                }
            }
        }
    }

    fun resetUnreadableLibrary() {
        val current = _state.value
        if (!current.libraryUnreadable || current.busy || current.loading || current.route != AddonRoute.Library) return
        _state.update { it.copy(busy = true, failure = null) }
        loadJob = work.launch {
            try {
                library.resetUnreadable()
                _state.value = AddonsUiState(loading = false)
            } catch (e: AddonException) {
                _state.update { it.copy(busy = false, failure = e.failure) }
            }
        }
    }

    fun install(rawUrl: String, replaceId: String? = null) {
        if (rawUrl.isBlank() || _state.value.busy || _state.value.libraryUnreadable) return
        loadJob?.cancel()
        _state.update { it.copy(busy = true, loading = false, failure = null) }
        loadJob = work.launch {
            try {
                library.install(rawUrl, replaceId)
                val entries = library.load()
                _state.update {
                    it.copy(busy = false, loading = false, addons = entries, failure = null)
                }
            } catch (e: AddonException) {
                _state.update { it.copy(busy = false, loading = false, failure = e.failure) }
            }
        }
    }

    fun remove(id: String) {
        if (_state.value.busy) return
        loadJob?.cancel()
        _state.update { it.copy(busy = true, loading = false, failure = null) }
        loadJob = work.launch {
            try {
                library.remove(id)
                val entries = library.load()
                val route = _state.value.route
                _state.update {
                    it.copy(
                        busy = false,
                        addons = entries,
                        failure = null,
                        route = if (route is AddonRoute.Catalogs && route.addonId == id) AddonRoute.Library else route,
                    )
                }
            } catch (e: AddonException) {
                _state.update { it.copy(busy = false, loading = false, failure = e.failure) }
            }
        }
    }

    fun refresh(id: String) {
        if (_state.value.busy) return
        loadJob?.cancel()
        _state.update { it.copy(busy = true, loading = false, failure = null) }
        loadJob = work.launch {
            try {
                library.refresh(id)
                val entries = library.load()
                _state.update {
                    it.copy(
                        busy = false,
                        addons = entries,
                        failure = null,
                        catalogs = catalogsFor(entries.firstOrNull { entry -> entry.manifest.id == id }),
                    )
                }
            } catch (e: AddonException) {
                _state.update { it.copy(busy = false, loading = false, failure = e.failure) }
            }
        }
    }

    fun openAddon(id: String) {
        if (_state.value.busy) return
        val entry = _state.value.addons.firstOrNull { it.manifest.id == id } ?: return
        localCatalog = emptyList()
        localCatalogRawIds.clear()
        catalogJob?.cancel()
        detailJob?.cancel()
        streamsJob?.cancel()
        _state.update {
            it.copy(
                route = AddonRoute.Catalogs(id),
                catalogs = catalogsFor(entry),
                catalogWindow = null,
                catalogItems = emptyList(),
                catalogFailure = null,
                catalogSearch = "",
                detail = null,
                streams = emptyList(),
                failure = null,
            )
        }
    }

    fun openCatalog(catalog: AddonCatalog) {
        val route = _state.value.route as? AddonRoute.Catalogs ?: return
        openCatalog(route.addonId, catalog)
    }

    fun openCatalog(addonId: String, catalog: AddonCatalog) {
        if (_state.value.busy) return
        val entry = entry(addonId) ?: return
        val offered = catalogsFor(entry).firstOrNull { it.type == catalog.type && it.id == catalog.id } ?: return
        detailJob?.cancel()
        streamsJob?.cancel()
        _state.update {
            it.copy(
                route = AddonRoute.Items(addonId, offered.type, offered.id, offered.name),
                catalogs = catalogsFor(entry),
                catalogCanSearch = offered.supportsSearch,
                catalogGenres = offered.genres,
                catalogRequiresGenre = offered.requiresGenre,
                catalogRequiresSearch = offered.requiresSearch,
                detail = null,
                detailPreview = null,
                streams = emptyList(),
            )
        }
        loadFirstPage(entry, offered, search = "", genre = null)
    }

    /**
     * Opens the combined live-TV list across every installed source's enumerable TV catalogues.
     * Collection is bounded and cancellable; a failed source never fails the list, whose header
     * states honestly what was capped, unpaged, excluded or failed. The list is rebuilt per
     * session and never persisted.
     */
    fun openCombined(processAll: Boolean = false) {
        if (browseSection == AddonBrowseSection.ENTERTAINMENT || (!processAll && browseSection != AddonBrowseSection.TV)) return
        combinedJob?.cancel()
        combinedResolveJob?.cancel()
        catalogJob?.cancel()
        detailJob?.cancel()
        streamsJob?.cancel()
        localCatalog = emptyList()
        combinedAll = emptyList()
        combinedWindowList = emptyList()
        _state.update {
            it.copy(
                route = AddonRoute.CombinedChannels,
                combined = emptyList(),
                combinedTotal = 0,
                combinedWindow = null,
                combinedLoading = true,
                combinedFailure = null,
                combinedStatus = null,
                combinedProgress = null,
                combinedRetainedPrevious = false,
                combinedSearch = "",
                combinedChannel = null,
                combinedResolveLoading = false,
                combinedResolveFailure = null,
                combinedNoStreams = false,
                combinedPlay = null,
                catalogWindow = null,
                catalogItems = emptyList(),
                detail = null,
                streams = emptyList(),
            )
        }
        combinedJob = work.launch {
            try {
                val previousSnapshot = if (processAll) {
                    playlists?.let { repository ->
                        repository.activeAdultProfileId()?.let { profileId -> repository.load(profileId) }
                    }
                } else null
                val entries = library.load()
                suspend fun collect(): Pair<AddonCombinedStatus, List<AddonCombinedRow>> {
                    val progress: (AddonProcessProgress) -> Unit = { update ->
                        if (processAll) _state.update { it.copy(combinedProgress = update) }
                    }
                    val result = if (processAll && playlists != null) {
                        val snapshot = playlists.process(progress) ?: throw AddonException(AddonFailure.INVALID_DATA)
                        _state.update { it.copy(combinedRetainedPrevious = snapshot === previousSnapshot) }
                        snapshot.collection
                    } else {
                        collectCombinedChannels(
                            source,
                            entries,
                            deadlineMs = if (processAll) AddonCombinedLimits.PROCESS_DEADLINE_MS else AddonCombinedLimits.DEADLINE_MS,
                            processAll = processAll,
                            onProgress = progress,
                        )
                    }
                    return result.status to combinedRowsOf(result.groups, entries)
                }
                val (status, rows) = if (processAll) withContext(Dispatchers.Default) { collect() } else collect()
                ensureActive()
                combinedAll = rows
                _state.update { it.copy(addons = entries, combinedLoading = false, combinedStatus = status, combinedProgress = null) }
                applyCombinedFilter("")
            } catch (e: AddonException) {
                ensureActive()
                _state.update { it.copy(combinedLoading = false, combinedFailure = e.failure, combinedProgress = null) }
            }
        }
    }

    /** Local filtering of the collected combined list: no request leaves the device. */
    fun searchCombined(text: String) {
        if (_state.value.route != AddonRoute.CombinedChannels) return
        applyCombinedFilter(text)
    }

    fun moveCombinedWindow(forward: Boolean): Boolean {
        val state = _state.value
        if (state.route != AddonRoute.CombinedChannels || state.combinedLoading) return false
        val current = state.combinedWindow ?: return false
        val offset = current.start + if (forward) AddonLimits.PAGE_SIZE else -AddonLimits.PAGE_SIZE
        if (offset !in combinedWindowList.indices) return false
        val window = AddonCatalogWindow(offset, combinedWindowList.size)
        _state.update {
            it.copy(combinedWindow = window, combined = combinedWindowList.subList(window.start, window.end).toList())
        }
        return true
    }

    /**
     * Opens one combined channel. Auto resolution starts immediately and once: it tunes the
     * chosen provenance, falling back to the other proven members only when that route has no
     * supported choice or fails ordinarily — never across unrelated channels. Back never
     * relaunches it; the per-source rows stay reachable whatever Auto found.
     */
    fun openCombinedChannel(row: AddonCombinedRow) {
        if (_state.value.route != AddonRoute.CombinedChannels) return
        // A source removed mid-session keeps its rows until the next collection; a channel whose
        // every source is gone is reported instead of navigated to.
        val installed = row.sources.filter { choice -> entry(choice.provenance.installId) != null }
        if (installed.isEmpty()) {
            _state.update { it.copy(combinedFailure = AddonFailure.INVALID_DATA) }
            return
        }
        combinedResolveJob?.cancel()
        val effective = row.copy(sources = installed)
        _state.update {
            it.copy(
                route = AddonRoute.CombinedChannel(row.key, row.name),
                combinedChannel = effective,
                combinedResolveLoading = true,
                combinedResolveFailure = null,
                combinedNoStreams = false,
                combinedPlay = null,
            )
        }
        resolveChannel(effective, preferred = null)
    }

    /** Re-runs the Auto tune for the open channel: an explicit press, bounded like the first one. */
    fun tuneCombinedAuto() {
        val state = _state.value
        if (state.route !is AddonRoute.CombinedChannel) return
        val row = state.combinedChannel ?: return
        resolveChannel(row, preferred = null)
    }

    /** Tunes one proven source choice explicitly; no other source is queried for it. */
    fun chooseCombinedSource(choice: AddonCombinedSourceChoice) {
        val state = _state.value
        if (state.route !is AddonRoute.CombinedChannel) return
        val row = state.combinedChannel ?: return
        resolveChannel(row, preferred = choice)
    }

    /** The one-shot tune target for the screen; consumed exactly once and never persisted. */
    fun consumeCombinedPlay(): AddonStream? {
        val state = _state.value
        if (state.route !is AddonRoute.CombinedChannel) return null
        val play = state.combinedPlay ?: return null
        _state.update { it.copy(combinedPlay = null) }
        return play
    }

    private fun applyCombinedFilter(query: String) {
        val trimmed = query.trim()
        val filtered = if (trimmed.isEmpty()) {
            combinedAll
        } else {
            combinedAll.filter { row -> row.name.contains(trimmed, ignoreCase = true) }
        }
        combinedWindowList = filtered
        val window = filtered.takeIf { it.isNotEmpty() }?.let { AddonCatalogWindow(0, it.size) }
        _state.update {
            it.copy(
                combinedSearch = query,
                combined = window?.let { w -> filtered.subList(w.start, w.end).toList() } ?: emptyList(),
                combinedWindow = window,
                combinedTotal = filtered.size,
            )
        }
    }

    /**
     * Resolves a tune lazily — nothing was requested while browsing. Auto tries the proven
     * members in order, bounded by the group's member count; a manual choice resolves only its
     * own original stream route. A stream is played by its provider's own ordering (the Auto-named
     * choice first), and no media URL is fetched per catalogue row or persisted anywhere.
     */
    private fun resolveChannel(row: AddonCombinedRow, preferred: AddonCombinedSourceChoice?) {
        combinedResolveJob?.cancel()
        _state.update {
            it.copy(
                combinedResolveLoading = true,
                combinedResolveFailure = null,
                combinedNoStreams = false,
                combinedPlay = null,
            )
        }
        combinedResolveJob = work.launch {
            val choices = if (preferred != null) listOf(preferred) else row.sources
            var lastFailure: AddonFailure? = null
            for (choice in choices) {
                val entry = entry(choice.provenance.installId)
                if (entry == null) {
                    lastFailure = AddonFailure.INVALID_DATA
                    continue
                }
                try {
                    val streams = source.fetchStreams(entry, choice.itemType, choice.itemId)
                    ensureActive()
                    val supported = streams.filter { it.playable }
                    val pick = supported.firstOrNull { stream ->
                        stream.name?.trim()?.equals("Auto", ignoreCase = true) == true
                    } ?: supported.firstOrNull()
                    if (pick != null) {
                        _state.update { it.copy(combinedPlay = pick, combinedResolveLoading = false) }
                        return@launch
                    }
                } catch (e: AddonException) {
                    ensureActive()
                    if (e.failure == AddonFailure.AUTHORIZATION) {
                        // An authorization denial is a terminal answer for the Auto pass: no
                        // alternate route of the channel is opened with a request a source just
                        // refused, and the entitlement answer is surfaced, never suppressed. The
                        // user-confirmed manual rows stay reachable for an explicit choice.
                        _state.update {
                            it.copy(
                                combinedResolveLoading = false,
                                combinedResolveFailure = AddonFailure.AUTHORIZATION,
                                combinedNoStreams = false,
                            )
                        }
                        return@launch
                    }
                    // Ordinary unavailability keeps the bounded fallback to the next proven member.
                    lastFailure = e.failure
                }
            }
            _state.update {
                it.copy(
                    combinedResolveLoading = false,
                    combinedResolveFailure = lastFailure,
                    combinedNoStreams = lastFailure == null,
                )
            }
        }
    }

    fun searchCatalog(text: String) {
        val state = _state.value
        val route = state.route as? AddonRoute.Items ?: return
        val entry = entry(route.addonId) ?: return
        val catalog = catalogOf(entry, route) ?: return
        if (!catalog.supportsSearch) return
        loadFirstPage(entry, catalog, text, state.catalogGenre)
    }

    fun selectGenre(genre: String?) {
        val state = _state.value
        val route = state.route as? AddonRoute.Items ?: return
        val entry = entry(route.addonId) ?: return
        val catalog = catalogOf(entry, route) ?: return
        if (catalog.genres.isEmpty() || (genre != null && genre !in catalog.genres)) return
        if (genre == state.catalogGenre) return
        loadFirstPage(entry, catalog, state.catalogSearch, genre)
    }

    private fun loadFirstPage(entry: AddonEntry, catalog: AddonCatalog, search: String, genre: String?) {
        catalogJob?.cancel()
        localCatalog = emptyList()
        localCatalogRawIds.clear()
        val ready = (!catalog.requiresSearch || search.isNotBlank()) && (!catalog.requiresGenre || genre != null)
        _state.update {
            it.copy(
                catalogSearch = search,
                catalogGenre = genre,
                catalogItems = emptyList(),
                catalogWindow = null,
                catalogNextSkip = null,
                catalogLoading = ready,
                catalogFailure = null,
            )
        }
        if (ready) loadCatalog(entry, catalog, search, genre, skip = null, append = false)
    }

    fun moveCatalogWindow(forward: Boolean): Boolean {
        val state = _state.value
        if (state.route !is AddonRoute.Items || state.catalogLoading) return false
        val current = state.catalogWindow ?: return false
        val offset = current.start + if (forward) AddonLimits.PAGE_SIZE else -AddonLimits.PAGE_SIZE
        if (offset !in localCatalog.indices) return false
        val window = AddonCatalogWindow(offset, localCatalog.size)
        _state.update { it.copy(catalogWindow = window, catalogItems = localCatalog.subList(window.start, window.end).toList()) }
        return true
    }

    /** Starts the next page and reports whether it actually did, so the UI only arms focus recovery for real loads. */
    fun loadMore(): Boolean {
        val state = _state.value
        val route = state.route as? AddonRoute.Items ?: return false
        val entry = entry(route.addonId) ?: return false
        val catalog = catalogOf(entry, route) ?: return false
        if (!catalog.supportsSkip || state.catalogLoading) return false
        val skip = state.catalogNextSkip ?: return false
        _state.update { it.copy(catalogLoading = true, catalogFailure = null) }
        loadCatalog(entry, catalog, state.catalogSearch, state.catalogGenre, skip = skip, append = true)
        return true
    }

    fun openItem(preview: AddonMetaPreview) {
        val state = _state.value
        val route = state.route as? AddonRoute.Items ?: return
        val entry = entry(route.addonId) ?: return
        if (browseSection?.acceptsItem(route.catalogType, preview.type) == false) return
        val isTvBrowser = browseSection == AddonBrowseSection.TV
        detailJob?.cancel()
        streamsJob?.cancel()
        _state.update {
            it.copy(
                route = AddonRoute.Detail(
                    addonId = route.addonId,
                    preview = preview,
                    type = preview.type,
                    id = preview.id,
                    catalogType = route.catalogType,
                    catalogId = route.catalogId,
                    catalogTitle = route.title,
                ),
                detail = null,
                detailPreview = preview,
                detailEffectiveType = null,
                detailLoading = true,
                detailFailure = null,
                videos = emptyList(),
                selectedVideo = null,
                streams = emptyList(),
                streamsFailure = null,
                streamsLoading = isTvBrowser,
                autoPlayPending = isTvBrowser,
            )
        }
        detailJob = work.launch {
            var meta: AddonMeta? = null
            var detailFailure: AddonFailure? = null
            try {
                meta = source.fetchMeta(entry, preview.type, preview.id)
            } catch (e: AddonException) {
                // A missing or broken meta must not hide streams the manifest advertises: the
                // catalogue preview is enough to request them by id.
                detailFailure = e.failure
            }
            ensureActive()
            val videos = if (isTvBrowser) emptyList() else meta?.videos.orEmpty()
            val type = if (browseSection != null) preview.type else meta?.type ?: preview.type
            _state.update {
                it.copy(detail = meta, detailEffectiveType = type, detailLoading = false, videos = videos, detailFailure = detailFailure)
            }
            val defaultVideo = meta?.behaviorHints?.defaultVideoId
                ?.let { wanted -> videos.firstOrNull { it.id == wanted } }
            // Movies and live channels play by the item id (a tv stream always uses the channel id).
            // A series waits for the viewer to choose an episode, unless the add-on named one.
            if (!isTvBrowser && type != "tv" && type != "movie" && videos.isNotEmpty()) {
                if (defaultVideo != null) {
                    _state.update { it.copy(selectedVideo = defaultVideo) }
                    fetchStreams(entry, type, defaultVideo.id)
                }
                return@launch
            }
            val streamId = if (isTvBrowser || type == "tv") {
                preview.id
            } else {
                meta?.behaviorHints?.defaultVideoId ?: preview.id
            }
            fetchStreams(entry, type, streamId)
        }
    }

    /** The first resolution of a clicked TV item opens one stream. Back never reopens it. */
    fun consumeAutoPlay(): AddonStream? {
        val state = _state.value
        if (state.route !is AddonRoute.Detail || !state.autoPlayPending || state.detailLoading || state.streamsLoading) return null
        _state.update { it.copy(autoPlayPending = false) }
        val supported = state.streams.filter { it.playable }
        return supported.firstOrNull { it.name?.trim()?.equals("Auto", ignoreCase = true) == true }
            ?: supported.firstOrNull()
    }

    fun selectVideo(video: AddonVideo) {
        val state = _state.value
        val route = state.route as? AddonRoute.Detail ?: return
        val entry = entry(route.addonId) ?: return
        streamsJob?.cancel()
        _state.update {
            it.copy(selectedVideo = video, streams = emptyList(), streamsLoading = true, streamsFailure = null)
        }
        val type = if (browseSection != null) route.type else state.detail?.type ?: route.type
        fetchStreams(entry, type, video.id)
    }

    fun back() {
        when (val route = _state.value.route) {
            AddonRoute.Library -> Unit
            AddonRoute.CombinedChannels -> {
                combinedJob?.cancel()
                combinedAll = emptyList()
                combinedWindowList = emptyList()
                _state.update {
                    it.copy(
                        route = AddonRoute.Library,
                        combined = emptyList(),
                        combinedTotal = 0,
                        combinedWindow = null,
                        combinedLoading = false,
                        combinedFailure = null,
                        combinedStatus = null,
                        combinedSearch = "",
                    )
                }
            }
            is AddonRoute.CombinedChannel -> {
                // Leaving the channel stops its resolution and drops the one-shot tune target, so
                // back never relaunches Auto; a fresh selection is a new, bounded tune.
                combinedResolveJob?.cancel()
                _state.update {
                    it.copy(
                        route = AddonRoute.CombinedChannels,
                        combinedChannel = null,
                        combinedResolveLoading = false,
                        combinedResolveFailure = null,
                        combinedNoStreams = false,
                        combinedPlay = null,
                    )
                }
            }
            is AddonRoute.Catalogs -> {
                catalogJob?.cancel()
                loadJob?.cancel()
                _state.update {
                    it.copy(
                        route = AddonRoute.Library,
                        catalogs = emptyList(),
                        catalogItems = emptyList(),
                        busy = false,
                        failure = null,
                    )
                }
            }
            is AddonRoute.Items -> {
                localCatalog = emptyList()
                localCatalogRawIds.clear()
                catalogJob?.cancel()
                detailJob?.cancel()
                streamsJob?.cancel()
                val entry = entry(route.addonId)
                _state.update {
                    it.copy(
                        route = AddonRoute.Catalogs(route.addonId),
                        catalogs = catalogsFor(entry),
                        catalogWindow = null,
                        catalogItems = emptyList(),
                        detail = null,
                        streams = emptyList(),
                        failure = null,
                        detailFailure = null,
                        streamsFailure = null,
                    )
                }
            }
            is AddonRoute.Detail -> {
                detailJob?.cancel()
                streamsJob?.cancel()
                _state.update {
                    it.copy(
                        route = AddonRoute.Items(
                            addonId = route.addonId,
                            catalogType = route.catalogType,
                            catalogId = route.catalogId,
                            title = route.catalogTitle,
                        ),
                        detail = null,
                        detailPreview = null,
                        detailEffectiveType = null,
                        videos = emptyList(),
                        selectedVideo = null,
                        streams = emptyList(),
                        autoPlayPending = false,
                        detailFailure = null,
                        streamsFailure = null,
                    )
                }
            }
        }
    }

    fun clearFailure() {
        _state.update { it.copy(failure = null) }
    }

    fun clearCatalogFailure() {
        _state.update { it.copy(catalogFailure = null) }
    }

    fun clearDetailFailure() {
        _state.update { it.copy(detailFailure = null) }
    }

    fun clearStreamsFailure() {
        _state.update { it.copy(streamsFailure = null) }
    }

    /** The add-on route left the screen: stop any in-flight manifest/catalog/meta/stream read. */
    fun cancelWork() {
        loadJob?.cancel()
        catalogJob?.cancel()
        detailJob?.cancel()
        streamsJob?.cancel()
        combinedJob?.cancel()
        combinedResolveJob?.cancel()
        _state.update {
            it.copy(
                loading = false,
                busy = false,
                catalogLoading = false,
                detailLoading = false,
                streamsLoading = false,
                combinedLoading = false,
                combinedResolveLoading = false,
                combinedPlay = null,
                failure = null,
                catalogFailure = null,
                detailFailure = null,
                streamsFailure = null,
            )
        }
    }

    /** Leave the read-only section browser at its source list and discard its active response. */
    fun closeBrowser() {
        cancelWork()
        localCatalog = emptyList()
        localCatalogRawIds.clear()
        combinedAll = emptyList()
        combinedWindowList = emptyList()
        _state.update { AddonsUiState(addons = it.addons) }
    }

    private fun loadCatalog(
        entry: AddonEntry,
        catalog: AddonCatalog,
        search: String,
        genre: String?,
        skip: Int?,
        append: Boolean,
    ) {
        catalogJob = work.launch {
            try {
                val items = source.fetchCatalog(entry, catalog, search, skip, genre)
                ensureActive()
                // Progress is measured before section filtering/deduplication: a server may repeat
                // visible rows while still returning new raw rows and advancing its offset.
                var rawProgress = false
                items.forEach { item ->
                    val identity = item.type to item.id
                    if (identity in localCatalogRawIds) return@forEach
                    if (localCatalogRawIds.size < AddonLimits.MAX_CATALOG_RESPONSE_ITEMS) {
                        localCatalogRawIds.add(identity)
                        rawProgress = true
                    }
                }
                val admitted = if (browseSection == null) items else items.filter { browseSection.acceptsItem(catalog.type, it.type) }
                val previous = if (append) localCatalog else emptyList()
                val merged = (previous + admitted).distinctBy { it.type to it.id }
                    .take(AddonLimits.MAX_CATALOG_RESPONSE_ITEMS)
                val stalled = append && items.isNotEmpty() && !rawProgress
                // Filtering affects the local rows, not the server offset. When the declared
                // schedule ends or reaches the limit, there is no remote action to advertise.
                val nextSkip = if (catalog.supportsSkip && !stalled && merged.size < AddonLimits.MAX_CATALOG_RESPONSE_ITEMS &&
                    localCatalogRawIds.size < AddonLimits.MAX_CATALOG_RESPONSE_ITEMS
                ) {
                    try {
                        AddonUrls.nextOffset(skip ?: 0, items.size, catalog)
                    } catch (failure: AddonException) {
                        if (failure.failure != AddonFailure.LIMIT && failure.failure != AddonFailure.NOT_SUPPORTED) throw failure
                        null
                    }
                } else null
                localCatalog = merged
                val needsWindow = merged.size > AddonLimits.MAX_CATALOG_ITEMS
                val window = if (needsWindow) AddonCatalogWindow(
                    _state.value.catalogWindow?.start?.coerceAtMost((merged.size - 1).coerceAtLeast(0)) ?: 0,
                    merged.size,
                ) else null
                _state.update {
                    it.copy(
                        catalogItems = if (window == null) merged.take(AddonLimits.MAX_LOADED_ITEMS)
                            else merged.subList(window.start, window.end).toList(),
                        catalogWindow = window,
                        catalogNextSkip = nextSkip,
                        catalogLoading = false,
                        catalogFailure = null,
                    )
                }
            } catch (e: AddonException) {
                ensureActive()
                _state.update { it.copy(catalogLoading = false, catalogFailure = e.failure) }
            }
        }
    }

    private fun fetchStreams(entry: AddonEntry, type: String, videoId: String) {
        streamsJob?.cancel()
        _state.update { it.copy(streamsLoading = true, streamsFailure = null) }
        streamsJob = work.launch {
            try {
                val streams = source.fetchStreams(entry, type, videoId)
                // A support or other external link can precede a usable media choice in a Bridge
                // response. Keep the provider's ordering within playable and unsupported groups.
                ensureActive()
                _state.update { it.copy(streams = streams.sortedBy { choice -> !choice.playable }, streamsLoading = false, streamsFailure = null) }
            } catch (e: AddonException) {
                _state.update { it.copy(streamsLoading = false, streamsFailure = e.failure) }
            }
        }
    }

    private fun entry(id: String): AddonEntry? = _state.value.addons.firstOrNull { it.manifest.id == id }

    private fun catalogOf(entry: AddonEntry, route: AddonRoute.Items): AddonCatalog? =
        catalogsFor(entry).firstOrNull { it.type == route.catalogType && it.id == route.catalogId }
}
