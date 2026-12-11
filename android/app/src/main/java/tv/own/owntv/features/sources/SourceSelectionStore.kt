package tv.own.owntv.features.sources

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.coroutines.cancellation.CancellationException
import tv.own.owntv.providers.ProviderId
import tv.own.owntv.providers.sync.SOURCE_SWITCH_PENDING_ID

/**
 * The one authority for which source is selected across the shell, Live TV, the TV Guide and
 * Settings. It deliberately owns no Room row and no provider fake id:
 *
 * - an ordinary playlist or "All playlists" is written through the existing `defaultSourceId`;
 * - a native provider is switched through the provider session boundary (whose projection then
 *   updates `defaultSourceId`, as before);
 * - the add-on channels are remembered here by active adult profile, because they are a cached,
 *   ephemeral list that has no Room or provider identity. The profile session's eligibility is
 *   re-checked on every probe, so deleting/uninstalling the cache or switching to a kids profile
 *   drops the selection instead of leaving a dead label.
 *
 * Navigating between Home, Live and Settings therefore does not close an add-on selection, and a
 * later switch back to a provider/playlist restores that filter because the add-on override does
 * not overwrite it.
 */
class SourceSelectionStore(
    activeProfileId: Flow<Long>,
    private val adultProfileId: suspend () -> Long?,
    private val addonCached: suspend (Long) -> Boolean,
    private val setDefaultSource: suspend (Long) -> Unit,
    private val switchProvider: suspend (ProviderId) -> Unit,
    /** The provider's existing Room projection id, when one has been projected before. */
    private val providerSourceId: suspend (ProviderId) -> Long?,
    private val scope: CoroutineScope,
    private val currentDefaultSource: suspend () -> Long = { -1L },
    addonCacheChanges: Flow<Unit> = emptyFlow(),
) {
    private val _addonProfile = MutableStateFlow<Long?>(null)
    private val _addonAvailable = MutableStateFlow(false)
    private val selectionMutex = Mutex()

    private suspend fun <T> readOrNull(block: suspend () -> T): T? = try {
        block()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        null
    }

    private suspend fun cachedAdultProfile(): Long? {
        val profile = readOrNull { adultProfileId() } ?: return null
        if (readOrNull { addonCached(profile) } != true) return null
        // Loading the disk cache may suspend across a profile switch.
        return profile.takeIf { readOrNull { adultProfileId() } == profile }
    }

    /** The profile whose cached add-on list is selected, or null. Never a fake source id. */
    val addonProfileId: StateFlow<Long?> = _addonProfile.asStateFlow()

    /** Whether the active adult profile currently has a usable cached add-on channel list. */
    val addonAvailable: StateFlow<Boolean> = _addonAvailable.asStateFlow()

    val addonSelected: StateFlow<Boolean> = _addonProfile
        .map { it != null }
        .stateIn(scope, SharingStarted.Eagerly, false)

    init {
        scope.launch {
            activeProfileId.distinctUntilChanged().collectLatest { profile ->
                // Hide a previous profile's selection immediately, even if reading the new
                // profile's cached catalogue would suspend.
                if (_addonProfile.value != profile) {
                    clearAddon()
                    _addonAvailable.value = false
                }
                refreshAddonAvailability()
            }
        }
        scope.launch { addonCacheChanges.collect { refreshAddonAvailability() } }
    }

    /**
     * Re-read who the active adult profile is and whether their cached add-on list is still usable.
     * A profile switch, kid-profile gate, removal or failed cache read clears the selection; a
     * successful read after a fresh "Process channels" makes the row selectable again.
     */
    suspend fun refreshAddonAvailability(): Boolean = selectionMutex.withLock {
        val profile = cachedAdultProfile()
        _addonAvailable.value = profile != null
        val selected = _addonProfile.value
        if (profile == null || (selected != null && selected != profile)) _addonProfile.value = null
        profile != null
    }

    /** The add-on selection is the only state that is not persisted elsewhere; drop it. */
    fun clearAddon() {
        _addonProfile.value = null
    }

    /** False when an add-on disappeared or became ineligible before selection. */
    suspend fun select(ref: SourceSelectionRef): Boolean = selectionMutex.withLock {
        when (ref) {
            SourceSelectionRef.Addon -> {
                val profile = cachedAdultProfile()
                _addonAvailable.value = profile != null
                _addonProfile.value = profile
                if (profile == null) return@withLock false
            }
            SourceSelectionRef.All -> {
                clearAddon()
                setDefaultSource(-1L)
            }
            is SourceSelectionRef.Provider -> {
                val previous = currentDefaultSource()
                val previousAddon = _addonProfile.value
                val profile = adultProfileId()
                clearAddon()
                val projection = readOrNull { providerSourceId(ref.provider) }
                // Publish the pending boundary before activating the provider. Until its projection
                // exists, no prior-source rows or preview may leak into the newly selected view.
                setDefaultSource(projection ?: SOURCE_SWITCH_PENDING_ID)
                try {
                    switchProvider(ref.provider)
                } catch (failure: Exception) {
                    // Restore only while this selection still owns the selected value; a
                    // profile change or publication may already have replaced it.
                    kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                        if (adultProfileId() == profile && currentDefaultSource() == (projection ?: SOURCE_SWITCH_PENDING_ID)) {
                            setDefaultSource(previous)
                            if (previousAddon == profile) _addonProfile.value = previousAddon
                        }
                    }
                    throw failure
                }
            }
            is SourceSelectionRef.Playlist -> {
                clearAddon()
                setDefaultSource(ref.sourceId)
            }
        }
        true
    }
}
