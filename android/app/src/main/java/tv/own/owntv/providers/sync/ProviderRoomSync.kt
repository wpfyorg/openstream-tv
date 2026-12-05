package tv.own.owntv.providers.sync

import android.content.Context
import java.time.LocalDate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import tv.own.owntv.R
import tv.own.owntv.core.database.dao.CategoryDao
import tv.own.owntv.core.database.dao.ChannelDao
import tv.own.owntv.core.database.dao.EpgDao
import tv.own.owntv.core.database.dao.ProfileDao
import tv.own.owntv.core.database.dao.SourceDao
import tv.own.owntv.core.database.entity.CategoryEntity
import tv.own.owntv.core.database.entity.ChannelEntity
import tv.own.owntv.core.database.entity.EpgChannelEntity
import tv.own.owntv.core.database.entity.EpgProgrammeEntity
import tv.own.owntv.core.database.entity.ProfileSourceCrossRef
import tv.own.owntv.core.database.entity.SourceEntity
import tv.own.owntv.core.model.MediaType
import tv.own.owntv.core.model.SourceType
import tv.own.owntv.core.settings.SettingsRepository
import tv.own.owntv.providers.ProviderId
import tv.own.owntv.providers.ProviderSessionManager
import tv.own.owntv.providers.catalog.ProviderCatalogSource
import tv.own.owntv.providers.catalog.ProviderChannel
import tv.own.owntv.providers.catalog.ProviderProgramme

/** The URL that marks a Room source row as the projection of a native provider session. */
internal const val PROVIDER_SOURCE_URL_PREFIX = "provider://"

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

/** The placeholder stream a provider channel row carries: playback resolves the real URL per tune. */
internal fun providerChannelStream(provider: ProviderId, channelId: String): String =
    "${providerSourceUrl(provider)}/$channelId"

/** Non-null, stable remote id for a provider folder, so re-syncs update instead of duplicating. */
private fun categoryRemoteId(name: String): String =
    "cat:" + name.trim().lowercase()

private fun nameKeyOf(value: String): String =
    value.lowercase().filter { it.isLetterOrDigit() }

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
    private val context: Context,
    private val manager: ProviderSessionManager,
    catalogSources: List<ProviderCatalogSource>,
    private val sourceDao: SourceDao,
    private val channelDao: ChannelDao,
    private val categoryDao: CategoryDao,
    private val epgDao: EpgDao,
    private val profileDao: ProfileDao,
    private val settings: SettingsRepository,
    private val scope: CoroutineScope,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val today: () -> LocalDate = { LocalDate.now() },
) {
    private val _publication = MutableStateFlow(0L)
    val publication: StateFlow<Long> = _publication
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
            kotlinx.coroutines.flow.combine(manager.state, settings.activeProfileId) { state, profileId ->
                state to profileId
            }.collectLatest { (state, profileId) ->
                try {
                    reconcile(state.activeProvider, state.revision, profileId)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // A failed provider read keeps the last projected catalogue on screen; the
                    // manager's next revision (or the next launch) retries.
                }
            }
        }
    }

    private suspend fun reconcile(provider: ProviderId?, revision: Long, profileId: Long) {
        if (!current(provider, revision, profileId)) return
        val known = withContext(io) { sourceDao.getAllOnce() }
        val providerSources = known.filter { providerOfSourceUrl(it.url) != null }
        val activeRow = provider?.let { p -> providerSources.firstOrNull { providerOfSourceUrl(it.url) == p } }

        if (provider == null) {
            return
        }
        val catalog = catalogByProvider[provider] ?: return

        val sourceId = ensureSourceRow(provider, activeRow)
        if (!current(provider, revision, profileId)) return
        linkProfile(sourceId, profileId)
        settings.setDefaultSource(sourceId)

        val snapshot = manager.activeProviderSession() ?: return
        if (snapshot.provider != provider || snapshot.revision != revision || !current(provider, revision, profileId)) return

        val channels = withContext(io) { catalog.channels(snapshot.session) }
        // A switch or logout while the catalogue read was in flight owns the tables now.
        if (!current(provider, revision, profileId)) return
        writeChannels(sourceId, provider, channels)
        if (current(provider, revision, profileId)) _publication.value++

        fillGuide(catalog, provider, revision, profileId, sourceId, channels)
        if (current(provider, revision, profileId)) _publication.value++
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
            settings.activeProfileId.first() == profileId

    private suspend fun writeChannels(sourceId: Long, provider: ProviderId, channels: List<ProviderChannel>) {
        withContext(io) {
            val categories = providerCategories(sourceId, channels)
            val existingCategories = categoryDao.remoteIdsForSource(sourceId, MediaType.LIVE).toSet()
            categoryDao.upsertAll(categories)
            val folderIds = categoryDao.findByRemoteIds(
                sourceId,
                MediaType.LIVE,
                categories.map { it.remoteId.orEmpty() },
            ).associate { it.remoteId.orEmpty() to it.id }
            val staleCategories = existingCategories - categories.mapNotNull { it.remoteId }.toSet()
            if (staleCategories.isNotEmpty()) {
                categoryDao.deleteByRemoteIds(sourceId, MediaType.LIVE, staleCategories.toList())
            }

            val rows = providerChannels(sourceId, provider, channels, folderIds)
            channelDao.upsertAll(rows)
            val current = channelDao.snapshotAll(listOf(sourceId), Int.MAX_VALUE)
            val keep = rows.mapNotNull { it.remoteId }.toSet()
            val stale = current.mapNotNull { it.remoteId }.filter { it !in keep }
            if (stale.isNotEmpty()) channelDao.deleteByRemoteIds(sourceId, stale)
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

    private fun providerLabel(provider: ProviderId): String = context.getString(
        when (provider) {
            ProviderId.JIOTV -> R.string.ost_provider_jio_tv
            ProviderId.JIOTV_PLUS -> R.string.ost_provider_jio_tv_plus
            ProviderId.FASTWAY -> R.string.ost_provider_fastway
            ProviderId.AIRTEL_XSTREAM -> R.string.ost_provider_airtel_xstream
            ProviderId.TATA_PLAY -> R.string.ost_provider_tata_play
            ProviderId.PLAYBOX_TV -> R.string.ost_provider_playbox_tv
            ProviderId.VZY -> R.string.ost_provider_vzy
            ProviderId.IPTV_ORG -> R.string.ost_provider_iptv_org
        },
    )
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

/** The Room channel rows of one provider catalogue, with folder ids resolved from [folderIds]. */
internal fun providerChannels(
    sourceId: Long,
    provider: ProviderId,
    channels: List<ProviderChannel>,
    folderIds: Map<String, Long>,
): List<ChannelEntity> = channels.mapIndexed { index, channel ->
    val category = channel.category?.trim()?.takeIf { it.isNotEmpty() }
    ChannelEntity(
        sourceId = sourceId,
        categoryId = category?.let { folderIds[categoryRemoteId(it)] },
        name = channel.name,
        logoUrl = channel.logoUrl,
        streamUrl = providerChannelStream(provider, channel.id),
        epgChannelId = channel.guideId?.takeIf { it.isNotBlank() },
        number = channel.number,
        remoteId = channel.id,
        sortOrder = index,
        providerName = provider.wireId,
        contentHash = (channel.id + "|" + channel.name + "|" + channel.logoUrl.orEmpty() + "|" + category.orEmpty()).hashCode(),
    )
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
