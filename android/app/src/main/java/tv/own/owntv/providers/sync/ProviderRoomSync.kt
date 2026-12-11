package tv.own.owntv.providers.sync

import java.time.LocalDate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import tv.own.owntv.core.database.dao.CategoryDao
import tv.own.owntv.core.database.dao.ChannelDao
import tv.own.owntv.core.database.dao.EpgDao
import tv.own.owntv.core.database.dao.SourceDao
import tv.own.owntv.core.database.entity.CategoryEntity
import tv.own.owntv.core.database.entity.ChannelEntity
import tv.own.owntv.core.database.entity.EpgChannelEntity
import tv.own.owntv.core.database.entity.EpgProgrammeEntity
import tv.own.owntv.core.database.entity.ProfileSourceCrossRef
import tv.own.owntv.core.database.entity.SourceEntity
import tv.own.owntv.core.model.MediaType
import tv.own.owntv.core.model.SourceType
import tv.own.owntv.providers.ProviderId
import tv.own.owntv.providers.ProviderSessionManager
import tv.own.owntv.providers.catalog.ProviderCatalogSource
import tv.own.owntv.providers.catalog.ProviderChannel
import tv.own.owntv.providers.catalog.ProviderProgramme

/** The URL that marks a Room source row as the projection of a native provider session. */
internal const val PROVIDER_SOURCE_URL_PREFIX = "provider://"

/** Selection sentinel: the chosen provider has no Room projection yet, so show no source rows. */
internal const val SOURCE_SWITCH_PENDING_ID: Long = Long.MIN_VALUE

internal fun shouldAdoptProviderDefault(defaultId: Long, sourceId: Long, providerSourceIds: Set<Long>): Boolean =
    defaultId != sourceId &&
        (defaultId == SOURCE_SWITCH_PENDING_ID || defaultId in providerSourceIds)

/** Stable marker URL for [provider]'s Room source row. Never fetched: it only identifies the row. */
internal fun providerSourceUrl(provider: ProviderId): String =
    PROVIDER_SOURCE_URL_PREFIX + provider.wireId

/** The provider a Room source row projects, or null for an ordinary (unreachable) playlist. */
internal fun providerOfSourceUrl(url: String?): ProviderId? =
    url?.takeIf { it.startsWith(PROVIDER_SOURCE_URL_PREFIX) }
        ?.removePrefix(PROVIDER_SOURCE_URL_PREFIX)
        ?.let(ProviderId::fromWireId)

/** Ordinary playlist rows remain visible; provider projections require an exact active-provider match. */
internal fun isProviderSourceVisible(url: String?, activeProvider: ProviderId?): Boolean {
    val provider = providerOfSourceUrl(url)
    return provider == null || provider == activeProvider
}

/**
 * The provider a channel's placeholder stream belongs to, or null for an ordinary playlist channel.
 * Reads the marker even when the source row is no longer in the live projection map.
 */
internal fun providerOfChannelStream(streamUrl: String?): ProviderId? =
    streamUrl
        ?.takeIf { it.startsWith(PROVIDER_SOURCE_URL_PREFIX) }
        ?.removePrefix(PROVIDER_SOURCE_URL_PREFIX)
        ?.substringBefore('/')
        ?.let(ProviderId::fromWireId)

/** A channel is visible when its source row is ordinary, or its provider is the active one. */
internal fun isProviderChannelVisible(
    streamUrl: String?,
    sourceUrl: String?,
    activeProvider: ProviderId?,
): Boolean {
    val provider = providerOfSourceUrl(sourceUrl) ?: providerOfChannelStream(streamUrl)
    return isProviderPlaybackAllowed(provider, activeProvider)
}

/** Ordinary channels always play; a provider channel only while its session is the active one. */
internal fun isProviderPlaybackAllowed(provider: ProviderId?, activeProvider: ProviderId?): Boolean =
    provider == null || provider == activeProvider

/** The placeholder stream a provider channel row carries: playback resolves the real URL per tune. */
internal fun providerChannelStream(provider: ProviderId, channelId: String): String =
    "${providerSourceUrl(provider)}/$channelId"

/** Non-null, stable remote id for a provider folder, so re-syncs update instead of duplicating. */
private fun categoryRemoteId(name: String): String =
    "cat:" + name.trim().lowercase()

private fun nameKeyOf(value: String): String =
    value.lowercase().filter { it.isLetterOrDigit() }

