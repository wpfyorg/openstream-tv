package tv.own.owntv.providers.playback

import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import tv.own.owntv.providers.ActiveProviderSession
import tv.own.owntv.providers.ProviderId
import tv.own.owntv.providers.ProviderSession
import tv.own.owntv.providers.ProviderSessionManager

/**
 * Resolves native playback for whichever provider is active, and owns the one bounded auth retry a
 * provider stream may need.
 *
 * Every call starts from a [ProviderSessionManager.activeProviderSession] snapshot, so the
 * provider, session and generation the caller passed are checked together. Provider I/O and parsing
 * run on [ioDispatcher], never on the caller's UI dispatcher, and outside the manager's lock. Before
 * a result is returned it is checked again against the live active session, so a switch,
 * reauthentication or logout during the request discards the result instead of handing the player a
 * stream for a superseded session. The returned [ResolvedNativePlayback.revision] is exactly the
 * generation that produced the playback; a fresh generation always wins, including A -> B -> A,
 * where the provider id comes back unchanged.
 *
 * A due JioTV/JioTV+ access token can be renewed before a new authorized tune. Otherwise on a
 * resolver denial ([PlaybackFailure.UNAUTHORIZED]) or an already observed media denial
 * (`recoverAuth`), the resolver attempts one access refresh and one retry. JioTV's proactive
 * SSO-only renewal leaves that access recovery available if the playback API explicitly denies it.
 * Refreshes are serialized per provider so two concurrent replays cannot rotate a single-use token:
 * the first caller persists the new session under compare-and-replace and records the exact
 * refresh, and a later caller reuses that recorded session only for the same failed generation. An
 * external reauthentication, import or provider switch is a different login and is rejected rather
 * than silently retuned. If the provider has no refresh flow, or its credentials do not permit one,
 * the stored session stays present and the caller receives a sanitized
 * [PlaybackFailure.UNAUTHORIZED]. A refresh transport/parse failure or a local write refusal is
 * reported as [PlaybackFailure.UNAVAILABLE] instead, so a provider outage or a failed save is
 * retryable rather than shown as a sign-in failure. Once a refresh request has started, the rotation
 * and its compare-and-replace run together under [NonCancellable]: a cancelled tune must not drop a
 * single-use token the provider already rotated, and the request itself stays bounded by
 * [tv.own.owntv.providers.catalog.CatalogHttp]'s deadline.
 */
