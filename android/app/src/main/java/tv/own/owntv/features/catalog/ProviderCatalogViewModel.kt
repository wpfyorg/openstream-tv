package tv.own.owntv.features.catalog

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import java.time.LocalDate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import tv.own.owntv.providers.ProviderId
import tv.own.owntv.providers.ProviderSessionManager
import tv.own.owntv.providers.ProviderSessionState
import tv.own.owntv.providers.catalog.ProviderCatalogSource
import tv.own.owntv.providers.catalog.ProviderChannel
import tv.own.owntv.providers.catalog.ProviderProgramme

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
 * work. A guide read is idempotent for the same revision, day and channel ids; [retryGuide] is the
 * explicit way to repeat it. While the guide scrolls, a replacement window in the same revision
 * and day retains the programmes of the overlapping channels until the replacement result (or a
 * failure) lands; [selectDay] and [retryCatalog] reset the guide to nothing. A null guide means
 * the provider has no guide support and publishes [CatalogLoad.UNAVAILABLE]; an empty list is a
 * real empty schedule and publishes [CatalogLoad.READY] — the Compose layer tells a pending
 * window from an empty one through [CatalogLoad.LOADING].
 */
internal class ProviderCatalogViewModel(
    private val manager: ProviderSessionManager,
    sources: List<ProviderCatalogSource>,
    /** Overridable for tests; the guide's "today" is evaluated when a session becomes active. */
    private val today: () -> LocalDate = { LocalDate.now() },
    /** Overridable for tests; production runs on [viewModelScope]. */
    private val scope: CoroutineScope? = null,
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
                state.copy(day = day, programmes = emptyList(), guideLoad = CatalogLoad.IDLE)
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
                    state.copy(programmes = emptyList(), guideLoad = CatalogLoad.IDLE)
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
                            )
                        }
                    }
                }
                return@launch
            }

            val channels: List<ProviderChannel>? = try {
                source.channels(snapshot.session)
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
                            channelsLoad = CatalogLoad.FAILED,
                            guideLoad = CatalogLoad.IDLE,
                        )
                    } else {
                        state.copy(
                            channels = channels,
                            programmes = emptyList(),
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
            // read is pending; the result replaces all of it. A different day (or generation)
            // starts from nothing, and the Compose layer tells pending from empty by LOADING.
            val retained = if (state.day == day) {
                state.programmes.filter { it.channelId in requested }
            } else {
                emptyList()
            }
            state.copy(programmes = retained, guideLoad = CatalogLoad.LOADING)
        }

        val source = sourceByProvider[provider]
        if (source == null) {
            updateCurrent(provider, revision) { it.copy(guideLoad = CatalogLoad.UNAVAILABLE) }
            return
        }
        val channels = _state.value.channels.filter { it.id in requested }
        if (channels.isEmpty()) {
            updateCurrent(provider, revision) { it.copy(guideLoad = CatalogLoad.IDLE) }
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
                                it.copy(programmes = emptyList(), guideLoad = CatalogLoad.UNAVAILABLE)
                            }
                        }
                    }
                }
                return@launch
            }

            val outcome = try {
                GuideOutcome.Answer(source.guide(snapshot.session, channels, day))
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                GuideOutcome.Failed
            }

            // Publish under the manager's lock so a switch/logout/reauthentication committed while
            // the read was in flight (or before this view model's collector ran) cannot receive it.
            manager.publishIfActiveSession(provider, revision) {
                if (!isCurrentGuide(requestId, provider, key)) return@publishIfActiveSession
                updateCurrent(provider, revision) { state ->
                    when (outcome) {
                        GuideOutcome.Failed -> state.copy(
                            programmes = emptyList(),
                            guideLoad = CatalogLoad.FAILED,
                        )
                        is GuideOutcome.Answer -> {
                            val programmes = outcome.programmes
                            if (programmes == null) {
                                state.copy(
                                    programmes = emptyList(),
                                    guideLoad = CatalogLoad.UNAVAILABLE,
                                )
                            } else {
                                state.copy(
                                    programmes = programmes
                                        .filter { it.channelId in requested }
                                        .sortedWith(
                                            compareBy(
                                                { it.startMillis },
                                                { it.endMillis },
                                                { it.channelId },
                                                { it.title },
                                            ),
                                        ),
                                    guideLoad = CatalogLoad.READY,
                                )
                            }
                        }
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
        data class Answer(val programmes: List<ProviderProgramme>?) : GuideOutcome

        data object Failed : GuideOutcome
    }
}