/** The identity of one projection pass: only a real active-session/profile change restarts it. */
private data class ProjectionKey(
    val provider: ProviderId?,
    val revision: Long,
    val profileId: Long,
    val guideDay: LocalDate,
)

private const val NO_SOURCE_ID = -1L
private const val PROJECTION_ATTEMPTS = 3
private const val PROJECTION_RETRY_MS = 2_000L
private const val PROJECTION_RECOVERY_MS = 45_000L
private const val GUIDE_DAY_CHECK_MS = 60_000L

/** What consumers need from the provider projection without depending on its internal class. */
interface ProviderProjection {
    /** Advances whenever the projected catalogue or guide changed, or a provider signed out. */
    val publication: StateFlow<Long>

    /** Requests a fresh projection for the current provider/session/profile, outside the key flow. */
    fun retry()
}

/**
 * Projects the active native provider session into the Room tables the imported OwnTV screens read.
 *
 * The provider session manager stays the single authority for credentials, activation and
 * reauthentication; this class only mirrors what the UI needs (one source row, its folders, its
 * channels and a bounded guide window) so `LiveViewModel`, `EpgViewModel`, `HomeViewModel`, Search
 * and Favorites keep working through their original code paths. It is deliberately one-way: nothing
 * here writes to the provider session store.
 *
 * The channel rows carry a `provider://` marker instead of a real stream URL. A tune is intercepted
 * by the player boundary (see the native tune path), so the marker is never fetched. Channel ids are
 * preserved across re-syncs by the `(sourceId, remoteId)` unique key, which keeps favorites,
 * history, watch progress and recording links valid when a session is refreshed or the provider is
 * re-activated.
 */
