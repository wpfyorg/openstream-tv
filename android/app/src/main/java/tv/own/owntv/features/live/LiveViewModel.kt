@file:OptIn(ExperimentalCoroutinesApi::class, FlowPreview::class)

package tv.own.owntv.features.live

import tv.own.owntv.core.epg.displayLogoUrl
import android.content.Context
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.paging.Pager
import androidx.paging.PagingConfig
import androidx.paging.PagingData
import androidx.paging.PagingSource
import androidx.paging.cachedIn
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.android.awaitFrame
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.withIndex
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.paging.filter
import androidx.paging.map
import tv.own.owntv.core.customize.CustomizationStore
import tv.own.owntv.core.customize.CustomizeKeys
import tv.own.owntv.features.customize.MoveTarget
import tv.own.owntv.core.customize.CategoryRestorePlan
import tv.own.owntv.core.customize.planCategoryRestore
import tv.own.owntv.core.customize.restoreCategoryToDefault
import tv.own.owntv.core.epg.CatchupUrl
import tv.own.owntv.core.live.StreamGrant
import tv.own.owntv.core.recording.RecordingSchedule
import tv.own.owntv.core.customize.SectionCustomizations
import tv.own.owntv.core.customize.sealsItemIn
import tv.own.owntv.core.categorylock.lockAwareCatchupCount
import tv.own.owntv.core.categorylock.lockAwareCountsByContexts
import tv.own.owntv.core.categorylock.visibleOnceRead
import tv.own.owntv.core.categorylock.whileSealed
import tv.own.owntv.core.customize.CategoryMove
import tv.own.owntv.core.customize.CategoryRailEditor
import tv.own.owntv.core.customize.railCategories
import tv.own.owntv.core.database.dao.CategoryDao
import tv.own.owntv.core.database.dao.ChannelDao
import tv.own.owntv.core.database.dao.ContentOrderDao
import tv.own.owntv.core.database.dao.CustomCategoryDao
import tv.own.owntv.core.database.dao.FavoriteDao
import tv.own.owntv.core.database.dao.HistoryDao
import tv.own.owntv.core.database.dao.ProfileDao
import tv.own.owntv.core.database.dao.SourceDao
import tv.own.owntv.core.database.dao.resolveExistingProfileId
import tv.own.owntv.core.database.entity.ChannelEntity
import tv.own.owntv.core.database.entity.ContentOrderEntity
import tv.own.owntv.core.database.entity.FavoriteEntity
import tv.own.owntv.core.database.entity.SourceEntity
import tv.own.owntv.core.database.entity.WatchHistoryEntity
import tv.own.owntv.core.launcher.LauncherIntegrationRepository
import tv.own.owntv.core.model.MediaType
import tv.own.owntv.core.util.throttleLatest
import tv.own.owntv.core.model.SourceType
import tv.own.owntv.core.parser.XtEpgEntry
import tv.own.owntv.core.parser.XtreamClient
import tv.own.owntv.core.repository.activeProfileSources
import tv.own.owntv.core.settings.SourceOverrides
import tv.own.owntv.core.settings.SettingsRepository
import tv.own.owntv.player.LiveExoWatchdog
import tv.own.owntv.player.LiveProgramme
import tv.own.owntv.player.OwnTVPlayer
import tv.own.owntv.ui.components.OwnTVIcon
import tv.own.owntv.core.live.LiveTimeshift
import tv.own.owntv.core.live.LiveKey
import tv.own.owntv.core.live.LiveBuiltIns
import tv.own.owntv.core.live.liveLandingKey
import tv.own.owntv.features.playback.NativeTuneChannel
import tv.own.owntv.features.search.positionOf
import tv.own.owntv.core.live.isChannelVisible
import tv.own.owntv.core.live.liveCountFlow
import tv.own.owntv.core.live.livePagingSource
import tv.own.owntv.core.live.serialize
import tv.own.owntv.core.live.EpgNowNext
import tv.own.owntv.core.live.LiveEpgReader
import tv.own.owntv.core.live.LiveArchiveUrls
import tv.own.owntv.core.live.CatchupContinue
import tv.own.owntv.features.addons.AddonChannelFacets
import tv.own.owntv.features.addons.AddonCombinedSourceChoice
import tv.own.owntv.features.addons.AddonException
import tv.own.owntv.features.addons.AddonLiveFilters
import tv.own.owntv.features.addons.AddonLivePlaylist
import tv.own.owntv.features.addons.AddonLiveTopic
import tv.own.owntv.features.addons.addonNowNext
import tv.own.owntv.features.addons.stripChoice
import tv.own.owntv.features.addons.toAddonProgramme
import tv.own.owntv.features.addons.withStripCountries
import tv.own.owntv.features.addons.withStripLanguages
import tv.own.owntv.features.sources.SourceSelectionRef
import tv.own.owntv.features.sources.SourceSelectionStore
import tv.own.owntv.player.DirectTuneChannelInfo
import tv.own.owntv.player.DirectTuneResult

/** Search actions bind to the exact current projected row, never an equal stale row/name/id. */
internal fun isCurrentAddonSearchResult(rows: List<ChannelEntity>, channel: ChannelEntity): Boolean =
    rows.any { it === channel }

internal fun ChannelEntity.nativeTuneChannel(numberLabel: String? = null) =
    NativeTuneChannel(remoteId ?: id.toString(), name, displayLogoUrl, numberLabel)

