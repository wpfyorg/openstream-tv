package tv.own.owntv.features.playback

import android.view.Surface
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import tv.own.owntv.providers.ProviderId
import tv.own.owntv.providers.playback.NativePlayback
import tv.own.owntv.providers.playback.PlaybackProtocol
import tv.own.owntv.providers.playback.PlaybackFailure
import tv.own.owntv.providers.playback.PlaybackResolutionException

/** The player's visible phase. FAILED is the only phase that keeps a retry action. */
internal enum class NativeLivePhase { CONNECTING, PLAYING, PAUSED, FAILED }

/** A failure the panel can explain without exposing provider material. */
internal enum class NativeLiveFailure { UNAUTHORIZED, CHANNEL_DENIED, UNAVAILABLE, UNSUPPORTED }

/** Everything the native live screen renders for one open tune. */
internal data class NativeLivePlayerState(
    val channel: NativeLiveChannel,
    val index: Int,
    val count: Int,
    val phase: NativeLivePhase,
    val failure: NativeLiveFailure? = null,
)

/** Events the engine raises after [NativePlayerEngine.prepare]. All are scoped to one prepare. */
internal sealed interface NativePlayerEvent {
    data object Ready : NativePlayerEvent

    /** A JioTV or JioTV+ HLS playlist was denied after Media3 exhausted fallback. */
    data object PlaylistRefused : NativePlayerEvent

    /** Real position advances, not just one ready frame, permit the next media-URL renewal. */
    data object SteadyPlayback : NativePlayerEvent

    /**
     * The live item reached the end of its presentation without a player error (the provider ended
     * the playlist or the live window collapsed). There is nothing to resume, so it is terminal for
     * this tune and the panel must offer Retry.
     */
    data object Ended : NativePlayerEvent

    /**
     * The platform paused playback on its own, for example when the audio route became noisy and
     * Media3's noisy-route handler paused the player. It is not a user pause: the controls must show
     * PAUSED, but the next Play/Pause press plays, and the tune must not start audio when it becomes
     * ready.
     */
    data object PausedExternally : NativePlayerEvent

    data class Failed(
        val reason: NativePlaybackErrorReason,
        val httpStatus: Int?,
    ) : NativePlayerEvent
}

/**
 * The thin engine boundary the lifecycle owns. Implementations create one underlying player and
 * must make [prepare] clear any previous media first; [clear] must stop and forget the held stream
 * without releasing the player, and [release] must free it and its surface.
 */
internal interface NativePlayerEngine {
    fun prepare(playback: NativePlayback, onEvent: (NativePlayerEvent) -> Unit)

    fun prepareRollingDash(playback: NativePlayback, renew: suspend () -> NativePlayback?, onEvent: (NativePlayerEvent) -> Unit) =
        prepare(playback, onEvent)

    fun clear()

    fun play()

    fun pause()

    fun release()
}

/** The video-output half of an engine, kept apart so the lifecycle stays testable without Android. */
interface NativeVideoSink {
    fun setSurface(surface: Surface)

    fun clearSurface()
}

/**
 * Owns one native live tune at a time: the channel list, the exact provider generation a stream was
 * resolved for, the one permitted media 401/403 credential recovery, and the player's release.
 *
 * Every asynchronous resolution is checked against the live session snapshot before it is applied.
 * A provider switch, logout or external reauthentication dismisses the tune (the screen closes); a
 * resolver-permitted refresh advances the revision and its result still matches, so the same tune
 * continues. A new tune clears the old media before it starts resolving, so a silently held stream
 * can never be mistaken for the channel the viewer selected.
 */