internal class ProviderRoomSync(
    private val providerLabel: (ProviderId) -> String,
    private val manager: ProviderSessionManager,
    catalogSources: List<ProviderCatalogSource>,
    private val sourceDao: SourceDao,
    private val channelDao: ChannelDao,
    private val categoryDao: CategoryDao,
    private val epgDao: EpgDao,
    private val activeProfileId: Flow<Long>,
    private val defaultSourceId: Flow<Long>,
    private val setDefaultSource: suspend (Long) -> Unit,
    /** Runs one catalogue write atomically; production uses Room's transaction. */
    private val transaction: suspend (suspend () -> Unit) -> Unit = { block -> block() },
    private val scope: CoroutineScope,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val today: () -> LocalDate = { LocalDate.now() },
) : ProviderProjection {
    private val _publication = MutableStateFlow(0L)
    override val publication: StateFlow<Long> = _publication
    private val retries = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    private var latestKey: ProjectionKey? = null
    private var recoveryJob: kotlinx.coroutines.Job? = null
    private val catalogByProvider: Map<ProviderId, ProviderCatalogSource> =
        catalogSources.associateBy { it.provider }

    /** How many guide days are mirrored, starting yesterday: enough for "on now" and the grid. */
    private val guideDayOffsets = listOf(0, -1, 1)

    /** Provider-guide windows are requested in bounded batches so one request never spans the list. */
    private val guideBatchSize = 64

    fun start() {
        scope.launch {
            // Restore persisted provider state before observing it. Starting these as sibling jobs
            // lets the initial null state race restore and delete the provider projection on boot.
            val restored = runCatching { manager.restore() }.isSuccess
            if (!restored) return@launch
            // Only a real active-session or profile change restarts channel/guide work. Pending-login
            // edits publish new states but never a new projection key, so cancelling a sign-in flow
            // for another provider can no longer abort the active provider's catalogue download.
            val guideDays = kotlinx.coroutines.flow.flow {
                var last = today()
                emit(last)
                while (true) {
                    delay(GUIDE_DAY_CHECK_MS)
                    val now = today()
                    if (now != last) {
                        last = now
                        emit(now)
                    }
                }
            }.distinctUntilChanged()
            val projections = combine(
                manager.state
                    .map { it.activeProvider to it.revision }
                    .distinctUntilChanged(),
                activeProfileId,
                guideDays,
            ) { (provider, revision), profileId, day -> ProjectionKey(provider, revision, profileId, day) }
                .distinctUntilChanged()
            merge(
                projections,
                // A failed first read must be recoverable without waiting for a session change or a
                // relaunch: the catalogue screen's Retry asks for the same key again.
                retries.mapNotNull { latestKey },
            ).collectLatest { key ->
                latestKey = key
                try {
                    reconcileWithRetry(key)
                    recoveryJob?.cancel()
                    recoveryJob = null
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // A failed provider read keeps the last projected catalogue on screen. A failed
                    // feed also has a 30 s internal backoff, so the short attempts above cannot see a
                    // recovered network; schedule one later pass independent of session changes.
                    scheduleRecovery()
                }
            }
        }
    }

    override fun retry() {
        retries.tryEmit(Unit)
    }

    /** One late pass after a failure; a provider/feed backoff longer than the short attempts recovers. */
    private fun scheduleRecovery() {
        if (recoveryJob?.isActive == true) return
        recoveryJob = scope.launch {
            delay(PROJECTION_RECOVERY_MS)
            retries.tryEmit(Unit)
        }
    }

    /** Three bounded attempts absorb a transient provider read; a real switch still cancels them. */
    private suspend fun reconcileWithRetry(key: ProjectionKey) {
        var attempt = 0
        while (true) {
            try {
                reconcile(key.provider, key.revision, key.profileId)
                return
            } catch (e: CancellationException) {
                throw e
            } catch (failure: Exception) {
                attempt++
                if (attempt >= PROJECTION_ATTEMPTS || !current(key.provider, key.revision, key.profileId)) {
                    throw failure
                }
                delay(PROJECTION_RETRY_MS * attempt)
            }
        }
    }

    private suspend fun reconcile(provider: ProviderId?, revision: Long, profileId: Long) {
        if (!current(provider, revision, profileId)) return
        val known = withContext(io) { sourceDao.getAllOnce() }
        val providerSources = known.filter { providerOfSourceUrl(it.url) != null }

        if (provider == null) {
            // The session owner is gone, but its rows stay for a re-login, favourites and history.
            // Consumers filter every provider:// row by the active provider; clearing the default
            // also stops the top-bar pill/subtitle and the playlist filter pointing at that source.
            clearStaleProviderDefault(providerSources)
            return
        }
        val catalog = catalogByProvider[provider] ?: return

        val activeRow = providerSources.firstOrNull { providerOfSourceUrl(it.url) == provider }
        val sourceId = ensureSourceRow(provider, activeRow)
        if (!current(provider, revision, profileId)) return
        linkProfile(sourceId, profileId)
        // Keep the previous filter (or the no-rows pending sentinel) until the new provider has
        // committed its first channel rows. This makes source inventory activation mean the target
        // is actually browsable, and prevents transient rows from another source appearing.
        val snapshot = manager.activeProviderSession() ?: return
        if (snapshot.provider != provider || snapshot.revision != revision || !current(provider, revision, profileId)) return

        val channels = withContext(io) { catalog.channels(snapshot.session) }
        // A switch or logout while the catalogue read was in flight owns the tables now.
        if (!current(provider, revision, profileId)) return
        // Once the local write starts it must finish together with its commit notification: a
        // cancellation that lands after Room committed must not leave the playback cache unpublished.
        withContext(NonCancellable) {
            writeChannels(sourceId, provider, channels)
            // The Room rows are committed: a source whose playback cache is separate may now publish
            // the same snapshot. A failed or cancelled write never reaches this call.
            catalog.committed(channels)
        }
        if (!current(provider, revision, profileId)) return
        // Only a provider-owned default or our pending sentinel follows a switch. "All playlists"
        // and an ordinary/local playlist are the user's filter choice and remain untouched.
        adoptProviderDefault(sourceId, providerSources)
        if (current(provider, revision, profileId)) _publication.value++

        fillGuide(catalog, provider, revision, profileId, sourceId, channels)
        if (current(provider, revision, profileId)) _publication.value++
    }

    /**
     * Moves a default that still points at another provider's projection to this provider.
     * A `-1` (All playlists) or an ordinary playlist row is deliberately left alone.
     */
    private suspend fun adoptProviderDefault(sourceId: Long, providerSources: List<SourceEntity>) {
        val default = defaultSourceId.first()
        if (shouldAdoptProviderDefault(default, sourceId, providerSources.mapTo(HashSet()) { it.id })) {
            setDefaultSource(sourceId)
        }
    }

    private suspend fun clearStaleProviderDefault(providerSources: List<SourceEntity>) {
        val default = defaultSourceId.first()
        if (default == SOURCE_SWITCH_PENDING_ID || providerSources.any { it.id == default }) {
            setDefaultSource(NO_SOURCE_ID)
        }
        // Consumers refresh even when the default was already clear: a sign-out still changes which
        // rows are visible, and a publication is cheaper than each screen guessing at logout.
        _publication.value++
    }

    private suspend fun ensureSourceRow(provider: ProviderId, existing: SourceEntity?): Long {
        val label = providerLabel(provider)
        if (existing != null) {
            if (existing.name != label) {
                withContext(io) { sourceDao.update(existing.copy(name = label)) }
            }
            return existing.id
        }
        val row = SourceEntity(
            name = label,
            type = SourceType.M3U,
            url = providerSourceUrl(provider),
            syncLive = true,
            syncMovies = false,
            syncSeries = false,
            createdAt = System.currentTimeMillis(),
        )
        return withContext(io) { sourceDao.insert(row) }
    }

    private suspend fun linkProfile(sourceId: Long, profileId: Long) {
        if (profileId < 0) return
        val linked = withContext(io) { sourceDao.sourceIdsForProfile(profileId) }
        if (sourceId !in linked) {
            withContext(io) { sourceDao.link(ProfileSourceCrossRef(profileId, sourceId)) }
        }
    }

    private suspend fun current(provider: ProviderId?, revision: Long, profileId: Long): Boolean =
        manager.state.value.let { it.activeProvider == provider && it.revision == revision } &&
            activeProfileId.first() == profileId

    private suspend fun writeChannels(sourceId: Long, provider: ProviderId, channels: List<ProviderChannel>) {
        withContext(io) {
            transaction {
                val desiredCategories = providerCategories(sourceId, channels)
                val remoteCategoryIds = desiredCategories.map { it.remoteId.orEmpty() }
                // Core's upsertAll is INSERT OR REPLACE. Replacing a category row would change its
                // autogenerated id (and the channel category links); update the existing row in place.
                val existingCategories = categoryDao.findByRemoteIds(
                    sourceId,
                    MediaType.LIVE,
                    remoteCategoryIds,
                ).associateBy { it.remoteId.orEmpty() }
                val categories = desiredCategories.map { row ->
                    existingCategories[row.remoteId]?.let { row.copy(id = it.id) } ?: row
                }
                val newCategories = categories.filter { it.id == 0L }
                val updatedCategories = categories.filter { it.id != 0L }
                if (newCategories.isNotEmpty()) categoryDao.insertAll(newCategories)
                if (updatedCategories.isNotEmpty()) categoryDao.updateAll(updatedCategories)
                val folderIds = categoryDao.findByRemoteIds(
                    sourceId,
                    MediaType.LIVE,
                    remoteCategoryIds,
                ).associate { it.remoteId.orEmpty() to it.id }
                val existingCategoryIds = categoryDao.remoteIdsForSource(sourceId, MediaType.LIVE).toSet()
                val staleCategories = existingCategoryIds - categories.mapNotNull { it.remoteId }.toSet()
                if (staleCategories.isNotEmpty()) {
                    categoryDao.deleteByRemoteIds(sourceId, MediaType.LIVE, staleCategories.toList())
                }

                val existingChannels = channelDao.snapshotAll(listOf(sourceId), Int.MAX_VALUE)
                val byRemoteId = existingChannels.associateBy { it.remoteId }
                val rows = providerChannels(sourceId, provider, channels, folderIds).map { row ->
                    byRemoteId[row.remoteId]?.let { row.copy(id = it.id) } ?: row
                }
                val newRows = rows.filter { it.id == 0L }
                val updatedRows = rows.filter { it.id != 0L }
                if (newRows.isNotEmpty()) channelDao.insertAll(newRows)
                if (updatedRows.isNotEmpty()) channelDao.updateAll(updatedRows)
                val keep = rows.mapNotNull { it.remoteId }.toSet()
                val stale = existingChannels.mapNotNull { it.remoteId }.filter { it !in keep }
                if (stale.isNotEmpty()) channelDao.deleteByRemoteIds(sourceId, stale)
            }
        }
    }

    /**
     * Mirrors [guideDayOffsets] of the provider guide. Runs in the same job as the catalogue, so a
     * switch cancels it; each batch is bounded and the guide is written as it arrives, which means
     * "on now" is available after the first window even while later days are still filling.
     */
    private suspend fun fillGuide(
        catalog: ProviderCatalogSource,
        provider: ProviderId,
        revision: Long,
        profileId: Long,
        sourceId: Long,
        channels: List<ProviderChannel>,
    ) {
        val withGuide = channels.filter { !it.guideId.isNullOrBlank() }
        if (withGuide.isEmpty()) return
        val guideIdOf = withGuide.associate { it.id to (it.guideId ?: it.id) }
        withContext(io) { epgDao.upsertChannels(providerEpgChannels(sourceId, withGuide)) }

        val baseDay = today()
        var currentDayPublished = false
        for (offset in guideDayOffsets) {
            val day = baseDay.plusDays(offset.toLong())
            withGuide.chunked(guideBatchSize).forEach { batch ->
                if (!current(provider, revision, profileId)) return
                val programmes = withContext(io) { catalog.guide(snapshotSession(provider, revision), batch, day) }
                    ?: return@fillGuide
                if (!current(provider, revision, profileId)) return
                val rows = providerProgrammes(sourceId, programmes, guideIdOf)
                if (rows.isNotEmpty()) withContext(io) { epgDao.upsertProgrammes(rows) }
                if (offset == 0 && !currentDayPublished && current(provider, revision, profileId)) {
                    _publication.value++
                    currentDayPublished = true
                }
            }
            delay(50)
        }
    }

    private suspend fun snapshotSession(provider: ProviderId, revision: Long) =
        manager.activeProviderSession()
            ?.takeIf { it.provider == provider && it.revision == revision }
            ?.session
            ?: throw CancellationException("provider session changed")
}