class LiveViewModel internal constructor(
    private val appContext: Context,
    private val channelDao: ChannelDao,
    private val categoryDao: CategoryDao,
    private val favoriteDao: FavoriteDao,
    private val historyDao: HistoryDao,
    private val userDataWriter: tv.own.owntv.core.backup.UserDataWriter,
    private val profileDao: ProfileDao,
    private val sourceDao: SourceDao,
    private val settings: SettingsRepository,
    private val xtreamClient: XtreamClient,
    private val customize: CustomizationStore,
    private val launcherIntegrationRepository: LauncherIntegrationRepository,
    private val epgDao: tv.own.owntv.core.database.dao.EpgDao,
    /** Shared with the Guide: one now/next cache, so an invalidation reaches both screens. */
    private val epgReader: LiveEpgReader,
    val player: OwnTVPlayer,
    val previewEngine: tv.own.owntv.player.LivePreviewEngine,
    private val forceMpvStore: tv.own.owntv.core.player.ForceMpvStore,
    private val contentOrderDao: ContentOrderDao,
    private val customCategoryDao: CustomCategoryDao,
    private val streamUrlResolver: tv.own.owntv.core.stalker.StreamUrlResolver,
    private val guideMatches: tv.own.owntv.core.epg.GuideMatches,
    private val externalPlayerLauncher: tv.own.owntv.core.player.ExternalPlayerLauncher,
    private val recordings: tv.own.owntv.core.recording.RecordingManager,
    /** Keeps the preview pane off a one-stream playlist while a download is using it. */
    private val downloadWatchGuard: tv.own.owntv.core.download.DownloadWatchGuard,
    /** Home and the screensaver reach the tuner through these, in the same call that frees the engines. */
    private val engines: tv.own.owntv.player.PlaybackEngines,
    /**
     * Native provider playback: a channel whose Room source is a provider projection is resolved
     * here through the provider boundary and rendered by the Media3 engine (origin-scoped
     * media/key/licence headers and the one permitted 401/403 credential refresh) instead of the
     * playlist engines. The host holds the per-tune engine; it never writes the session store.
     */
    private val providerSessions: tv.own.owntv.providers.ProviderSessionManager,
    private val nativeResolver: tv.own.owntv.providers.playback.NativePlaybackResolver,
    /** Base client for the per-tune Media3 engine (the engine never inherits provider credentials). */
    private val okHttpClient: okhttp3.OkHttpClient,
    private val addonPlaylists: tv.own.owntv.features.addons.AddonPlaylistRepository,
    /** The committed iptv-org snapshot, for the Live strip's country join (never a fresh fetch). */
    private val iptvOrgFeed: tv.own.owntv.providers.iptvorg.IptvOrgFeed,
    /** Optional iptv-org country metadata; refreshed only when the strip's country pill is opened. */
    private val iptvOrgCountries: tv.own.owntv.providers.iptvorg.IptvOrgCountries,
    /** The one selection authority shared with the shell picker, Settings and the Guide. */
    private val sourceSelection: SourceSelectionStore,
    private val jioPlans: tv.own.owntv.providers.jiotv.JioTvPlanReader,
    private val database: tv.own.owntv.core.database.OwnTVDatabase,
) : ViewModel() {

    // --- "Record what I'm watching" --------------------------------------------------------------

    /**
     * The row opened for the channel currently being recorded off the player's own stream, or null.
     *
     * Held here rather than derived from the table because this recording belongs to *this* playing
     * stream: it ends when the stream does, and nothing in the database says which stream that was.
     */
    private val _playerRecording =
        MutableStateFlow<tv.own.owntv.core.database.entity.RecordingEntity?>(null)

    val playerRecording: StateFlow<tv.own.owntv.core.database.entity.RecordingEntity?> = _playerRecording

    /**
     * Start or stop recording the channel on screen, from its start time of *now*.
     *
     * **This fetches the channel itself rather than copying the open stream, and that is deliberate.**
     * The original design tapped mpv's `stream-record`, which costs no second connection — but that
     * copies bytes as they pass through mpv's stream layer, and an HLS channel never puts them there:
     * FFmpeg's `hls` demuxer opens each segment on its own. mpv accepted the instruction
     * (`Set property: stream-record="…" -> 1`) and wrote nothing, every time, on every HLS channel —
     * which on a normal IPTV playlist is all of them. Proven on the television's own mpv log.
     *
     * So it goes through the same engine as a scheduled recording, and inherits its behaviour: it
     * costs one of the playlist's connections, it **keeps running** when the channel is changed or the
     * player is left, and the Recordings screen can stop it. The connection is why
     * [RecordingManager.canRecordOn] is asked first — a refusal is a sentence, not a failed recording.
     */
    fun togglePlayerRecording(channel: ChannelEntity) {
        if (isAddonRow(channel)) return
        viewModelScope.launch {
            val open = _playerRecording.value
            if (open != null) {
                recordings.stop(open)
                _playerRecording.value = null
                return@launch
            }
            val pid = currentProfileId() ?: return@launch
            _playerRecording.value = startRecordingNow(channel, pid, nowNext.value?.now)
        }
    }

    /**
     * Record this channel from now, whether or not it is the one on screen.
     *
     * The guide's Record needs a programme to record, so a channel the provider publishes no guide
     * for cannot be recorded from there at all — and those are exactly the channels a user is most
     * likely to want kept. This is the same recording by another door: long-press the channel in the
     * list. With a programme on screen it ends when that programme does; with none it runs for
     * [RecordingSchedule.NO_GUIDE_RUNTIME_MINUTES] and is stopped from Downloads → Live TV.
     */
    fun recordNow(channel: ChannelEntity) {
        if (isProviderChannel(channel)) return
        viewModelScope.launch {
            val pid = currentProfileId() ?: return@launch
            // The programme is only known for the channel the guide pane is showing; from the list
            // this is a channel like any other, so its own now-programme is looked up here.
            startRecordingNow(channel, pid, epgReader.nowNext(channel, custom.value, epgOffset.value)?.now)
        }
    }

    /** Channels with a recording running right now, so their menu offers Stop instead of Record. */
    val recordingChannelIds: StateFlow<Set<Long>> = recordings.observeRunning()
        .map { rows -> rows.mapTo(HashSet()) { it.channelId } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptySet())

    /** Stop the running recording(s) of this channel, keeping what was captured. */
    fun stopRecordingOn(channel: ChannelEntity) {
        viewModelScope.launch {
            recordings.observeRunning().first().filter { it.channelId == channel.id }.forEach { row ->
                recordings.stop(row)
                if (_playerRecording.value?.id == row.id) _playerRecording.value = null
            }
        }
    }

    /** What already claims this channel's playlist over the window — the clash the dialog warns about. */
    suspend fun recordingClashes(channel: ChannelEntity, startMs: Long, stopMs: Long): List<tv.own.owntv.core.database.entity.RecordingEntity> {
        val window = RecordingSchedule.manualWindow(startMs, stopMs, System.currentTimeMillis()) ?: return emptyList()
        return recordings.clashesWith(channel.sourceId, window.first, window.last)
    }

    /** Record [channel] between two picked times (#2); [onScheduled] gets the start once it is saved. */
    fun scheduleRecording(channel: ChannelEntity, startMs: Long, stopMs: Long, onScheduled: (Long) -> Unit) {
        // A provider channel's streamUrl is a provider:// placeholder resolved only by the native
        // tune path; the recorder cannot open it, so it must not be scheduled.
        if (isProviderChannel(channel)) return
        viewModelScope.launch {
            val pid = currentProfileId() ?: return@launch
            recordings.scheduleManual(pid, channel, startMs, stopMs)?.let { onScheduled(it.programmeStartMs) }
        }
    }

    private suspend fun startRecordingNow(
        channel: ChannelEntity,
        profileId: Long,
        programme: tv.own.owntv.core.parser.XtEpgEntry?,
    ): tv.own.owntv.core.database.entity.RecordingEntity? {
        if (isProviderChannel(channel)) return null
        if (recordings.canRecordOn(channel.sourceId) !is StreamGrant.Allowed) return null
        val startMs = System.currentTimeMillis()
        // Start now: the programme is already under way and a live edge cannot be rewound, so the
        // pre-roll has nothing to reach back to. The end is the programme's own, padding included.
        val stopMs = programme
            ?.let { recordings.windowFor(it.startMs, it.stopMs).last }
            ?.takeIf { it > startMs }
            ?: (startMs + RecordingSchedule.NO_GUIDE_RUNTIME_MINUTES * 60_000L)
        return recordings.schedule(
            tv.own.owntv.core.database.entity.RecordingEntity(
                profileId = profileId,
                sourceId = channel.sourceId,
                channelId = channel.id,
                channelName = channel.name,
                channelIconUrl = channel.logoUrl,
                epgChannelId = channel.epgChannelId,
                streamUrl = channel.streamUrl,
                httpHeaders = channel.httpHeaders,
                title = programme?.title ?: channel.name,
                description = programme?.description,
                programmeStartMs = programme?.startMs ?: startMs,
                programmeStopMs = programme?.stopMs ?: stopMs,
                startMs = startMs,
                stopMs = stopMs,
            ),
        )
    }


    data class ChannelMoveState(val items: List<ChannelEntity>, val activeIndex: Int, val contextKey: String, val carried: Set<Long> = emptySet())
    private val _moveState = MutableStateFlow<ChannelMoveState?>(null)
    val moveState: StateFlow<ChannelMoveState?> = _moveState.asStateFlow()

    /** Hide and reorder a category from the rail — the same editor Settings → Customize writes through. */
    private val categoryEditor = CategoryRailEditor(customize, categoryDao, profileDao)

    private val _categoryMoveState = MutableStateFlow<CategoryMove?>(null)
    val categoryMoveState: StateFlow<CategoryMove?> = _categoryMoveState.asStateFlow()

    val livePreviewEnabled: StateFlow<Boolean> = settings.livePreviewEnabled
        .stateIn(viewModelScope, SharingStarted.Eagerly, true)

    /** "OK previews first" for Live TV: focus no longer plays the preview, OK does. */
    val livePreviewOnOk: StateFlow<Boolean> = settings.livePreviewOnOk
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    /** List ordering for this section (Playlist order vs A–Z), persisted in DataStore. */
    val sortMode: StateFlow<SettingsRepository.SortMode> = settings.sortLive
        .stateIn(viewModelScope, SharingStarted.Eagerly, SettingsRepository.SortMode.PLAYLIST)

    fun toggleSort() {
        viewModelScope.launch {
            settings.setSortLive(
                if (sortMode.value == SettingsRepository.SortMode.PLAYLIST) SettingsRepository.SortMode.ALPHA
                else SettingsRepository.SortMode.PLAYLIST,
            )
        }
    }

    internal val livePreviewAudio: StateFlow<Boolean> = settings.livePreviewAudio
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    /** Settings → "Channel numbers": shows the provider number in the lists and the player, and enables
     *  typing one to tune. Off hides every number without touching the stored data. Eager so a playback
     *  path can read [StateFlow.value] synchronously when building its [tv.own.owntv.player.MediaMeta]. */
    val showChannelNumbers: StateFlow<Boolean> = settings.directTune
        .stateIn(viewModelScope, SharingStarted.Eagerly, true)

    /** The "#123" the player shows under the channel name, in the top bar and on the channel card.
     *  Gating it here rather than at each call site means every playback path — Exo, mpv, Stalker —
     *  is covered by the one check, and a null simply omits the line as it did before numbers existed. */
    private fun channelNumberLabel(channel: ChannelEntity): String? =
        channel.number?.takeIf { showChannelNumbers.value }?.let { "#$it" }

    private data class Ctx(
        val profileId: Long,
        val sourceIds: List<Long>,
        val sourceNames: Map<Long, String>,
        /** Source rows that are native provider projections: native-only channels and categories. */
        val providerSourceIds: Set<Long>,
        /** The live iptv-org source row, when one is shown: the only profile the country join has. */
        val iptvOrgSourceId: Long? = null,
        val sourceSwitchPending: Boolean = false,
        val jioSourceId: Long? = null,
    )

    // Observe the active profile's sources REACTIVELY so adding/removing a playlist refreshes Live TV
    // immediately (it used to be read once at startup, so a new playlist showed nothing until restart).
    // Full sources by id — lets the synchronous play() paths tell a Stalker source (needs play-time
    // create_link resolution) from M3U/Xtream (final URL already stored) without a DB round-trip.
    private var sourceById: Map<Long, tv.own.owntv.core.database.entity.SourceEntity> = emptyMap()

    private val ctx: StateFlow<Ctx> = combine(
        activeProfileSources(settings, sourceDao),
        providerSessions.state,
        settings.defaultSourceId,
    ) { aps, providerState, selectedSourceId ->
            sourceById = aps.sources.associateBy { it.id }
            val activeProviderId = providerState.activeProvider?.wireId
            val pending = selectedSourceId == tv.own.owntv.providers.sync.SOURCE_SWITCH_PENDING_ID
            val liveIds = if (pending) emptyList() else aps.liveSourceIds.filter { id ->
                val source = aps.sources.firstOrNull { it.id == id }
                tv.own.owntv.providers.sync.isProviderSourceVisible(source?.url, providerState.activeProvider)
            }
            Ctx(
                aps.profileId,
                liveIds,
                aps.sources.filter { it.id in liveIds }.associate { it.id to it.name },
                aps.sources
                    .filter { tv.own.owntv.providers.sync.providerOfSourceUrl(it.url) != null }
                    .mapTo(mutableSetOf()) { it.id },
                aps.sources.firstOrNull { it.id in liveIds && it.url == tv.own.owntv.providers.sync.providerSourceUrl(tv.own.owntv.providers.ProviderId.IPTV_ORG) }?.id,
                pending,
                aps.sources.firstOrNull { it.id in liveIds && tv.own.owntv.providers.sync.providerOfSourceUrl(it.url) == tv.own.owntv.providers.ProviderId.JIOTV }?.id,
            )
        }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.Eagerly, Ctx(-1L, emptyList(), emptyMap(), emptySet()))

    internal val jioView = combine(ctx, providerSessions.state, sourceSelection.addonSelected) { c, session, addon ->
        Triple(c.profileId, c.jioSourceId.takeUnless { addon }, session)
    }.distinctUntilChanged().flatMapLatest { (profile, source, generation) ->
        val active = providerSessions.activeProviderSession()
        if (source == null || active == null || active.provider != tv.own.owntv.providers.ProviderId.JIOTV || active.revision != generation.revision)
            return@flatMapLatest flowOf(null)
        val account = jioPlans.store.accountKey(active.session)
        if (account.isEmpty()) return@flatMapLatest flowOf(null)
        val tick = flow {
            while (true) {
                emit(Unit)
                val evidence = jioPlans.refresh(active.session)
                emit(Unit)
                kotlinx.coroutines.delay(((evidence?.validUntilEpochMillis ?: (System.currentTimeMillis() + 60_000L)) - System.currentTimeMillis()).coerceIn(1_000L,60_000L))
            }
        }
        combine(tick, jioPlans.store.revision) { _, _ ->
            jioPlans.store.snapshot(account, profile, source, System.currentTimeMillis())
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    internal fun toggleJioView() {
        val current = jioView.value ?: return
        val all = tv.own.owntv.providers.jiotv.JioTvChannelView.ALL
        jioPlans.store.setView(current.account,current.profile,current.source, if (current.view == all) tv.own.owntv.providers.jiotv.JioTvChannelView.AVAILABLE else all)
    }

    private val addonPlaylist = MutableStateFlow<tv.own.owntv.features.addons.AddonLivePlaylist?>(null)
    val addonPlaylistAvailable: StateFlow<Boolean> = sourceSelection.addonAvailable
    val addonPlaylistSelected: StateFlow<Boolean> = sourceSelection.addonSelected
    private val addonFilterStore by lazy { appContext.getSharedPreferences("addon-live-filters", Context.MODE_PRIVATE) }
    private val _addonFilters = MutableStateFlow<AddonLiveFilters>(AddonLiveFilters())
    internal val addonFilters = _addonFilters.asStateFlow()
    private var addonProfileForFilters: Long? = null
    private var addonInitializedProfile: Long? = null
    private var addonActivation: Job? = null
    private var preserveAddonPlaybackOnInvalidation = false

    private fun loadAddonFilters(profile: Long?) {
        if (addonProfileForFilters == profile) return
        addonProfileForFilters = profile
        fun read(kind: String): Set<String> =
            if (profile == null) emptySet() else addonFilterStore.getStringSet("$profile:$kind", emptySet()).orEmpty().toSet()
        _addonFilters.value = AddonLiveFilters(read("groups"), read("countries"), read("languages"))
    }

    internal fun applyAddonFilters(profile: Long, filters: AddonLiveFilters) {
        viewModelScope.launch {
            if (addonPlaylists.activeAdultProfileId() != profile) return@launch
            loadAddonFilters(profile)
            saveAddonFilters(profile, filters)
        }
    }

    /** Called only after the suspending profile check; read-modify-write then cannot lose sibling facets. */
    private fun saveAddonFilters(profile: Long, filters: AddonLiveFilters) {
        addonFilterStore.edit()
            .putStringSet("$profile:groups", filters.groups)
            .putStringSet("$profile:countries", filters.countries)
            .putStringSet("$profile:languages", filters.languages)
            .apply()
        _addonFilters.value = filters
    }

    private fun updateAddonFilters(profile: Long, transform: (AddonLiveFilters) -> AddonLiveFilters) {
        viewModelScope.launch {
            if (addonPlaylists.activeAdultProfileId() != profile) return@launch
            loadAddonFilters(profile)
            saveAddonFilters(profile, transform(_addonFilters.value))
        }
    }

    internal suspend fun addonFilterOptions(profile: Long): AddonChannelFacets? {
        if (addonPlaylists.activeAdultProfileId() != profile) return null
        val playlist = addonPlaylist.value?.takeIf { it.snapshot.profileId == profile }
            ?: loadAddonSnapshot(profile)?.let { addonPlaylists.project(it) } ?: return null
        return withContext(Dispatchers.Default) { playlist.options() }
    }
    private var regularLiveKey: LiveKey = LiveKey.All

    fun checkAddonPlaylist() {
        viewModelScope.launch { sourceSelection.refreshAddonAvailability() }
    }

    private suspend fun loadAddonSnapshot(profileId: Long): tv.own.owntv.features.addons.AddonPlaylistSnapshot? =
        try { addonPlaylists.load(profileId) } catch (_: tv.own.owntv.features.addons.AddonException) { null }

    /** Select the cached add-on channels through the shared authority; the projection follows. */
    fun openAddonPlaylist() {
        viewModelScope.launch { sourceSelection.select(SourceSelectionRef.Addon) }
    }

    /** Clearing the shared selection is enough: the collector below closes the projection. */
    fun closeAddonPlaylist() {
        sourceSelection.clearAddon()
    }

    /**
     * Keep the Live projection in step with the one selection authority. This is the narrow entry
     * point Live owns: choosing an add-on elsewhere opens the same cached list, and choosing a
     * provider/playlist closes it without changing that provider/playlist's own filter.
     */
    private fun applyAddonSelection(profileId: Long?) {
        if (profileId == null) {
            clearPendingAddonPick()
            val wasInitialized = addonInitializedProfile != null
            addonInitializedProfile = null
            addonActivation?.cancel()
            val hadProjection = addonPlaylist.value != null
            if (!wasInitialized && !hadProjection) return
            if (hadProjection) {
                addonPlaylist.value = null
                invalidateAddonGuide()
                if (!preserveAddonPlaybackOnInvalidation) stopNativeTune()
                stopPreview()
            }
            preserveAddonPlaybackOnInvalidation = false
            // Back on the provider profile's rail: the remembered scope goes through the same
            // folder/topic invariant as a pick, so a folder remembered under a topic cannot restore
            // a pair whose intersection is empty. The country is independent and stays.
            requestedFilters.value = filtersForScope(requestedFilters.value, regularLiveKey)
            _selected.value = regularLiveKey
            _search.value = ""
            return
        }
        val isNewAddonSource = addonInitializedProfile != profileId
        if (isNewAddonSource) {
            if (addonInitializedProfile == null) regularLiveKey = _selected.value
            addonInitializedProfile = profileId
            // Initialize the source transition before any suspending projection work. A newer
            // metadata publication may supersede this projection, but must not retain the previous
            // provider's preview or search on the newly selected source.
            stopPreview()
            _selected.value = LiveKey.All
            _search.value = ""
        }
        addonActivation?.cancel()
        addonActivation = viewModelScope.launch {
            val snapshot = loadAddonSnapshot(profileId)
            val playlist = try {
                snapshot?.let { addonPlaylists.project(it) }
            } catch (_: tv.own.owntv.features.addons.AddonException) {
                null
            }
            if (sourceSelection.addonProfileId.value != profileId) return@launch
            if (snapshot != null && playlist != null && (!addonPlaylists.isCurrent(snapshot) ||
                    sourceSelection.addonProfileId.value != profileId ||
                    addonPlaylists.published.value !== snapshot ||
                    addonPlaylists.channelData.data.value.release != playlist.dataRelease)) return@launch
            if (playlist == null) {
                // The cache was removed, the add-on set changed, or the profile is no longer
                // eligible between the selection and this load. Drop the selection so the pill and
                // Settings do not keep claiming a source that cannot be shown.
                sourceSelection.clearAddon()
                return@launch
            }
            loadAddonFilters(profileId)
            val current = addonPlaylist.value
            if (current != null && current.snapshot.profileId == profileId &&
                (current.dataRelease != playlist.dataRelease || current.snapshot.publicationOrder >= playlist.snapshot.publicationOrder)
            ) return@launch
            publishAddonProjection(playlist)
        }
    }

    internal fun isAddonRow(channel: ChannelEntity): Boolean = channel.sourceId == 0L && channel.id < 0L

    /** The selected profile's projection identity; a refresh may rebuild equal ChannelEntity values. */
    internal val addonSearchProjection = combine(addonPlaylist, sourceSelection.addonProfileId) { playlist, profile ->
        playlist?.takeIf { it.snapshot.profileId == profile }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    internal fun watchAddonSearchResult(channel: ChannelEntity): Boolean {
        val current = addonPlaylist.value ?: return false
        if (current.snapshot.profileId != sourceSelection.addonProfileId.value || !isCurrentAddonSearchResult(current.channels, channel)) return false
        return watchFullscreen(channel, current.channels)
    }

    internal fun addonChoices(channel: ChannelEntity): List<tv.own.owntv.features.addons.AddonCombinedSourceChoice> =
        addonPlaylist.value?.rows?.get(channel.id)?.sources.orEmpty()

    /** Empty for zero/one active Live source so single-playlist layouts stay unchanged. */
    val providerNames: StateFlow<Map<Long, String>> = ctx
        .map { c -> c.sourceNames.takeIf { it.size > 1 } ?: emptyMap() }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyMap())

    /** Sources whose channels only play through the native tune path (no playlist engine). */
    val providerSourceIds: StateFlow<Set<Long>> = ctx
        .map { it.providerSourceIds }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptySet())

    // --- Native provider live playback --------------------------------------------------------------
    // A channel whose Room source is a provider projection never opens the playlist engines: its
    // stream is resolved per tune through the provider boundary and rendered by the Media3 engine
    // with the provider's origin-scoped media/key/licence headers. The original player chrome drives
    // it through the [tv.own.owntv.player.PlaybackEngine] adapter in [NativeTuneUi].

    private val nativeHost = tv.own.owntv.features.playback.NativeLiveTuneHost(
        context = appContext,
        client = okHttpClient,
        manager = providerSessions,
        resolver = nativeResolver,
        scope = viewModelScope,
    )

    private val nativePreviewHost = tv.own.owntv.features.playback.NativeLiveTuneHost(
        context = appContext,
        client = okHttpClient,
        manager = providerSessions,
        resolver = nativeResolver,
        scope = viewModelScope,
        previewOnly = true,
    )

    /** The open provider tune, or null while no provider channel is playing. */
    val nativeTune: StateFlow<tv.own.owntv.features.playback.NativeTuneUi?> = nativeHost.tune
    val nativeTuneDismissals = nativeHost.dismissals
    private val addonHandoffs = AddonPlaybackHandoff()
    internal val addonHandoff = addonHandoffs.active
    private data class PendingAddonPick(
        val token: Long,
        val channel: ChannelEntity,
        val playlist: AddonLivePlaylist,
        val preferred: AddonCombinedSourceChoice?,
    )
    private var pendingAddonPick: PendingAddonPick? = null
    private var addonFrameJob: Job? = null

    /** The provider behind a channel's source row, or null for an ordinary playlist channel. */
    private fun providerOf(channel: ChannelEntity): tv.own.owntv.providers.ProviderId? =
        tv.own.owntv.providers.sync.providerOfSourceUrl(sourceById[channel.sourceId]?.url)
            ?: tv.own.owntv.providers.sync.providerOfChannelStream(channel.streamUrl)

    /** Ordinary playlist channels always open; a provider channel only while its session is active. */
    private fun isProviderPlayable(provider: tv.own.owntv.providers.ProviderId?): Boolean =
        tv.own.owntv.providers.sync.isProviderPlaybackAllowed(
            provider,
            providerSessions.state.value.activeProvider,
        )

    /** True for a provider projection row; false for an ordinary playlist/local channel. */
    fun isProviderChannel(channel: ChannelEntity): Boolean = isAddonRow(channel) || providerOf(channel) != null

    /** Shell CH+/− and the channel overlay use LiveZapList. The decoder needs only the chosen row. */
    private fun playNative(channel: ChannelEntity, provider: tv.own.owntv.providers.ProviderId) {
        // Already inside live.launch: the previous job has been cancelled, not the current pick.
        releasePlaylistPlaybackForNative()
        nativeHost.open(provider, channel.nativeTuneChannel(channelNumberLabel(channel)))
    }

    private fun releasePlaylistPlaybackForNative() {
        // Core's releaseForArchive also stops the shared preview ExoPlayer and evicts its HTTP pool.
        // Stopping previewEngine a second time starts another eviction thread on every native tune.
        live.releaseForArchive()
        runCatching { player.stop() }
    }

    /** Stops the open provider tune and releases its player. Idempotent. */
    fun stopNativeTune() {
        clearPendingAddonPick()
        nativeHost.stop()
    }

    private fun clearPendingAddonPick() {
        pendingAddonPick = null
        addonFrameJob?.cancel()
        addonFrameJob = null
        addonHandoffs.invalidate()
    }

    /** The app became invisible: release the native tune's decoder like the other engines. */
    fun onNativeBackground() {
        addonHandoffs.background()
        addonFrameJob?.cancel()
        addonFrameJob = null
        nativeHost.background()
    }

    /** Capture before the asynchronous seal check so an intervening background makes it stale. */
    fun onNativeForegroundRequested(): Long = addonHandoffs.requestForeground()

    /** Resume only after the matching foreground event passed the seal check. */
    fun onNativeForeground(epoch: Long) {
        if (!addonHandoffs.authorizeForeground(epoch)) return
        val pending = pendingAddonPick
        if (pending != null && addonHandoffs.isCurrent(pending.token)) {
            startAddonFrameGate(pending, retained = nativeTune.value)
        } else {
            nativeHost.foreground()
        }
    }

    /**
     * The Stage playlist mark per source, coloured by the playlist's position in the
     * profile's list — the order the playlist switcher uses. Empty with one playlist, like [providerNames].
     */
    val playlistMarks: StateFlow<Map<Long, tv.own.owntv.ui.stage.PlaylistMark>> =
        tv.own.owntv.providers.sync.providerVisibleSources(
            activeProfileSources(settings, sourceDao),
            providerSessions,
        )
            .map { aps ->
                if (aps.liveSourceIds.size < 2) emptyMap()
                else aps.sources.withIndex().associate { (i, s) -> s.id to tv.own.owntv.ui.stage.PlaylistMark.of(s.name, i) }
            }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyMap())

    private val folderContextKeys: StateFlow<Map<Long, String>> = ctx
        .flatMapLatest { c ->
            if (c.profileId < 0) flowOf(emptyMap())
            else categoryDao.observe(c.sourceIds, MediaType.LIVE).map { cats ->
                cats.associateBy({ it.id }, { CustomizeKeys.category(it) })
            }
        }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyMap())

    /** Contexts that actually have manual-order rows: only those folders pay the
     *  unindexable content_order join-sort; everything else stays on the plain indexed query. */
    private val orderedContexts: StateFlow<Set<String>> = ctx
        .flatMapLatest { c ->
            if (c.profileId < 0) flowOf(emptySet())
            else contentOrderDao.observeContextKeys(c.profileId, MediaType.LIVE).map { it.toSet() }
        }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptySet())

    private val _selected = MutableStateFlow<LiveKey>(LiveKey.All)
    val selectedKey: StateFlow<LiveKey> = _selected.asStateFlow()

    // A playlist switch can leave a category of the previous playlist selected. The rail no longer lists
    // it, so the heading fell back to the rail's first row while the titles kept coming from that old
    // category. Back to All whenever the selected folder is not on one of the playlists now shown.
    init {
        viewModelScope.launch {
            ctx.filter { it.profileId >= 0L }.map { it.sourceIds }.distinctUntilChanged().drop(1).collect { ids ->
                val key = _selected.value as? LiveKey.Folder ?: return@collect
                val sourceId = categoryDao.getById(key.id)?.sourceId
                if (sourceId == null || sourceId !in ids) _selected.value = LiveKey.All
            }
        }
    }

    private val _search = MutableStateFlow("")
    val searchQuery: StateFlow<String> = _search.asStateFlow()

    private val _previewChannel = MutableStateFlow<ChannelEntity?>(null)
    val previewChannel: StateFlow<ChannelEntity?> = _previewChannel.asStateFlow()

    /**
     * The channel the preview pane was last asked to play — by a preview or a full-screen tune, whose
     * stream the pane takes back on return. Usually [previewChannel]; with "OK previews first" on in
     * Live TV the highlight moves on while this stays, so the pane keeps playing what OK chose.
     */
    private val _paneChannel = MutableStateFlow<ChannelEntity?>(null)
    val paneChannel: StateFlow<ChannelEntity?> = _paneChannel.asStateFlow()

    /**
     * The channel the mini player is playing while the user browses Live TV or the Guide behind it.
     * Focus still moves [_previewChannel] (the info pane follows the highlighted row), so the playing
     * channel is kept here and put back when the player is expanded: the HUD's guide card, Record,
     * CH+/-, Multiview and catch-up all read [_previewChannel] and must act on what is playing, not on
     * the row last highlighted. Null when no browse moved away from it.
     */
    private val miniPlaying = MutableStateFlow<ChannelEntity?>(null)
    @Volatile private var miniOpen = false

    /** The channel the player is on: during a mini-player browse, the one playing, not the one highlighted. */
    val playingChannel: ChannelEntity? get() = miniPlaying.value ?: _previewChannel.value
    val playingChannelId: Flow<Long?> = combine(miniPlaying, previewChannel) { held, highlighted ->
        (held ?: highlighted)?.id
    }.distinctUntilChanged()

    /** The shell's player mode: [mini] while the mini player is up, [open] while any player is. */
    fun onPlayerMode(mini: Boolean, open: Boolean) {
        miniOpen = mini
        if (mini) return
        val playing = miniPlaying.value ?: return
        if (open && _previewChannel.value?.id != playing.id) _previewChannel.value = playing
        miniPlaying.value = null
    }

    /** Focus moved [_previewChannel] to [channel]; keep what the mini player is playing first. */
    private fun browseTo(channel: ChannelEntity) {
        if (miniOpen && miniPlaying.value == null) _previewChannel.value?.takeIf { it.id != channel.id }?.let { miniPlaying.value = it }
        _previewChannel.value = channel
    }

    /** [channel] is being tuned: it is what plays now, wherever the player is. */
    private fun tuned(channel: ChannelEntity) {
        _previewChannel.value = channel
        miniPlaying.value = null
        _paneChannel.value = channel
    }

    /** Every guide read this screen makes, and the now/next cache that used to live here — see
     *  [LiveEpgReader]. The shift it applies is passed in at each call, so this view model stays the
     *  single place that knows a customization changed. */

    /** The same candidate set the Guide's picker uses — filtered by no source. */
    private val guideCandidates = tv.own.owntv.core.epg.GuideCandidates(epgDao)

    /** Catch-up and live-rewind archive URL construction — see [LiveArchiveUrls]. */
    private val archiveUrls = LiveArchiveUrls(sourceDao, xtreamClient, streamUrlResolver, settings)

    /** Bumped when a channel's EPG mapping changes so [nowNext] reloads for the same focused channel. */
    private val epgRefresh = MutableStateFlow(0)

    // ---- Live rewind / timeshift -------------------------------------------------------------------
    // Watch a catch-up-capable live channel a few minutes behind the live edge (a missed goal, etc.) using
    // the provider's rolling archive (Xtream timeshift / M3U catchup), then jump back to live. The archive
    // is a VOD-style stream on mpv (isArchive, mid-GOP tolerant); "Go to live" returns to ExoPlayer.
    //
    // How far back the user is, when to reload and the counters that run while an archive plays all live
    // in [LiveTimeshift]. This view model keeps only what opening a stream needs.
    private val timeshift = LiveTimeshift(
        scope = viewModelScope,
        playback = object : LiveTimeshift.Playback {
            override val positionMs: Long get() = player.position.value
            override val hasError: Boolean get() = player.error.value != null
            override val hasActiveStream: Boolean get() = player.hasActiveStream
        },
        loadArchive = ::loadArchiveStream,
        onLiveEdge = { goToLive() },
        // A channel without catch-up rewinds into its own saved copy. Forwarded, because the
        // controller is built further down.
        local = object : LiveTimeshift.Local {
            override fun windowSec(ch: ChannelEntity): Int? = live.localRewind.windowSec(ch)
            override fun depthSec(): Int = live.localRewind.depthSec()
            override fun watchingWallMs(): Long? = live.localRewind.watchingWallMs()
            override fun liveEdgeWallMs(): Long? = live.localRewind.liveEdgeWallMs()
            override fun seek(wallMs: Long?) = live.localRewind.seek(wallMs)
        },
    )

    /** "Watching" clock: the wall-clock instant actually on screen. During archive playback the HUD
     *  clock alone is misleading — it reads 10:00 while the picture is yesterday at 13:00. Null
     *  whenever the picture IS the present (live edge, or a movie/episode). */
    val watchingWallMs: StateFlow<Long?> = timeshift.watchingWallMs


    /** Now/next for the focused channel, fetched (debounced) — each answer with the id of the channel it
     *  was looked up for, so [zapGuide] can tell a stale one. [nowNext] is the answer alone. */
    private val keyedNowNext: StateFlow<Pair<Long?, EpgNowNext?>> = combine(_previewChannel, epgRefresh) { ch, tick -> ch to tick }
        .debounce(350)
        .distinctUntilChanged { a, b -> a.first?.id == b.first?.id && a.second == b.second }
        .mapLatest { (ch, _) ->
            ch?.id to ch?.let {
                if (isAddonRow(it)) {
                    val now = System.currentTimeMillis()
                    addonSchedule(listOf(it), now, nextWindowMs = 6 * 60 * 60 * 1000L)[it.id]?.addonNowNext(now)
                } else epgReader.nowNext(it, custom.value, epgOffset.value)
            }
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null to null)

    val nowNext: StateFlow<EpgNowNext?> = keyedNowNext.map { it.second }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    /**
     * Now/next for the channel-change banner. Null until the answer is for the channel actually on
     * screen: [nowNext] is debounced, so for a moment after a zap it still holds the previous channel's
     * programme, and the banner would otherwise name the new channel over the old one's show.
     */
    val zapGuide: StateFlow<EpgNowNext?> = combine(keyedNowNext, _previewChannel) { (id, epg), ch ->
        epg.takeIf { id != null && id == ch?.id }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    /**
     * "PLAYING / THEN" — what was on air at the moment being replayed. Null unless an archive is on
     * screen, so the HUD simply omits the card the rest of the time.
     *
     * Keyed on the watched instant rounded to the minute, not the raw value: [watchingWallMs] ticks
     * every second, and the answer can only change when a programme boundary is crossed. Without that
     * rounding this would hit the guide database once a second for the whole of a replay.
     */
    val archiveNowNext: StateFlow<EpgNowNext?> = combine(
        _previewChannel,
        watchingWallMs.map { ms -> ms?.let { it / 60_000L } }.distinctUntilChanged(),
        epgRefresh,
    ) { ch, minute, _ -> Triple(ch, minute, Unit) }
        .mapLatest { (ch, minute, _) ->
            if (ch == null || minute == null) null
            else epgReader.nowNextAt(ch, minute * 60_000L, custom.value, epgOffset.value)
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    /**
     * The playing channel's guide entries, for the player's live timeline: they become the programme
     * boundary ticks drawn on the bar and the name the scrub bubble reads out. Keyed on the channel
     * alone — scrubbing must not re-query the guide, the whole two-hour window is already here.
     */
    val timelineProgrammes: StateFlow<List<LiveProgramme>> =
        combine(_previewChannel, epgRefresh) { ch, tick -> ch to tick }
            .distinctUntilChanged { a, b -> a.first?.id == b.first?.id && a.second == b.second }
            .mapLatest { (ch, _) ->
                ch?.let { catchupProgrammes(it).map { p -> LiveProgramme(p.startMs, p.stopMs, p.title) } }.orEmpty()
            }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    /**
     * The focused channel's REAL category name — resolved from its `categoryId`, NOT from whatever rail
     * item the user is currently browsing (Favorites / History / All are browse contexts, not the
     * channel's actual category). Null when the channel has no category or it can't be resolved.
     * Drives the category chip + genre-dot in the preview pane's metadata row.
     */
    val previewCategoryName: StateFlow<String?> = _previewChannel
        .mapLatest { ch ->
            val id = ch?.categoryId ?: return@mapLatest null
            delay(150) // a quick scroll cancels this before the lookup runs
            categoryDao.getById(id)?.name
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)
    /** This profile's customizations for Live TV, null until read: the item lists wait for them. */
    private val customOnceRead: StateFlow<SectionCustomizations?> = ctx
        .flatMapLatest { c -> customize.visibleOnceRead(c.profileId, MediaType.LIVE) }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    /** This profile's hide/rename/reorder customizations for Live TV. */
    private val custom: StateFlow<SectionCustomizations> = customOnceRead.filterNotNull()
        .stateIn(viewModelScope, SharingStarted.Eagerly, SectionCustomizations())

    /** Global guide shift (minutes); a per-channel override in [custom] wins over it. Changing it
     *  drops the now/next cache so the details pane reflects the new offset straight away. */
    // The first value is the stored one, not a change — and it can arrive synchronously during
    // construction, before nowPlayingCache below exists (a monitor-enter NPE on cold start).
    private val epgOffset: StateFlow<Int> = settings.epgOffsetMinutes
        .withIndex()
        .onEach { if (it.index > 0) { epgReader.clearCache(); epgRefresh.value++; clearNowPlaying() } }
        .map { it.value }
        .stateIn(viewModelScope, SharingStarted.Eagerly, 0)

    /** The user's custom combined categories with live member counts — the "Move to…" dialog's list. */
    val moveTargets: StateFlow<List<MoveTarget>> = combine(ctx, custom) { c, cust -> c to cust }
        .flatMapLatest { (c, cust) ->
            if (c.profileId < 0 || cust.customCategories.isEmpty()) flowOf(emptyList())
            else customCategoryDao.lockAwareCountsByContexts(
                c.profileId, MediaType.LIVE,
                cust.customCategories.map { it.id }, c.sourceIds.ifEmpty { listOf(-1L) }, cust.sealedCategoryIds,
            ).map { counts ->
                cust.customCategories.map { cc ->
                    MoveTarget(
                        id = cc.id,
                        displayName = cust.categoryNames[cc.id] ?: cc.name,
                        count = counts.firstOrNull { it.contextKey == cc.id }?.count ?: 0,
                    )
                }
            }
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    /** The stable key of a provider folder ([null] when the folder vanished) — the Move dialog's origin. */
    fun folderKey(id: Long): String? = folderContextKeys.value[id]

    /** Creates a custom category — the Move dialog's "＋ New category…" flow. */
    fun createCustomCategory(name: String) {
        viewModelScope.launch {
            val pid = currentProfileId() ?: return@launch
            customize.createCustomCategory(pid, MediaType.LIVE, name)
        }
    }

    /**
     * Moves (or copies, [keepInOrigin]) one channel into a custom category. The item is
     * appended at the category's tail (maxPosition + 1). Without [keepInOrigin] the item leaves its
     * origin: a favorite row is deleted, a custom-category membership row is deleted, and a provider
     * folder is marked in movedFromOrigin — the pager chain then drops it from that folder while
     * keeping it in All / search / recent.
     */
    fun moveToCategory(itemKey: String, itemId: Long, originKey: String, targetId: String, keepInOrigin: Boolean) {
        if (targetId == originKey) return
        viewModelScope.launch {
            val pid = currentProfileId() ?: return@launch
            customCategoryDao.appendItem(pid, MediaType.LIVE, targetId, itemId)
            if (!keepInOrigin) {
                when {
                    originKey == ContentOrderEntity.FAV_CONTEXT -> userDataWriter.removeFavorite(pid, MediaType.LIVE, itemId)
                    CustomizeKeys.isCustom(originKey) -> userDataWriter.removeCustomCategoryMember(pid, MediaType.LIVE, originKey, itemId)
                    else -> customize.setItemMovedFromOrigin(pid, MediaType.LIVE, itemKey, originKey, moved = true)
                }
            }
        }
    }

    /**
     * Category DB ids of the profile's hidden categories. Hiding a category used to only drop its rail
     * folder — its channels still showed in "All Channels", search and recently-watched (so hiding the
     * adult groups left them all visible under ALL). Resolving the hidden category keys to ids here lets
     * those lists filter the channels out, so hiding a group hides its channels everywhere.
     */
    private val hiddenCategoryIds: StateFlow<Set<Long>> = ctx
        .flatMapLatest { c ->
            if (c.profileId < 0) {
                flowOf(emptySet())
            } else {
                combine(categoryDao.observe(c.sourceIds, MediaType.LIVE), custom, profileDao.observeById(c.profileId)) { cats, cust, profile ->
                    tv.own.owntv.core.content.AdultCategoryClassifier.hiddenCategoryIds(
                        cats,
                        cust.hiddenCategories,
                        profile?.isKids == true,
                    )
                }
            }
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptySet())

    /** The locked provider folders not open this session: their channels leave every count. */
    private val sealedCategoryIds: Flow<Set<Long>> = custom.map { it.sealedCategoryIds }.distinctUntilChanged()

    /** Customizations + resolved hidden-category ids, bundled so the list pipeline takes one flow. */
    private data class CustState(val cust: SectionCustomizations, val hiddenCats: Set<Long>)
    private val custResolved: StateFlow<CustState?> = combine(customOnceRead, hiddenCategoryIds) { c, h -> c?.let { CustState(it, h) } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    /**
     * The rail with the context it was built for, so the category restore can tell a rail complete for
     * this profile and these playlists from the one still on screen from before a switch. Built from that
     * profile's own category edits, read here rather than through [custom]: that one starts empty and
     * keeps the previous profile's edits for a moment after a switch, and a rail built from either
     * lacks the profile's custom categories and shows its hidden ones.
     */
    private val railSnapshot: StateFlow<Pair<Ctx?, List<LiveRailItem>>> = ctx
        .flatMapLatest { c ->
            if (c.profileId < 0) flowOf(null to defaultRail)
            else combine(
                categoryDao.observe(c.sourceIds, MediaType.LIVE),
                customize.visibleOnceRead(c.profileId, MediaType.LIVE).filterNotNull(),
                combine(sortMode, settings.liveBuiltIns) { s, b -> s to b },
                // Catch-up sits between History and All, but ONLY when the provider actually advertises
                // an archive — otherwise every user without catch-up gets a folder that can never fill.
                channelDao.lockAwareCatchupCount(c.sourceIds.ifEmpty { listOf(-1L) }, sealedCategoryIds).distinctUntilChanged(),
                profileDao.observeById(c.profileId),
            ) { cats, cust, (sort, builtIns), catchupCount, profile ->
                // The categories follow the sort chip too (A–Z by shown name, custom categories
                // included); a category the user moved keeps its place in either sort. Custom categories
                // ride the SAME customization keys, so renames/hides/reorders apply to them too.
                val folders = cats.railCategories(
                    cust,
                    kids = profile?.isKids == true,
                    alphabetical = sort == SettingsRepository.SortMode.ALPHA,
                )
                val multiSourceNames = c.sourceNames.takeIf { it.size > 1 }.orEmpty()
                val categoriesById = cats.associateBy { it.id }
                c to railWithCatchup(catchupCount > 0, builtIns) + folders.map { e ->
                    val sourceId = e.categoryId?.let(categoriesById::get)?.sourceId
                    LiveRailItem(
                        key = e.categoryId?.let { LiveKey.Folder(it) } ?: LiveKey.Custom(e.customId!!),
                        title = e.displayName, locked = e.locked, sealed = e.sealed,
                        providerName = sourceId?.let(multiSourceNames::get),
                        sourceId = sourceId,
                    )
                }
            }
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null to defaultRail)

    val railItems: StateFlow<List<LiveRailItem>> = railSnapshot
        .combine(addonPlaylist) { snapshot, addon ->
            if (addon == null) snapshot.second else defaultRail.filter { it.key == LiveKey.All }
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), defaultRail)

    // --- The top strip's group and country choices ----------------------------------------------
    // Two shapes over the same surface. A provider profile keeps one browse position (scope plus
    // topic/country filters, reconciled by LiveBrowseSelection's folder/topic invariant); a cached
    // add-on playlist maps its single-choice chips onto the same persisted per-profile filter sets
    // the Add-ons settings dialog manages. Neither path re-scans or fetches on its own.

    private val requestedFilters = MutableStateFlow(LiveBrowseFilters())
    private val browseFiltersPaused = MutableStateFlow(false)

    /** The country pill is offered only while an iptv-org source is one of the profile's live sources. */
    val showCountryFilter: StateFlow<Boolean> = ctx.map { it.iptvOrgSourceId != null }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    /** The strip's topic chips: the rail's open category folders (provider profiles only). */
    val topics: StateFlow<List<LiveRailItem>> = railItems
        .map { items -> items.filter { it.key is LiveKey.Folder && !it.sealed } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    // The committed iptv-org snapshot joined with the optional country metadata. Both are the
    // process's existing caches; nothing here triggers a fetch (the pill refresh is click-time).
    private val channelsByCountry = combine(iptvOrgFeed.committedEntries, iptvOrgCountries.countryByTvgId) { entries, countries ->
        tv.own.owntv.providers.iptvorg.iptvOrgChannelsByCountry(entries.orEmpty(), countries)
    }.flowOn(kotlinx.coroutines.Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyMap())

    val countryCodes: StateFlow<Set<String>> = channelsByCountry.map { it.keys }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptySet())

    internal val browseFilters: StateFlow<LiveBrowseFilters> =
        combine(requestedFilters, browseFiltersPaused, topics, countryCodes, showCountryFilter) { filters, paused, rail, codes, countryVisible ->
            if (paused) LiveBrowseFilters()
            else filters.available(rail.mapTo(mutableSetOf()) { (it.key as LiveKey.Folder).id }, if (countryVisible) codes else emptySet())
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), LiveBrowseFilters())

    /** The country pill's click: refresh the metadata (bounded, backed off) and reuse the caches. */
    fun loadCountryMetadata() {
        if (ctx.value.iptvOrgSourceId == null) return
        viewModelScope.launch { iptvOrgFeed.entries() }
        viewModelScope.launch { iptvOrgCountries.refresh() }
    }

    fun selectCountry(code: String?) {
        requestedFilters.value = requestedFilters.value.copy(countryCode = code)
    }

    fun selectTopic(id: Long?) {
        // Under a More-screen pin the strip is hidden: applying a topic before select() bails out
        // would only leave a filter the restored browse section never agreed to.
        if (lockedKey != null) return
        // Choosing a topic while a category folder is open leaves the folder for All channels: the
        // topic is the category selection now, and folder + disjoint topic is always an empty list.
        val selection = LiveBrowseSelection(_selected.value, requestedFilters.value).withTopic(id)
        requestedFilters.value = selection.filters
        if (selection.scope != _selected.value) select(selection.scope)
    }

    private val browseMatch = combine(browseFilters, channelsByCountry) { filters, byCountry ->
        filters.topicId to filters.countryCode?.let(byCountry::get)
    }.distinctUntilChanged()

    // Top-level topics are reviewed/recognized categories, not catalogue/provider names.
    internal val addonTopics: StateFlow<Set<AddonLiveTopic>> = addonPlaylist
        .map { playlist -> playlist?.topicOptions().orEmpty() }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptySet())

    private val requestedAddonTopic = MutableStateFlow<Pair<Long, AddonLiveTopic>?>(null)
    private fun matchingAddonTopic(playlist: AddonLivePlaylist, request: Pair<Long, AddonLiveTopic>?): AddonLiveTopic? =
        request?.second?.takeIf { request.first == playlist.snapshot.profileId }

    internal val addonTopicChoice: StateFlow<AddonLiveTopic?> = combine(addonPlaylist, requestedAddonTopic) { playlist, request ->
        playlist?.let { matchingAddonTopic(it, request) }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    val addonCountries: StateFlow<List<String>> = addonPlaylist
        .map { playlist -> playlist?.options()?.countries?.toList().orEmpty() }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    internal val addonLanguages: StateFlow<List<String>> = addonPlaylist
        .map { playlist -> playlist?.options()?.languages?.toList().orEmpty() }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    internal fun addonLanguageCodes(channelId: Long): Set<String> =
        addonPlaylist.value?.facets?.get(channelId)?.languages.orEmpty()

    /** The add-on country chip the pill shows as chosen (null = All countries). */
    val addonCountryChoice: StateFlow<String?> = addonFilters.map { it.countries.stripChoice() }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    /** Browse locally without overwriting the independent multi-select in Add-ons Settings. */
    internal fun selectAddonTopic(topicId: String?) {
        val playlist = addonPlaylist.value ?: return
        val topic = AddonLiveTopic.entries.firstOrNull { it.name == topicId }
        requestedAddonTopic.value = topic?.let { playlist.snapshot.profileId to it }
    }

    /** The add-on country pill: replaces the persisted country set; null is the All-countries reset. */
    fun selectAddonCountry(code: String?) {
        viewModelScope.launch {
            val profile = addonPlaylists.activeAdultProfileId() ?: return@launch
            updateAddonFilters(profile) { it.withStripCountries(code) }
        }
    }

    internal fun selectAddonLanguage(code: String?) {
        viewModelScope.launch {
            val profile = addonPlaylists.activeAdultProfileId() ?: return@launch
            updateAddonFilters(profile) { it.withStripLanguages(code) }
        }
    }

    val channels: Flow<PagingData<ChannelEntity>> = combine(
        _selected,
        ctx,
        _search.map { it.trim() }.debounce(300).distinctUntilChanged(),
        sortMode,
        custResolved.filterNotNull(),
    ) { key, c, query, sort, cs -> Args(key, c, query, sort, cs) }
        // Rebuild the pager when a folder gains/loses manual order: the fast-path plain
        // PagingSource doesn't observe content_order, so the switch must recreate it.
        .combine(orderedContexts) { args, _ -> args }
        .combine(combine(addonPlaylist, addonFilters, requestedAddonTopic, ::Triple)) { args, addon -> args to addon }
        .combine(browseMatch) { source, match -> source to match }
        .combine(sourceSelection.addonProfileId, ::Pair)
        .combine(jioView, ::Pair)
        .flatMapLatest { (inputs, accountView) ->
            val (scoped, addonProfile) = inputs
            val (source, match) = scoped
            val (args, addonPair) = source
            val (key, c, query, sort, cs) = args
            val (candidate, filters, topicRequest) = addonPair
            if (addonProfile != null) {
                // Don't show provider rows under the add-on label while the cache loads, or an
                // older profile's projection after the selected source changes.
                val addon = candidate?.takeIf { it.snapshot.profileId == addonProfile }
                    ?: return@flatMapLatest flowOf(PagingData.empty())
                val topic = matchingAddonTopic(addon, topicRequest)
                val visible = withContext(Dispatchers.Default) { addon.filtered(query, filters, topic) }
                return@flatMapLatest flowOf(PagingData.from(visible))
            }
            // The strip's topic/country predicate rides on the same ordered Room query (see
            // LiveFilteredPagingSource): keys stay Room offsets and invalidation stays the query's.
            val (topic, countryIds) = match
            val filter = LiveBrowseMatch(topic, countryIds.takeIf { c.iptvOrgSourceId != null }, c.iptvOrgSourceId)
            val cust = cs.cust
            val movedFrom = cust.movedFromOrigin
            val hasVisibilityRules = cust.hiddenItems.isNotEmpty() || cs.hiddenCats.isNotEmpty() ||
                movedFrom.isNotEmpty() || cust.sealedCategories.isNotEmpty()
            // Customizations are applied to each fresh PagingData inside the pager chain — a PagingData
            // that the UI already collected must never be re-transformed (Paging forbids re-collection,
            // which is why hiding a channel used to crash). A customization change re-creates the pager.
            val scopedView = accountView?.takeIf { it.profile == c.profileId && it.source == c.jioSourceId }
            val accountFilter = scopedView?.view == tv.own.owntv.providers.jiotv.JioTvChannelView.AVAILABLE
            val visible: (ChannelEntity) -> Boolean = { channel ->
                (scopedView?.includes(channel.sourceId, channel.remoteId) != false) && isChannelVisible(channel, cust, cs.hiddenCats, key) &&
                    (key !is LiveKey.Folder || movedFrom[CustomizeKeys.channel(channel)]?.let {
                        it != folderContextKeys.value[key.id]
                    } != false)
            }
            Pager(PagingConfig(pageSize = 80, prefetchDistance = 40, initialLoadSize = 120, maxSize = 400, enablePlaceholders = !filter.active && !accountFilter)) {
                val room = pagingSource(key, c, query, sort)
                if (filter.active || accountFilter) LiveFilteredPagingSource(room) { filter.includes(it) && visible(it) } else room
            }.flow.map { paging ->
                val shown = if (!filter.active && hasVisibilityRules) paging.filter(visible) else paging
                if (cust.itemNames.isEmpty()) shown
                else shown.map { ch -> cust.itemNames[CustomizeKeys.channel(ch)]?.let { ch.copy(name = it) } ?: ch }
            }
        }
        .cachedIn(viewModelScope)

    private data class Args(val key: LiveKey, val ctx: Ctx, val query: String, val sort: SettingsRepository.SortMode, val cs: CustState)

    /** Hide the focused channel from all lists (undo via Settings → Customize → Hidden channels). */
    fun hideChannel(channel: ChannelEntity) {
        if (_previewChannel.value?.id == channel.id) stopPreview()
        viewModelScope.launch {
            val pid = currentProfileId() ?: return@launch
            customize.setItemHidden(pid, MediaType.LIVE, CustomizeKeys.channel(channel), channel.name, true)
        }
    }

    /** Rename the channel for this profile (blank restores the provider's name). */
    fun renameChannel(channel: ChannelEntity, newName: String?) {
        viewModelScope.launch {
            val pid = currentProfileId() ?: return@launch
            customize.renameItem(pid, MediaType.LIVE, CustomizeKeys.channel(channel), newName)
        }
    }

    /** Manually map a channel to an EPG channel id (null clears the override → auto-match). */
    fun setEpgMatch(channel: ChannelEntity, epgChannelId: String?) {
        viewModelScope.launch {
            val pid = currentProfileId() ?: return@launch
            // The matched id may have no stored programmes yet (bulk sync only keeps ids in use) — core
            // tops it up from the cached XMLTV, or queues a guide re-sync when that cannot. Then drop the
            // channel's stale now/next and re-fetch, so the details pane reflects the new match at once.
            if (!epgChannelId.isNullOrBlank()) {
                runCatching { guideMatches.match(pid, mapOf(CustomizeKeys.channel(channel) to epgChannelId)) }
            } else {
                customize.setEpgMatch(pid, MediaType.LIVE, CustomizeKeys.channel(channel), null)
            }
            epgReader.invalidate(channel.id)
            epgRefresh.value++
        }
    }

    /** Hide a category by its rail key (undo via Settings → Customize). */
    fun hideCategory(key: LiveKey) {
        viewModelScope.launch {
            categoryEditor.hide(currentProfileId() ?: return@launch, MediaType.LIVE, key)
        }
    }

    /** The content_order / movedFromOrigin context behind a rail key, or null for All / Favorites / History. */
    private fun categoryContextKey(key: LiveKey): String? = when (key) {
        is LiveKey.Folder -> folderContextKeys.value[key.id]
        is LiveKey.Custom -> key.id
        else -> null
    }

    /** What restoring [key]'s category to the playlist default would undo (empty when nothing). */
    suspend fun categoryRestorePlan(key: LiveKey): CategoryRestorePlan {
        val contextKey = categoryContextKey(key) ?: return CategoryRestorePlan()
        val pid = currentProfileId() ?: return CategoryRestorePlan()
        return planCategoryRestore(customize, contentOrderDao, pid, MediaType.LIVE, contextKey, customCategoryDao) {
            when (key) {
                is LiveKey.Folder -> channelDao.snapshotByCategoryManual(key.id, pid, contextKey, false, Int.MAX_VALUE)
                    .mapTo(HashSet()) { CustomizeKeys.channel(it) }
                else -> customCategoryDao.stableItemKeys(pid, contextKey).toSet()
            }
        }
    }

    /** Back to the playlist's order and contents (see [restoreCategoryToDefault]). */
    fun restoreCategory(key: LiveKey) {
        val contextKey = categoryContextKey(key) ?: return
        viewModelScope.launch {
            val pid = currentProfileId() ?: return@launch
            restoreCategoryToDefault(customize, contentOrderDao, pid, MediaType.LIVE, contextKey, categoryRestorePlan(key))
        }
    }

    fun enterCategoryMoveMode(key: LiveKey) {
        if (key !is LiveKey.Folder && key !is LiveKey.Custom) return
        viewModelScope.launch {
            val c = ctx.first { it.profileId >= 0 }
            _categoryMoveState.value = categoryEditor.beginMove(
                profileId = c.profileId,
                sourceIds = c.sourceIds,
                type = MediaType.LIVE,
                alphabetical = sortMode.value == SettingsRepository.SortMode.ALPHA,
                key = key,
            )
        }
    }

    fun moveCategory(from: Int, to: Int) {
        val s = _categoryMoveState.value ?: return
        if (from !in s.rows.indices || to !in s.rows.indices || from == to) return
        val rows = s.rows.toMutableList().apply { add(to, removeAt(from)) }
        _categoryMoveState.value = s.copy(rows = rows, activeIndex = to, targetKey = rows[to].key, carried = s.carried + s.rows[from].key)
    }

    fun commitCategoryMove() {
        val s = _categoryMoveState.value ?: return
        _categoryMoveState.value = null
        viewModelScope.launch {
            val pid = currentProfileId() ?: return@launch
            customize.saveCategoryMove(pid, MediaType.LIVE, s.keys, s.carried)
        }
    }

    fun cancelCategoryMove() {
        _categoryMoveState.value = null
    }

    /** The current manual EPG id for a channel, or null if auto-matched. */
    fun currentEpgMatch(channel: ChannelEntity): String? = custom.value.epgMatchResolver.epgIdFor(channel)

    /** Shift this channel's guide by [minutes] (null → follow the global EPG offset). */
    fun setEpgShift(channel: ChannelEntity, minutes: Int?) {
        viewModelScope.launch {
            val pid = currentProfileId() ?: return@launch
            val key = CustomizeKeys.channel(channel)
            customize.setEpgShift(pid, MediaType.LIVE, key, minutes)
            // The guide read takes the shift off `custom` — let the DataStore edit reach it before refreshing.
            kotlinx.coroutines.withTimeoutOrNull(1_000) { custom.first { it.epgShifts[key]?.toIntOrNull() == minutes } }
            epgReader.invalidate(channel.id) // the cached now/next was built on the old shift
            epgRefresh.value++
        }
    }

    /** The channel's own guide shift in minutes, or null when it follows the global offset. */
    fun currentEpgShift(channel: ChannelEntity): Int? =
        tv.own.owntv.core.epg.EpgShift.overrideFor(custom.value, channel)

    /** The global guide shift, shown as the per-channel dialog's "follow global" default. */
    fun globalEpgShift(): Int = epgOffset.value

    /** The playlist's name, for the channel menu's "category · playlist" line. */
    fun sourceNameOf(sourceId: Long): String? = sourceById[sourceId]?.name

    /** Distinct EPG channels for the "Match EPG" picker (across the profile's playlists + EPG feeds),
     *  ranked so guide channels resembling [channelName] come first instead of a plain A-Z list. */
    suspend fun availableEpgChannels(channelName: String, query: String): List<tv.own.owntv.core.epg.GuideCandidate> {
        if (currentProfileId() == null) return emptyList()
        return guideCandidates.forPicker(channelName, query)
    }

    /** List view or Guide view: what Live TV shows, and so what it opens in next time. */
    val liveView: StateFlow<SettingsRepository.LiveView> = settings.liveView
        .stateIn(viewModelScope, SharingStarted.Eagerly, SettingsRepository.LiveView.LIST)

    fun setLiveView(view: SettingsRepository.LiveView) {
        viewModelScope.launch { settings.setLiveView(view) }
    }

    /** Live TV layout: the categories as a sheet on Left (Stage), or a column always on screen. */
    val liveLayout: StateFlow<SettingsRepository.LiveLayout> = settings.liveLayout
        .stateIn(viewModelScope, SharingStarted.Eagerly, SettingsRepository.LiveLayout.STAGE)

    /**
     * The channel count beside every category in the sheet or column: each fixed entry and custom
     * category by the same query as the header's count, and every provider folder from one grouped
     * query. Only collected while the categories are on screen.
     */
    val railCounts: StateFlow<Map<LiveKey, Int>> = combine(ctx, hiddenCategoryIds, railItems, sealedCategoryIds) { c, hidden, items, sealed ->
            val single = items.filter { it.key !is LiveKey.Folder }.map { item ->
                countFlow(item.key, c, hidden, sealed).map { mapOf(item.key to it) }
            }
            // A sealed folder shows no count: how many channels it holds is the lock's business.
            val folders = channelDao.observeCountsByCategory(c.sourceIds.ifEmpty { listOf(-1L) })
                .map { rows -> rows.filter { it.categoryId !in sealed }.associate { LiveKey.Folder(it.categoryId) as LiveKey to it.itemCount } }
            combine(single + folders) { parts -> parts.fold(emptyMap<LiveKey, Int>()) { acc, m -> acc + m } }.throttleLatest()
        }
        .flatMapLatest { it }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyMap())

    /**
     * True while a provider switch is waiting for its first projected source. The channel list is
     * genuinely empty then, but it is syncing rather than empty, so Live shows a spinner instead of
     * "No channels here" (the sentinel source list the query uses would otherwise render instantly
     * as a finished empty page until projection commits).
     */
    val sourcePending: StateFlow<Boolean> = ctx
        .map { it.sourceSwitchPending }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    val count: StateFlow<Int> = combine(_selected, ctx, hiddenCategoryIds, sealedCategoryIds) { key, c, hidden, sealed -> countFlow(key, c, hidden, sealed) }
        .flatMapLatest { it.throttleLatest() } // Cap live COUNT re-runs during bulk sync
        .combine(combine(addonPlaylist, addonFilters, ::Pair)) { count, (addon, filters) ->
            addon?.let { withContext(Dispatchers.Default) { it.filtered("", filters).size } } ?: count
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), 0)

    val favoriteIds: StateFlow<Set<Long>> = ctx
        .flatMapLatest { favoriteDao.observeFavoriteIds(it.profileId, MediaType.LIVE) }
        .map { it.toSet() }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptySet())

    val recentlyWatched: StateFlow<List<ChannelEntity>> = ctx
        .flatMapLatest { c ->
            channelDao.recentlyWatched(c.profileId, 20).map { list ->
                val ids = c.sourceIds.toSet()
                list.filter { it.sourceId in ids }
            }
        }
        .combine(custResolved.filterNotNull()) { list, cs ->
            list.filter {
                CustomizeKeys.channel(it) !in cs.cust.hiddenItems && !cs.cust.sealsItemIn(it.categoryId) &&
                    (it.categoryId == null || it.categoryId !in cs.hiddenCats)
            }
                .map { ch -> cs.cust.itemNames[CustomizeKeys.channel(ch)]?.let { ch.copy(name = it) } ?: ch }
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    /**
     * Set while this view model is serving More -> Favourites or More -> History rather than the
     * browse section. Those screens are one folder each: the selection is theirs to fix, and it must
     * not be persisted as the remembered category.
     */
    private val browsePin = LiveBrowsePin()
    private val lockedKey: LiveKey? get() = browsePin.lockedKey

    /** What the browse section was showing before the pin, so [unlock] can put it back. */
    private var previousKey: LiveKey?
        get() = browsePin.restoreKey
        set(value) = browsePin.replaceRestore(value)

    fun lock(key: LiveKey) {
        browsePin.lock(key, currentScope = _selected.value)
        // The strip is hidden under the pin; its filters must not keep shaping a list that shows
        // one fixed folder. [unlock] restores them with the same folder/topic invariant as a pick.
        browseFiltersPaused.value = true
        _selected.value = key
    }

    /**
     * Release the pin and put the browse section back where it was.
     *
     * **This is not optional bookkeeping.** On the television this view model is a single instance
     * shared between the browse section and the More screens, so a pin that outlived the screen that
     * took it froze the section's category rail — focusable, but every click a no-op. The screen that
     * locks therefore unlocks on dispose.
     */
    fun unlock() {
        // The restored scope goes through the same folder/topic invariant as a user pick: a
        // programmatic placement under the pin may have parked the section on a category folder
        // while a topic was set, and restoring both would leave an empty list. The country stays.
        val restored = browsePin.release(requestedFilters.value) ?: return
        browseFiltersPaused.value = false
        requestedFilters.value = restored.filters
        _selected.value = restored.scope
    }

    /** The user picks [key]: it is shown and remembered (see [LiveCategoryMemory]). Ignored under a pin. */
    fun select(key: LiveKey) {
        if (lockedKey != null) return
        // A category folder replaces a topic instead of intersecting a disjoint category with it.
        val selection = LiveBrowseSelection(_selected.value, requestedFilters.value).withScope(key)
        requestedFilters.value = selection.filters
        categoryMemory.picked(key)
        _selected.value = key
    }

    /**
     * Shows [key] for the app rather than the user — a startup choice, the playing channel's category:
     * not remembered, and it wins over a restore still waiting. Under a More-screen pin it becomes what
     * [unlock] goes back to.
     */
    fun show(key: LiveKey) {
        categoryMemory.placed()
        place(key)
    }

    private fun place(key: LiveKey) {
        if (lockedKey != null) browsePin.place(key)
        else {
            // A programmatic jump to a category folder carries the same invariant as [select]: the
            // folder and a concrete topic both select the category, so the topic gives way.
            requestedFilters.value = filtersForScope(requestedFilters.value, key)
            _selected.value = key
        }
    }

    private val categoryMemory = LiveCategoryMemory(viewModelScope) { settings.setLastLiveCategory(it.serialize()) }

    /** The remembered category, or null while "Remember last category — Live TV" is off. */
    private suspend fun rememberedCategory(): String? =
        if (settings.rememberCategoryLive.first()) settings.lastLiveCategory.first() else null

    /**
     * The category the user last chose, checked against the rail built for [c] — null when it is
     * forgotten, gone, or the rail is still being built after [RAIL_WAIT_MS]. Callers fall back to the
     * channel's own folder then, which is what the app did before this was remembered at all.
     */
    private suspend fun rememberedKey(c: Ctx): LiveKey? {
        val stored = rememberedCategory() ?: return null
        val rail = kotlinx.coroutines.withTimeoutOrNull(RAIL_WAIT_MS) { completeRail(c) } ?: return null
        return LiveCategoryMemory.restoreKey(stored, rail)
    }

    /** The first category list built for [c]'s profile and playlists — not the one left from before a switch. */
    private suspend fun completeRail(c: Ctx): List<LiveRailItem> =
        railSnapshot.first { (built, _) -> built?.profileId == c.profileId && built.sourceIds == c.sourceIds }.second

    /**
     * [completeRail] for a caller outside this view model: the TV Guide's restored category is checked
     * against the rail built for the active profile and its playlists, never against the placeholder
     * rail the state flow starts on — there a folder that still exists would look gone and the Guide
     * would fall back to All on every open.
     */
    suspend fun completeRail(): List<LiveRailItem> = completeRail(ctx.first { it.profileId >= 0 })

    /** "TV Guide follows Live TV" on: whether the TV Guide shares this screen's remembered category. */
    val guideFollowsLive: StateFlow<Boolean> = settings.guideFollowsLiveCategory
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    /** The category the TV Guide opens on, or null to keep its own (see [LiveCategoryMemory.guideOpening]). */
    suspend fun guideOpeningKey(): LiveKey? {
        if (!settings.guideFollowsLiveCategory.first()) return null
        // No profile yet: the guide shows its own message, and must not wait here for one.
        val c = ctx.value.takeIf { it.profileId >= 0 } ?: return null
        return LiveCategoryMemory.guideOpening(true, rememberedCategory(), completeRail(c))
    }

    init {
        // A first-time provider selection has no Room rows yet. Clear any preview/pane from the
        // previous source immediately rather than leaving it visible while projection sync runs.
        viewModelScope.launch {
            ctx.filter { it.sourceSwitchPending }.collect {
                stopPreview()
                miniPlaying.value = null
            }
        }
        // Bring the remembered category back at startup and after each profile or playlist switch, as this
        // view model outlives them: each profile has its own. Gated by "Remember last category — Live TV"
        // (Settings → Browsing & lists), on by default.
        viewModelScope.launch {
            ctx.filter { it.profileId >= 0 }
                .distinctUntilChanged { a, b -> a.profileId == b.profileId && a.sourceIds == b.sourceIds }
                .collect { c -> categoryMemory.restore({ rememberedCategory() }, { completeRail(c) }, ::place) }
        }
        // A hidden All / Catch-up — at a cold start, from a remembered key, after a playlist switch,
        // when switched off in Settings, or when the active topic is reset — is never left selected:
        // it moves to fallbackKey. The one exception is a hidden All kept by a topic the rail still
        // offers (see [topicKeepsHiddenAll]); clearing that topic re-evaluates here even though the
        // rail and settings did not emit.
        viewModelScope.launch {
            reconcileHiddenSelection(railItems, defaultRail, settings.liveBuiltIns, _selected, requestedFilters) { lockedKey != null }
        }
        // Another playlist or profile can leave the selection on a folder the new playlists do not have:
        // its channels stayed listed under a wrong name. Such a folder falls back to All channels, or with All hidden to the new list's first category.
        viewModelScope.launch {
            ctx.filter { it.profileId >= 0 }.map { it.sourceIds }.distinctUntilChanged().drop(1).collect { ids ->
                suspend fun gone(key: LiveKey?) = key is LiveKey.Folder && categoryDao.getById(key.id)?.sourceId !in ids
                if (gone(previousKey)) previousKey = LiveKey.All
                val stale = _selected.value
                if (lockedKey == null && gone(stale)) {
                    val next = fallbackAfterSwitch(railItems, defaultRail, stale)
                    // Don't overwrite a pick the user made while the new rail was loading.
                    if (lockedKey == null && _selected.value == stale) _selected.value = next
                }
            }
        }
        // Persist the last focused/interacted channel (debounced), and restore it once at startup so opening
        // Live TV lands focus back on it. Restore leaves the preview disarmed (no auto-preview on launch).
        // The restore is gated by the "Remember last item — Live TV" setting so users who want each category
        // to start at the top don't also get yanked to a saved channel on re-entry. The category restore
        // above is a separate toggle ("Remember last category — Live TV").
        viewModelScope.launch {
            // A browse behind the mini player is not a channel watched: the playing one stays saved.
            _previewChannel.drop(1).filterNotNull().filter { !isAddonRow(it) }.map { it.id }.debounce(800).filter { miniPlaying.value == null }.distinctUntilChanged()
                .collect { settings.setLastLiveChannelId(it) }
        }
        // Again after a profile switch, each profile has its own: the previous profile's channel is
        // replaced (or cleared when this one has none), the preview disarmed as at launch. Left alone
        // while the mini player plays.
        viewModelScope.launch {
            var atLaunch = true
            ctx.filter { it.profileId >= 0 }.map { it.profileId }.distinctUntilChanged().collect { pid ->
                val first = atLaunch.also { atLaunch = false }
                if (!settings.rememberLastLive.first() || miniPlaying.value != null) return@collect
                if (first && _previewChannel.value != null) return@collect
                val saved = settings.lastLiveChannelId.first().takeIf { it > 0 }
                    ?.let { channelDao.getById(it) }
                    ?.takeIf { !customize.sealsCategory(pid, it.categoryId) }
                if (first) {
                    if (saved != null && _previewChannel.value == null) _previewChannel.value = saved
                } else {
                    _previewArmed.value = false
                    _previewChannel.value = saved
                    _paneChannel.value = null // the previous profile's pick; its folder may be locked here
                }
            }
        }
    }

    fun setSearchQuery(query: String) {
        _search.value = query
    }

    fun onChannelFocused(channel: ChannelEntity) {
        _previewArmed.value = true // a real user focus — the in-pane preview may now play
        browseTo(channel)
    }

    /** Search's "Go to channel": the list scrolls to [reveal] and focuses it, then calls [revealDone]. */
    private val _reveal = MutableStateFlow<tv.own.owntv.features.search.Reveal?>(null)
    val reveal: StateFlow<tv.own.owntv.features.search.Reveal?> = _reveal.asStateFlow()

    /**
     * Open [channel] where it lives: its own category, or the landing list (All channels while it is
     * shown) when that category is not in the rail or the channel is not in it. It becomes the
     * preview, as if the user had walked there. With All hidden and the channel's own category hidden
     * too, no list holds it: the list stays where it is and only the preview changes. The category is
     * shown, not saved: it was the channel that was chosen ([show]).
     *
     * [preferRemembered] is for the app opening a channel by itself at launch: the list the user last
     * had Live TV on is tried first, so a restart does not replace Favorites with the channel's
     * provider folder. Search keeps its own rule — a result is revealed in its own category.
     */
    fun revealChannel(channel: ChannelEntity, preferRemembered: Boolean = false) {
        // Search's Go to channel uses the unfiltered position. Clear the browse filters so an
        // excluded row cannot shift that position or hide the target.
        requestedFilters.value = LiveBrowseFilters()
        _search.value = ""
        _previewArmed.value = true
        browseTo(channel)
        viewModelScope.launch {
            val c = ctx.first { it.profileId >= 0 }
            c.jioSourceId?.takeIf { sourceSelection.addonProfileId.value == null }?.let { source ->
                val active = providerSessions.activeProviderSession()
                if (active?.provider == tv.own.owntv.providers.ProviderId.JIOTV &&
                    ctx.value == c && sourceSelection.addonProfileId.value == null &&
                    providerSessions.state.value.revision == active.revision
                ) {
                    val store = jioPlans.store
                    val account = store.accountKey(active.session)
                    val all = tv.own.owntv.providers.jiotv.JioTvChannelView.ALL
                    if (account.isNotBlank() && store.view(account, c.profileId, source) != all) {
                        store.setView(account, c.profileId, source, all)
                    }
                }
            }
            val sort = settings.sortLive.first()
            val folder = channel.categoryId?.let { LiveKey.Folder(it) }
            val inRail = folder != null &&
                kotlinx.coroutines.withTimeoutOrNull(2_000) { railItems.first { list -> list.any { it.key == folder } } } != null
            // The remembered list is only a candidate: `positionOf` below decides, and a list that does
            // not hold the channel steps aside for its own folder.
            val remembered = if (preferRemembered) rememberedKey(c) else null
            val candidates = listOfNotNull(remembered, folder.takeIf { inRail }, fallbackKey(railItems.value)).distinct()
            for (key in candidates) {
                val position = pagingSource(key, c, "", sort).positionOf(channel.id, { it.id }) ?: continue
                show(key)
                _reveal.value = tv.own.owntv.features.search.Reveal(key, channel.id, position)
                return@launch
            }
        }
    }

    fun revealDone() { _reveal.value = null }

    /** The rail entry [channel] lives in: its own category, or the landing list when that category is
     *  not in the rail — never a hidden All, which would only be moved off again a moment later. */
    suspend fun railKeyOf(channel: ChannelEntity): LiveKey {
        val folder = channel.categoryId?.let { LiveKey.Folder(it) } ?: return fallbackKey(railItems.value)
        val inRail = kotlinx.coroutines.withTimeoutOrNull(2_000) { railItems.first { list -> list.any { it.key == folder } } } != null
        return if (inRail) folder else fallbackKey(railItems.value)
    }

    /**
     * The list a channel the app opened by itself belongs in: the category the user last chose when it
     * still holds the channel, otherwise the channel's own provider folder. Startup modes used this
     * path's absence to replace Favorites with the channel's folder on every launch, which looked like
     * the remembered category had been forgotten after a restart.
     *
     * All channels needs no check — every channel is in it — so a huge playlist is not scanned at boot.
     */
    suspend fun startupKeyOf(channel: ChannelEntity): LiveKey {
        val c = ctx.first { it.profileId >= 0 }
        val remembered = rememberedKey(c) ?: return railKeyOf(channel)
        if (remembered == LiveKey.All) return remembered
        val sort = settings.sortLive.first()
        return if (pagingSource(remembered, c, "", sort).positionOf(channel.id, { it.id }) != null) remembered
        else railKeyOf(channel)
    }

    // The in-pane preview only plays once the user has actually focused a channel — so restoring the last
    // focused channel on startup positions focus & the details pane WITHOUT auto-previewing on launch (#6).
    private val _previewArmed = MutableStateFlow(false)
    val previewArmed: StateFlow<Boolean> = _previewArmed.asStateFlow()


    /**
     * Live routing, the fallback ladder, the ExoPlayer ⇄ mpv handovers, the Stalker reconnect link and
     * the preview pane's engine — core's, the same code the phone runs. What stays here is the
     * television's own: which channel is on screen, the zap list, history, catch-up and the HUD state.
     */
    private val live = tv.own.owntv.player.LiveTuneController(
        scope = viewModelScope,
        engines = tv.own.owntv.player.EnginePair(previewEngine, player),
        host = tv.own.owntv.player.LiveTuneController.CoreHost(
            context = appContext,
            settings = settings,
            sourceDao = sourceDao,
            resolver = streamUrlResolver,
            forceMpvStore = forceMpvStore,
            label = ::channelNumberLabel,
            // The warm playlist map, so a preview on a focus step never waits on the database.
            sourceLookup = { id -> sourceById[id] },
            // A handover re-opens the channel at its live edge: the rewind is over.
            backToLiveEdge = { clearTimeshift() },
            downloadHolds = downloadWatchGuard::holdsOnlyStream,
        ),
    )

    init {
        engines.liveTuner = live
    }

    override fun onCleared() {
        if (engines.liveTuner === live) engines.liveTuner = null
        nativePreviewHost.stop()
        stopNativeTune()
    }

    // True while the in-pane preview is suppressed because the provider allows one stream at a time and
    // that stream is already in use (full-screen playback). The pane says so instead of sitting silently
    // dead — otherwise "no preview" looks like a broken channel.
    val previewBlockedSingleSession: StateFlow<Boolean> = live.previewBlockedSingleSession

    /** In-pane preview playback (no history) — triggered by the UI after the focus settles. */
    fun playPreview(channel: ChannelEntity) {
        // Recorded even when it cannot play (a hidden folder, a one-stream panel): a second OK on it
        // must still open full screen.
        _paneChannel.value = channel
        if (channel.categoryId != null && channel.categoryId in hiddenCategoryIds.value) return
        // The visible Live/Search pane starts provider previews on the native engine. Never send
        // the projected channel's provider marker into the playlist engine.
        if (isProviderChannel(channel)) {
            live.stopExo()
            return
        }
        nativePreviewHost.stop()
        // Core keeps the preview off a promoted full-screen stream, re-mutes on a re-focus instead of
        // reloading, mints a Stalker link, and holds back on a one-session panel while mpv plays.
        live.preview(channel, muted = !livePreviewAudio.value)
    }

    /** Only the visible, started browse pane owns this tune; it never writes watch history. */
    internal suspend fun runNativePreview(
        channel: ChannelEntity,
        muted: Boolean,
        onTune: (tv.own.owntv.features.playback.NativeTuneUi?) -> Unit,
    ) {
        if (isAddonRow(channel)) {
            val playlist = addonPlaylist.value ?: return
            val row = playlist.rows[channel.id] ?: return
            if (!livePreviewEnabled.value || nativeTune.value != null || paneChannel.value?.id != channel.id) return
            nativePreviewHost.openAddon(row.name, previewMuted = muted) {
                { addonPlaylists.resolve(playlist.snapshot, row) }
            }
            collectOwnedPreview(onTune)
            return
        }
        val provider = providerOf(channel) ?: return
        if (!isVisibleToActiveProfile(channel) || !isProviderPlayable(provider) ||
            !livePreviewEnabled.value || nativeTune.value != null || paneChannel.value?.id != channel.id ||
            (channel.categoryId != null && channel.categoryId in hiddenCategoryIds.value)
        ) return
        nativePreviewHost.open(provider, channel.nativeTuneChannel(), previewMuted = muted)
        collectOwnedPreview(onTune)
    }

    private suspend fun collectOwnedPreview(onTune: (tv.own.owntv.features.playback.NativeTuneUi?) -> Unit) {
        val owned = nativePreviewHost.tune.value ?: return
        try {
            nativePreviewHost.tune.collect { onTune(it?.takeIf { tune -> tune === owned }) }
        } finally {
            if (nativePreviewHost.tune.value === owned) nativePreviewHost.stop()
            onTune(null)
        }
    }

    // --- Multiview: channels kept from the browse screen ------------------------------------------
    // The plan's second entry point: pick two to four channels from the Live list, then press play and
    // the grid opens already filled. Held here rather than in the shell because the context menu that
    // fills it and the player that empties it are two different screens.
    private val _multiviewSelection = MutableStateFlow<List<ChannelEntity>>(emptyList())
    val multiviewSelection: StateFlow<List<ChannelEntity>> = _multiviewSelection.asStateFlow()

    /** Keep [channel] for the grid, up to [limit] tiles. Adding one twice does nothing. */
    fun addToMultiview(channel: ChannelEntity, limit: Int) {
        // A Multiview tile is a playlist engine; it cannot carry a provider session or its marker.
        if (isProviderChannel(channel)) return
        val current = _multiviewSelection.value
        if (current.any { it.id == channel.id } || current.size >= limit) return
        _multiviewSelection.value = current + channel
    }

    fun clearMultiviewSelection() {
        _multiviewSelection.value = emptyList()
    }

    /** The playlist a channel came from, so a caller can ask what it allows (Multiview's tile budget). */
    fun sourceOf(channel: ChannelEntity): SourceEntity? = sourceById[channel.sourceId]

    /** The channel's own headers plus its playlist's Referer, unless the channel names one itself. */
    private fun headersFor(channel: ChannelEntity): String? =
        SourceOverrides.headersWithReferer(channel.httpHeaders, sourceById[channel.sourceId])

    /**
     * Tune [channel] into a Multiview tile's own engine.
     *
     * Deliberately routed through here rather than built in the grid: which URL a channel actually
     * plays is not a property of the channel row. It is the playlist's pre-buffer override, its live
     * latency, its User-Agent, the channel's own headers and DRM, and — for Stalker — a `cmd` that
     * has to be resolved to a link per play. All of that already lives here, and a second copy in the
     * grid would drift the first time one of them changed.
     */
    fun tuneTile(engine: tv.own.owntv.player.LivePreviewEngine, channel: ChannelEntity, muted: Boolean) {
        if (isProviderChannel(channel)) return
        viewModelScope.launch { live.playTile(engine, channel, muted) }
    }

    // The ordered channel list the player zaps within (CH+/CH-, D-pad up/down) and shows in the
    // left-hand overlay. This is playback CONTEXT: the Favorites/History/All/folder/custom rail that
    // launched the channel, or a provider category explicitly selected in the in-player browser.
    // `channel.categoryId` remains metadata and is used only when a caller has no browse context.
    //
    // Which list is armed, where CH± lands and which background rebuild may publish all live in
    // [LiveZapList]. What stays here is the querying: the loaders below, because the hide/rename rules
    // they apply are shared with the browse lists and belong beside them.
    private val zapList = LiveZapList(
        scope = viewModelScope,
        playingChannelId = { playingChannel?.id },
        loadForChannel = ::channelsAroundChannel,
        loadForCategory = ::channelsInCategory,
        loadWindowAround = ::buildZapList,
        categoryName = { id -> categoryDao.getById(id)?.name },
        sealedCategories = sealedCategoryIds,
    )
    val canZap: StateFlow<Boolean> = zapList.canZap
    val zapChannels: StateFlow<List<ChannelEntity>> = zapList.channels
    val zapListTitle: StateFlow<String?> = zapList.title
    val zapListKey: StateFlow<LiveKey?> = zapList.key

    // --- Category browser (second Left press shows all categories) ---
    /** The categories' search text. Here, not in the list, so it survives the player: the browse UI
     *  is removed while a channel plays full screen, and a search lost on return meant pressing Up
     *  through dozens of categories to reach the field again. */
    private val _categoryQuery = MutableStateFlow("")
    val categoryQuery: StateFlow<String> = _categoryQuery.asStateFlow()
    fun setCategoryQuery(query: String) { _categoryQuery.value = query }

    private val _showCategoryBrowser = MutableStateFlow(false)
    val showCategoryBrowser: StateFlow<Boolean> = _showCategoryBrowser.asStateFlow()

    /** Categories for the in-player category browser and the Multiview picker: the Live rail's own
     *  folders, so custom categories, renames, hides, kids filtering and the order all match it. */
    val browserCategories: StateFlow<List<Pair<LiveKey, String>>> = railItems
        .map { items -> items.filter { (it.key is LiveKey.Folder || it.key is LiveKey.Custom) && !it.sealed }.map { it.key to it.title.orEmpty() } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    fun showCategories() { _showCategoryBrowser.value = true }
    fun hideCategoryBrowser() { _showCategoryBrowser.value = false }

    // --- Full-screen channel browser (◀◀: categories beside a category's channels) ---
    private val peek = LiveCategoryPeek(viewModelScope)
    val peekChannels: StateFlow<List<ChannelEntity>> = peek.channels
    val peekKey: StateFlow<LiveKey?> = peek.key

    init {
        viewModelScope.launch { sealedCategoryIds.collect { peek.dropCategories(it) } }
    }

    /** ◀ from the in-player channel list: categories beside the list CH± zaps in, on its category. */
    fun openChannelBrowser() {
        peek.start(zapList.channels.value, zapList.key.value ?: playingChannel?.categoryId?.let { LiveKey.Folder(it) })
        _showCategoryBrowser.value = true
    }

    /** OK on a category in the channel browser: its channels on the right. Nothing tunes, CH± is untouched. */
    fun peekCategory(key: LiveKey) {
        peek.load(key) {
            when (key) {
                is LiveKey.Folder -> channelsInCategory(key.id)
                is LiveKey.Custom -> channelsInCustom(key)
                LiveKey.Favorites, LiveKey.History, LiveKey.Catchup, LiveKey.All -> channelsInRail(key)
            }
        }
    }

    fun rememberPeekFocus(channelId: Long) = peek.rememberFocus(channelId)
    fun peekEntryChannel(): Long? = peek.entryChannel(playingChannel?.id)

    /** OK on a channel in the channel browser: CH± now steps through the list it was picked from, then it tunes. */
    fun watchFromPeek(channel: ChannelEntity) {
        val list = peek.channels.value
        if (list != zapList.channels.value) {
            val key = peek.key.value
            zapList.armFromBrowse(
                channels = list,
                title = railItems.value.firstOrNull { it.key == key }?.title,
                key = key,
                categoryId = (key as? LiveKey.Folder)?.id,
            )
        }
        _showCategoryBrowser.value = false
        ensurePlaying(channel)
    }

    /** Load channels for a category picked in the browser into the zap list. */
    fun loadChannelsForCategory(key: LiveKey) {
        val close = { _showCategoryBrowser.value = false }
        when (key) {
            is LiveKey.Folder -> zapList.armForCategory(key.id, close)
            is LiveKey.Custom -> {
                val title = browserCategories.value.firstOrNull { it.first == key }?.second.orEmpty()
                zapList.armForKey(key, title, { channelsInCustom(key) }, close)
            }
            LiveKey.Favorites, LiveKey.History, LiveKey.Catchup, LiveKey.All ->
                zapList.armForKey(key, null, { channelsInRail(key) }, close)
        }
    }

    /** A built-in rail for the in-player category sheet, bounded like every zap list and with the hide /
     *  rename treatment the browsing lists get. */
    private suspend fun channelsInRail(key: LiveKey): List<ChannelEntity> {
        val c = ctx.value
        if (c.profileId < 0) return emptyList()
        if (key == LiveKey.History) return historyChannels(ZAP_LIST_LIMIT).map { it.channel }
        val sources = c.sourceIds.ifEmpty { listOf(-1L) }
        val raw = withContext(Dispatchers.IO) {
            when (key) {
                LiveKey.Favorites -> channelDao.snapshotFavoritesManual(c.profileId, ContentOrderEntity.FAV_CONTEXT, sources, ZAP_LIST_LIMIT)
                LiveKey.Catchup -> channelDao.snapshotCatchup(sources, ZAP_LIST_LIMIT)
                else -> {
                    // A favourite beyond the bounded All snapshot still belongs at the front of the
                    // in-player zapper; read the small curated set separately before capping.
                    val favourites = channelDao.snapshotFavoritesManual(
                        c.profileId, ContentOrderEntity.FAV_CONTEXT, sources, ZAP_LIST_LIMIT,
                    )
                    (favourites + channelDao.snapshotAll(sources, ZAP_LIST_LIMIT)).distinctBy { it.id }
                }
            }
        }
        val cust = custom.value
        val hiddenCats = hiddenCategoryIds.value
        val ordered = when {
            key == LiveKey.All && sortMode.value == SettingsRepository.SortMode.ALPHA ->
                raw.sortedWith(compareBy({ it.name.lowercase() }, { it.id }))
            key == LiveKey.All -> favoriteFirstProviderOrder(raw, c.sourceIds, favoriteIds.value)
            key == LiveKey.Catchup && sortMode.value == SettingsRepository.SortMode.ALPHA ->
                raw.sortedWith(compareBy({ it.name.lowercase() }, { it.id }))
            key == LiveKey.Catchup -> providerChannelOrder(raw, c.sourceIds)
            else -> raw
        }
        return ordered
            .filter { CustomizeKeys.channel(it) !in cust.hiddenItems && (it.categoryId == null || it.categoryId !in hiddenCats) }
            .map { ch -> cust.itemNames[CustomizeKeys.channel(ch)]?.let { ch.copy(name = it) } ?: ch }
    }

    /** One custom category in its rail order, with the hide/rename treatment the Live list gives it. */
    private suspend fun channelsInCustom(key: LiveKey.Custom): List<ChannelEntity> {
        val c = ctx.value
        if (c.profileId < 0) return emptyList()
        val cs = custResolved.value ?: return emptyList()
        return withContext(Dispatchers.IO) {
            customCategoryDao.snapshotChannels(c.profileId, key.id, c.sourceIds.ifEmpty { listOf(-1L) }, sortMode.value == SettingsRepository.SortMode.ALPHA, ZAP_LIST_LIMIT)
        }
            .filter { isChannelVisible(it, cs.cust, cs.hiddenCats, key) }
            .map { ch -> cs.cust.itemNames[CustomizeKeys.channel(ch)]?.let { ch.copy(name = it) } ?: ch }
    }

    /** One provider category, in its manual order — the in-player category browser's pick. */
    private suspend fun channelsInCategory(categoryId: Long): List<ChannelEntity> {
        val pid = currentProfileId()?.takeIf { !customize.sealsCategory(it, categoryId) } ?: return emptyList()
        val ctxKey = folderContextKeys.value[categoryId] ?: ""
        return channelDao.snapshotByCategoryManual(categoryId, pid, ctxKey, sortMode.value == SettingsRepository.SortMode.ALPHA, ZAP_LIST_LIMIT)
    }

    /** [channel]'s own provider category, with the same hide/rename treatment the browsing lists get,
     *  so the in-player overlay matches what the user sees everywhere else. */
    private suspend fun channelsAroundChannel(channel: ChannelEntity): List<ChannelEntity> {
        val catId = channel.categoryId
        val pid = currentProfileId()
        val raw = withContext(Dispatchers.IO) {
            if (catId != null && pid != null) {
                channelDao.snapshotByCategoryManual(catId, pid, folderContextKeys.value[catId] ?: "", sortMode.value == SettingsRepository.SortMode.ALPHA, ZAP_LIST_LIMIT)
            } else {
                // No category on this row (hand-made M3U entries) — fall back to All Channels.
                channelDao.snapshotAll(ctx.value.sourceIds.ifEmpty { listOf(-1L) }, ZAP_LIST_LIMIT)
            }
        }
        val cust = custom.value
        val hiddenCats = hiddenCategoryIds.value
        val ordered = when {
            catId != null -> raw
            sortMode.value == SettingsRepository.SortMode.ALPHA ->
                raw.sortedWith(compareBy({ it.name.lowercase() }, { it.id }))
            sortMode.value == SettingsRepository.SortMode.PLAYLIST ->
                favoriteFirstProviderOrder(raw, ctx.value.sourceIds, favoriteIds.value)
            // Other saved sorts have no provider-position equivalent here; keep the pre-PR
            // provider fallback rather than floating favourites in that mode.
            else -> providerChannelOrder(raw, ctx.value.sourceIds)
        }
        return ordered
            .filter { CustomizeKeys.channel(it) !in cust.hiddenItems && (it.categoryId == null || it.categoryId !in hiddenCats) }
            .map { ch -> cust.itemNames[CustomizeKeys.channel(ch)]?.let { ch.copy(name = it) } ?: ch }
    }

    /** Live, profile/source-scoped watch history for the player HUD and history overlay. Room observes
     *  the actual watch-history table written by [recordLiveHistory], so a completed debounced tune
     *  updates the HUD without polling or triggering another history mutation. */
    fun observeHistoryChannels(limit: Int = HISTORY_LIST_LIMIT): Flow<List<tv.own.owntv.core.database.dao.ChannelWithWatchedAt>> =
        ctx.flatMapLatest { current ->
            if (current.profileId < 0L) return@flatMapLatest flowOf(emptyList())
            val sourceIds = current.sourceIds.ifEmpty { listOf(-1L) }
            combine(
                channelDao.recentlyWatchedWithTimestampFiltered(
                    current.profileId, sourceIds, limit.coerceIn(1, HISTORY_LIST_LIMIT),
                ),
                customize.visibleOnceRead(current.profileId, MediaType.LIVE).filterNotNull(),
                combine(categoryDao.observe(sourceIds, MediaType.LIVE), profileDao.observeById(current.profileId)) { categories, profile ->
                    categories to profile
                },
            ) { entries, cust, categoryContext ->
                val (categories, profile) = categoryContext
                if (profile == null) return@combine emptyList()
                val hiddenCategories = tv.own.owntv.core.content.AdultCategoryClassifier.hiddenCategoryIds(
                    categories, cust.hiddenCategories, profile.isKids,
                )
                entries.filter { (channel) ->
                    CustomizeKeys.channel(channel) !in cust.hiddenItems && !cust.sealsItemIn(channel.categoryId) &&
                        (channel.categoryId == null || channel.categoryId !in hiddenCategories)
                }.map { entry ->
                    cust.itemNames[CustomizeKeys.channel(entry.channel)]?.let { name ->
                        entry.copy(channel = entry.channel.copy(name = name))
                    } ?: entry
                }
            }
        }

    /** The profile's recently-watched channels and when each was watched, for the right-hand in-player
     *  history overlay. */
    suspend fun historyChannels(limit: Int = HISTORY_LIST_LIMIT): List<tv.own.owntv.core.database.dao.ChannelWithWatchedAt> {
        val pid = currentProfileId() ?: return emptyList()
        val cust = custom.value
        val hiddenCats = hiddenCategoryIds.value
        val ids = ctx.value.sourceIds.ifEmpty { listOf(-1L) }
        return channelDao.recentlyWatchedWithTimestampFiltered(pid, ids, limit).first()
            .filter { (ch) -> CustomizeKeys.channel(ch) !in cust.hiddenItems && (ch.categoryId == null || ch.categoryId !in hiddenCats) }
            .map { e -> cust.itemNames[CustomizeKeys.channel(e.channel)]?.let { e.copy(channel = e.channel.copy(name = it)) } ?: e }
    }

    /** True when full-screen is running on the **ExoPlayer** engine (a promoted preview) rather than mpv.
     *  The shell renders the ExoPlayer surface instead of mpv's when this is set. */
    val liveOnExo: StateFlow<Boolean> = live.liveOnExo

    // Apply the "Preview audio" toggle to a preview that is ALREADY playing — it used to take effect only
    // on the next tune, so turning it off left the current channel audible until focus moved. Never while
    // promoted to full-screen (_liveOnExo): that stream is meant to be heard.
    // Declared HERE, below _liveOnExo/previewEngine: viewModelScope is Main.immediate, so this collector
    // starts inline during construction and must not touch a property initialized further down the class.
    init {
        // The highlighted and playing preview channels may differ in the "OK previews first" mode.
        viewModelScope.launch { _previewChannel.whileSealed(sealedCategoryIds) { it.categoryId }.collect { if (_previewChannel.value?.id == it.id) stopPreview() } }
        viewModelScope.launch { _paneChannel.whileSealed(sealedCategoryIds) { it.categoryId }.collect { if (_paneChannel.value?.id == it.id) stopPreview() } }
        viewModelScope.launch {
            livePreviewAudio.collect { on ->
                if (!liveOnExo.value && previewEngine.currentUrl != null) previewEngine.setMuted(!on)
            }
        }
        viewModelScope.launch { player.archiveEnded.collect { continueAfterCatchup() } }
        viewModelScope.launch { player.archiveStalled.collect { liveAfterStall() } }
        // On a 2 GB TV the preview pane decodes at most 720p — a second full-size
        // decoder re-tuning on every focus step is the heaviest background cost there. Lifted the moment
        // the channel goes full-screen, so the promoted stream switches up to its full variant.
        if (tv.own.owntv.core.player.PlayerBudget.of(appContext).lowSpec) {
            viewModelScope.launch {
                liveOnExo.collect { fullScreen -> previewEngine.setMaxVideoHeight(if (fullScreen) null else PREVIEW_MAX_HEIGHT) }
            }
        }
    }

    /** Called when anything OTHER than a promoted live channel takes over full-screen (a movie/episode,
     *  catch-up, an EPG/search channel — all play on mpv). Clears the ExoPlayer flag so the shell renders
     *  mpv's surface (not the leftover live channel) and stops the preview so it doesn't hold a connection. */
    /** Back out of full-screen to the Live screen: we're no longer full-screen on ExoPlayer, so the preview
     *  pane may re-take the engine (and re-apply the preview mute) on the next focus. Keeps the stream
     *  playing (no stop) — just clears the flag so [playPreview] works again. */
    fun onFullscreenExited() {
        live.detach() // the stream stays; its watchers and the give-up alarm stand down
        // Leaving full-screen ends the rewind: the archive stream is torn down with the player, and the
        // 1 Hz "behind live" ticker would otherwise keep running against nothing for the rest of the session.
        clearTimeshift()
        // With the in-pane preview enabled, the preview pane re-takes the ExoPlayer engine on the next
        // focus and re-applies the preview mute — so we can leave it running here. But when live preview
        // is OFF, nothing ever re-takes it, and the engine would keep decoding the (unmuted) channel's
        // audio in the background after exit. Stop it so leaving fullscreen actually silences the stream.
        if (!livePreviewEnabled.value) live.stopExo()
    }

    fun clearLiveOnExo() {
        // A live tune still in flight would otherwise start over whatever takes mpv now.
        nativePreviewHost.stop()
        live.cancelTune()
        live.releaseForArchive()
    }

    /** The most-recently-watched live channel for the active profile (for "resume last channel"). Waits
     *  for the profile to be known, then reads the newest watch-history row. Null if there is none. */
    suspend fun lastWatchedLiveChannel(): ChannelEntity? {
        val current = ctx.first { it.profileId >= 0 }
        val pid = current.profileId
        // At a cold start the lock store's first read costs as much as the history query (0.3–0.6 s each on
        // the TCL with a 55k-channel playlist), and the start-up choice holds the splash on this call: read
        // it alongside the query, so the seal check below finds it already loaded.
        // The newest history row may belong to a signed-out provider that is deliberately filtered
        // out of ctx. Ask for a bounded window of the *visible* sources instead of reading one global
        // row and giving up, so an ordinary playlist's last channel still resumes.
        val ids = current.sourceIds.ifEmpty { listOf(-1L) }
        return kotlinx.coroutines.coroutineScope {
            launch { customize.observeHasLocks(pid).first() }
            channelDao.recentlyWatchedWithTimestampFiltered(pid, ids, 20).first()
        }.firstOrNull { !customize.sealsCategory(pid, it.channel.categoryId) }?.channel
    }

    /** Final startup/deep-entry visibility check, including profile source and Customize policy. */
    suspend fun isVisibleToActiveProfile(channel: ChannelEntity): Boolean {
        val current = ctx.first { it.profileId >= 0L }
        if (channel.sourceId !in current.sourceIds) return false
        if (!tv.own.owntv.core.content.AdultCategoryClassifier.allows(current.profileId, channel.categoryId, profileDao, categoryDao) || customize.sealsCategory(current.profileId, channel.categoryId)) return false
        val customizations = customize.observeVisible(current.profileId, MediaType.LIVE).first()
        if (CustomizeKeys.channel(channel) in customizations.hiddenItems) return false
        val category = channel.categoryId?.let { categoryDao.getById(it) }
        if (category == null || CustomizeKeys.category(category) !in customizations.hiddenCategories) return true
        // Its folder is hidden, but a custom category the user kept it in still shows it (as the lists do).
        return customCategoryDao.contextsOf(current.profileId, MediaType.LIVE, channel.id)
            .any { it !in customizations.hiddenCategories }
    }

    /** Open a channel fullscreen, preserving the browse context it was launched from. The channel's
     *  provider category is metadata (used by [previewCategoryName]); it must not replace Favorites,
     *  History, All, a custom category, or the provider folder the user is actually browsing. */
    fun watchFullscreen(channel: ChannelEntity, list: List<ChannelEntity>): Boolean {
        // A retained row from an inactive provider must not open the player chrome either.
        if (!isProviderPlayable(providerOf(channel))) return false
        // Opened with no browse list behind it — the catch-up programme dialog does exactly this. Without
        // a zap list, CH+/CH− and the channel-list button are dead for the rest of the session, so rebuild
        // the channel's own category the way the Guide/Search path does.
        if (list.none { it.id == channel.id }) {
            zapList.armFor(channel)
            return ensurePlaying(channel)
        }
        val key = _selected.value
        zapList.armFromBrowse(
            channels = list,
            title = railItems.value.firstOrNull { it.key == key }?.title,
            // Built-in rails (Favorites / History / All) carry no title — their labels are UI strings.
            // Hand the key out so the overlay can name them properly instead of "All channels".
            key = key,
            categoryId = (key as? LiveKey.Folder)?.id,
        )
        return ensurePlaying(channel)
    }

    /**
     * Tune a channel picked outside the Live TV list — the Guide — keeping the list it was picked from
     * as the zap context, exactly as OK on a Live TV row does: CH+/CH− and the in-player channel list
     * step through what the user was looking at. [channels] is the Guide's own visible rows (its
     * category, sort and search included) and [key] the list they came from. This used to arm the
     * channel's provider folder instead, so opening a favourite from Favorites zapped through its
     * provider's category — the one navigation path in the app that dropped the browse list.
     *
     * Falls back to the channel's own category when the row is not in [channels] (a stale list, or a
     * caller with no browse list behind it) and when that list holds nothing to step through — the
     * Guide's rows are its category ∩ guide-matched channels ∩ search, so a thin guide could otherwise
     * arm a list of one and leave CH± and the channel-list button dead.
     *
     * History is written straight away, unlike [ensurePlaying]: this is a deliberate one-shot pick (you
     * chose a channel, or "Watch channel" in a programme dialog), not the zap-through-a-category flow
     * the history debounce exists to filter, and such a channel was not reliably landing in History.
     *
     * Every live entry point funnels through [playChannel], so Prefer HLS, the ExoPlayer→mpv ladder,
     * compatibility-mode pins, learned stream quirks, the per-playlist pre-buffer and the
     * external-player toggle apply however the channel was found.
     */
    fun watchFromGuide(channel: ChannelEntity, channels: List<ChannelEntity>, key: LiveKey?): Boolean {
        if (!isProviderPlayable(providerOf(channel))) return false
        if (channels.size > 1 && channels.any { it.id == channel.id }) {
            zapList.armFromBrowse(
                channels = channels,
                title = railItems.value.firstOrNull { it.key == key }?.title,
                // Built-in rails (Favorites / History / All) carry no title — their labels are UI strings.
                key = key,
                categoryId = (key as? LiveKey.Folder)?.id,
            )
        } else {
            zapList.armFor(channel)
        }
        val started = ensurePlaying(channel)
        if (started) recordLiveHistory(channel, immediate = true)
        return started
    }

    /** Zap to the neighbouring channel ([delta] = +1 down / -1 up) — see [LiveZapList.next] for how
     *  the target is chosen. [ensurePlaying], reached through [zapTo], cancels any pending rebuild. */
    fun zap(delta: Int) {
        zapList.next(delta)?.let { zapTo(it) }
    }

    /** When the last CH+/- press moved the channel (elapsedRealtime); null before the first. */
    private var lastZapPressMs: Long? = null

    /**
     * CH+/- step: show the channel at once, open the stream once the user stops moving.
     *
     * Holding the channel key steps roughly every 170 ms, and every step used to open a stream —
     * thirteen opens in 3.6 s on a real remote. Providers answer that as abuse: a one-session Xtream
     * panel locks the account for ~2 minutes (HTTP 458, every channel refused until it clears), and a
     * Stalker portal returns 429 for the duration of the burst. Neither is a playback problem, and no
     * fallback ladder can help, because the stream the user actually wants is refused too.
     *
     * So the *decision* stays instant — the channel changes on screen, history and the zap anchor move,
     * and the next press steps from here — while the network work waits [ZAP_TUNE_DELAY_MS] and is
     * cancelled by the next press. Ten channels passed at speed cost one stream open instead of ten.
     *
     * Deliberately NOT applied to deliberate picks ([ensurePlaying] from the channel list, Guide, Home
     * or a deep link): those are a single considered choice and must open immediately.
     *
     * An isolated press is one of those too: with no zap key for [ZAP_ISOLATED_PRESS_MS] it opens at once,
     * on single-connection panels as well (see [zapTuneDelayMs]). Only presses that follow it closely wait, so a held key or a burst still
     * costs at most two opens — the first step and the channel the user stops on.
     */
    private fun zapTo(channel: ChannelEntity) {
        // The zap list is rebuilt on a provider change, but a step already queued must not preview
        // (or time) a channel whose provider is no longer active.
        if (!addonHandoffs.acceptZap(playable = isProviderPlayable(providerOf(channel)))) return
        clearPendingAddonPick()
        tuned(channel)
        val now = android.os.SystemClock.elapsedRealtime()
        val delayMs = zapTuneDelayMs(lastZapPressMs, now)
        // Logged only: single-connection panels follow the same rule (see ZAP_ISOLATED_PRESS_MS).
        val singleConnection = sourceById[channel.sourceId]?.maxConnections == 1 ||
            tv.own.owntv.player.LiveStreamQuirks.isSingleSession(channel.streamUrl)
        tv.own.owntv.player.LiveDiagnosticsLog.event(
            "zap: tune wait ${delayMs}ms — ${zapWaitReason(lastZapPressMs, now, singleConnection)}",
        )
        lastZapPressMs = now
        // Diagnostics only: the tune this press causes claims it and times its first frame from here.
        tv.own.owntv.player.ZapTiming.shared.markPress(now)
        pendingZapTuneJob?.cancel()
        if (delayMs <= 0L) {
            pendingZapTuneJob = null
            startTune(channel)
            return
        }
        pendingZapTuneJob = viewModelScope.launch {
            delay(delayMs)
            // Cleared before handing over, so this tune's own [startTune] doesn't cancel the job
            // it is running inside.
            pendingZapTuneJob = null
            startTune(channel)
        }
    }

    private var pendingZapTuneJob: Job? = null

    /**
     * Direct-tune: resolve a provider channel number to a channel and tune it.
     *
     * Two-stage lookup: the playing channel's source first, then other active Live sources only when
     * the current source has zero visible matches. Duplicate numbers are resolved via zap-context
     * tiebreaker. Hidden channels/categories are excluded.
     *
     * What happens after resolution — immediate playback, the guarded background rebuild of the
     * bounded window, and the CH+/- anchor that covers the gap — is [LiveZapList.directTune].
     */
    /**
     * Resolve a dialled channel number outside the player. Mirrors [tuneByNumber]'s lineup source,
     * saved Jio account view and revalidation, but does not require a channel to already be playing;
     * the caller opens playback with [watchFullscreen] so zap navigation is initialised too.
     */
    suspend fun channelByNumber(number: Int): ChannelEntity? {
        if (sourceSelection.addonSelected.value) return null
        val selection = ctx.value
        if (selection.sourceIds.isEmpty()) return null
        val generation = providerSessions.state.value.revision
        val rows = withContext(Dispatchers.IO) {
            channelDao.findByNumber(selection.sourceIds, number)
        }
        android.util.Log.d("OSTVDial", "lookup n=$number sources=${selection.sourceIds} rows=${rows.size}")
        // A dialled number is explicit: the saved Jio account view filters browsing, but an imported
        // session's snapshot can lag the catalogue, and silently refusing a dial reads as a dead remote.
        val row = rows.firstOrNull { candidate ->
            isVisibleToActiveProfile(candidate) && isProviderPlayable(providerOf(candidate))
        } ?: return null
        if (ctx.value != selection || providerSessions.state.value.revision != generation) return null
        if (row.sourceId !in ctx.value.sourceIds) return null
        // A lookup that began on a playlist must not return after the user switched to an add-on.
        // Read the profile marker directly: the derived boolean can trail one dispatch behind.
        if (sourceSelection.addonProfileId.value != null) return null
        return row
    }

    suspend fun tuneByNumber(number: Int): DirectTuneResult {
        val current = playingChannel ?: return DirectTuneResult.NotFound(number)
        if (isAddonRow(current)) return tuneAddonByNumber(number, current)
        val selection = ctx.value
        val generation = providerSessions.state.value.revision
        fun stillCurrent() = playingChannel?.id == current.id && ctx.value == selection &&
            sourceSelection.addonProfileId.value == null && providerSessions.state.value.revision == generation
        if (!stillCurrent() || current.sourceId !in selection.sourceIds) return DirectTuneResult.Cancelled
        val zapContext = zapList.channels.value
        val evidenceRevision = jioPlans.store.revision.value
        try {
            val lookup = withContext(Dispatchers.IO) {
                // Use the same saved view as Live/Guide, even when the browse pager isn't collected.
                // This reads local derived evidence only; dialling a number makes no plan request.
                val requireAccountView = jioView.value?.view == tv.own.owntv.providers.jiotv.JioTvChannelView.AVAILABLE
        val jio = selection.jioSourceId?.let { source ->
                    val active = providerSessions.activeProviderSession()?.takeIf { it.revision == generation &&
                        it.provider == tv.own.owntv.providers.ProviderId.JIOTV } ?: return@let null
                    val store = jioPlans.store
                    store.snapshot(store.accountKey(active.session), selection.profileId, source, System.currentTimeMillis())
                }
                lookupLineupNumber(current.sourceId, selection.sourceIds, number, zapContext, channelDao::findByNumber) { row ->
                    jio?.includes(row.sourceId, row.remoteId) != false && isVisibleToActiveProfile(row)
                }
            }
            if (!stillCurrent() || (selection.jioSourceId != null && evidenceRevision != jioPlans.store.revision.value)) {
                return DirectTuneResult.Cancelled
            }
            val row = when (lookup) {
                is LineupNumberMatch.One -> lookup.channel
                is LineupNumberMatch.Many -> return DirectTuneResult.Ambiguous(number, lookup.count)
                LineupNumberMatch.None -> return DirectTuneResult.NotFound(number)
            }
            if (!isVisibleToActiveProfile(row) || !isProviderPlayable(providerOf(row)) || !stillCurrent() ||
                (selection.jioSourceId != null && evidenceRevision != jioPlans.store.revision.value)) return DirectTuneResult.Cancelled
            val tuned = custom.value.itemNames[CustomizeKeys.channel(row)]?.let { row.copy(name = it) } ?: row
            val restart = tuned.id != current.id
            if (restart) {
                // An earlier burst of CH± must not undo this deliberate pick when its timer fires.
                pendingZapTuneJob?.cancel()
                pendingZapTuneJob = null
                zapList.directTune(current.id, tuned) { live.launch { playChannel(it) }.join() }
            } else {
                // The dial is the viewer's latest pick. A pending Add-on frame gate must not
                // open its earlier channel over this one, and a background stop must not leave
                // the accepted channel silent. Foreground is a no-op when it was still visible.
                clearPendingAddonPick()
                nativeHost.foreground()
            }
            return DirectTuneResult.Found(DirectTuneChannelInfo(tuned.number, tuned.name, tuned.logoUrl, restarted = restart))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            Log.w(TAG, "direct tune lookup failed", failure)
            return DirectTuneResult.Failed(number)
        }
    }

    private suspend fun tuneAddonByNumber(number: Int, current: ChannelEntity): DirectTuneResult {
        val playlist = addonPlaylist.value ?: return DirectTuneResult.Cancelled
        val target = playlist.channelAtNumber(number) ?: return DirectTuneResult.NotFound(number)
        if (sourceSelection.addonProfileId.value != playlist.snapshot.profileId ||
            !addonPlaylists.isCurrent(playlist.snapshot) || addonPlaylist.value !== playlist ||
            sourceSelection.addonProfileId.value != playlist.snapshot.profileId || playingChannel?.id != current.id) {
            return DirectTuneResult.Cancelled
        }
        val restart = target.id != current.id
        if (restart) {
            val context = zapList.channels.value
            val lineup = if (context.any { it.id == target.id }) context else playlist.channels
            if (!watchFullscreen(target, lineup)) return DirectTuneResult.Cancelled
        } else {
            // Accepting the dial supersedes an Add-on pick still waiting for its frame gate.
            // If background stopped this channel, foreground restarts its media now; when it
            // was never backgrounded, AddonDirectNativeTune.foreground() returns immediately.
            clearPendingAddonPick()
            nativeHost.foreground()
        }
        return DirectTuneResult.Found(DirectTuneChannelInfo(target.number, target.name, target.logoUrl, restarted = restart))
    }

    /** The bounded provider-order window around a channel, so CH+/- and the channel-list overlay work
     *  after a numeric tune jumped outside the original list (half before, half after), with
     *  hidden-channel/category filtering and custom names applied. Pure builder: it mutates nothing,
     *  so [LiveZapList] can discard a stale or cancelled result. */
    private suspend fun buildZapList(channel: ChannelEntity): List<ChannelEntity> = withContext(Dispatchers.IO) {
        val cust = custom.value
        val hiddenCats = hiddenCategoryIds.value
        val half = ZAP_WINDOW_HALF
        val afterRaw: List<ChannelEntity>
        val beforeRaw: List<ChannelEntity>
        val categoryId = channel.categoryId
        if (categoryId != null) {
            afterRaw = channelDao.channelsAfterCategory(categoryId, channel.sortOrder, channel.id, half)
            beforeRaw = channelDao.channelsBeforeCategory(categoryId, channel.sortOrder, channel.id, half)
        } else {
            afterRaw = channelDao.channelsAfterSource(channel.sourceId, channel.sortOrder, channel.id, half)
            beforeRaw = channelDao.channelsBeforeSource(channel.sourceId, channel.sortOrder, channel.id, half)
        }
        // beforeRaw is in reverse order; combine: before(reversed) + tuned + after
        val raw = beforeRaw.asReversed() + channel + afterRaw
        raw
            .filter { isChannelVisible(it, cust, hiddenCats) }
            .map { ch -> cust.itemNames[CustomizeKeys.channel(ch)]?.let { ch.copy(name = it) } ?: ch }
    }

    /** "External player" is on for Live TV — the screen must NOT open the fullscreen in-app player
     *  (mounting it spins up an engine even though the channel went to the external app). */
    val externalPlayerOn: StateFlow<Boolean> = settings.externalPlayerLive
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    /** Hand [channel] to an external app (VLC, MX Player). Used by the Live TV long-press menu, and by
     *  [playChannel] when Live TV's external-player default is on. Stalker channels store a portal
     *  cmd rather than a URL, so it's resolved first — an external app can't mint one. */
    fun playExternal(channel: ChannelEntity) {
        viewModelScope.launch { launchExternalChannel(channel) }
    }

    /** A recent pick waits in its cancellable tune job. Scheduling a resolver is not a handoff. */
    private suspend fun launchExternalChannel(channel: ChannelEntity): Boolean {
        if (isAddonRow(channel) || !isProviderPlayable(providerOf(channel)) ||
            channel.streamUrl.startsWith(tv.own.owntv.providers.sync.PROVIDER_SOURCE_URL_PREFIX)) return false
        val pid = currentProfileId() ?: return false
        if (!isVisibleToActiveProfile(channel)) return false
        val source = withContext(Dispatchers.IO) { sourceDao.getById(channel.sourceId) }
        val url = if (streamUrlResolver.needsResolve(source)) {
            withContext(Dispatchers.IO) {
                runCatching { streamUrlResolver.resolve(source!!, channel.streamUrl) }
                    .onFailure { Log.w(TAG, "stalker resolve failed channelId=${channel.id}") }
                    .getOrNull()
            } ?: return false
        } else channel.streamUrl
        if (currentProfileId() != pid || !isVisibleToActiveProfile(channel)) return false
        val launched = externalPlayerLauncher.launch(
            url = url,
            title = channel.name,
            userAgent = source?.userAgent,
            httpHeaders = SourceOverrides.headersWithReferer(channel.httpHeaders, source),
        )
        if (launched) recordLiveHistory(channel, immediate = true)
        return launched
    }

    /** Go full-screen on [channel]. Cancels any pending direct-tune zap rebuild first, so normal
     *  navigation always wins over an in-flight rebuild. ExoPlayer is the **primary** live engine
     *  (instant for HLS, and it plays the channels mpv struggles to open): promote the running
     *  preview if it's already this channel, else (re)start ExoPlayer on it. We fall back to the
     *  full **mpv** player ONLY if ExoPlayer **errors** (a stream it can't open) — never just
     *  because it's still loading (clicking OK before the preview is ready used to drop to mpv and
     *  stick on a black screen for HLS). */
    fun ensurePlaying(channel: ChannelEntity): Boolean = requestPlaying(channel)

    private fun requestPlaying(channel: ChannelEntity, onExternalPlayback: (() -> Unit)? = null): Boolean {
        // A deliberate pick, not a CH+/- step: an unclaimed zap press must not be timed against it.
        // Returning the result closes the window between the caller's check and this tune: a sign-out
        // or switch that lands in between must not let the caller mount the fullscreen chrome.
        if (isAddonRow(channel) && addonPlaylist.value?.rows?.containsKey(channel.id) != true) return false
        if (!isProviderPlayable(providerOf(channel))) return false
        tv.own.owntv.player.ZapTiming.shared.clear()
        startTune(channel, onExternalPlayback)
        return true
    }

    /** [ensurePlaying] without forgetting the zap press: the tune a CH+/- step opens, timed from that press. */
    private fun startTune(channel: ChannelEntity, onExternalPlayback: (() -> Unit)? = null) {
        clearPendingAddonPick()
        zapList.cancelPendingRebuild()
        // A deliberate pick supersedes a CH+/- step still waiting out its delay — otherwise the deferred
        // tune would land half a second later and drag the user off the channel they just chose.
        pendingZapTuneJob?.cancel()
        pendingZapTuneJob = null
        // Before the full-screen player is first drawn: a channel ExoPlayer is already previewing opens on
        // ExoPlayer's surface straight away, instead of on mpv's until the tune below gets there.
        if (!isAddonRow(channel)) live.expectPromotion(channel)
        // The controller's one tune job: a quicker second pick cancels the first wherever it has
        // got to, so two picks can no longer finish in the wrong order.
        live.launch { playChannel(channel, onExternalPlayback) }
    }

    private suspend fun getSource(sourceId: Long): tv.own.owntv.core.database.entity.SourceEntity? =
        sourceById[sourceId] ?: sourceDao.getById(sourceId)

    /** Internal playback: the canonical ExoPlayer / mpv / Stalker / history side-effects for a
     *  channel. Direct-tune's background rebuild path calls this without cancelling the rebuild
     *  so the in-flight rebuild it owns isn't killed by its own play. */
    private suspend fun playChannel(channel: ChannelEntity, onExternalPlayback: (() -> Unit)? = null) {
        if (isAddonRow(channel)) { playAddonChannel(channel); return }
        val pid = currentProfileId() ?: return
        if (!tv.own.owntv.core.content.AdultCategoryClassifier.allows(pid, channel.categoryId, profileDao, categoryDao) || customize.sealsCategory(pid, channel.categoryId)) return
        // A retained tile from a signed-out or inactive provider must not tune, record history,
        // or interrupt the active browse preview.
        val provider = providerOf(channel)
        if (!isProviderPlayable(provider)) return
        nativePreviewHost.stop()
        // Resolve provider streams through the authenticated engine behind the same HUD and zap list.
        if (provider != null) {
            tuned(channel)
            clearTimeshift() // normal live = not timeshifted
            _catchupActive.value = false // tuning live ends any archive playback the HUD was showing
            playNative(channel, provider)
            recordLiveHistory(channel)
            return
        }
        // Never pass an internal provider marker to a playlist engine or external player.
        if (channel.streamUrl.startsWith(tv.own.owntv.providers.sync.PROVIDER_SOURCE_URL_PREFIX)) return
        // Live TV set to play externally: hand the channel over instead of tuning an in-app engine.
        // History is still recorded, so the channel shows up in History/Recently watched either way.
        // A protected channel stays in-app whatever this setting says: no standard intent extra
        // carries a licence URL, so the external player would open it and fail immediately.
        if (externalPlayerOn.value && channel.drmConfig == null) {
            if (launchExternalChannel(channel)) {
                stopNativeTune()
                onExternalPlayback?.invoke()
            }
            return
        }
        stopNativeTune()
        tuned(channel)
        clearTimeshift() // normal live = not timeshifted
        _catchupActive.value = false // tuning live ends any archive playback the HUD was showing
        // Core routes it (DRM, the pin, a learned panel refusal, the playlist, the setting), arms the
        // ladder and starts the engine — the same code the phone runs.
        live.start(channel, getSource(channel.sourceId))
        recordLiveHistory(channel)
    }

    private fun playAddonChannel(channel: ChannelEntity, preferred: AddonCombinedSourceChoice? = null) {
        if (!isAddonRow(channel)) return
        val playlist = addonPlaylist.value ?: return
        val row = playlist.rows[channel.id] ?: return
        if (preferred != null && preferred !in row.sources) return
        addonFrameJob?.cancel()
        val pending = PendingAddonPick(addonHandoffs.begin(), channel, playlist, preferred)
        pendingAddonPick = pending
        startAddonFrameGate(pending)
    }

    private fun matchesAddonPick(pending: PendingAddonPick): Boolean =
        pendingAddonPick === pending && matchesPendingAddonPublication(
            picked = pending.playlist.snapshot,
            projected = addonPlaylist.value?.snapshot,
            published = addonPlaylists.published.value,
            activeProfile = sourceSelection.addonProfileId.value,
        )

    private fun startAddonFrameGate(
        pending: PendingAddonPick,
        retained: tv.own.owntv.features.playback.NativeTuneUi? = null,
    ) {
        val epoch = addonHandoffs.frameEpoch(pending.token) ?: return
        addonFrameJob?.cancel()
        addonFrameJob = viewModelScope.launch {
            val playlist = pending.playlist
            val channel = pending.channel
            val candidateRow = playlist.rows[channel.id]
            // Draw the connecting surface before the old decoder is released on its UI looper.
            // The next frame callbacks leave one traversal for Compose to present that surface.
            repeat(2) { awaitFrame() }
            if (!addonHandoffs.canFinishFrames(pending.token, epoch)) return@launch
            val installsCurrent = candidateRow != null && matchesAddonPick(pending) && try {
                addonPlaylists.isCurrent(playlist.snapshot)
            } catch (_: AddonException) {
                false
            }
            // Library/profile validation suspends. An old frame task must not clear a newer
            // choice or commit after a background, even if that choice uses the same token again.
            currentCoroutineContext().ensureActive()
            if (!addonHandoffs.canFinishFrames(pending.token, epoch) || pendingAddonPick !== pending) return@launch
            val pickUsable = installsCurrent && matchesAddonPick(pending)
            val profile = playlist.snapshot.profileId
            // A rejected resumed pick must not strand the prior holder. Recheck the adult
            // profile before restoring it; the holder itself revalidates its playback source.
            val retainedProfile = if (!pickUsable && retained != null && nativeTune.value === retained &&
                sourceSelection.addonProfileId.value == profile
            ) addonPlaylists.activeAdultProfileId() else null
            currentCoroutineContext().ensureActive()
            if (pendingAddonPick !== pending) return@launch
            val result = addonHandoffs.frameResult(
                pending.token,
                epoch,
                pickUsable,
                retainedUsable = retained != null && retainedProfile == profile &&
                    sourceSelection.addonProfileId.value == profile && nativeTune.value === retained,
            )
            if (result == AddonPlaybackHandoff.FrameResult.SUPERSEDED) return@launch
            pendingAddonPick = null
            try {
                when (result) {
                    AddonPlaybackHandoff.FrameResult.RESUME_RETAINED -> {
                        nativeHost.foreground()
                        return@launch
                    }
                    AddonPlaybackHandoff.FrameResult.OPEN_PICK -> Unit
                    AddonPlaybackHandoff.FrameResult.DROP_PICK, AddonPlaybackHandoff.FrameResult.SUPERSEDED -> return@launch
                }
                // Neither successful-path identity checks nor the handover below suspend.
                val row = checkNotNull(candidateRow)
                historyJob?.cancel()
                nativePreviewHost.stop()
                releasePlaylistPlaybackForNative()
                tuned(channel)
                clearTimeshift()
                _catchupActive.value = false
                val preferred = pending.preferred
                nativeHost.openAddon(
                    title = row.name,
                    automaticFallback = preferred == null,
                    canContinue = { addonPlaylists.isCurrent(playlist.snapshot) },
                    newCandidateResolver = {
                        if (preferred == null) addonPlaylists.autoCandidateResolver(playlist.snapshot, row)
                        else suspend { addonPlaylists.resolve(playlist.snapshot, row, preferred) }
                    },
                )
            } finally {
                addonHandoffs.finish(pending.token)
            }
        }
    }

    internal fun watchAddonChoice(
        channel: ChannelEntity,
        choice: tv.own.owntv.features.addons.AddonCombinedSourceChoice,
        visibleRows: List<ChannelEntity>,
    ): Boolean {
        if (!isAddonRow(channel) || choice !in addonChoices(channel)) return false
        pendingZapTuneJob?.cancel()
        zapList.armFromBrowse(visibleRows, title = null, key = LiveKey.All, categoryId = null)
        live.launch { playAddonChannel(channel, choice) }
        return true
    }

    /** HUD "compatibility mode" toggle: flip the current channel's engine and pin the choice. */
    fun toggleForceMpv() {
        // A catch-up archive is loaded, not the live stream: re-tuning here would replace the programme
        // the user is watching with the channel's CURRENT one. The HUD hides the toggle then too.
        if (_catchupActive.value) return
        // Same while rewound into the live archive: swapping engines re-opens the channel at the edge.
        // Not for a copy saved on this device: the other engine continues it at the same moment.
        if (timeshift.isRewound && live.localTimeshift.value == null) return
        live.toggleEngine()
    }

    /**
     * Tune the channel watched before this one (the remote's "last channel" key). Re-read by id, so
     * a channel removed by a sync is skipped, and only from a playlist this profile has active;
     * [playChannel] applies the adult filter. It is a deliberate pick, so it opens at once.
     */
    /** [previousChannel]'s target when it belongs to this profile's active playlists — the HUD button
     *  shows only while this is non-null. */
    val previousChannelTarget: StateFlow<ChannelEntity?> = combine(live.previousChannel, ctx) { p, c ->
        p?.takeIf { it.sourceId in c.sourceIds }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    fun previousChannel() {
        val previous = live.previousChannel.value ?: return
        viewModelScope.launch {
            val channel = withContext(Dispatchers.IO) { channelDao.getById(previous.id) } ?: return@launch
            if (channel.sourceId !in ctx.value.sourceIds) return@launch
            zapList.armFor(channel)
            ensurePlaying(custom.value.itemNames[CustomizeKeys.channel(channel)]?.let { channel.copy(name = it) } ?: channel)
        }
    }

    /** Open a channel from a caller-owned rail (for example Home favorites), preserving that rail as the
     *  playback browse/zap context instead of replacing it with provider-category metadata. A channel in
     *  a locked category, or one that is gone, does not open: false. */
    suspend fun ensurePlayingByIdAsync(
        channelId: Long,
        zapChannels: List<ChannelEntity> = emptyList(),
        onExternalPlayback: (() -> Unit)? = null,
    ): Boolean {
        val channel = channelDao.getById(channelId)?.takeUnless { customize.sealsCategory(settings.activeProfileId.first(), it.categoryId) } ?: return false
        if (!isProviderPlayable(providerOf(channel))) return false
        if (zapChannels.isEmpty()) {
            // A single Home "continue watching" tile has no browse rail of its own.
            zapList.armFor(channel)
        } else {
            zapList.armFromBrowse(zapChannels, title = null, key = null, categoryId = null)
        }
        return requestPlaying(channel, onExternalPlayback)
    }

    private var historyJob: Job? = null

    /**
     * Record [channel] in the profile's watch history.
     *
     * Normally deferred by [HISTORY_DEBOUNCE_MS] and cancelled by the next tune, so zapping through a
     * category doesn't fill History with channels the user only passed over. [immediate] skips that
     * wait for entry points where the tune is unambiguously deliberate and no zapping follows — the
     * Guide's "Watch channel", and handing a channel to an external player (where the user leaves the
     * app immediately and the delayed write would have nothing to protect against anyway).
     */
    private fun recordLiveHistory(channel: ChannelEntity, immediate: Boolean = false) {
        if (isAddonRow(channel)) return
        // History is a playback side-effect: a retained row from an inactive provider must not land
        // in Continue/History just because a stale tile was pressed.
        if (!isProviderPlayable(providerOf(channel))) return
        historyJob?.cancel()
        historyJob = viewModelScope.launch {
            if (!immediate) delay(HISTORY_DEBOUNCE_MS)
            // A sign-out or switch during the debounce owns the session now; its channel must not
            // reappear in history or in the launcher's recent-live row.
            if (!isProviderPlayable(providerOf(channel))) return@launch
            val pid = currentProfileId() ?: return@launch
            Log.d(TAG, "ensurePlaying history profile=$pid channelId=${channel.id}")
            runCatching {
                historyDao.record(WatchHistoryEntity(profileId = pid, mediaType = MediaType.LIVE, itemId = channel.id))
            }.onFailure { t ->
                Log.w(TAG, "ensurePlaying history record failed channelId=${channel.id} profile=$pid", t)
            }
            runCatching { launcherIntegrationRepository.refreshRecentLive(pid) }
        }
    }

    // ---- Catch-up from Live TV: pick a recent programme to replay from the archive (#proposal) ----

    /** Recent (already-aired) programmes for a catch-up channel, newest first — drives the Live TV
     *  catch-up picker. Bounded to the EPG we retain (≈ 2 days) and the channel's archive window. */
    suspend fun catchupProgrammes(ch: ChannelEntity): List<tv.own.owntv.core.database.entity.EpgProgrammeEntity> =
        epgReader.catchupProgrammes(ch, custom.value, epgOffset.value, ctx.value.sourceIds)

    /** Full description for a programme picked in the catch-up dialog. The list query drops it to stay
     *  under the CursorWindow limit, so the detail popup fetches it on demand (same as the Guide). */
    suspend fun programmeDescription(programmeId: Long): String? = epgReader.programmeDescription(programmeId)

    /** True while a catch-up **archive programme** is what's on screen, rather than the live stream.
     *  The HUD keys off this: an archive is VOD-style playback, so it must offer the mpv/ExoPlayer VOD
     *  engine toggle (which reloads the SAME archive URL at the same position) instead of Live TV's
     *  compatibility toggle — the latter re-tunes the live stream and drops you onto the current
     *  programme, which is exactly the bug this flag exists to prevent. Live rewind/timeshift is NOT
     *  catch-up: that one is still the live channel and keeps the live controls. */
    private val _catchupActive = MutableStateFlow(false)
    val catchupActive: StateFlow<Boolean> = _catchupActive.asStateFlow()

    /** Which player takes a catch-up archive — read by the UI so "Watch from start" can route itself. */
    val catchupPlayer: StateFlow<SettingsRepository.CatchupPlayer> = settings.catchupPlayer
        .stateIn(viewModelScope, SharingStarted.Eagerly, SettingsRepository.CatchupPlayer.INTERNAL)

    /**
     * No archive URL could be built for what the user just picked.
     *
     * Every one of these paths used to `return@launch` in silence, so pressing "Watch from start" or
     * "Go back to…" on a provider that cannot serve the archive did *nothing at all* — no picture, no
     * message, nothing to tell the difference between a broken app and a provider without a recording.
     * The Guide has said [EpgMatchSummary.CatchupUnavailable] all along; Live TV now says it too.
     */
    private val _catchupUnavailable = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val catchupUnavailable: SharedFlow<Unit> = _catchupUnavailable.asSharedFlow()

    /** Hand an archive programme to an external app (VLC, MX Player). No HUD, resume or engine toggle
     *  once it leaves, but external players cope with mid-GOP archive segments some providers serve. */
    fun playCatchupExternal(ch: ChannelEntity, programme: tv.own.owntv.core.database.entity.EpgProgrammeEntity) {
        viewModelScope.launch {
            val pid = currentProfileId() ?: return@launch
            if (!tv.own.owntv.core.content.AdultCategoryClassifier.allows(pid, ch.categoryId, profileDao, categoryDao) || customize.sealsCategory(pid, ch.categoryId)) return@launch
            if (!isProviderPlayable(providerOf(ch))) return@launch
            val url = archiveUrls.forProgramme(ch, programme) ?: run {
                _catchupUnavailable.tryEmit(Unit)
                return@launch
            }
            stopNativeTune()
            Log.i(ENGINE_TAG, "catch-up external '${ch.name}' prog='${programme.title}'")
            // The same identity the in-app catch-up opens with: playlist User-Agent, the channel's own
            // headers and the playlist's Referer — a provider that checks them checks the archive too.
            externalPlayerLauncher.launch(
                url, ch.name, programme.title,
                userAgent = sourceById[ch.sourceId]?.userAgent,
                httpHeaders = headersFor(ch),
            )
            recordLiveHistory(ch, immediate = true)
        }
    }

    /** The archive programme on screen, for [continueAfterCatchup] to find the one after it. Null
     *  whenever the picture is not a fixed catch-up programme. */
    private var playingCatchupProgramme: tv.own.owntv.core.database.entity.EpgProgrammeEntity? = null

    /**
     * Whether the guide holds any programme for [ch], through a manual match or its own guide id, in
     * the days its Archive page shows. Rows only outside them — a feed that stopped weeks ago, or one
     * that lists only days ahead — would open a page of empty days. One indexed lookup, cheap enough to
     * ask when a button is pressed. A channel with none keeps the "Go back to…" offsets, which need no guide.
     */
    suspend fun hasGuideData(ch: ChannelEntity): Boolean {
        val key = (custom.value.epgMatchResolver.epgIdFor(ch) ?: ch.epgChannelId)
            ?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return false
        val span = tv.own.owntv.features.epg.archivePageSpan(ch, System.currentTimeMillis())
        return runCatching { epgDao.hasProgrammesBetween(key, span.first, span.last) }.getOrDefault(false)
    }

    /** Start of the archive programme on screen, so the Archive page can open on it; null while live. */
    fun currentCatchupProgrammeStartMs(): Long? = if (_catchupActive.value) playingCatchupProgramme?.startMs else null

    /** Replay a past programme from the channel's archive (seekable, like the Guide's "Watch from start"). */
    fun playCatchupProgramme(ch: ChannelEntity, programme: tv.own.owntv.core.database.entity.EpgProgrammeEntity): Boolean {
        // Synchronous provider gate so the caller does not mount the fullscreen chrome over a tune
        // the coroutine is about to refuse; the coroutine repeats every check for the async path.
        if (!isProviderPlayable(providerOf(ch))) return false
        // The controller's one tune job: a live tune still resolving is cancelled rather than starting
        // over the programme a moment later.
        live.launch {
            val pid = currentProfileId() ?: return@launch
            if (!tv.own.owntv.core.content.AdultCategoryClassifier.allows(pid, ch.categoryId, profileDao, categoryDao) || customize.sealsCategory(pid, ch.categoryId)) return@launch
            if (!isProviderPlayable(providerOf(ch))) return@launch
            val url = archiveUrls.forProgramme(ch, programme) ?: run {
                _catchupUnavailable.tryEmit(Unit)
                return@launch
            }
            stopNativeTune()
            val sourceUa = withContext(Dispatchers.IO) { sourceDao.getById(ch.sourceId)?.userAgent }
            // The archive URL shape decides whether ExoPlayer can take it at all (progressive .ts vs
            // .m3u8 vs an extension-less panel endpoint), so log it redacted — it's the first thing
            // needed when the HUD's engine toggle can't get a catch-up programme playing.
            Log.i(ENGINE_TAG, "catch-up '${ch.name}' prog='${programme.title}' -> ${tv.own.owntv.core.network.HttpClient.redactUrl(url)}")
            tuned(ch)
            clearTimeshift()                 // a fixed programme replaces any live rewind in progress
            _catchupActive.value = true      // HUD: VOD engine toggle, not the live compatibility toggle
            playingCatchupProgramme = programme // …and the anchor auto-play continues from
            releaseForArchive() // catch-up is a VOD-style archive on mpv, not the live ExoPlayer channel
            // isLive=false → seekable archive; isArchive → mid-GOP tolerant (hardware first, software rescue).
            // Keyed on the channel's archive, not the time-specific URL; a Stalker archive gets a
            // fresh create_link on Retry.
            player.play(
                url, title = ch.name, subtitle = programme.title, logoUrl = ch.displayLogoUrl, isLive = false, isArchive = true,
                userAgent = sourceUa, httpHeaders = headersFor(ch), contentKey = tv.own.owntv.core.player.catchupPinKey(ch),
                reconnectProvider = archiveUrls.reconnectFor(ch, programme),
            )
            // The picture is this programme's own airtime, not the present — drive the "watching" clock
            // from its start, exactly as the rewind path does from the archive's start. The offset stays
            // null: a fixed programme is not the live rewind, so the HUD keeps its VOD chrome.
            timeshift.followArchiveFrom(programme.startMs)
            // Watching a programme from a channel's archive is watching that channel — the external
            // catch-up path above has always recorded it, and this one silently did not, so the channel
            // never reached History or Recently watched when catch-up played in-app.
            recordLiveHistory(ch, immediate = true)
        }
        return true
    }

    /**
     * A catch-up programme played to its end and auto-play is on ("Auto-play next" in Settings, the
     * same switch that carries a series from one episode to the next). Continue down the guide instead
     * of leaving the black screen a finished archive used to leave.
     *
     * The player raises [OwnTVPlayer.archiveEnded] because it cannot know what "next" is — that lives
     * in the guide. [CatchupContinue] decides between the next programme, the live stream and stopping;
     * everything here is the lookup.
     *
     * Guarded on [_catchupActive] rather than on the remembered programme: that flag is the app's one
     * answer to "is a fixed archive programme on screen", and it is already cleared by every path that
     * puts something else there — tuning live, a rewind, leaving full-screen.
     */
    private fun continueAfterCatchup() {
        if (!_catchupActive.value) return
        val ch = _previewChannel.value ?: return
        val ended = playingCatchupProgramme ?: return
        viewModelScope.launch {
            val next = epgReader.programmeAfter(ch, ended.stopMs, custom.value, epgOffset.value, ctx.value.sourceIds)
            when (CatchupContinue.decide(next?.startMs, next?.stopMs, System.currentTimeMillis())) {
                is CatchupContinue.Next.Programme -> next?.let { playCatchupProgramme(ch, it) }
                CatchupContinue.Next.Live -> {
                    // Caught up with the present: the next programme IS what is on air, so tune it.
                    _catchupActive.value = false
                    ensurePlaying(ch)
                }
                CatchupContinue.Next.Stop -> Unit // no guide beyond here — stop, as before
            }
        }
    }

    /**
     * The archive on screen stopped arriving ([OwnTVPlayer.archiveStalled]). A replay of a programme
     * still on air, or a rewind close to now, goes live instead of freezing; anything else stays with
     * the player's own recovery. The rule is core's [CatchupContinue.liveAfterStall].
     */
    private fun liveAfterStall() {
        val programmeStop = if (_catchupActive.value) playingCatchupProgramme?.stopMs else null
        val rewound = timeshift.offsetSec.value != null
        if (programmeStop == null && !rewound) return
        val watching = if (rewound) timeshift.watchingWallMs.value else null
        if (!CatchupContinue.liveAfterStall(programmeStop, watching, System.currentTimeMillis())) return
        _catchupActive.value = false // as [continueAfterCatchup]: the channel is tuned live, not replayed
        goToLive()
    }

    // ---- Live rewind / timeshift: the view model's half ---------------------------------------------
    // The state machine is [LiveTimeshift] (declared near the top, beside the other extracted helpers).
    // What is left here is what only this view model can do: turn an offset into an archive URL and put
    // it on screen, and the HUD-facing wrappers that add the channel currently being previewed.

    /** How far behind live the picture is. Null at the live edge. */
    val timeshiftOffsetSec: StateFlow<Int?> = timeshift.offsetSec

    /** True when the channel on screen records an archive, or is saved on this device — the HUD
     *  then offers "Rewind" on live. */
    val canRewindLive: StateFlow<Boolean> =
        combine(_previewChannel, live.localTimeshift) { ch, copy -> ch?.catchup == true || (ch != null && copy != null) }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    /** The user came back to a channel whose copy was kept: where they were, for "Resume from
     *  buffer / Go live". Null when there is nothing to offer. */
    val timeshiftResumeAt: StateFlow<Long?> = live.localTimeshift.map { it?.resumeAtWallMs }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    fun resumeTimeshift() {
        val at = timeshiftResumeAt.value ?: return
        live.dismissResumeOffer()
        live.seekTimeshift(at)
    }

    fun dismissTimeshiftResume() = live.dismissResumeOffer()

    /** The wall-clock holes in the saved copy on screen, for the rewind bar. */
    fun timeshiftGaps(): List<LongRange> = live.localGaps()

    /** The channel on screen plays from its saved copy. */
    val onLocalCopy: StateFlow<Boolean> = live.localTimeshift.map { it != null }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    /** Settings → Live rewind step (default 30 s), read live so a change applies without a restart. */
    private val rewindStepSec: StateFlow<Int> = settings.liveRewindStepSec
        .stateIn(
            viewModelScope, SharingStarted.Eagerly,
            tv.own.owntv.core.settings.SeekSteps.DEFAULT_LIVE_REWIND_STEP_SEC,
        )

    /** One press of the archive rewind/forward buttons. */
    fun rewindLive() = scrubLive(rewindStepSec.value)
    fun forwardLive() = scrubLive(-rewindStepSec.value)

    // ---- "Go back to…" — aim at a point in the archive instead of nudging toward it ----------------
    // The rewind button moves 30 s a press, so three hours back is a held key and a crawling counter.
    // These jump straight there. Same archive machinery, just a bigger offset, so nothing about how a
    // stream is opened changes.

    /** Offsets offered for [ch], nearest first. Empty when the channel has no archive. */
    fun catchupJumpOptions(ch: ChannelEntity): List<Int> = timeshift.jumpOptions(ch)

    /** Offsets for the channel on screen — the player HUD's "Go back to…" list. */
    fun currentJumpOptions(): List<Int> = _previewChannel.value?.let { catchupJumpOptions(it) } ?: emptyList()

    /** Archive depth of [ch] / of the channel on screen, in seconds — the bound the exact-time picker
     *  clamps its day and HH:MM wheels to. */
    fun catchupWindowOf(ch: ChannelEntity): Int = if (!timeshift.canRewind(ch)) 0 else timeshift.windowSec(ch)
    fun currentCatchupWindowSec(): Int = _previewChannel.value?.let { catchupWindowOf(it) } ?: 0

    /** The start of the programme on air on the channel on screen, when the archive still reaches it —
     *  the first row of the player's "Go back to…" list. Looked up as the list opens rather than taken
     *  from [nowNext], which is debounced and can still hold the previous channel's programme for a
     *  moment after a zap; core bounds the wait, so the list never hangs on a network guide. */
    suspend fun currentProgrammeStart(): tv.own.owntv.core.live.CatchupProgrammeStart? {
        val ch = _previewChannel.value ?: return null
        return tv.own.owntv.core.live.CatchupProgrammeStart.lookUp(epgReader, ch, custom.value, epgOffset.value, catchupWindowOf(ch))
    }

    /** Jump the channel already on screen to [offsetSec] behind live. */
    fun jumpBackTo(offsetSec: Int) {
        val ch = _previewChannel.value ?: return
        if (!timeshift.canRewind(ch)) return
        _catchupActive.value = false // a live rewind, not a fixed programme: the HUD keeps its live chrome
        timeshift.beginAt(ch, offsetSec)
    }

    /** Open [ch] straight into its archive at [offsetSec] behind live, from the browse list — the
     *  channel is not playing yet, so this also arms CH+/CH− and records the watch, exactly as tuning
     *  it live would. Without that the channel-list overlay and zapping stay dead for the session. */
    fun playCatchupAt(ch: ChannelEntity, offsetSec: Int): Boolean {
        if (!ch.catchup) return false
        if (ch.categoryId != null && ch.categoryId in hiddenCategoryIds.value) return false
        if (!isProviderPlayable(providerOf(ch))) return false
        zapList.armFor(ch)
        stopNativeTune()
        tuned(ch)
        _catchupActive.value = false
        timeshift.beginAt(ch, offsetSec)
        recordLiveHistory(ch, immediate = true)
        return true
    }

    /** Move [deltaSec] further back (+) or toward live (−) into the archive (also drives the timeline
     *  scrubber). */
    fun scrubLive(deltaSec: Int) {
        val ch = _previewChannel.value ?: return
        timeshift.scrub(ch, deltaSec)
    }

    /** Drop every trace of a live rewind. Anything that puts the channel back on a real-time stream has
     *  to call this — see [LiveTimeshift.clear]. */
    private fun clearTimeshift() { timeshift.clear() }

    /** Jump back to the real-time live edge (back on the fast ExoPlayer engine). */
    fun goToLive() {
        clearTimeshift()
        _previewChannel.value?.let { ensurePlaying(it) }
    }

    /**
     * Turn one point in [ch]'s archive into a playing stream — the "URL out" half of [LiveTimeshift],
     * and the only part of a rewind that needs this view model's collaborators.
     *
     * Returns the instant the archive really starts at (on the minute for Xtream), or null when no
     * archive URL can be built, or when the user reached the live edge while it was being resolved.
     */
    private suspend fun loadArchiveStream(ch: ChannelEntity, startMs: Long, offsetSec: Int): Long? {
        val (archive, sourceUa) = withContext(Dispatchers.IO) {
            val source = sourceDao.getById(ch.sourceId) ?: return@withContext null
            val tz = settings.resolveCatchupTimeZone(source)
            archiveUrls.forTimeshift(ch, source, startMs, offsetSec, tz)?.let { it to source.userAgent }
        } ?: run {
            // The rewind hands back to the live edge from here (see LiveTimeshift.scheduleLoad), which
            // on its own looks exactly like the button doing nothing. Say why.
            _catchupUnavailable.tryEmit(Unit)
            return null
        }
        if (timeshift.offsetSec.value == null) return null // user jumped back to live meanwhile
        // Keep the rewind instant semantic. The player HUD formats it with the current
        // localized context, so an in-session locale switch updates an already-visible subtitle.
        tuned(ch)
        clearLiveOnExo() // archive plays as a VOD-style mpv stream, not the live ExoPlayer channel
        player.play(
            url = archive.url,
            title = ch.name,
            logoUrl = ch.displayLogoUrl,
            isArchive = true,
            userAgent = sourceUa,
            httpHeaders = headersFor(ch),
            rewindStartMs = archive.startMs,
            contentKey = tv.own.owntv.core.player.catchupPinKey(ch),
            reconnectProvider = archive.reconnect,
        )
        return archive.startMs
    }

    fun toggleFavorite(channel: ChannelEntity) {
        if (isAddonRow(channel)) return
        viewModelScope.launch {
            val pid = currentProfileId() ?: return@launch
            if (favoriteIds.value.contains(channel.id)) {
                userDataWriter.removeFavorite(pid, MediaType.LIVE, channel.id)
            } else {
                favoriteDao.add(FavoriteEntity(profileId = pid, mediaType = MediaType.LIVE, itemId = channel.id))
            }
        }
    }

    fun stopPreview() {
        nativePreviewHost.stop()
        live.stop() // both engines, every watcher and the give-up alarm, and the reconnect link
        _previewChannel.value = null
        _paneChannel.value = null
    }

    /**
     * The programme currently airing on each of [channels] (channel id → title), looked up in ONE batch
     * against the stored bulk guide — same query the Home "On Now" rail uses. This powers the small
     * "current programme" subtitle under each channel row in the Live list and the in-player channel
     * overlay. Only the stored guide is consulted (no per-channel short-EPG API calls): a channel with no
     * guide simply has no entry here, and the row shows no second line. Returns only channels that
     * actually have something airing right now.
     */
    suspend fun nowPlayingFor(channels: List<ChannelEntity>): Map<Long, tv.own.owntv.core.parser.XtEpgEntry> {
        val (addOnRows, regularRows) = channels.partition(::isAddonRow)
        val regular = if (regularRows.isEmpty()) emptyMap() else epgReader.nowProgrammesFor(regularRows, custom.value, epgOffset.value)
        val now = System.currentTimeMillis()
        val schedules = if (addOnRows.isEmpty()) emptyMap() else addonSchedule(addOnRows, now)
        val addon = schedules.mapNotNull { (row, records) ->
            records.lastOrNull { it.startMs <= now && now < it.stopMs }?.let { row to it.toAddonProgramme() }
        }.toMap()
        return regular + addon
    }

    private suspend fun addonSchedule(channels: List<ChannelEntity>, now: Long, nextWindowMs: Long = 0) =
        withContext(Dispatchers.Default) {
            val playlist = addonPlaylist.value ?: return@withContext emptyMap()
            if (channels.isEmpty() || addonPlaylists.activeAdultProfileId() != playlist.snapshot.profileId) return@withContext emptyMap()
            val candidates = channels.mapNotNull { row ->
                playlist.facets[row.id]?.guide?.takeIf { it.isNotEmpty() }?.let { row.id to it }
            }.toMap()
            val data = addonPlaylists.channelData.data.value
            if (playlist.dataRelease != data.release) return@withContext emptyMap()
            val result = addonPlaylists.guides.schedules(data, playlist.snapshot.profileId, candidates, now, nextWindowMs)
            result.takeIf { addonPlaylists.activeAdultProfileId() == playlist.snapshot.profileId && addonPlaylist.value === playlist }.orEmpty()
        }

    internal val addonGuideRevision get() = epgRefresh

    /**
     * Current programme title per channel id, shared by the Live list and the in-player overlays.
     *
     * Bounded and least-recently-used: any screen may add to it, and none of them prunes on another's
     * behalf. An earlier version had each caller drop everything outside its own list, which made the
     * Live list and the channel-list overlay evict each other's work every time one opened.
     */
    private val nowPlayingCache = object : LinkedHashMap<Long, tv.own.owntv.core.parser.XtEpgEntry?>(256, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, tv.own.owntv.core.parser.XtEpgEntry?>?) = size > MAX_NOW_PLAYING
    }

    private val _nowPlaying = MutableStateFlow<Map<Long, tv.own.owntv.core.parser.XtEpgEntry?>>(emptyMap())

    /**
     * Channel id → the programme airing now.
     *
     * Channels that were asked about and have no guide are held internally as null, so they are
     * not asked again on every append; that sentinel is filtered out here, so such a row simply has
     * no entry and draws no second line.
     */
    val nowPlaying: StateFlow<Map<Long, String>> = _nowPlaying
        .map { found -> buildMap { found.forEach { (id, p) -> if (p != null) put(id, p.title) } } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyMap())

    /** [nowPlaying] with the programme's start and stop, for the Stage rows' time left and progress. */
    val nowProgrammes: StateFlow<Map<Long, tv.own.owntv.core.parser.XtEpgEntry>> = _nowPlaying
        .map { found -> buildMap { found.forEach { (id, p) -> if (p != null) put(id, p) } } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyMap())

    private var nowPlayingJob: kotlinx.coroutines.Job? = null

    private fun publishNowPlaying(resolved: Map<Long, tv.own.owntv.core.parser.XtEpgEntry?>) {
        synchronized(nowPlayingCache) {
            nowPlayingCache.putAll(resolved)
            _nowPlaying.value = HashMap(nowPlayingCache)
        }
    }

    private fun cachedNowPlaying(): Map<Long, tv.own.owntv.core.parser.XtEpgEntry?> = synchronized(nowPlayingCache) { HashMap(nowPlayingCache) }

    /** Forget every resolved title — the guide data or the offset moved underneath them. */
    private fun clearNowPlaying() {
        synchronized(nowPlayingCache) { nowPlayingCache.clear() }
        _nowPlaying.value = emptyMap()
    }

    /**
     * Fill in "now playing" for [loaded], querying **only what is missing**.
     *
     * The Live screen used to key a producer on the whole paging snapshot, so every appended page
     * re-asked for every channel already on screen, and a 60-second timer then repeated that for the
     * full set. Scrolled deep into a large category that is a dozen chunked queries a minute to learn
     * almost nothing new. The phone has always done it this way; this is the television adopting it.
     */
    fun ensureNowPlaying(loaded: List<ChannelEntity>) {
        if (loaded.isEmpty()) return
        val known = cachedNowPlaying()
        val missing = rowsWithPossibleGuide(loaded).filter { it.id !in known }
        if (missing.isEmpty()) return
        nowPlayingJob?.cancel()
        nowPlayingJob = viewModelScope.launch {
            val found = runCatching { nowPlayingFor(missing) }.getOrDefault(emptyMap())
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            // Remember the ones with no guide too, as null — otherwise they are re-queried on
            // every single append, which is most of the cost this removes.
            publishNowPlaying(found + missing.filter { it.id !in found }.associate { it.id to null })
        }
    }

    /**
     * Re-read [loaded] because the programmes have turned over.
     *
     * Called on the **minute boundary** by the screen, not 60 seconds after it opened: a programme
     * changes on the minute, so a timer started from mount shows rows changing up to 59 seconds late
     * and at different instants from one another.
     */
    fun refreshNowPlaying(loaded: List<ChannelEntity>) {
        val eligible = rowsWithPossibleGuide(loaded)
        if (eligible.isEmpty()) return
        nowPlayingJob?.cancel()
        nowPlayingJob = viewModelScope.launch {
            val found = runCatching { nowPlayingFor(eligible) }.getOrDefault(emptyMap())
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            publishNowPlaying(found + eligible.filter { it.id !in found }.associate { it.id to null })
        }
    }

    private fun rowsWithPossibleGuide(loaded: List<ChannelEntity>) = loaded.filter {
        !isAddonRow(it) || addonPlaylist.value?.facets?.get(it.id)?.guide?.isNotEmpty() == true
    }

    private suspend fun currentProfileId(): Long? {
        val preferred = settings.activeProfileId.first()
        return if (preferred >= 0) profileDao.resolveExistingProfileId(preferred) else null
    }

    private fun pagingSource(key: LiveKey, c: Ctx, query: String, sort: SettingsRepository.SortMode): PagingSource<Int, ChannelEntity> {
        // PLAYLIST is the default; All is the requested lineup. Explicit A-Z, Catch-up and search
        // keep core's owned queries. Favourites still decide their own manual rail separately.
        if (key == LiveKey.All && query.isBlank() && sort == SettingsRepository.SortMode.PLAYLIST && c.profileId >= 0L) {
            return FavoriteFirstLivePagingSource(database, c.sourceIds, c.profileId)
        }
        return livePagingSource(
            key = key,
            profileId = c.profileId,
            sourceIds = c.sourceIds,
            query = query,
            sort = sort,
            channelDao = channelDao,
            customCategoryDao = customCategoryDao,
            contextKey = { folderContextKeys.value[it] },
            hasManualOrder = { it in orderedContexts.value },
        )
    }

    fun enterMoveMode(channel: ChannelEntity, key: LiveKey) {
        viewModelScope.launch {
            val pid = currentProfileId() ?: return@launch
            val contextKey = when (key) {
                is LiveKey.Folder -> folderContextKeys.value[key.id] ?: return@launch
                is LiveKey.Custom -> key.id
                LiveKey.Favorites -> ContentOrderEntity.FAV_CONTEXT
                else -> return@launch
            }
            val alpha = sortMode.value == SettingsRepository.SortMode.ALPHA
            val items = when (key) {
                is LiveKey.Folder -> channelDao.snapshotByCategoryManual(key.id, pid, contextKey, alpha, 5000)
                is LiveKey.Custom -> customCategoryDao.snapshotChannels(pid, key.id, ctx.value.sourceIds.ifEmpty { listOf(-1L) }, alpha, 5000)
                LiveKey.Favorites -> channelDao.snapshotFavoritesManual(pid, contextKey, ctx.value.sourceIds.ifEmpty { listOf(-1L) }, 5000)
                // Catch-up joins History/All as a computed view: it has no stored order to move within.
                LiveKey.History, LiveKey.All, LiveKey.Catchup -> return@launch
            }
            val idx = items.indexOfFirst { it.id == channel.id }
            if (idx < 0) return@launch
            _moveState.value = ChannelMoveState(items, idx, contextKey)
        }
    }

    /** Takes the item being moved out and puts it back at [target]; the rest close up around it. */
    /** Takes the item at [from] out and puts it back at [to]; the rest close up around it. */
    fun move(from: Int, to: Int) {
        val s = _moveState.value ?: return
        if (from !in s.items.indices || to !in s.items.indices || from == to) return
        val list = s.items.toMutableList().apply { add(to, removeAt(from)) }
        _moveState.value = s.copy(items = list, activeIndex = to, carried = s.carried + s.items[from].id)
    }

    fun commitMove() {
        val s = _moveState.value ?: return
        _moveState.value = null
        viewModelScope.launch {
            val pid = currentProfileId() ?: return@launch
            contentOrderDao.saveMove(pid, MediaType.LIVE, s.contextKey, s.items.map { it.id }, s.carried)
        }
    }

    fun cancelMove() {
        _moveState.value = null
    }

    /** Take [channel] out of the custom category [key] only. If it had been moved out of its provider
     *  folder into here, it goes back there — the same as deleting the whole category does. */
    fun removeFromCustomCategory(channel: ChannelEntity, key: LiveKey.Custom) {
        viewModelScope.launch {
            val pid = currentProfileId() ?: return@launch
            userDataWriter.removeCustomCategoryMember(pid, MediaType.LIVE, key.id, channel.id)
            val itemKey = CustomizeKeys.channel(channel)
            custom.value.movedFromOrigin[itemKey]?.let { origin ->
                customize.setItemMovedFromOrigin(pid, MediaType.LIVE, itemKey, origin, moved = false)
            }
        }
    }

    fun removeFromHistory(channelId: Long) {
        viewModelScope.launch {
            val pid = currentProfileId() ?: return@launch
            userDataWriter.removeHistory(pid, MediaType.LIVE, channelId)
        }
    }

    private fun countFlow(key: LiveKey, c: Ctx, hiddenCats: Set<Long>, sealedCats: Set<Long>): Flow<Int> =
        liveCountFlow(key, c.profileId, c.sourceIds, hiddenCats, channelDao, customCategoryDao, sealedCats)

    init {
        viewModelScope.launch {
            sourceSelection.addonProfileId.collect { profile -> applyAddonSelection(profile) }
        }
        viewModelScope.launch {
            addonPlaylists.libraryChanges.collect {
                val selected = sourceSelection.addonProfileId.value ?: return@collect
                val current = addonPlaylist.value
                if (current == null) {
                    sourceSelection.refreshAddonAvailability()
                    if (sourceSelection.addonProfileId.value == selected) applyAddonSelection(selected)
                    return@collect
                }
                if (current.snapshot.profileId != selected || !addonPlaylists.isCurrent(current.snapshot)) {
                    // Revalidate the shared authority against the installed library. A stale cache
                    // is not projected under the old add-on label; closing it must not interrupt a
                    // valid stream that was already tuned from the prior projection.
                    preserveAddonPlaybackOnInvalidation = true
                    sourceSelection.refreshAddonAvailability()
                    if (sourceSelection.addonProfileId.value != null) preserveAddonPlaybackOnInvalidation = false
                }
            }
        }
        viewModelScope.launch {
            ctx.map { it.profileId }.distinctUntilChanged().flatMapLatest { id ->
                if (id < 0) flowOf(null) else profileDao.observeById(id)
            }.collect { profile ->
                val id = profile?.takeUnless { it.isKids }?.id
                loadAddonFilters(id)
                addonPlaylist.value?.let { if (it.snapshot.profileId != id) closeAddonPlaylist() }
                sourceSelection.refreshAddonAvailability()
            }
        }
        // Reconcile the newest playlist and channel-data release as one pair. collectLatest
        // cancels an obsolete projection; identity/revision checks after the suspend read prevent
        // a stale completion from publishing after either input or the selected profile changes.
        viewModelScope.launch {
            combine(addonPlaylists.published, addonPlaylists.channelData.data) { snapshot, data -> snapshot to data }
                .collectLatest { (snapshot, data) ->
                    snapshot ?: return@collectLatest
                    val profile = sourceSelection.addonProfileId.value ?: return@collectLatest
                    if (snapshot.profileId != profile || addonPlaylists.activeAdultProfileId() != profile) return@collectLatest
                    sourceSelection.refreshAddonAvailability()
                    val updated = addonPlaylists.project(snapshot) ?: return@collectLatest
                    if (sourceSelection.addonProfileId.value != profile ||
                        addonPlaylists.published.value !== snapshot ||
                        addonPlaylists.channelData.data.value.release != data.release ||
                        updated.dataRelease != data.release
                    ) return@collectLatest
                    val current = addonPlaylist.value
                    if (current == null || current.snapshot.profileId != profile ||
                        current.snapshot.publicationOrder < snapshot.publicationOrder || current.dataRelease != data.release
                    ) publishAddonProjection(updated)
                }
        }
        viewModelScope.launch {
            addonPlaylists.guides.changes.collect {
                if (addonPlaylist.value != null) invalidateAddonGuide()
            }
        }
    }

    private fun publishAddonProjection(projection: AddonLivePlaylist) {
        addonPlaylist.value = projection
        invalidateAddonGuide()
    }

    internal fun tickAddonGuide() {
        if (addonPlaylist.value != null) epgRefresh.value++
    }

    private fun invalidateAddonGuide() {
        nowPlayingJob?.cancel()
        clearNowPlaying()
        epgRefresh.value++
    }

    internal companion object {
        const val ENGINE_TAG = "LiveEngine"

        /** How long a channel must stay tuned before it counts as watched — see [recordLiveHistory]. */
        const val HISTORY_DEBOUNCE_MS = 5_000L
        /** The preview pane's video ceiling on a 2 GB TV. */
        const val PREVIEW_MAX_HEIGHT = 720
        const val TAG = "OwnTVHome"
        // In-player channel lists: one category is normally far smaller, but cap the uncategorized
        // → All Channels fallback so a huge playlist can't be pulled into memory on every tune.
        const val ZAP_LIST_LIMIT = 2_000

        // The CH+/- timing constants (ZAP_TUNE_DELAY_MS, ZAP_ISOLATED_PRESS_MS) live in ZapTuneDelay.kt.
        const val HISTORY_LIST_LIMIT = 30
        /** How long a remembered category may wait for the complete rail before the channel's own
         *  folder is used instead — a startup must not hold the list on a slow, large playlist. */
        private const val RAIL_WAIT_MS = 2_000L
        val defaultRail = listOf(
            LiveRailItem(LiveKey.Favorites, icon = OwnTVIcon.FAVORITE),
            LiveRailItem(LiveKey.History, icon = OwnTVIcon.HISTORY),
            LiveRailItem(LiveKey.All),
        )

        /** [defaultRail] with the Catch-up entry inserted before All when [hasCatchup], minus whichever
         *  of the two the user hid ([builtIns]). */
        fun railWithCatchup(hasCatchup: Boolean, builtIns: LiveBuiltIns = LiveBuiltIns()): List<LiveRailItem> {
            val base =
                if (!hasCatchup) defaultRail
                // CATCHUP (a TV with a replay loop), not EPG or a calendar: this rail is the guide-free
                // route, and a calendar next to Favorites/History would read as "schedule" — the one thing
                // it deliberately is not.
                else defaultRail.dropLast(1) + LiveRailItem(LiveKey.Catchup, icon = OwnTVIcon.CATCHUP) + defaultRail.last()
            return if (builtIns == LiveBuiltIns()) base else base.filter { builtIns.shows(it.key) }
        }

        /** Where Live TV lands when nothing else is chosen — core's rule, shared with the phone. */
        fun fallbackKey(rail: List<LiveRailItem>): LiveKey = liveLandingKey(rail, { it.key }, { it.sealed })
        const val ZAP_WINDOW_HALF = 50 // channels loaded on each side of the tuned channel for CH+/-
        /**
         * How long a channel that HAS played may stay stalled before it goes to mpv — see
         * [LiveExoWatchdog].
         *
         * DERIVED from the engine's own death verdict rather than chosen independently. The two numbers
         * had drifted badly apart: this was a flat 30s while the engine calls a stalled feed dead at 12s
         * and reconnects at 13.5s, so the handoff sat through two of the engine's own reconnect attempts
         * — fifteen seconds of frozen picture spent waiting for a recovery that had already been tried
         * and failed.
         *
         * The grace on top is one reconnect's worth: the engine's first retry gets a fair chance to
         * actually open before the channel is offered to the other player. Sitting through a SECOND one
         * is what this no longer does.
         */

        /** How long mpv gets to produce a picture before the channel moves to the next rung of the
         *  ladder — see [watchMpvOutcome]. Looser than ExoPlayer's: mpv runs its own open watchdog
         *  (10s) plus a retry and a format alternate underneath this one, and cutting in before that
         *  finishes would throw away attempts that often succeed. */
        const val MPV_OPEN_TIMEOUT_MS = 35_000L

        /** Resolved "now playing" titles kept at once. Big enough for a large category plus the
         *  overlays that share the map, small enough that it cannot grow with the catalogue. */
        const val MAX_NOW_PLAYING = 2_000

    }
}
