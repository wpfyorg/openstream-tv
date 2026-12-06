package tv.own.owntv.features.catalog

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import java.time.LocalDate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import tv.own.owntv.providers.ProviderId
import tv.own.owntv.providers.ProviderSessionManager
import tv.own.owntv.providers.ProviderSessionState
import tv.own.owntv.providers.catalog.ProviderCatalogSource
import tv.own.owntv.providers.catalog.ProviderChannel
import tv.own.owntv.providers.catalog.ProviderProgramme
import tv.own.owntv.providers.sync.ProviderProjection

/** A hard ceiling on one guide request; real UI windows are much smaller. */
private const val MAX_GUIDE_CHANNEL_IDS = 32

/**
 * Owns the native channels and programme-guide reads for whichever provider is active.
 *
 * It observes only the manager's credential-free [ProviderSessionState] and starts work from an
 * atomic [ProviderSessionManager.activeProviderSession] snapshot. Every request carries the active
 * provider/revision and a local request generation, so a result is applied only if the session,
 * day and channel window it was started for are still current. Cancelling the previous job is the
 * fast path; the request-id checks are the fast correctness path for a source that ignores
 * cancellation. The authoritative check is [ProviderSessionManager.publishIfActiveSession]: a
 * result is published while holding the manager's lock, so a session that was committed after the
 * request started can never observe it — not even in the window before this view model's state
 * collector has caught up with the newer generation (or after a conflated A -> B -> A switch,
 * where the provider id ends up unchanged but the revision does not).
 *
 * A switch, reauthentication or logout clears channels, programmes, the selected day and pending
 * work. A guide read is idempotent for the same revision, day and channel ids — but only while it
 * is in flight or has landed: a failed read forgets its key, so the same window can be requested
 * again instead of being treated as cached, and it keeps the same-day programmes the request
 * started with (already narrowed to the window that failed) rather than dropping usable
 * "On now" data. [retryGuide] is the explicit way to repeat the last window, bypassing
 * idempotency. While the guide scrolls, a replacement window in the same revision
 * and day retains the programmes of the overlapping channels until the replacement result (or a
 * failure) lands; [selectDay] and [retryCatalog] reset the guide to nothing. Coverage is published
 * separately from the outcome: [CatalogUiState.guideCoveredIds] holds exactly the channel ids the
 * provider answered for (a legitimately empty schedule, or an unsupported provider, still covers
 * its ids), is pruned to the requested window whenever that window replaces the data, and is
 * cleared with the day/generation reset. A null guide means
 * the provider has no guide support and publishes [CatalogLoad.UNAVAILABLE]; an empty list is a
 * real empty schedule and publishes [CatalogLoad.READY] — the Compose layer tells a pending
 * window from an empty one through [CatalogLoad.LOADING].
 *
 * Provider reads run on [catalogDispatcher], not on the dispatcher that hosts this view model's
 * collector. The transport resumes its continuation on the caller's dispatcher, so a read started
 * from [viewModelScope] would otherwise decode and parse the provider body on the UI thread. The
 * same block also filters and sorts the guide result, so neither the provider response nor the
 * local preparation runs inside [ProviderSessionManager.publishIfActiveSession]'s lock; only the
 * cheap state copy is published while the lock is held.
 */