/** The provider folders of [channels], keyed by their stable remote id. */
internal fun providerCategories(sourceId: Long, channels: List<ProviderChannel>): List<CategoryEntity> {
    val names = LinkedHashSet<String>()
    channels.forEach { channel -> channel.category?.trim()?.takeIf { it.isNotEmpty() }?.let(names::add) }
    return names.mapIndexed { index, name ->
        CategoryEntity(
            sourceId = sourceId,
            mediaType = MediaType.LIVE,
            name = name,
            remoteId = categoryRemoteId(name),
            sortOrder = index,
        )
    }
}

/**
 * Follow OwnTV's PlaylistNumbering rule at the same boundary as playlist import. A wholly
 * unnumbered feed gets 1-based numbers in its full lineup, not in a filtered/favourites view.
 * If the provider supplies even one number, keep its gaps and duplicates rather than invent LCNs.
 */
internal fun providerChannels(
    sourceId: Long,
    provider: ProviderId,
    channels: List<ProviderChannel>,
    folderIds: Map<String, Long>,
): List<ChannelEntity> {
    val deriveNumbers = channels.none { it.number != null }
    return channels.mapIndexed { index, channel ->
        val category = channel.category?.trim()?.takeIf { it.isNotEmpty() }
        ChannelEntity(
            sourceId = sourceId,
            categoryId = category?.let { folderIds[categoryRemoteId(it)] },
            name = channel.name,
            logoUrl = channel.logoUrl,
            streamUrl = providerChannelStream(provider, channel.id),
            epgChannelId = channel.guideId?.takeIf { it.isNotBlank() },
            number = if (deriveNumbers) index + 1 else channel.number,
            remoteId = channel.id,
            sortOrder = index,
            providerName = provider.wireId,
            contentHash = (channel.id + "|" + channel.name + "|" + channel.logoUrl.orEmpty() + "|" + category.orEmpty()).hashCode(),
        )
    }
}

