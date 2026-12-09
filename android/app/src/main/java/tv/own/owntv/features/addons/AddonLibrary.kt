package tv.own.owntv.features.addons

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * The installed add-on library. It owns the one in-memory copy of the encrypted snapshot and all
 * mutations of it; every write persists a full replacement and only then updates memory, so a
 * failed save never looks like a successful install. Manifest URLs are validated and fetched
 * before they are ever written, and an add-on is identified by its manifest id (or its exact URL
 * when the id changed), which makes re-adding a configured URL an update rather than a duplicate.
 */
internal class AddonLibrary(
    private val store: EncryptedAddonStore,
    private val source: AddonSource,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) {

    private val mutex = Mutex()
    private var entries: MutableList<AddonEntry>? = null
    private val _changes = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val changes = _changes.asSharedFlow()

    suspend fun load(): List<AddonEntry> = withContext(io) {
        mutex.withLock {
            ensureLoadedLocked().toList()
        }
    }

    suspend fun install(rawUrl: String, replaceId: String? = null): AddonEntry = withContext(io) {
        val url = AddonUrls.validateManifest(rawUrl)
        val manifest = source.fetchManifest(url)
        val entry = AddonEntry(
            url = url.toString(),
            manifest = manifest,
            addedAtEpochMillis = System.currentTimeMillis(),
        )
        mutex.withLock {
            val loaded = ensureLoadedLocked()
            // Editing an add-on to a URL whose manifest id changed must replace the row the viewer
            // edited, not leave the old row behind as a second add-on.
            val current = if (replaceId != null) {
                loaded.filterNot { it.manifest.id == replaceId }.toMutableList()
            } else {
                loaded.toMutableList()
            }
            val previous = current.firstOrNull {
                it.manifest.id == manifest.id || it.url == entry.url
            }
            val nextEntry = previous?.let {
                entry.copy(addedAtEpochMillis = it.addedAtEpochMillis)
            } ?: entry
            val updated = if (previous != null) {
                // One manifest id and one URL may each appear at most once. Removing both kinds of
                // match also handles a configured URL whose manifest id changed.
                val updatedList = current.mapIndexedNotNull { index, item ->
                    when {
                        item.manifest.id == manifest.id || item.url == entry.url -> {
                            if (item === previous) nextEntry else null
                        }
                        else -> item
                    }
                }.toMutableList()
                // If the previous entry was not the first match (it always is), make sure the
                // replacement is present exactly once.
                if (updatedList.none { it.manifest.id == manifest.id && it.url == entry.url }) {
                    updatedList.add(0, nextEntry)
                }
                updatedList
            } else {
                if (current.size >= AddonLimits.MAX_ADDONS) throw AddonException(AddonFailure.LIMIT)
                (current + nextEntry).toMutableList()
            }
            persistLocked(updated)
            entries = updated
            _changes.tryEmit(Unit)
            updated.first { it.manifest.id == manifest.id || it.url == entry.url }
        }
    }

    suspend fun refresh(id: String): AddonEntry = withContext(io) {
        val current = mutex.withLock {
            ensureLoadedLocked().firstOrNull { it.manifest.id == id }
                ?: throw AddonException(AddonFailure.INVALID_DATA)
        }
        val url = AddonUrls.validateManifest(current.url)
        val manifest = source.fetchManifest(url)
        if (manifest.id != id) throw AddonException(AddonFailure.INVALID_MANIFEST)
        mutex.withLock {
            val list = ensureLoadedLocked()
            val index = list.indexOfFirst { it.manifest.id == id }
            if (index < 0) throw AddonException(AddonFailure.INVALID_DATA)
            // Even an identical remove/reinstall supersedes the in-flight request.
            if (list[index] !== current) throw AddonException(AddonFailure.INVALID_DATA)
            val updated = list.toMutableList().also { it[index] = it[index].copy(manifest = manifest) }
            persistLocked(updated)
            entries = updated
            _changes.tryEmit(Unit)
            updated[index]
        }
    }

    suspend fun remove(id: String) = withContext(io) {
        mutex.withLock {
            val list = ensureLoadedLocked()
            val index = list.indexOfFirst { it.manifest.id == id }
            if (index < 0) return@withLock
            val updated = list.filterIndexed { i, _ -> i != index }.toMutableList()
            persistLocked(updated)
            entries = updated
            _changes.tryEmit(Unit)
        }
    }

    private fun ensureLoadedLocked(): MutableList<AddonEntry> {
        entries?.let { return it }
        when (val read = store.read()) {
            AddonStoreRead.Empty -> entries = mutableListOf()
            is AddonStoreRead.Loaded -> entries = read.entries.toMutableList()
            // An unreadable store must not be treated as empty: saving over it would destroy a
            // library that may still be recoverable. The screen reports the storage failure.
            AddonStoreRead.Unreadable -> throw AddonException(AddonFailure.STORAGE)
        }
        return entries!!
    }

    private fun persistLocked(list: List<AddonEntry>) {
        if (store.write(list) != AddonStoreWrite.Written) throw AddonException(AddonFailure.STORAGE)
    }
}