internal class ProviderCatalogViewModel(
    private val manager: ProviderSessionManager,
    sources: List<ProviderCatalogSource>,
    /** Overridable for tests; the guide's "today" is evaluated when a session becomes active. */
    private val today: () -> LocalDate = { LocalDate.now() },
    /** Overridable for tests; production runs on [viewModelScope]. */
    private val scope: CoroutineScope? = null,
    /** Runs provider reads and their parsing/sorting; overridable so tests stay deterministic. */
    private val catalogDispatcher: CoroutineDispatcher = Dispatchers.Default,
    /** Lets a manual retry re-run the Room projection that feeds the shell, not just this page. */
    private val projection: ProviderProjection? = null,
) : ViewModel() {

    private val work: CoroutineScope = scope ?: viewModelScope
    private val sourceByProvider: Map<ProviderId, ProviderCatalogSource> =
        sources.associateBy { it.provider }

    private val _state = MutableStateFlow(CatalogUiState(day = today()))
    val state: StateFlow<CatalogUiState> = _state.asStateFlow()

    private var activeGeneration: CatalogGeneration? = null
    private var channelsJob: Job? = null
    private var guideJob: Job? = null
    private var channelsRequestId = 0L
    private var guideRequestId = 0L
    private var guideKey: GuideKey? = null
    private var requestedGuideIds: List<String> = emptyList()

    init {
        work.launch { manager.state.collect { sessions -> onSessionState(sessions) } }
        work.launch { manager.restore() }
    }

    /** Moves the guide to [day]. A guide already requested for the channel window is re-issued. */
    fun selectDay(day: LocalDate) {
        val current = _state.value
        if (current.day == day) return
        val provider = current.activeProvider
        val ids = requestedGuideIds.filter { id -> current.channels.any { it.id == id } }
        guideJob?.cancel()
        guideRequestId++
        guideKey = null
        requestedGuideIds = emptyList()
        _state.update { state ->
            if (state.activeProvider == current.activeProvider && state.revision == current.revision) {
                state.copy(
                    day = day,
                    programmes = emptyList(),
                    guideCoveredIds = emptySet(),
                    guideLoad = CatalogLoad.IDLE,
                )
            } else {
                state
            }
        }
        if (provider != null && ids.isNotEmpty() && current.channelsLoad == CatalogLoad.READY) {
            startGuide(provider, current.revision, day, ids)
        }
    }

    /**
     * Requests the guide for a bounded window of [channelIds]. Ids that are not in the current
     * catalogue are ignored, and at most 32 unique ids survive, chosen in caller-priority order.
     * The request can never grow to a provider-wide guide download.
     */
    fun loadGuide(channelIds: List<String>) {
        val current = _state.value
        val provider = current.activeProvider ?: return
        if (current.channelsLoad != CatalogLoad.READY) return

        val known = current.channels.mapTo(HashSet()) { it.id }
        val ids = channelIds.asSequence()
            .filter { it in known }
            .distinct()
            // Keep the first 32 current channels in caller-priority order, then sort so the request
            // key stays stable. Real UI windows never reach this ceiling.
            .take(MAX_GUIDE_CHANNEL_IDS)
            .sorted()
            .toList()
        if (ids.isEmpty()) {
            guideJob?.cancel()
            guideRequestId++
            guideKey = null
            requestedGuideIds = emptyList()
            _state.update { state ->
                if (state.activeProvider == provider && state.revision == current.revision) {
                    state.copy(
                        programmes = emptyList(),
                        guideCoveredIds = emptySet(),
                        guideLoad = CatalogLoad.IDLE,
                    )
                } else {
                    state
                }
            }
            return
        }

        val key = GuideKey(current.revision, current.day, ids)
        if (key == guideKey) return
        startGuide(provider, current.revision, current.day, ids)
    }

    /** Repeats the last guide window for the current revision and day, bypassing idempotency. */
    fun retryGuide() {
        val current = _state.value
        val provider = current.activeProvider ?: return
        val ids = requestedGuideIds.filter { id -> current.channels.any { it.id == id } }
        if (ids.isEmpty()) return
        startGuide(provider, current.revision, current.day, ids)
    }

    /** Retries the channel list. Pending guide work and its result are invalidated. */
    fun retryCatalog() {
        val current = _state.value
        val provider = current.activeProvider ?: return
        projection?.retry()
        channelsJob?.cancel()
        channelsRequestId++
        guideJob?.cancel()
        guideRequestId++
        guideKey = null
        requestedGuideIds = emptyList()
        _state.update { state ->
            if (state.activeProvider == provider && state.revision == current.revision) {
                state.copy(
                    channels = emptyList(),
                    programmes = emptyList(),
                    guideCoveredIds = emptySet(),
                    channelsLoad = CatalogLoad.LOADING,
                    guideLoad = CatalogLoad.IDLE,
                )
            } else {
                state
            }
        }
        startChannels(provider, current.revision)
    }

    override fun onCleared() {
        channelsRequestId++
        guideRequestId++
        channelsJob?.cancel()
        guideJob?.cancel()
    }

    // ------------------------------------------------------------------ active-session lifecycle

    private fun onSessionState(sessions: ProviderSessionState) {
        val generation = CatalogGeneration(sessions.activeProvider, sessions.revision)
        if (generation == activeGeneration) return
        activeGeneration = generation
        channelsJob?.cancel()
        guideJob?.cancel()
        channelsRequestId++
        guideRequestId++
        guideKey = null
        requestedGuideIds = emptyList()

        val provider = sessions.activeProvider
        val day = today()
        if (provider == null) {
            _state.value = CatalogUiState(
                activeProvider = null,
                revision = sessions.revision,
                day = day,
            )
            return
        }

        if (!sourceByProvider.containsKey(provider)) {
            _state.value = CatalogUiState(
                activeProvider = provider,
                revision = sessions.revision,
                day = day,
                channelsLoad = CatalogLoad.UNAVAILABLE,
                guideLoad = CatalogLoad.UNAVAILABLE,
            )
            return
        }

        _state.value = CatalogUiState(
            activeProvider = provider,
            revision = sessions.revision,
            day = day,
            channelsLoad = CatalogLoad.LOADING,
        )
        startChannels(provider, sessions.revision)
    }

    private fun startChannels(provider: ProviderId, revision: Long) {
        val requestId = ++channelsRequestId
        channelsJob?.cancel()
        channelsJob = work.launch {
            val snapshot = manager.activeProviderSession()
            if (snapshot == null) {
                // The manager no longer has this active session; its collector will publish the
                // replacement state. The guarded update only does anything for the degenerate
                // case where the provider/revision are still nominally current.
                manager.publishIfActiveSession(provider, revision) {
                    if (requestId == channelsRequestId) {
                        updateCurrent(provider, revision) {
                            it.copy(
                                channels = emptyList(),
                                programmes = emptyList(),
                                guideCoveredIds = emptySet(),
                                channelsLoad = CatalogLoad.UNAVAILABLE,
                                guideLoad = CatalogLoad.UNAVAILABLE,
                            )
                        }
                    }
                }
                return@launch
            }
            // A manager state we have not observed yet owns this work; its collector will start the
            // replacement load instead of letting this one write into the new generation.
            if (snapshot.provider != provider || snapshot.revision != revision) return@launch

            val source = sourceByProvider[provider]
            if (source == null) {
                manager.publishIfActiveSession(provider, revision) {
                    if (requestId == channelsRequestId) {
                        updateCurrent(provider, revision) {
                            it.copy(
                                channelsLoad = CatalogLoad.UNAVAILABLE,
                                guideLoad = CatalogLoad.UNAVAILABLE,
                                guideCoveredIds = emptySet(),
                            )
                        }
                    }
                }
                return@launch
            }

            val channels: List<ProviderChannel>? = try {
                // The transport resumes on its caller's dispatcher, so the whole read — including
                // the provider's response parsing and sorting — runs off the UI thread.
                withContext(catalogDispatcher) { source.channels(snapshot.session) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }

            // Publish under the manager's lock so a switch/logout/reauthentication committed while
            // the read was in flight (or before this view model's collector ran) cannot receive it.
            manager.publishIfActiveSession(provider, revision) {
                if (requestId != channelsRequestId) return@publishIfActiveSession
                updateCurrent(provider, revision) { state ->
                    if (channels == null) {
                        state.copy(
                            channels = emptyList(),
                            programmes = emptyList(),
                            guideCoveredIds = emptySet(),
                            channelsLoad = CatalogLoad.FAILED,
                            guideLoad = CatalogLoad.IDLE,
                        )
                    } else {
                        state.copy(
                            channels = channels,
                            programmes = emptyList(),
                            guideCoveredIds = emptySet(),
                            channelsLoad = CatalogLoad.READY,
                            guideLoad = CatalogLoad.IDLE,
                        )
                    }
                }
            }
        }
    }

    // ------------------------------------------------------------------ guide lifecycle

    private fun startGuide(
        provider: ProviderId,
        revision: Long,
        day: LocalDate,
        channelIds: List<String>,
    ) {
        val key = GuideKey(revision, day, channelIds)
        val requestId = ++guideRequestId
        guideJob?.cancel()
        guideKey = key
        requestedGuideIds = channelIds
        val requested = channelIds.toSet()
        updateCurrent(provider, revision) { state ->
            // Scrolling keeps the overlapping part of the window on screen while its replacement
            // read is pending; the result replaces all of it. Coverage follows the same window, so
            // a channel evicted by the replacement is no longer treated as loaded even if that
            // replacement later fails. A different day (or generation) starts from nothing, and
            // the Compose layer tells pending from empty by LOADING.
            val retained = if (state.day == day) {
                state.programmes.filter { it.channelId in requested }
            } else {
                emptyList()
            }
            val retainedCoverage = if (state.day == day) {
                state.guideCoveredIds intersect requested
            } else {
                emptySet()
            }
            state.copy(
                programmes = retained,
                guideCoveredIds = retainedCoverage,
                guideLoad = CatalogLoad.LOADING,
            )
        }

        val source = sourceByProvider[provider]
        if (source == null) {
            updateCurrent(provider, revision) {
                it.copy(guideCoveredIds = emptySet(), guideLoad = CatalogLoad.UNAVAILABLE)
            }
            return
        }
        val channels = _state.value.channels.filter { it.id in requested }
        if (channels.isEmpty()) {
            updateCurrent(provider, revision) {
                it.copy(guideCoveredIds = emptySet(), guideLoad = CatalogLoad.IDLE)
            }
            return
        }

        guideJob = work.launch {
            val snapshot = manager.activeProviderSession()
            if (snapshot == null || snapshot.provider != provider || snapshot.revision != revision) {
                if (snapshot == null) {
                    // The manager no longer has this active session; its collector owns the reset.
                    manager.publishIfActiveSession(provider, revision) {
                        if (isCurrentGuide(requestId, provider, key)) {
                            updateCurrent(provider, revision) {
                                it.copy(
                                    programmes = emptyList(),
                                    guideCoveredIds = emptySet(),
                                    guideLoad = CatalogLoad.UNAVAILABLE,
                                )
                            }
                        }
                    }
                }
                return@launch
            }

            val outcome: GuideOutcome = try {
                // The transport resumes on its caller's dispatcher, so the provider read, its
                // response parsing and the local filter/sort all run off the UI thread and before
                // the manager lock is taken. Only the prepared list is published under the lock.
                withContext(catalogDispatcher) {
                    when (val programmes = source.guide(snapshot.session, channels, day)) {
                        null -> GuideOutcome.Unsupported
                        else -> GuideOutcome.Ready(
                            programmes
                                .filter { it.channelId in requested }
                                .sortedWith(
                                    compareBy(
                                        { it.startMillis },
                                        { it.endMillis },
                                        { it.channelId },
                                        { it.title },
                                    ),
                                ),
                        )
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                GuideOutcome.Failed
            }

            // Publish under the manager's lock so a switch/logout/reauthentication committed while
            // the read was in flight (or before this view model's collector ran) cannot receive it.
            manager.publishIfActiveSession(provider, revision) {
                if (!isCurrentGuide(requestId, provider, key)) return@publishIfActiveSession
                if (outcome == GuideOutcome.Failed) {
                    // A failed attempt is not coverage. Forget the key so this window can be
                    // requested again (the phone retries it when it is still on screen), while a
                    // successful window keeps its key and stays idempotent.
                    guideKey = null
                }
                updateCurrent(provider, revision) { state ->
                    when (outcome) {
                        GuideOutcome.Failed -> state.copy(
                            // Keep the same-day programmes the failed replacement started with.
                            // startGuide already narrowed them to this window, and the same
                            // revision/day/request guards still hold, so this restores the
                            // overlapping "On now" data without exposing another day, another
                            // generation or a channel that left the window. Coverage keeps the
                            // same narrowed window: a failed read never covers its ids.
                            programmes = state.programmes.filter { it.channelId in requested },
                            guideCoveredIds = state.guideCoveredIds intersect requested,
                            guideLoad = CatalogLoad.FAILED,
                        )
                        GuideOutcome.Unsupported -> state.copy(
                            // An unsupported provider definitively answers every requested id with
                            // no guide, so the window is covered and is not requested again.
                            programmes = emptyList(),
                            guideCoveredIds = requested,
                            guideLoad = CatalogLoad.UNAVAILABLE,
                        )
                        is GuideOutcome.Ready -> state.copy(
                            programmes = outcome.programmes,
                            // Every requested id succeeded, even when its schedule is empty.
                            guideCoveredIds = requested,
                            guideLoad = CatalogLoad.READY,
                        )
                    }
                }
            }
        }
    }

    // ------------------------------------------------------------------ guards

    private fun isCurrent(provider: ProviderId, revision: Long): Boolean =
        activeGeneration == CatalogGeneration(provider, revision) &&
            _state.value.activeProvider == provider &&
            _state.value.revision == revision

    private fun isCurrentGuide(
        requestId: Long,
        provider: ProviderId,
        key: GuideKey,
    ): Boolean =
        requestId == guideRequestId &&
            guideKey == key &&
            isCurrent(provider, key.revision) &&
            _state.value.day == key.day

    private inline fun updateCurrent(
        provider: ProviderId,
        revision: Long,
        transform: (CatalogUiState) -> CatalogUiState,
    ) {
        _state.update { state ->
            if (state.activeProvider == provider && state.revision == revision) {
                transform(state)
            } else {
                state
            }
        }
    }

    private data class CatalogGeneration(val provider: ProviderId?, val revision: Long)

    private data class GuideKey(
        val revision: Long,
        val day: LocalDate,
        val channelIds: List<String>,
    )

    private sealed interface GuideOutcome {
        /** Already filtered to the requested window and sorted for display, off the UI thread. */
        data class Ready(val programmes: List<ProviderProgramme>) : GuideOutcome

        /** The provider has no guide support (the source returned null). */
        data object Unsupported : GuideOutcome

        data object Failed : GuideOutcome
    }
}