/** The guide's channel index rows for the provider's catalogue. */
internal fun providerEpgChannels(sourceId: Long, channels: List<ProviderChannel>): List<EpgChannelEntity> =
    channels.mapNotNull { channel ->
        val guideId = channel.guideId?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
        EpgChannelEntity(
            sourceId = sourceId,
            epgChannelId = guideId,
            displayName = channel.name,
            iconUrl = channel.logoUrl,
            normName = nameKeyOf(channel.name),
            normId = nameKeyOf(guideId),
        )
    }

/** Provider programmes translated onto the guide's channel ids (canonical id -> guide id). */
internal fun providerProgrammes(
    sourceId: Long,
    programmes: List<ProviderProgramme>,
    guideIdOf: Map<String, String>,
): List<EpgProgrammeEntity> = programmes.mapNotNull { programme ->
    val guideId = guideIdOf[programme.channelId] ?: return@mapNotNull null
    if (programme.endMillis <= programme.startMillis) return@mapNotNull null
    val row = EpgProgrammeEntity(
        sourceId = sourceId,
        epgChannelId = guideId,
        startMs = programme.startMillis,
        stopMs = programme.endMillis,
        title = programme.title,
        description = programme.description,
    )
    // Same shape core's own guide sync stores: a stable hash of the fields the guide renders, so a
    // changed programme (a corrected title/description) is distinguishable from an unchanged one.
    row.copy(contentHash = (row.epgChannelId + "|" + row.startMs + "|" + row.stopMs + "|" + row.title + "|" + row.description.orEmpty()).hashCode())
}