internal class NativeLivePlayerController(
    private val tunes: NativeLiveTuneSource,
    private val engine: NativePlayerEngine,
    private val scope: CoroutineScope,
) {
    private val _state = MutableStateFlow<NativeLivePlayerState?>(null)
    val state: StateFlow<NativeLivePlayerState?> = _state.asStateFlow()

    private val _closed = MutableStateFlow(false)
    val closed: StateFlow<Boolean> = _closed.asStateFlow()

    private var provider: ProviderId? = null
    private var channels: List<NativeLiveChannel> = emptyList()
    private var index: Int = 0
    private var tuneJob: Job? = null
    /**
     * The job that actually started the most recent resolver call, which may be older than
     * [tuneJob] when intermediate tunes were cancelled while still waiting to start. A new tune
     * waits for this operation, not for its immediate (possibly cancelled) predecessor, because a
     * cancelled waiter never ran provider work but an in-flight resolver call can still commit its
     * one permitted refresh.
     */
    private var resolveJob: Job? = null
    private var observerJob: Job? = null
    private var tuneId: Long = 0L
    private var tuning: Boolean = false
    private var prepared: Boolean = false
    private var appliedRevision: Long? = null
    /** The active generation the currently open screen belongs to; survives backgrounding. */
    private var screenRevision: Long? = null
    /** The generation whose retryable failure the panel shows, or null outside FAILED. */
    private var failedRevision: Long? = null
    private var recoveryUsed: Boolean = false
    private var mediaRenewalUsed: Boolean = false
    private var renewableMediaPrepared: Boolean = false
    private var pausedByUser: Boolean = false

    /**
     * The platform paused the current tune (noisy audio route). Kept apart from [pausedByUser]: the
     * pause must survive a prepare/Ready that was already in flight, but the next Play/Pause press is
     * a resume, not a second pause.
     */
    private var pausedExternally: Boolean = false
    private var resumeAfterBackground: Boolean = false

    /** Opens [provider]'s [startChannelId] from the given active channel list. */
    fun open(provider: ProviderId, channels: List<NativeLiveChannel>, startChannelId: String) {
        if (channels.isEmpty()) {
            close()
            return
        }
        observerJob?.cancel()
        tuneJob?.cancel()
        tuneId++
        resolveJob = null
        tuning = false
        prepared = false
        appliedRevision = null
        screenRevision = null
        failedRevision = null
        recoveryUsed = false
        mediaRenewalUsed = false
        pausedByUser = false
        pausedExternally = false
        resumeAfterBackground = false
        this.provider = provider
        this.channels = channels.toList()
        this.index = this.channels.indexOfFirst { it.id == startChannelId }.takeIf { it >= 0 } ?: 0
        // startTune clears synchronously before launching its resolver coroutine, so clearing here
        // would stop/forget the same player twice on every open.
        _closed.value = false
        observeSessions()
        startTune(index, recoverAuth = false, expectedRevision = null)
    }

    /**
     * An explicit shell pick on the same open provider can keep its player and surface, like
     * OwnTV's LivePreviewEngine. The media, resolver call and recovery budget are still per tune.
     * Never adopt an unknown/new login or a closed screen as a warm tune.
     */
    fun tuneOnOpenPlayer(requestedProvider: ProviderId, channel: NativeLiveChannel): Boolean {
        val current = _state.value ?: return false
        val session = tunes.sessions.value
        if (_closed.value || provider != requestedProvider || session.activeProvider != requestedProvider ||
            screenRevision == null || session.revision != screenRevision) return false
        // A repeated pick while loading or playing isn't a request to restart the same channel.
        if (current.channel.id == channel.id &&
            (current.phase == NativeLivePhase.CONNECTING || current.phase == NativeLivePhase.PLAYING)) return true
        channels = listOf(channel)
        startChannel(0)
        return true
    }

    /** Repeated after a failure panel. This is a fresh tune, so its recovery budget resets. */
    fun retry() {
        if (_state.value?.phase != NativeLivePhase.FAILED) return
        recoveryUsed = false
        mediaRenewalUsed = false
        pausedByUser = false
        pausedExternally = false
        startTune(index, recoverAuth = false, expectedRevision = screenRevision)
    }

    fun togglePlayPause() {
        val current = _state.value ?: return
        when (current.phase) {
            NativeLivePhase.PLAYING -> {
                engine.pause()
                pausedByUser = true
                pausedExternally = false
                _state.value = current.copy(phase = NativeLivePhase.PAUSED)
            }

            NativeLivePhase.PAUSED -> {
                // Both a user pause and a platform pause (noisy route) resume with one press.
                pausedByUser = false
                pausedExternally = false
                if (prepared) {
                    engine.play()
                    _state.value = current.copy(phase = NativeLivePhase.PLAYING)
                } else {
                    // The surface/engine was released in the background; a fresh tune is the only
                    // honest way back and it starts at the live edge.
                    startTune(index, recoverAuth = false, expectedRevision = screenRevision)
                }
            }

            NativeLivePhase.CONNECTING, NativeLivePhase.FAILED -> Unit
        }
    }

    fun next() = step(1)

    fun previous() = step(-1)

    /** Releases the decoder and surface while the activity is invisible; a foreground retunes. */
    fun onBackground() {
        val current = _state.value ?: return
        val wasTuning = tuning
        val wasActive = current.phase == NativeLivePhase.CONNECTING ||
            current.phase == NativeLivePhase.PLAYING
        // Only an actually playing/connecting tune arms the automatic foreground retune. A recovery
        // the user paused can spend time in CONNECTING while it resolves, but it is still a paused
        // tune and must not resume itself later. A repeated background call already sees PAUSED and
        // must not clear the flag the first call set.
        if (wasActive && !pausedByUser) resumeAfterBackground = true
        tuneJob?.cancel()
        tuneId++
        tuning = false
        appliedRevision = null
        prepared = false
        // Stop and forget the stream without destroying the player/surface: the same engine is
        // retuned at the live edge when the activity returns.
        engine.clear()
        if (wasActive) {
            _state.value = current.copy(phase = NativeLivePhase.PAUSED)
        }
        // The observer drops same-provider revisions emitted while this tune was CONNECTING, and
        // StateFlow does not repeat them. If the tune is cancelled before its apply re-checks the
        // generation, this background call is the last chance to notice the skipped revision.
        if (wasTuning) reconcileSkippedRevision()
    }

    fun onForeground() {
        val current = _state.value ?: return
        if (current.phase == NativeLivePhase.FAILED) return
        if (!resumeAfterBackground) return
        if (pausedByUser) {
            // A user-paused tune never auto-resumes, so drop any bookkeeping that would otherwise
            // outlive this foreground visit.
            resumeAfterBackground = false
            return
        }
        resumeAfterBackground = false
        startTune(index, recoverAuth = false, expectedRevision = screenRevision)
    }

    /** Stops everything and frees the player. Idempotent. */
    fun close() {
        if (_closed.value) return
        observerJob?.cancel()
        observerJob = null
        tuneJob?.cancel()
        tuneJob = null
        tuneId++
        tuning = false
        prepared = false
        appliedRevision = null
        screenRevision = null
        failedRevision = null
        engine.clear()
        engine.release()
        _state.value = null
        _closed.value = true
    }

    private fun observeSessions() {
        observerJob = scope.launch {
            tunes.sessions.collect { sessions ->
                val openProvider = provider ?: return@collect
                if (_state.value == null) return@collect
                if (sessions.activeProvider != openProvider) {
                    dismiss()
                    return@collect
                }
                if (tuning) return@collect
                // While a tune is resolving, a revision bump may be the resolver's own allowed
                // refresh; the coroutine checks its result against the exact live revision. Once
                // the tune has applied or failed, the screen belongs to exactly one generation, so
                // any newer login is an external reauthentication/logout and closes it.
                val expected = appliedRevision ?: failedRevision ?: screenRevision
                if (expected == null) return@collect
                reconcileSessions(openProvider, expected)
            }
        }
    }

    /**
     * Reconciles the open screen against the live session snapshot. The screen survives only while
     * the snapshot still names [expected] or this screen's own committed refresh; any other
     * revision is a switch, logout or external reauthentication and dismisses it.
     *
     * The observer and [onBackground] share this check, so a revision the observer skipped while
     * [tuning] still closes the screen even though StateFlow does not re-emit it.
     */
    private suspend fun reconcileSessions(
        openProvider: ProviderId,
        expected: Long,
    ) {
        if (tunes.sessions.value.revision == expected) return
        val adopted = if (appliedRevision == null) {
            committedRefreshRevision(openProvider, expected)
        } else {
            null
        }
        // The record read takes the resolver's publication barrier and can suspend behind an
        // in-flight commit. Backgrounding, even a repeated background call, advances the tune id
        // without replacing this screen; only a close, a provider change, a newer tune, or a
        // different pinned generation makes this answer irrelevant. Comparing the pinned revision
        // (rather than the tune id) keeps a backgrounded screen able to dismiss itself for the live
        // foreign revision instead of stranding a stale session.
        if (_state.value == null || provider != openProvider) return
        if (tuning || screenRevision != expected) return
        val latest = tunes.sessions.value
        if (latest.activeProvider != openProvider) {
            dismiss()
            return
        }
        if (adopted != null && adopted == latest.revision) {
            // The cancellation that backgrounded the tune still let its own refresh commit. Keep
            // the screen open on exactly that generation rather than mistaking it for a foreign
            // login.
            screenRevision = adopted
            if (failedRevision == expected) failedRevision = adopted
        } else {
            dismiss()
        }
    }

    /**
     * Re-runs the observer's reconciliation when [onBackground] interrupted a CONNECTING tune.
     * While [tuning] is true the observer ignores same-provider revisions, so a revision already
     * emitted then cannot reach it again. A real committed refresh is still adopted; anything else
     * closes the backgrounded screen.
     */
    private fun reconcileSkippedRevision() {
        val openProvider = provider ?: return
        val expected = screenRevision ?: return
        if (tunes.sessions.value.revision == expected) return
        scope.launch { reconcileSessions(openProvider, expected) }
    }

    /**
     * The live revision only when it is this screen's own resolver refresh from [failedRevision].
     * Any read failure is treated as foreign, so an unreadable session can never preserve a tune.
     */
    private suspend fun committedRefreshRevision(
        provider: ProviderId,
        failedRevision: Long,
    ): Long? = try {
        tunes.committedRefreshRevision(provider, failedRevision)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        null
    }

    private fun startTune(
        channelIndex: Int,
        recoverAuth: Boolean,
        expectedRevision: Long?,
        renewMediaUrl: Boolean = false,
    ) {
        val openProvider = provider ?: return
        if (channels.isEmpty()) return
        val safeIndex = channelIndex.coerceIn(0, channels.lastIndex)
        val channel = channels[safeIndex]
        index = safeIndex

        // Pin the generation synchronously, before the coroutine exists. An external
        // reauthentication that lands after this point must not be adopted by the older screen,
        // even though it may happen before the coroutine gets to read the live session.
        val pinnedRevision = expectedRevision
        val outgoing = tuneJob
        // Wait for the actual in-flight resolver call, not just the previous tune's waiting job. A
        // tune cancelled while it waited never reached the provider, but the operation it was
        // waiting on may still commit its one refresh; skipping it would let this tune resolve
        // against a session that is about to rotate.
        val predecessorOperation = resolveJob
        val id = ++tuneId
        outgoing?.cancel()
        tuning = true
        prepared = false
        renewableMediaPrepared = false
        appliedRevision = null
        failedRevision = null
        // Clear the previous tune's media before the provider is asked for the next one. The viewer
        // must never keep hearing the old channel while the new resolution is in flight.
        engine.clear()
        _state.value = NativeLivePlayerState(
            channel = channel,
            index = index,
            count = channels.size,
            phase = NativeLivePhase.CONNECTING,
        )

        tuneJob = scope.launch {
            // Serialize the transition: let the operation that actually reached the provider finish
            // its call and any committed refresh before this tune snapshots the session. Joining the
            // operation job (not the cancelled waiter) means a burst of D-pad steps can cancel
            // intermediate requests without any later tune resolving on the pre-rotation session.
            // Cancellation is still preserved because every suspending provider call is cancellable.
            predecessorOperation?.join()
            if (id != tuneId) return@launch

            val snapshot = try {
                tunes.currentSession()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            }
            if (id != tuneId) return@launch
            if (snapshot == null || snapshot.provider != openProvider) {
                dismissIfCurrent(id)
                return@launch
            }
            var tuneRevision = snapshot.revision
            if (pinnedRevision != null && tuneRevision != pinnedRevision) {
                // A newer same-provider generation is live. Continue only when it is this screen's
                // own committed refresh (the previous tune may have been cancelled between its
                // compare-and-replace and its retry); a switch, logout or external reauthentication
                // stays foreign and closes the screen.
                val adopted = committedRefreshRevision(openProvider, pinnedRevision)
                // The record read waits on the resolver's publication barrier; a later tune may
                // have superseded this one while it was suspended.
                if (id != tuneId) return@launch
                if (adopted == null || adopted != tuneRevision) {
                    dismissIfCurrent(id)
                    return@launch
                }
                tuneRevision = adopted
            }
            screenRevision = tuneRevision

            // From here this tune owns the exact generation it is resolving. Record the job so a
            // later tune waits for this provider call (and its possible refresh commit) even if
            // this tune is cancelled meanwhile.
            resolveJob = coroutineContext[Job]
            val resolveStartedAt = System.nanoTime() / 1_000_000L
            val resolution = try {
                tunes.resolve(
                    provider = openProvider,
                    revision = tuneRevision,
                    channelId = channel.id,
                    recoverAuth = recoverAuth,
                    renewMediaUrl = renewMediaUrl,
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: PlaybackResolutionException) {
                if (id != tuneId) return@launch
                if (failure.authRefreshAttempted) recoveryUsed = true
                if (renewMediaUrl && tunes.allowsAuthRefresh && !recoveryUsed &&
                    failure.reason == PlaybackFailure.UNAUTHORIZED && failure.producingRevision == tuneRevision
                ) {
                    // The playback API itself, not the CDN, denied the live account session.
                    recoveryUsed = true
                    startTune(index, recoverAuth = true, expectedRevision = tuneRevision)
                    return@launch
                }
                resolveFailed(id, tuneRevision, failure.reason, failure.producingRevision)
                return@launch
            } catch (_: Exception) {
                resolveFailed(id, tuneRevision, PlaybackFailure.UNAVAILABLE, null)
                return@launch
            } finally {
                NativePlaybackLog.duration(
                    NativePlaybackTiming.RESOLUTION,
                    System.nanoTime() / 1_000_000L - resolveStartedAt,
                )
            }
            if (id != tuneId) return@launch

            // Only an actual access-credential attempt spends this budget, even if it failed
            // transiently and the still-valid access token resolved the stream. An SSO-only renewal
            // can advance the session revision without consuming the one later access recovery.
            if (resolution.authRefreshAttempted) recoveryUsed = true

            // Apply only while the exact generation that produced this stream is still live. A
            // switch, logout or external reauthentication between resolution and apply closes the
            // tune instead of playing a stream for a superseded session.
            val live = try {
                tunes.currentSession()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            }
            if (id != tuneId) return@launch
            if (live == null || live.provider != openProvider || live.revision != resolution.revision) {
                dismissIfCurrent(id)
                return@launch
            }

            // End the tuning phase first, then compare the current StateFlow snapshot synchronously
            // against the exact generation that produced this stream. A same-provider revision
            // published between the suspending read above and this point is dropped by
            // observeSessions() while tuning is true, and StateFlow never re-emits it, so only this
            // direct check can catch that skipped emission before the stream is prepared.
            tuning = false
            val current = tunes.sessions.value
            if (current.activeProvider != openProvider || current.revision != resolution.revision) {
                dismissIfCurrent(id)
                return@launch
            }
            if (id != tuneId) return@launch

            appliedRevision = resolution.revision
            screenRevision = resolution.revision
            prepared = true
            renewableMediaPrepared = resolution.playback.renewMediaUrlOnDenial
            val notify: (NativePlayerEvent) -> Unit = { event -> onEngineEvent(id, event) }
            val rollingDash = openProvider == ProviderId.JIOTV ||
                (openProvider == ProviderId.JIOTV_PLUS && tunes.allowsAuthRefresh)
            if (rollingDash && resolution.playback.protocol == PlaybackProtocol.DASH &&
                resolution.playback.renewMediaUrlOnDenial && resolution.playback.manifestUrl.isHttps
            ) {
                val revision = resolution.revision
                fun active(): Boolean = id == tuneId && prepared && tunes.sessions.value.let {
                    it.activeProvider == openProvider && it.revision == revision
                }
                engine.prepareRollingDash(resolution.playback, renew = renew@{
                    if (!active()) return@renew null
                    val refreshed = try {
                        tunes.resolve(openProvider, revision, channel.id, recoverAuth = false, renewMediaUrl = true)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: PlaybackResolutionException) {
                        if (active() && failure.producingRevision == revision) {
                            when (failure.reason) {
                                PlaybackFailure.CHANNEL_DENIED -> _state.value?.let {
                                    enterFailure(it, failureFor(PlaybackFailure.CHANNEL_DENIED))
                                }
                                PlaybackFailure.UNAUTHORIZED -> {
                                    // A speculative TV+ request must not tear down a working stream.
                                    // An actual media refusal still runs the bounded recovery above.
                                    if (openProvider == ProviderId.JIOTV_PLUS) return@renew null
                                    if (tunes.allowsAuthRefresh && !recoveryUsed) {
                                        recoveryUsed = true
                                        startTune(index, recoverAuth = true, expectedRevision = revision)
                                    } else {
                                        _state.value?.let { enterFailure(it, failureFor(PlaybackFailure.UNAUTHORIZED)) }
                                    }
                                }
                                else -> Unit
                            }
                        }
                        return@renew null
                    } catch (_: Exception) {
                        return@renew null // transient: do not discard a buffer which is still playing
                    }
                    refreshed.playback.takeIf { active() && refreshed.revision == revision }
                }, onEvent = notify)
            } else {
                engine.prepare(resolution.playback, notify)
            }
            // prepare starts the player unconditionally. A tune paused by the user or by the
            // platform (noisy route) — including an auth recovery started from that pause — must not
            // begin audible playback before a Play press; the visible phase can still be CONNECTING
            // while recovery resolves.
            if (pausedByUser || pausedExternally) engine.pause()
        }
    }

    private suspend fun resolveFailed(
        id: Long,
        startedRevision: Long,
        reason: PlaybackFailure,
        producingRevision: Long?,
    ) {
        if (id != tuneId) return
        // A resolver-permitted refresh may have advanced the generation past the snapshot this
        // tune started from; the exception then names the exact generation that produced the
        // retry's failure. With no such attribution, only the starting snapshot is acceptable.
        val expectedRevision = producingRevision ?: startedRevision
        val live = try {
            tunes.currentSession()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
        if (id != tuneId) return
        if (live == null || live.provider != provider || live.revision != expectedRevision) {
            // The session moved on while the provider was answering: that is a switch, logout or
            // external reauthentication, not a retryable stream failure.
            dismissIfCurrent(id)
            return
        }
        // As on the apply path, leave the tuning phase before the final check, then read the current
        // snapshot synchronously. A same-provider revision that landed after the suspending read
        // was dropped by observeSessions() while tuning was true; showing a retry panel for the
        // superseded generation would let the viewer retune a session that no longer exists.
        tuning = false
        val current = tunes.sessions.value
        if (current.activeProvider != provider || current.revision != expectedRevision) {
            dismissIfCurrent(id)
            return
        }
        if (id != tuneId) return
        screenRevision = expectedRevision
        failedRevision = expectedRevision
        prepared = false
        engine.clear()
        _state.value = _state.value?.copy(
            phase = NativeLivePhase.FAILED,
            failure = failureFor(reason),
        )
    }

    private fun onEngineEvent(id: Long, event: NativePlayerEvent) {
        if (id != tuneId || !prepared) return
        val current = _state.value ?: return
        when (event) {
            NativePlayerEvent.Ready -> {
                if (pausedByUser || pausedExternally) {
                    // A paused tune's prepare still sets playWhenReady; pause again here so a
                    // synchronously delivered Ready cannot start audio before a Play press. This
                    // also covers a platform pause that arrived while the tune was CONNECTING.
                    engine.pause()
                    _state.value = current.copy(phase = NativeLivePhase.PAUSED)
                } else {
                    _state.value = current.copy(phase = NativeLivePhase.PLAYING)
                }
            }

            NativePlayerEvent.PausedExternally -> {
                // Remember the platform pause so a later Ready (or a re-prepare) stays paused, and
                // show PAUSED when the controls were claiming playback. Nothing is shown while the
                // tune is CONNECTING: Ready will land in PAUSED on its own. FAILED has no engine.
                pausedExternally = true
                if (current.phase == NativeLivePhase.PLAYING) {
                    _state.value = current.copy(phase = NativeLivePhase.PAUSED)
                }
            }

            NativePlayerEvent.Ended -> {
                // A live item has no next item to advance to. Treat the end as a retryable failure
                // so the panel offers Retry instead of a PLAYING phase with no action.
                if (current.phase != NativeLivePhase.FAILED) {
                    enterFailure(current, NativeLiveFailure.UNAVAILABLE)
                }
            }

            NativePlayerEvent.SteadyPlayback -> mediaRenewalUsed = false

            NativePlayerEvent.PlaylistRefused -> renewMedia(current)

            is NativePlayerEvent.Failed -> {
                // Also handle Media3's ordinary terminal error here. Even if it races the playlist
                // callback, a signed media URL denial must not rotate the login on its own.
                // After playback starts, an exhausted network load or a lost live window
                // can also be repaired by resolving at the live edge. Share the same budget.
                val interrupted = current.phase == NativeLivePhase.PLAYING &&
                    when (event.reason) {
                        NativePlaybackErrorReason.NETWORK, NativePlaybackErrorReason.LIVE_WINDOW,
                        NativePlaybackErrorReason.STALLED -> true
                        NativePlaybackErrorReason.HTTP -> event.httpStatus == 404
                        else -> false
                    }
                if (renewableMediaPrepared && (event.reason == NativePlaybackErrorReason.AUTH || interrupted)) {
                    renewMedia(current)
                    return
                }
                // iptv-org is accountless: a public feed's 401/403 (usually geo-blocking) is a
                // stream problem, not a reason to offer a provider sign-in that cannot exist.
                if (event.reason == NativePlaybackErrorReason.AUTH &&
                    tunes.allowsAuthRefresh && !recoveryUsed &&
                    provider != ProviderId.IPTV_ORG
                ) {
                    // Exactly one media 401/403 recovery per tune. The resolver performs the bounded
                    // provider refresh; a second denial falls through to the failure panel.
                    recoveryUsed = true
                    startTune(index, recoverAuth = true, expectedRevision = screenRevision)
                } else {
                    enterFailure(
                        current,
                        when (event.reason) {
                            NativePlaybackErrorReason.AUTH ->
                                failureFor(PlaybackFailure.UNAUTHORIZED)
                            NativePlaybackErrorReason.UNSUPPORTED -> NativeLiveFailure.UNSUPPORTED
                            else -> NativeLiveFailure.UNAVAILABLE
                        },
                    )
                }
            }
        }
    }

    private fun renewMedia(current: NativeLivePlayerState) {
        if (renewableMediaPrepared && !mediaRenewalUsed) {
            mediaRenewalUsed = true
            startTune(index, recoverAuth = false, expectedRevision = screenRevision, renewMediaUrl = true)
        } else {
            // Repeated media failures are not evidence of a rejected account.
            enterFailure(current, NativeLiveFailure.UNAVAILABLE)
        }
    }

    /**
     * Ends the current tune on a retryable panel. The screen is pinned to the generation that was
     * visible when the failure arrived, so a later external login still dismisses it while Retry
     * retunes exactly that generation.
     */
    private fun enterFailure(current: NativeLivePlayerState, failure: NativeLiveFailure) {
        tuning = false
        prepared = false
        renewableMediaPrepared = false
        val expected = appliedRevision ?: screenRevision
        if (expected != null) {
            screenRevision = expected
            failedRevision = expected
        }
        engine.clear()
        _state.value = current.copy(phase = NativeLivePhase.FAILED, failure = failure)
    }

    private fun step(delta: Int) {
        // Closed or not-yet-open controllers have no screen to advance: prepare is a no-op once the
        // engine is released, and resurrecting a CONNECTING state would strand a dead controller.
        if (_closed.value || _state.value == null) return
        if (channels.size <= 1) return
        startChannel((index + delta + channels.size) % channels.size)
    }

    private fun startChannel(next: Int) {
        recoveryUsed = false
        mediaRenewalUsed = false
        pausedByUser = false
        pausedExternally = false
        resumeAfterBackground = false
        startTune(next, recoverAuth = false, expectedRevision = screenRevision)
    }

    private fun dismissIfCurrent(id: Long) {
        if (id != tuneId) return
        dismiss()
    }

    private fun dismiss() {
        // The observer and a background reconciliation can both decide to dismiss the same screen;
        // the first one wins so the player is released exactly once.
        if (_closed.value) return
        observerJob?.cancel()
        observerJob = null
        tuneJob?.cancel()
        tuneJob = null
        tuneId++
        tuning = false
        prepared = false
        appliedRevision = null
        screenRevision = null
        failedRevision = null
        resumeAfterBackground = false
        engine.clear()
        engine.release()
        _state.value = null
        _closed.value = true
    }

    private fun failureFor(reason: PlaybackFailure): NativeLiveFailure = when (reason) {
        // The public iptv-org provider has no account or token to re-authenticate, so a denial is
        // reported as the retryable stream failure it is rather than a sign-in prompt.
        PlaybackFailure.UNAUTHORIZED ->
            if (provider == ProviderId.IPTV_ORG) {
                NativeLiveFailure.UNAVAILABLE
            } else {
                NativeLiveFailure.UNAUTHORIZED
            }
        PlaybackFailure.CHANNEL_DENIED -> NativeLiveFailure.CHANNEL_DENIED
        PlaybackFailure.UNSUPPORTED -> NativeLiveFailure.UNSUPPORTED
        PlaybackFailure.UNAVAILABLE -> NativeLiveFailure.UNAVAILABLE
    }
}
