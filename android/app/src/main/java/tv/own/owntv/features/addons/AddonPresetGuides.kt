package tv.own.owntv.features.addons

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.koin.core.context.GlobalContext
import tv.own.owntv.core.database.dao.ProfileDao
import tv.own.owntv.core.epg.EpgSourceStore
import tv.own.owntv.core.repository.EpgRepository
import tv.own.owntv.core.settings.EpgAutoRefresh
import tv.own.owntv.core.settings.EpgRefresh
import tv.own.owntv.core.settings.SettingsRepository
import tv.own.owntv.core.sync.work.EpgSyncScheduler

internal data class AddonGuideWorkStatus(val pending: Boolean = false, val failure: AddonGuideFailure? = null, val storage: Boolean = false)

internal class AddonPresetGuides(
    context: Context,
    private val settings: SettingsRepository,
    private val profiles: ProfileDao,
    private val metadata: AddonChannelDataRepository,
    private val importer: AddonGuideImporter,
    private val coreSources: EpgSourceStore,
    private val coreEpg: EpgRepository,
    private val coreScheduler: EpgSyncScheduler,
) {
    private val store = AddonPresetGuideSubscriptions(context)
    private val cache = AddonPresetGuideCache(File(context.noBackupFilesDir, "addon-preset-epg"))
    private val work by lazy { WorkManager.getInstance(context) }
    private val mutex = Mutex()
    private val migrationLock = Mutex()
    private var loaded = false
    private val _subscriptions = MutableStateFlow<List<AddonGuideSubscription>>(emptyList())
    val subscriptions = _subscriptions.asStateFlow()
    private val _changes = MutableStateFlow(0)
    val changes = _changes.asStateFlow()
    private val started = HashSet<String>()
    private val knownBindings = HashMap<String, Boolean>()

    init {
        // Metadata releases can add/remove guide bindings without changing consent. Reconcile only
        // the affected active-profile timers, and do not reset periodic schedules on every release.
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            // Do not reconcile the initial empty StateFlow placeholder against persisted timers.
            // load() publishes the bundled/cached metadata before the collector may cancel or update
            // any existing periodic work.
            metadata.load()
            settings.activeProfileId.combine(metadata.data) { profile, data -> profile to data }
                .collect { (profile, data) ->
                    if (data.release <= 0 || !canUse(profile)) return@collect
                    mutex.withLock {
                        if (!canUse(profile)) return@withLock
                        loadLocked()
                        for (record in _subscriptions.value.filter { it.key.profile == profile }) {
                            val has = hasBindings(record, data)
                            val previous = knownBindings.put(record.authorization, has)
                            if (previous != has) configureTimer(record)
                        }
                    }
                }
        }
    }

    private suspend fun canUse(profile: Long): Boolean = profile >= 0 &&
        settings.activeProfileIdNow() == profile &&
        profiles.observeById(profile).first()?.isKids == false &&
        settings.activeProfileIdNow() == profile

    private fun loadLocked() {
        if (!loaded) {
            _subscriptions.value = store.getAll()
            loaded = true
        }
    }

    private fun putLocked(record: AddonGuideSubscription): Boolean {
        if (!store.put(record)) return false
        val old = _subscriptions.value
        val index = old.indexOfFirst { it.key == record.key }
        _subscriptions.value = if (index == -1) old + record else old.toMutableList().also { it[index] = record }
        _changes.value++
        return true
    }

    suspend fun activate(profile: Long, preset: AddonGuidePreset, name: String, refresh: EpgRefresh) = withContext(Dispatchers.IO) {
        val data = metadata.load()
        mutex.withLock {
            if (!canUse(profile) || data.presets.none { it.id == preset.id && it.url == preset.url }) return@withLock
            loadLocked()
            val key = AddonPresetKey(profile, preset.id)
            val old = _subscriptions.value.firstOrNull { it.key == key }
            val url = preset.url.toString()
            val safeName = sanitizedName(name, preset.name)
            val record = if (old != null && old.url == url) old.copy(name = safeName, refresh = refresh)
            else AddonGuideSubscription(key, safeName, url, refresh)
            if (!putLocked(record)) return@withLock
            if (old != null && old.authorization != record.authorization) {
                work.cancelUniqueWork(syncName(key))
                cache.remove(key)
            }
            configureTimer(record)
            enqueue(record)
        }
    }

    suspend fun setRefresh(record: AddonGuideSubscription, refresh: EpgRefresh): Boolean = withContext(Dispatchers.IO) {
        mutex.withLock {
            if (!canUse(record.key.profile)) return@withLock false
            loadLocked()
            val current = current(record.key, record.authorization) ?: return@withLock false
            val updated = current.copy(refresh = refresh)
            if (!putLocked(updated)) return@withLock false
            configureTimer(updated)
            true
        }
    }

    suspend fun resync(record: AddonGuideSubscription) = withContext(Dispatchers.IO) {
        mutex.withLock {
            if (!canUse(record.key.profile)) return@withLock
            loadLocked()
            current(record.key, record.authorization)?.let(::enqueue)
        }
    }

    suspend fun cancel(record: AddonGuideSubscription) = withContext(Dispatchers.IO) {
        mutex.withLock {
            if (!canUse(record.key.profile)) return@withLock
            loadLocked()
            if (current(record.key, record.authorization) != null) work.cancelUniqueWork(syncName(record.key))
        }
    }

    suspend fun remove(record: AddonGuideSubscription) = withContext(Dispatchers.IO) {
        mutex.withLock {
            if (!canUse(record.key.profile)) return@withLock
            loadLocked()
            if (current(record.key, record.authorization) == null || !store.remove(record.key)) return@withLock
            _subscriptions.value = _subscriptions.value.filterNot { it.key == record.key }
            _changes.value++
            work.cancelUniqueWork(syncName(record.key))
            work.cancelUniqueWork(timerName(record.key))
            cache.remove(record.key)
        }
    }

    /** The previous app registered opted-in presets as ordinary standalone EPG sources. */
    private suspend fun migrateLegacy(data: AddonChannelData, profile: Long) = migrationLock.withLock {
        val links = store.legacyLinks()
        val own = links.filterKeys { it.profile == profile }
        if (own.isEmpty()) return@withLock
        val existing = coreSources.getAll()
        val refreshPolicies = settings.epgAutoRefresh.first()
        for ((key, id) in own) {
            if (!canUse(profile)) return@withLock
            val source = existing.firstOrNull { it.id == id }
            if (source == null) {
                store.retireLegacy(key)
                continue
            }
            // Never intercept a generic source (even at the same URL), a changed link, or one
            // another migrated profile still uses.
            val preset = data.presets.firstOrNull { it.id == key.preset && it.url.toString() == source.url } ?: continue
            if (links.values.count { it == id } != 1) continue
            val migrated = mutex.withLock persist@{
                if (!canUse(profile)) return@persist false
                loadLocked()
                val current = _subscriptions.value.firstOrNull { it.key == key }
                if (store.isRevoked(key)) true // tear down the legacy source, never re-enable consent
                else if (current != null) current.url == source.url else putLocked(AddonGuideSubscription(
                    key, sanitizedName(source.name, preset.name), source.url, refreshPolicies[id] ?: EpgRefresh.OFF,
                ))
            }
            if (!migrated) continue
            // Tear down only the confirmed v1 preset source. Keep unrelated core settings, Room
            // channels, XMLTV sources and schedules untouched. The new job never uses core sync.
            if (coreSources.getAll().none { it.id == id && it.url == source.url }) continue
            coreScheduler.cancelSync(id)
            settings.setEpgAutoRefresh(id, EpgRefresh.OFF)
            coreEpg.clear(id)
            coreSources.remove(id)
            store.retireLegacy(key)
        }
    }

    /** Runs once per selected adult profile per process, not from a browse or tune request. */
    suspend fun onProfileActive(profile: Long) = withContext(Dispatchers.IO) {
        if (!canUse(profile)) return@withContext
        val data = metadata.load()
        migrateLegacy(data, profile)
        mutex.withLock {
            if (!canUse(profile)) return@withLock
            loadLocked()
            for (record in _subscriptions.value.filter { it.key.profile == profile }) {
                // Reinstall a timer on profile re-entry if bindings became available while this
                // authorization was inactive; do not reset an unchanged periodic schedule.
                if (data.release > 0) {
                    val has = hasBindings(record, data)
                    if (knownBindings.put(record.authorization, has) != has) configureTimer(record)
                }
                if (!started.add(record.authorization)) continue
                if (record.refresh.mode == EpgAutoRefresh.STARTUP || due(record, data, System.currentTimeMillis())) enqueue(record)
            }
        }
    }

    suspend fun generations(data: AddonChannelData, profile: Long, presets: Set<String>): Map<String, AddonGuideGeneration> =
        withContext(Dispatchers.IO) {
            if (presets.isEmpty() || !canUse(profile)) return@withContext emptyMap()
            mutex.withLock {
                loadLocked()
                _subscriptions.value.filter { it.key.profile == profile && it.key.preset in presets }
                    .mapNotNull { record -> readGeneration(record, data)?.let { record.key.preset to it } }
                    .toMap()
            }
        }

    /** A recognized legacy preset may not fall back to the generic Room import. */
    enum class LegacyResync { NOT_PRESET, QUEUED, UNAVAILABLE }

    suspend fun resyncLegacy(sourceId: Long, url: String): LegacyResync = withContext(Dispatchers.IO) {
        val profile = settings.activeProfileIdNow()
        val key = store.legacyLinks().entries.firstOrNull { it.key.profile == profile && it.value == sourceId }?.key
            ?: return@withContext LegacyResync.NOT_PRESET
        if (!canUse(profile)) return@withContext LegacyResync.UNAVAILABLE
        val data = metadata.load()
        val preset = data.presets.firstOrNull { it.id == key.preset } ?: return@withContext LegacyResync.UNAVAILABLE
        if (preset.url.toString() != url) return@withContext LegacyResync.NOT_PRESET
        migrateLegacy(data, profile)
        mutex.withLock {
            if (!canUse(profile)) return@withLock LegacyResync.UNAVAILABLE
            val record = _subscriptions.value.firstOrNull { it.key == key && it.url == url }
            if (record != null && enqueue(record)) LegacyResync.QUEUED else LegacyResync.UNAVAILABLE
        }
    }

    suspend fun summary(record: AddonGuideSubscription): Pair<Int, Int>? {
        val data = metadata.load()
        return generations(data, record.key.profile, setOf(record.key.preset))[record.key.preset]?.let {
            it.byChannel.size to it.programmes.size
        }
    }

    private fun readGeneration(record: AddonGuideSubscription, data: AddonChannelData): AddonGuideGeneration? {
        if (data.presets.none { it.id == record.key.preset && it.url.toString() == record.url }) return null
        val binding = data.guideHash(record.key.preset) ?: return null
        return cache.read(record.key, record.authorization, binding)
    }

    private fun current(key: AddonPresetKey, authorization: String): AddonGuideSubscription? =
        _subscriptions.value.firstOrNull { it.key == key && it.authorization == authorization }

    private fun due(record: AddonGuideSubscription, data: AddonChannelData, now: Long): Boolean {
        val wait = record.refresh.thresholdMs ?: return false
        val last = readGeneration(record, data)?.updatedAtMs ?: return true
        // A periodic timer is anchored when consent is saved, while the initial import can finish
        // later. Allow the bounded import duration so each subsequent on-time tick starts one
        // refresh instead of systematically skipping every other interval.
        val importDrift = minOf(MAX_IMPORT_DRIFT_MS, wait / 2)
        return now < last || now - last >= wait - importDrift
    }

    private fun hasBindings(record: AddonGuideSubscription, data: AddonChannelData): Boolean =
        data.guideHash(record.key.preset) != null && data.presets.any {
            it.id == record.key.preset && it.url.toString() == record.url
        }

    private fun enqueue(record: AddonGuideSubscription): Boolean {
        if (!hasBindings(record, metadata.data.value)) return false
        val job = OneTimeWorkRequestBuilder<AddonPresetGuideWorker>()
            .setInputData(record.workInput(timer = false))
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .build()
        work.enqueueUniqueWork(syncName(record.key), ExistingWorkPolicy.KEEP, job)
        return true
    }

    private fun configureTimer(record: AddonGuideSubscription) {
        val threshold = record.refresh.thresholdMs
        val data = metadata.data.value
        // An unavailable pack is not evidence that a preset was removed. An explicit Off
        // policy can still cancel its timer even while metadata is unavailable.
        if (threshold != null && data.release <= 0) return
        if (threshold == null || !hasBindings(record, data)) {
            work.cancelUniqueWork(timerName(record.key))
            return
        }
        val tick = PeriodicWorkRequestBuilder<AddonPresetGuideWorker>(threshold.coerceAtLeast(900_000), TimeUnit.MILLISECONDS)
            .setInitialDelay(threshold, TimeUnit.MILLISECONDS)
            .setInputData(record.workInput(timer = true))
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .build()
        work.enqueueUniquePeriodicWork(timerName(record.key), ExistingPeriodicWorkPolicy.UPDATE, tick)
    }

    private fun AddonGuideSubscription.workInput(timer: Boolean) = workDataOf(
        PROFILE to key.profile, PRESET to key.preset, AUTH to authorization, TIMER to timer,
    )

    fun observe(record: AddonGuideSubscription) =
        work.getWorkInfosForUniqueWorkFlow(syncName(record.key)).combine(metadata.data) { infos, data ->
            if (!hasBindings(record, data)) AddonGuideWorkStatus(failure = AddonGuideFailure.NO_BINDINGS)
            else if (infos.any { !it.state.isFinished }) AddonGuideWorkStatus(pending = true)
            else {
                val last = infos.filter { it.outputData.getString(AUTH) == record.authorization }
                    .maxByOrNull { it.outputData.getLong(AT, 0L) }
                val reason = last?.takeIf { it.state == WorkInfo.State.FAILED }?.outputData?.getString(FAILURE)
                AddonGuideWorkStatus(failure = AddonGuideFailure.entries.firstOrNull { it.name == reason }, storage = reason == STORAGE)
            }
        }

    suspend fun run(key: AddonPresetKey, auth: String, timer: Boolean): androidx.work.ListenableWorker.Result = withContext(Dispatchers.IO) {
        val data = metadata.load()
        val record = mutex.withLock {
            loadLocked()
            current(key, auth)
        } ?: return@withContext androidx.work.ListenableWorker.Result.success()
        if (!canUse(key.profile)) {
            return@withContext if (timer) androidx.work.ListenableWorker.Result.success()
            else androidx.work.ListenableWorker.Result.retry()
        }
        val preset = data.presets.firstOrNull { it.id == key.preset && it.url.toString() == record.url }
            ?: return@withContext finish(auth, AddonGuideFailure.NO_BINDINGS.name)
        if (timer) {
            mutex.withLock {
                val live = current(key, auth)
                // WorkManager already paces this worker at the saved interval. Always queue one
                // refresh per tick: publication time includes arbitrary queue delay, so comparing
                // it to the tick can incorrectly skip an otherwise on-time interval.
                if (live != null && canUse(key.profile)) enqueue(live)
            }
            return@withContext androidx.work.ListenableWorker.Result.success()
        }
        val ids = data.guideIds(key.preset)
        val binding = data.guideHash(key.preset) ?: return@withContext finish(auth, AddonGuideFailure.NO_BINDINGS.name)
        val result = importer.fetch(preset.url, ids, System.currentTimeMillis())
        currentCoroutineContext().ensureActive()
        mutex.withLock {
            val latest = metadata.data.value
            if (current(key, auth)?.url != record.url ||
                latest.presets.none { it.id == key.preset && it.url == preset.url } || latest.guideHash(key.preset) != binding
            ) return@withLock androidx.work.ListenableWorker.Result.success()
            if (!canUse(key.profile)) return@withLock androidx.work.ListenableWorker.Result.retry()
            when (result) {
                is AddonGuideImport.Failed -> finish(auth, result.failure.name)
                is AddonGuideImport.Ready -> {
                    // Defense in depth: even an importer change cannot publish a different ID.
                    val valid = result.programmes.filter { it.channelId in ids }
                        .map { if (it.description.length <= 2048) it else it.copy(description = it.description.take(2048)) }
                    if (valid.isEmpty()) return@withLock finish(auth, AddonGuideFailure.NO_MATCH.name)
                    if (!cache.replace(key, AddonGuideGeneration(auth, binding, System.currentTimeMillis(), valid))) {
                        return@withLock finish(auth, STORAGE)
                    }
                    _changes.value++
                    finish(auth, null)
                }
            }
        }
    }

    private fun finish(auth: String, reason: String?): androidx.work.ListenableWorker.Result {
        val output = workDataOf(AUTH to auth, AT to System.currentTimeMillis(), FAILURE to reason)
        return if (reason == null) androidx.work.ListenableWorker.Result.success(output) else androidx.work.ListenableWorker.Result.failure(output)
    }

    companion object {
        internal const val PROFILE = "profile"
        internal const val PRESET = "preset"
        internal const val AUTH = "authorization"
        internal const val TIMER = "timer"
        private const val AT = "completed"
        private const val FAILURE = "failure"
        private const val STORAGE = "storage"
        private const val MAX_IMPORT_DRIFT_MS = 90_000L
        private fun syncName(key: AddonPresetKey) = "addon-guide-sync-${key.profile}-${key.preset}"
        private fun timerName(key: AddonPresetKey) = "addon-guide-timer-${key.profile}-${key.preset}"
        private fun sanitizedName(name: String, fallback: String) =
            name.filterNot { it.isISOControl() }.trim().take(100).ifBlank { fallback }
    }
}

class AddonPresetGuideWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val profile = inputData.getLong(AddonPresetGuides.PROFILE, -1L)
        val preset = inputData.getString(AddonPresetGuides.PRESET) ?: return Result.failure()
        val auth = inputData.getString(AddonPresetGuides.AUTH) ?: return Result.failure()
        val key = try { AddonPresetKey(profile, preset) } catch (_: IllegalArgumentException) { return Result.failure() }
        return GlobalContext.get().get<AddonPresetGuides>().run(key, auth, inputData.getBoolean(AddonPresetGuides.TIMER, false))
    }
}
