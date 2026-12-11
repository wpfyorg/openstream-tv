package tv.own.owntv.features.addons

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl
import org.koin.core.context.GlobalContext
import tv.own.owntv.core.database.dao.ProfileDao
import tv.own.owntv.core.settings.SettingsRepository

/** Owns the last successfully processed catalogue, not live stream or provider-session state. */
internal class AddonPlaylistRepository(
    private val cache: AddonPlaylistCache,
    private val library: AddonLibrary,
    private val source: AddonSource,
    private val settings: SettingsRepository,
    private val profiles: ProfileDao,
    private val context: Context,
    val channelData: AddonChannelDataRepository,
    val guides: AddonGuideReader,
) {
    private val writeLock = Mutex()
    // Serialize disk reads that publish with commit, without waiting for a network rebuild.
    private val publicationLock = Mutex()
    private var publicationSequence = 0L
    private val _published = MutableStateFlow<AddonPlaylistSnapshot?>(null)
    val published = _published.asStateFlow()
    val availabilityChanges = published
        .map { snapshot -> snapshot?.let { it.profileId to it.collection.groups.isNotEmpty() } }
        .distinctUntilChanged().drop(1).map { Unit }
    val libraryChanges = library.changes

    suspend fun hasChannels(profileId: Long): Boolean = load(profileId)?.collection?.groups?.isNotEmpty() == true

    suspend fun activeAdultProfileId(): Long? {
        val id = settings.activeProfileIdNow()
        if (id < 0) return null
        val active = profiles.observeById(id).first() ?: return null
        return id.takeIf { active.id == it && !active.isKids && settings.activeProfileIdNow() == it }
    }

    /** Keep a cached list usable offline, but never use an uninstalled/replaced request identity. */
    suspend fun load(profileId: Long): AddonPlaylistSnapshot? = withContext(Dispatchers.IO) {
        if (activeAdultProfileId() != profileId) return@withContext null
        publicationLock.withLock {
            val snapshot = cache.read(profileId) ?: return@withLock null
            if (!isCurrent(snapshot)) return@withLock null
            publishFromDisk(snapshot)
        }
    }

    suspend fun process(onProgress: (AddonProcessProgress) -> Unit): AddonPlaylistSnapshot? {
        val id = activeAdultProfileId() ?: throw AddonException(AddonFailure.INVALID_DATA)
        val snapshot = rebuild(id, onlyPreviouslyProcessed = false, onProgress = onProgress)
        if (snapshot != null) schedule(id)
        return snapshot
    }

    suspend fun refresh(profileId: Long) {
        rebuild(profileId, onlyPreviouslyProcessed = true)
    }

    suspend fun project(snapshot: AddonPlaylistSnapshot): AddonLivePlaylist? {
        if (activeAdultProfileId() != snapshot.profileId) return null
        val entries = library.load()
        if (!snapshot.appliesTo(entries)) return null
        val data = channelData.load()
        val projected = withContext(Dispatchers.Default) { AddonLivePlaylist.project(snapshot, entries, data) }
        return projected.takeIf { isCurrent(snapshot) }
    }

    /** Whether an in-flight add-on Auto tune still belongs to the active profile and installs. */
    suspend fun isCurrent(snapshot: AddonPlaylistSnapshot): Boolean {
        val profileId = snapshot.profileId
        if (activeAdultProfileId() != profileId) return false
        return snapshot.appliesTo(library.load()) && activeAdultProfileId() == profileId
    }

    /**
     * Creates a stateful, lazy resolver for an explicitly tuned Auto row. Each call fetches only
     * enough ordered sources to produce one distinct playable stream; later alternatives are not
     * requested until the player reports a retryable failure.
     */
    fun autoCandidateResolver(
        snapshot: AddonPlaylistSnapshot,
        row: AddonCombinedRow,
    ): suspend () -> AddonStream? {
        val profileId = snapshot.profileId
        var byId: Map<String, AddonEntry>? = null
        var sourceIndex = 0
        var pending = emptyList<AddonStream>()
        var pendingIndex = 0
        val seen = HashSet<Triple<HttpUrl, String?, HttpUrl?>>()
        var emitted = 0
        var remainingNanos = TimeUnit.MILLISECONDS.toNanos(AddonCombinedLimits.DEADLINE_MS)
        return resolver@{
            if (emitted >= AddonLimits.MAX_STREAMS || activeAdultProfileId() != profileId) return@resolver null
            val entries = byId ?: library.load().let { loaded ->
                if (!snapshot.appliesTo(loaded)) return@resolver null
                loaded.associateBy { it.manifest.id }.also { byId = it }
            }
            if (!snapshot.appliesTo(library.load()) || activeAdultProfileId() != profileId) return@resolver null
            val started = System.nanoTime()
            try {
                withTimeoutOrNull(TimeUnit.NANOSECONDS.toMillis(remainingNanos)) {
                    while (emitted < AddonLimits.MAX_STREAMS) {
                        currentCoroutineContext().ensureActive()
                        if (activeAdultProfileId() != profileId || !snapshot.appliesTo(library.load())) return@withTimeoutOrNull null
                        while (pendingIndex < pending.size) {
                            val stream = pending[pendingIndex++]
                            if (!stream.playable) continue
                            val url = stream.url ?: continue
                            if (seen.add(Triple(url, stream.mediaHeaders.userAgent, stream.mediaHeaders.referer))) {
                                emitted++
                                return@withTimeoutOrNull stream
                            }
                        }
                        if (sourceIndex >= row.sources.size.coerceAtMost(AddonLimits.MAX_STREAMS) || emitted >= AddonLimits.MAX_STREAMS) return@withTimeoutOrNull null
                        val choice = row.sources[sourceIndex++]
                        val entry = entries[choice.provenance.installId] ?: continue
                        val streams = try {
                            source.fetchStreams(entry, choice.itemType, choice.itemId)
                        } catch (failure: AddonException) {
                            if (failure.failure == AddonFailure.AUTHORIZATION) throw failure
                            currentCoroutineContext().ensureActive()
                            continue
                        }
                        currentCoroutineContext().ensureActive()
                        if (activeAdultProfileId() != profileId || !snapshot.appliesTo(library.load())) return@withTimeoutOrNull null
                        val preferredAuto = streams.firstOrNull {
                            it.playable && it.name?.trim()?.equals("Auto", ignoreCase = true) == true
                        }
                        pending = if (preferredAuto == null) streams else listOf(preferredAuto) + streams.filterNot { it === preferredAuto }
                        pendingIndex = 0
                    }
                    null
                }
            } finally {
                // Time spent playing a candidate is not time spent resolving it.
                remainingNanos = (remainingNanos - (System.nanoTime() - started)).coerceAtLeast(0L)
            }
        }
    }

    /** Resolve one current cached row only when explicitly tuned; no URLs enter the cache. */
    suspend fun resolve(
        snapshot: AddonPlaylistSnapshot,
        row: AddonCombinedRow,
        preferred: AddonCombinedSourceChoice? = null,
    ): AddonStream? {
        val profileId = snapshot.profileId
        if (activeAdultProfileId() != profileId) return null
        val entries = library.load()
        if (!snapshot.appliesTo(entries)) return null
        val byId = entries.associateBy { it.manifest.id }
        val choices = if (preferred != null) listOfNotNull(row.sources.firstOrNull { it == preferred }) else row.sources
        for (choice in choices) {
            val entry = byId[choice.provenance.installId] ?: continue
            val streams = try {
                source.fetchStreams(entry, choice.itemType, choice.itemId)
            } catch (failure: AddonException) {
                if (failure.failure == AddonFailure.AUTHORIZATION) throw failure
                currentCoroutineContext().ensureActive()
                continue
            }
            currentCoroutineContext().ensureActive()
            val playable = streams.firstOrNull { it.playable && it.name?.trim()?.equals("Auto", ignoreCase = true) == true }
                ?: streams.firstOrNull { it.playable }
            if (playable != null) {
                return playable.takeIf { activeAdultProfileId() == profileId && snapshot.appliesTo(library.load()) }
            }
        }
        return null
    }

    private suspend fun rebuild(
        profileId: Long,
        onlyPreviouslyProcessed: Boolean,
        onProgress: (AddonProcessProgress) -> Unit = {},
    ): AddonPlaylistSnapshot? = withContext(Dispatchers.IO) {
        writeLock.withLock {
            if (activeAdultProfileId() != profileId) return@withLock null
            val existing = cache.read(profileId)
            if (onlyPreviouslyProcessed && existing == null) return@withLock null
            val entries = library.load()
            val bindings = addonPlaylistBindings(entries)
            val previous = existing?.takeIf { it.installBindings == bindings }
            if (bindings.isEmpty()) return@withLock null
            val processed = withContext(Dispatchers.Default) {
                collectCombinedChannels(
                    source, entries, deadlineMs = AddonCombinedLimits.PROCESS_DEADLINE_MS,
                    processAll = true, onProgress = onProgress,
                )
            }
            publicationLock.withLock publish@{
                currentCoroutineContext().ensureActive()
                val snapshot = AddonPlaylistSnapshot(profileId, System.currentTimeMillis(), bindings, processed)
                if (!isCurrent(snapshot)) return@publish null
                if (processed.shouldRetainPrevious(previous?.collection)) {
                    // The rebuild lock prevented another write since this disk read.
                    return@publish previous?.let(::publishFromDisk)
                }
                if (!cache.write(snapshot)) throw AddonException(AddonFailure.STORAGE)
                publishNew(snapshot)
            }
        }
    }

    /** Called under publicationLock for the current durable value. */
    private fun publishFromDisk(snapshot: AddonPlaylistSnapshot): AddonPlaylistSnapshot =
        _published.value?.takeIf {
            it.profileId == snapshot.profileId && it.installBindings == snapshot.installBindings
        } ?: publishNew(snapshot)

    private fun publishNew(snapshot: AddonPlaylistSnapshot): AddonPlaylistSnapshot =
        snapshot.copy(publicationOrder = ++publicationSequence).also { _published.value = it }

    private fun schedule(profileId: Long) {
        val request = PeriodicWorkRequestBuilder<AddonPlaylistRefreshWorker>(6, TimeUnit.HOURS)
            .setInitialDelay(6, TimeUnit.HOURS)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setInputData(workDataOf(PROFILE_KEY to profileId))
            .build()
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(
            "addon-playlist-refresh-$profileId", ExistingPeriodicWorkPolicy.KEEP, request,
        )
    }

    companion object {
        internal const val PROFILE_KEY = "profile"
    }
}

/** A verified empty result withdraws channels; an incomplete result cannot make that claim. */
internal fun AddonCombinedCollection.shouldRetainPrevious(previous: AddonCombinedCollection?): Boolean =
    !status.isComplete && (groups.isEmpty() || previous != null && (
        groups.size < previous.groups.size || status.contributingInstalls < previous.status.contributingInstalls
    ))

/** Refresh only profiles that explicitly processed the playlist; Android may defer this work. */
class AddonPlaylistRefreshWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val id = inputData.getLong(AddonPlaylistRepository.PROFILE_KEY, -1L)
        if (id < 0) return Result.failure()
        return try {
            GlobalContext.get().get<AddonPlaylistRepository>().refresh(id)
            Result.success()
        } catch (_: AddonException) {
            // Keep the last usable list and let the next periodic run try again. No burst retries.
            Result.success()
        }
    }
}