internal class NativePlaybackResolver(
    private val manager: ProviderSessionManager,
    sources: List<ProviderPlaybackSource>,
    /** Runs provider resolution, refresh and parsing off the caller's dispatcher. */
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val nowMillis: () -> Long = System::currentTimeMillis,
) {

    /**
     * The last refresh this resolver itself committed, keyed by the failed generation it started
     * from. It is written only while holding that provider's refresh lock and only after the
     * compare-and-replace succeeded; [refreshed] carries the exact committed revision and session
     * together, so an external login can never be mistaken for that refresh.
     */
    private data class RecordedRefresh(
        val failedRevision: Long,
        val failedSession: ProviderSession,
        val refreshed: ActiveProviderSession,
        val attemptedAccessRefresh: Boolean,
    )

    /**
     * One provider's rotation gate: the lock that serializes refresh calls and the bounded exact
     * ancestry this resolver committed most recently. [recorded] is written under that provider's
     * mutex and only after compare-and-replace succeeds, so the mutex is also the publication
     * barrier. Two receipts are retained because one resolution may commit an SSO rotation followed
     * by its single access-token recovery; older ancestry is deliberately forgotten.
     */
    private class RefreshGate {
        val mutex = Mutex()
        val recorded = ArrayDeque<RecordedRefresh>()
    }

    private val sources: Map<ProviderId, ProviderPlaybackSource> = sources.associateBy { it.provider }

    private companion object {
        /** SSO renewal and one access-token recovery are the maximum contiguous chain. */
        const val MAX_RECORDED_REFRESHES = 2
    }

    private val refreshGates: Map<ProviderId, RefreshGate> =
        sources.map { it.provider }.distinct().associateWith { RefreshGate() }

    /** Whether a compiled source can resolve playback for [provider]. */
    fun supports(provider: ProviderId?): Boolean = provider != null && provider in sources

    /**
     * The exact live revision when it is the refresh this resolver itself committed from
     * [failedRevision], or null when the live session is a switch, logout, external
     * reauthentication or any other generation.
     *
     * A tune can be cancelled after [refreshForRetry] commits R -> R+1 but before its retry
     * returns, leaving the controller holding R. This is how it recognises that R+1 is still its
     * own continuation rather than a foreign login. The provider gate's mutex is the publication
     * barrier: a refresh holds it across its compare-and-replace and the recording of the exact
     * committed revision, so this read waits for that commit and can only ever match the final
     * recorded revision and session. A switch, logout, external reauthentication or a later
     * refresh advances the live revision past that record and is rejected.
     */
    suspend fun committedRefreshRevision(provider: ProviderId, failedRevision: Long): Long? {
        val gate = refreshGates[provider] ?: return null
        return gate.mutex.withLock {
            val live = manager.activeProviderSession() ?: return@withLock null
            if (live.provider != provider) return@withLock null

            // Follow only exact contiguous edges. A receipt is usable only when its predecessor
            // revision and full session match the current cursor, and the complete chain ends at
            // the exact live snapshot. This lets a cancelled tune pinned at R1 adopt R3 after
            // resolver-owned R1→R2→R3 rotations without accepting a foreign login or a stale
            // revision that happens to reuse credentials.
            val receipts = gate.recorded.toList()
            val first = receipts.indexOfFirst { it.failedRevision == failedRevision }
            if (first < 0) return@withLock null
            var revision = failedRevision
            var session = receipts[first].failedSession
            for (receipt in receipts.drop(first)) {
                if (receipt.failedRevision != revision || receipt.failedSession != session) return@withLock null
                revision = receipt.refreshed.revision
                session = receipt.refreshed.session
                if (revision == live.revision && session == live.session) {
                    return@withLock live.revision
                }
            }
            null
        }
    }

    /**
     * Resolves [channelId] for [provider] only while [revision] still identifies the live active
     * session, returning the stream with the exact generation that produced it. With [recoverAuth],
     * the caller has already observed a media denial (for example a 401/403 from the manifest or a
     * segment), so the session is refreshed before the single resolve instead of replaying the
     * denied manifest. For media-URL renewal, [allowAuthRefresh] is false: ask the playback API
     * once on the same session and let its own refusal, not a CDN refusal, justify login recovery.
     *
     * Throws [PlaybackResolutionException] and never lets a provider URL, header or credential
     * leave this boundary. Runs entirely on [ioDispatcher].
     */
    suspend fun resolve(
        provider: ProviderId,
        revision: Long,
        channelId: String,
        recoverAuth: Boolean = false,
        allowAuthRefresh: Boolean = true,
    ): ResolvedNativePlayback = withContext(ioDispatcher) {
        val source = sources[provider]
            ?: throw PlaybackResolutionException(PlaybackFailure.UNSUPPORTED)
        val requested = activeSession(provider, revision)
            ?: throw PlaybackResolutionException(PlaybackFailure.UNAVAILABLE)

        if (!allowAuthRefresh) return@withContext resolveOnce(source, requested, channelId)
        if (recoverAuth) {
            return@withContext resolveAfterRefresh(source, refreshForRetryConfirmed(source, requested), channelId)
        }
        val now = nowMillis()
        if (providerRenewalDue(requested.session, now)) {
            // A due access rotation spends the same budget as reactive access recovery. JioTV
            // can instead renew only SSO, so it has not yet tried to replace the access token.
            val (usable, attemptedAccess) = try {
                val refresh = refreshForRetryConfirmed(source, requested, dueAt = now)
                // A concurrent tune may have committed a different permitted kind of rotation.
                // Honor the kind the refresh gate actually recorded for this predecessor.
                refresh.refreshed to refresh.attemptedAccessRefresh
            } catch (failure: PlaybackResolutionException) {
                if (failure.reason != PlaybackFailure.UNAVAILABLE && failure.reason != PlaybackFailure.UNAUTHORIZED ||
                    requested.session.isExpiredAt(nowMillis()) ||
                    activeSession(provider, revision)?.session != requested.session
                ) throw failure
                // Failure to refresh is not a playback denial. Try the still-valid access token.
                requested to failure.authRefreshAttempted
            }
            val resolved = try {
                resolveOnce(source, usable, channelId)
            } catch (failure: PlaybackResolutionException) {
                if (attemptedAccess || failure.reason != PlaybackFailure.UNAUTHORIZED ||
                    failure.producingRevision != usable.revision
                ) {
                    throw failure.afterAccessRefresh(attemptedAccess)
                }
                // A confirmed access denial after an SSO-only attempt can spend the remaining
                // one-access-refresh budget. Never retry an unattributed or second denial here.
                return@withContext resolveAfterRefresh(source, refreshForRetryConfirmed(source, usable), channelId)
            }
            return@withContext resolved.copy(authRefreshAttempted = attemptedAccess)
        }

        try {
            resolveOnce(source, requested, channelId)
        } catch (failure: PlaybackResolutionException) {
            if (failure.reason != PlaybackFailure.UNAUTHORIZED) throw failure
            // Exactly one retry: a second denial propagates from resolveOnce.
            resolveAfterRefresh(source, refreshForRetryConfirmed(source, requested), channelId)
        }
    }

    private suspend fun resolveAfterRefresh(
        source: ProviderPlaybackSource,
        refresh: RecordedRefresh,
        channelId: String,
    ): ResolvedNativePlayback = try {
        resolveOnce(source, refresh.refreshed, channelId).copy(authRefreshAttempted = refresh.attemptedAccessRefresh)
    } catch (failure: PlaybackResolutionException) {
        throw failure.afterAccessRefresh(refresh.attemptedAccessRefresh)
    }

    private fun PlaybackResolutionException.afterAccessRefresh(attempted: Boolean) =
        if (attempted && !authRefreshAttempted) PlaybackResolutionException(reason, producingRevision, true) else this

    /** The live snapshot for [provider]/[revision], or null when either has moved on. */
    private suspend fun activeSession(provider: ProviderId, revision: Long): ActiveProviderSession? {
        val active = manager.activeProviderSession() ?: return null
        if (active.provider != provider || active.revision != revision) return null
        return active
    }

    /**
     * Performs one provider resolve and discards its result unless the exact session that produced
     * it is still the live active session afterwards.
     */
    private suspend fun resolveOnce(
        source: ProviderPlaybackSource,
        active: ActiveProviderSession,
        channelId: String,
    ): ResolvedNativePlayback {
        // Re-check immediately before provider I/O as well as after it: a session that moved on
        // while the caller was queued must not start a request at all.
        if (activeSession(active.provider, active.revision)?.session != active.session) {
            throw PlaybackResolutionException(PlaybackFailure.UNAVAILABLE)
        }

        val playback = try {
            source.resolve(active.session, channelId)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: PlaybackResolutionException) {
            throw confirmedFailure(active, failure.reason)
        } catch (_: Exception) {
            // A transport, HTTP or parse failure may carry a signed URL, header or credential in
            // its message. Reduce it to a fixed reason rather than forwarding it.
            throw confirmedFailure(active, PlaybackFailure.UNAVAILABLE)
        }

        val live = manager.activeProviderSession()
        if (live == null ||
            live.provider != active.provider ||
            live.revision != active.revision ||
            live.session != active.session
        ) {
            // A switch, reauthentication or logout landed while the provider was answering. The
            // result belongs to a superseded session, so it is discarded even if it arrived
            // successfully.
            throw PlaybackResolutionException(PlaybackFailure.UNAVAILABLE)
        }
        return ResolvedNativePlayback(playback = playback, revision = active.revision)
    }

    /**
     * Attributes a provider failure to [active]'s generation only after re-confirming that this
     * exact session is still live. A failure whose session moved on (switch, logout or external
     * reauthentication) has no producing revision. Keep an authorization denial eligible for the
     * refresh gate, which can reuse a rotation recorded for this exact snapshot and rejects any
     * unrelated session change.
     */
    private suspend fun confirmedFailure(
        active: ActiveProviderSession,
        reason: PlaybackFailure,
    ): PlaybackResolutionException {
        val live = activeSession(active.provider, active.revision)
        if (live?.session != active.session) {
            val staleReason = if (reason == PlaybackFailure.UNAUTHORIZED) reason else PlaybackFailure.UNAVAILABLE
            return PlaybackResolutionException(staleReason)
        }
        return PlaybackResolutionException(reason, producingRevision = active.revision)
    }

    /** JioTV's due path handles only SSO when access is not itself due. */
    private fun attemptsAccessRefresh(session: ProviderSession, dueAt: Long?): Boolean =
        dueAt == null || session.provider != ProviderId.JIOTV || providerAccessRenewalDue(session, dueAt)

    /**
     * Runs one auth step and attributes a failed attempt only if its exact input session is still
     * active. This is especially important after an SSO-only rotation: a subsequent access refresh
     * refusal belongs to that committed SSO revision, but never to a foreign login or provider.
     */
    private suspend fun refreshForRetryConfirmed(
        source: ProviderPlaybackSource,
        failed: ActiveProviderSession,
        dueAt: Long? = null,
    ): RecordedRefresh = try {
        refreshForRetry(source, failed, dueAt)
    } catch (failure: PlaybackResolutionException) {
        val live = activeSession(failed.provider, failed.revision)
        throw PlaybackResolutionException(
            reason = failure.reason,
            producingRevision = failed.revision.takeIf { live?.session == failed.session },
            authRefreshAttempted = failure.authRefreshAttempted,
        )
    }

    /**
     * Produces the session for one auth step. Rotate or reuse only a refresh tied to the exact
     * active predecessor, and record whether that rotation spent the access recovery budget.
     */
    private suspend fun refreshForRetry(
        source: ProviderPlaybackSource,
        failed: ActiveProviderSession,
        dueAt: Long? = null,
    ): RecordedRefresh {
        val gate = refreshGates.getValue(source.provider)
        return gate.mutex.withLock {
            val live = manager.activeProviderSession()
                ?: throw PlaybackResolutionException(PlaybackFailure.UNAVAILABLE)
            if (live.provider != source.provider) {
                throw PlaybackResolutionException(PlaybackFailure.UNAVAILABLE)
            }
            if (live.session != failed.session) {
                // A newer session already exists. Reuse it only when this resolver recorded it as
                // the successful refresh of the caller's exact failed generation. An external
                // reauthentication, an import or an A -> B -> A return is a different login and must
                // reject rather than retune a stream the player no longer owns.
                val recorded = gate.recorded.lastOrNull { receipt ->
                    receipt.failedRevision == failed.revision &&
                        receipt.failedSession == failed.session &&
                        receipt.refreshed.provider == live.provider &&
                        receipt.refreshed.revision == live.revision &&
                        receipt.refreshed.session == live.session
                }
                if (recorded != null) return@withLock recorded
                throw PlaybackResolutionException(PlaybackFailure.UNAVAILABLE)
            }
            if (live.revision != failed.revision) {
                // A -> B -> A came back with the same credentials but a newer generation. The
                // denied playback belongs to the old session; do not revive it.
                throw PlaybackResolutionException(PlaybackFailure.UNAVAILABLE)
            }

            // A cancelled tune must not be able to drop a refresh response the provider has
            // already issued. JioTV and JioTV+ refresh tokens are single-use and rotate on every
            // call, so a discarded response leaves the stored session holding a token the server
            // has already retired; the next tune that needs a refresh then fails and the user must
            // sign in again. Once the rotation starts, the provider call and its
            // compare-and-replace + record therefore run together under NonCancellable. Each
            // request is still bounded: CatalogHttp enforces a request deadline (20 s) and its own
            // timeout, so this window cannot outlive one refresh. Cancellation before the rotation
            // starts is still preserved, because the check below runs on the caller's job first.
            coroutineContext.ensureActive()
            val attemptedAccess = attemptsAccessRefresh(live.session, dueAt)
            val refreshedActive = withContext(NonCancellable) {
                val refreshed = try {
                    if (dueAt != null) source.refreshDue(live.session, dueAt) else source.refresh(live.session)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: PlaybackResolutionException) {
                    throw PlaybackResolutionException(failure.reason, authRefreshAttempted = attemptedAccess)
                } catch (_: Exception) {
                    // A transport or parse failure is not a confirmed credential rejection: report
                    // it as unavailable so the panel offers a retry rather than a sign-in prompt.
                    // Provider messages are never forwarded.
                    throw PlaybackResolutionException(PlaybackFailure.UNAVAILABLE, authRefreshAttempted = attemptedAccess)
                }

                // Null means the provider cannot refresh (no flow, or the stored credentials do
                // not permit it). Leave the session exactly as it is and report the denial
                // sanitized.
                if (refreshed == null ||
                    refreshed == live.session ||
                    refreshed.provider != source.provider
                ) {
                    throw PlaybackResolutionException(PlaybackFailure.UNAUTHORIZED, authRefreshAttempted = attemptedAccess)
                }

                // The provider has already rotated a token, so this commit and its record must not
                // be torn by cancellation: otherwise a persisted generation could exist without the
                // record that proves it belongs to this tune. The tail runs under this provider's
                // gate mutex, so committedRefreshRevision either blocks here or sees the exact
                // committed revision, never an intermediate publication.
                val committed = manager.replaceActiveSessionIfCurrent(
                    provider = source.provider,
                    revision = live.revision,
                    expected = live.session,
                    replacement = refreshed,
                )
                if (committed == null) {
                    // The compare-and-replace lost to a session that committed while the provider
                    // was refreshing. That is a different login, not this resolver's rotation, so
                    // no record may describe it. The previously recorded refresh, if any, is left
                    // untouched: it still truthfully names the generation an earlier commit
                    // produced, and a tune cancelled after that commit is still pinned to it. Only
                    // a successful commit below may replace the record.
                    null
                } else {
                    // A genuine replacement advanced the manager's revision. Record exactly that
                    // refresh and validate the retry against it, so the same playback continues
                    // across this one permitted rotation without accepting a different login.
                    val active = ActiveProviderSession(
                        provider = source.provider,
                        revision = committed.revision,
                        session = refreshed,
                    )
                    RecordedRefresh(
                        failedRevision = failed.revision,
                        failedSession = failed.session,
                        refreshed = active,
                        attemptedAccessRefresh = attemptedAccess,
                    ).also {
                        gate.recorded.addLast(it)
                        while (gate.recorded.size > MAX_RECORDED_REFRESHES) gate.recorded.removeFirst()
                    }
                }
            }
            // A lost compare-and-replace did not record the provider's replacement. Treat a
            // local refusal or foreign login as unavailable, never as a credential denial.
            refreshedActive ?: throw PlaybackResolutionException(
                PlaybackFailure.UNAVAILABLE,
                authRefreshAttempted = attemptedAccess,
            )
        }
    }
}
