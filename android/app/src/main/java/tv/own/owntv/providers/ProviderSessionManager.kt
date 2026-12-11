package tv.own.owntv.providers

import android.content.Context
import java.io.File
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * What the Provider Manager and the UI observe: the active provider, the authenticated providers
 * (credential-free), the in-memory pending logins, and the outcome of the last restore or
 * failed-write reconciliation if the persisted store could not be read. Credentials live only
 * behind [ProviderSessionManager.session].
 */
data class ProviderSessionState(
    val activeProvider: ProviderId? = null,
    val authenticated: List<ProviderSessionSummary> = emptyList(),
    val pendingLogins: Map<ProviderId, PendingProviderLogin> = emptyMap(),
    val restoreFailure: SessionReadFailure? = null,
    /**
     * A monotonically increasing generation for the active identity. It changes on an actual
     * switch, reauthentication, or logout of the active provider — never for a pending-login edit
     * or an inactive provider's change — so a consumer can discard work started for an older
     * active session even when the provider id comes back to the same value (A -> B -> A).
     */
    val revision: Long = 0,
)

/**
 * The active provider, its generation and its full session read under one lock. Callers that need
 * to start provider work use this instead of reading [ProviderSessionState.activeProvider] and then
 * [ProviderSessionManager.session] separately, so a switch cannot slip between the two reads.
 */
data class ActiveProviderSession(
    val provider: ProviderId,
    val revision: Long,
    val session: ProviderSession,
) {
    override fun toString(): String =
        "ActiveProviderSession(provider=$provider, revision=$revision, session=$session)"
}

/** One repository-confirmed session view for transfer discovery, export, or occupancy checks. */
internal sealed interface ProviderTransferSessionRead {
    data class Loaded(val sessions: Map<ProviderId, ProviderSession>) : ProviderTransferSessionRead

    data class Unreadable(val failure: SessionReadFailure) : ProviderTransferSessionRead
}

enum class ProviderSessionMutationFailure {
    /** No session is stored for the provider the mutation targets. */
    NO_SESSION,

    /** The store refused the write; memory and disk were left as they were. */
    WRITE_FAILED,

    /** The pending login was cancelled, logged out, or superseded by a newer flow. */
    STALE_LOGIN,

    /** The provider requires an account choice and the pending flow's selection does not match. */
    ACCOUNT_MISMATCH,

    /** An import file was empty, duplicated a provider, or carried no applicable session. */
    INVALID_SESSION,

    /** A session already exists and the caller did not explicitly ask to replace it. */
    EXISTING_SESSION,

    /** An imported session expired between preview and the atomic store write. */
    EXPIRED_SESSION,

    /** The transfer clock is before the Unix epoch and cannot safely validate expiry. */
    INVALID_CLOCK,
}

/** The outcome of a session mutation. Memory changes only after the store accepted the write. */
sealed interface ProviderSessionMutation {
    data class Applied(val state: ProviderSessionState) : ProviderSessionMutation

    data class Rejected(
        val failure: ProviderSessionMutationFailure,
        val writeFailure: SessionWriteFailure? = null,
    ) : ProviderSessionMutation
}

/**
 * The shared provider session boundary: one manager holding every provider's session separately,
 * at most one active provider, and the pending-login flows that lead to sessions.
 *
 * Consistency rules, all under one lock and one atomic store:
 * - a mutation persists first; after a refused write, memory is reconciled from store read-back when
 *   possible, but an unreadable read leaves commit status unconfirmed;
 * - after a failed write, the manager reads the store back and reconciles memory when the read is
 *   conclusive; an unreadable read cannot confirm whether the attempted snapshot committed;
 * - logging out the active provider leaves no active provider (there is no implicit fallback);
 * - pending logins are memory-only and are cleared when their provider authenticates or logs out.
 *
 * This class performs no provider network I/O: adapters authenticate with the provider, then the
 * UI orchestration commits the result through [completeLogin] (which verifies the pending flow)
 * or, for import/refresh, [storeSession]. Adapters never mutate the manager directly.
 */
class ProviderSessionManager(
    private val repository: ProviderSessionRepository,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {

    private val mutex = Mutex()
    private var loaded = false
    private var snapshot = ProviderSessionSnapshot()
    private var restoreFailure: SessionReadFailure? = null
    private val pendingLogins = HashMap<ProviderId, PendingProviderLogin>()
    private var nextFlowId = 1L
    private var revision = 0L

    private val _state = MutableStateFlow(ProviderSessionState())
    val state: StateFlow<ProviderSessionState> = _state.asStateFlow()

    /** Loads the persisted snapshot; transient read failures are retried on later calls. */
    suspend fun restore(): ProviderSessionState = withContext(ioDispatcher) {
        mutex.withLock {
            ensureLoadedLocked()
            currentStateLocked()
        }
    }

    suspend fun activeProvider(): ProviderId? = readLocked { snapshot.activeProvider }

    suspend fun authenticatedProviders(): List<ProviderId> =
        readLocked { snapshot.sessions.keys.sortedBy { it.ordinal } }

    /** The full session, credentials included; adapters only. */
    suspend fun session(provider: ProviderId): ProviderSession? =
        readLocked { snapshot.sessions[provider] }

    /**
     * Reads a fresh, coherent repository snapshot for a transfer operation. Unlike ordinary
     * session reads, this never treats an unreadable store as an empty store or uses a stale
     * snapshot to decide transfer occupancy. The read and in-memory reconciliation are serialized
     * with all manager operations.
     */
    internal suspend fun readSessionsForTransfer(providers: Set<ProviderId>): ProviderTransferSessionRead =
        withContext(ioDispatcher) {
            mutex.withLock {
                when (val read = loadRepositoryLocked()) {
                    is ProviderSessionRead.Loaded -> ProviderTransferSessionRead.Loaded(
                        read.snapshot.sessions.filterKeys { it in providers },
                    )
                    ProviderSessionRead.Empty -> ProviderTransferSessionRead.Loaded(emptyMap())
                    is ProviderSessionRead.Unreadable -> ProviderTransferSessionRead.Unreadable(read.failure)
                }
            }
        }

    /**
     * The active provider and its session, with the matching generation, read atomically. A caller
     * that compares [ActiveProviderSession.revision] with [ProviderSessionState.revision] knows
     * whether work started from this snapshot still belongs to the live active session.
     */
    suspend fun activeProviderSession(): ActiveProviderSession? = readLocked {
        val provider = snapshot.activeProvider ?: return@readLocked null
        val session = snapshot.sessions[provider] ?: return@readLocked null
        ActiveProviderSession(provider = provider, revision = revision, session = session)
    }

    /**
     * Runs [publish] only while [provider]/[revision] still identify the active session, holding
     * the same lock as every session mutation. Because a switch, reauthentication or logout must
     * take that lock to commit, a result that passed this check can never be published after a
     * newer session committed — not even in the window before a state collector has observed the
     * new generation. The check and the callback are pure memory work on the caller's dispatcher:
     * no store read, provider I/O or network happens here, and [publish] must not suspend.
     */
    internal suspend fun publishIfActiveSession(
        provider: ProviderId,
        revision: Long,
        publish: () -> Unit,
    ) {
        mutex.withLock {
            if (snapshot.activeProvider == provider && this.revision == revision) publish()
        }
    }

    /**
     * Compare-and-replace for the active provider's session. The write happens only while
     * [provider]/[revision] still identify the active session and its stored session is exactly
     * [expected]; any switch, reauthentication, logout or earlier refresh that committed in the
     * meantime makes this return null and writes nothing. Returns the published state on success —
     * a genuine replacement advances [ProviderSessionState.revision] — so a conditional token
     * refresh cannot overwrite a newer session or move the active provider.
     *
     * [replacement] must belong to [provider]. This method performs no provider I/O; the caller
     * does that before asking, outside the manager's lock.
     */
    suspend fun replaceActiveSessionIfCurrent(
        provider: ProviderId,
        revision: Long,
        expected: ProviderSession,
        replacement: ProviderSession,
    ): ProviderSessionState? = withContext(ioDispatcher) {
        require(expected.provider == provider) { "expected session must belong to the provider" }
        require(replacement.provider == provider) { "replacement session must belong to the provider" }
        mutex.withLock {
            ensureLoadedLocked()
            if (unresolvedReadRejectionLocked() != null) return@withLock null
            if (snapshot.activeProvider != provider ||
                this@ProviderSessionManager.revision != revision
            ) {
                return@withLock null
            }
            if (snapshot.sessions[provider] != expected) return@withLock null
            val next = ProviderSessionSnapshot(
                activeProvider = provider,
                sessions = snapshot.sessions + (provider to replacement),
            )
            when (val mutation = applyMutationLocked(next) { }) {
                is ProviderSessionMutation.Applied -> mutation.state
                is ProviderSessionMutation.Rejected -> null
            }
        }
    }

    /**
     * The intentional store/update API for import and later conditional refresh. It does not
     * consume a pending login: live login completion must use [completeLogin], which verifies the
     * flow and its account choice under the same lock as the persistent write.
     */
    suspend fun storeSession(session: ProviderSession, makeActive: Boolean = false): ProviderSessionMutation =
        withContext(ioDispatcher) {
            mutex.withLock {
                ensureLoadedLocked()
                unresolvedReadRejectionLocked()?.let { return@withLock it }
                val nextActive = if (makeActive) session.provider else snapshot.activeProvider
                val next = ProviderSessionSnapshot(
                    activeProvider = nextActive,
                    sessions = snapshot.sessions + (session.provider to session),
                )
                applyMutationLocked(next) { }
            }
        }

    /**
     * Commits several imported sessions in one atomic store write. The active provider is never
     * changed and an existing session is never overwritten unless [replaceExisting] is explicitly
     * true. A duplicate provider, an empty list or a refused write leaves memory and disk exactly
     * as they were.
     */
    suspend fun importSessions(
        sessions: List<ProviderSession>,
        replaceExisting: Boolean = false,
        nowEpochMillis: (() -> Long)? = null,
    ): ProviderSessionMutation =
        withContext(ioDispatcher) {
            if (sessions.isEmpty() || sessions.map { it.provider }.toSet().size != sessions.size) {
                return@withContext ProviderSessionMutation.Rejected(
                    ProviderSessionMutationFailure.INVALID_SESSION,
                )
            }
            mutex.withLock {
                ensureLoadedLocked()
                unresolvedReadRejectionLocked()?.let { return@withLock it }
                // Revalidate while holding the same mutex as the atomic write. An import that
                // expired while waiting for persistence must not overwrite or partially commit.
                val commitTime = nowEpochMillis?.invoke()
                if (commitTime != null && commitTime < 0L) {
                    return@withLock ProviderSessionMutation.Rejected(
                        ProviderSessionMutationFailure.INVALID_CLOCK,
                    )
                }
                if (commitTime != null && sessions.any { it.isExpiredAt(commitTime) }) {
                    return@withLock ProviderSessionMutation.Rejected(
                        ProviderSessionMutationFailure.EXPIRED_SESSION,
                    )
                }
                if (!replaceExisting &&
                    sessions.any { snapshot.sessions.containsKey(it.provider) }
                ) {
                    return@withLock ProviderSessionMutation.Rejected(
                        ProviderSessionMutationFailure.EXISTING_SESSION,
                    )
                }
                val imported = sessions.associateBy { it.provider }
                val next = ProviderSessionSnapshot(
                    activeProvider = snapshot.activeProvider,
                    sessions = snapshot.sessions + imported,
                )
                applyMutationLocked(next) { }
            }
        }

    /**
     * Commits the session a live login produced, but only while the pending flow [flowId] for
     * [session.provider] is still current and, for providers that require it, its selected account
     * is the account [session] belongs to. Verification and the persistent write share one lock,
     * so a cancel, logout or newer `beginLogin` cannot race a stale attempt into storage; those
     * attempts return [ProviderSessionMutationFailure.STALE_LOGIN] and write nothing.
     */
    suspend fun completeLogin(
        flowId: Long,
        session: ProviderSession,
        makeActive: Boolean = false,
    ): ProviderSessionMutation = withContext(ioDispatcher) {
        mutex.withLock {
            ensureLoadedLocked()
            val pending = pendingLogins[session.provider]
            if (pending == null || pending.flowId != flowId) {
                return@withLock ProviderSessionMutation.Rejected(ProviderSessionMutationFailure.STALE_LOGIN)
            }
            if (session.provider.loginCapabilities.requiresAccountSelection) {
                val selectedId = pending.selectedAccount?.id
                if (selectedId == null || selectedId != session.account?.id) {
                    return@withLock ProviderSessionMutation.Rejected(
                        ProviderSessionMutationFailure.ACCOUNT_MISMATCH,
                    )
                }
            }
            unresolvedReadRejectionLocked()?.let { return@withLock it }
            val nextActive = if (makeActive) session.provider else snapshot.activeProvider
            val next = ProviderSessionSnapshot(
                activeProvider = nextActive,
                sessions = snapshot.sessions + (session.provider to session),
            )
            applyMutationLocked(next) { pendingLogins.remove(session.provider) }
        }
    }

    /** Makes [provider] active; requires a stored session for it. */
    suspend fun switchActive(provider: ProviderId): ProviderSessionMutation = withContext(ioDispatcher) {
        mutex.withLock {
            ensureLoadedLocked()
            unresolvedReadRejectionLocked()?.let { return@withLock it }
            if (!snapshot.sessions.containsKey(provider)) {
                return@withLock ProviderSessionMutation.Rejected(ProviderSessionMutationFailure.NO_SESSION)
            }
            if (snapshot.activeProvider == provider) {
                return@withLock ProviderSessionMutation.Applied(currentStateLocked())
            }
            applyMutationLocked(snapshot.copy(activeProvider = provider)) { }
        }
    }

    /**
     * Forgets [provider]'s session and any pending login for it. Idempotent when the provider
     * has neither. A provider that was active leaves no active provider behind.
     */
    suspend fun logout(provider: ProviderId): ProviderSessionMutation = withContext(ioDispatcher) {
        mutex.withLock {
            ensureLoadedLocked()
            unresolvedReadRejectionLocked()?.let { return@withLock it }
            if (!snapshot.sessions.containsKey(provider)) {
                if (pendingLogins.remove(provider) != null) publishLocked()
                return@withLock ProviderSessionMutation.Applied(currentStateLocked())
            }
            applyMutationLocked(
                ProviderSessionSnapshot(
                    activeProvider = snapshot.activeProvider?.takeIf { it != provider },
                    sessions = snapshot.sessions - provider,
                ),
            ) { pendingLogins.remove(provider) }
        }
    }

    /**
     * Opens a pending login for [provider], replacing any previous one. The flow stays in memory
     * until a session replaces it, and is never persisted.
     */
    suspend fun beginLogin(
        provider: ProviderId,
        method: ProviderLoginMethod,
        accounts: List<ProviderAccount> = emptyList(),
        selectedAccount: ProviderAccount? = null,
    ): PendingProviderLogin = withContext(ioDispatcher) {
        mutex.withLock {
            ensureLoadedLocked()
            require(provider.loginCapabilities.supports(method))
            val login = PendingProviderLogin(
                flowId = nextFlowId++,
                provider = provider,
                method = method,
                accounts = accounts.toList(),
                selectedAccount = selectedAccount,
            )
            pendingLogins[provider] = login
            publishLocked()
            login
        }
    }

    /**
     * Records the accounts a pending login can choose between. Returns null when the flow was
     * already replaced or cancelled.
     */
    suspend fun setPendingAccounts(
        provider: ProviderId,
        flowId: Long,
        accounts: List<ProviderAccount>,
        selectedAccount: ProviderAccount? = null,
    ): PendingProviderLogin? = withContext(ioDispatcher) {
        mutex.withLock {
            updatePendingLocked(provider, flowId) { current ->
                current.copy(accounts = accounts.toList(), selectedAccount = selectedAccount)
            }
        }
    }

    /** Records the chosen account; null when the flow is gone or [flowId] is stale. */
    suspend fun selectPendingAccount(
        provider: ProviderId,
        flowId: Long,
        account: ProviderAccount,
    ): PendingProviderLogin? = withContext(ioDispatcher) {
        mutex.withLock {
            updatePendingLocked(provider, flowId) { current -> current.copy(selectedAccount = account) }
        }
    }

    suspend fun pendingLogin(provider: ProviderId): PendingProviderLogin? = withContext(ioDispatcher) {
        mutex.withLock {
            ensureLoadedLocked()
            pendingLogins[provider]
        }
    }

    /** Cancels the pending login; with [flowId], only if it is still that flow. */
    suspend fun cancelPendingLogin(provider: ProviderId, flowId: Long? = null): Boolean =
        withContext(ioDispatcher) {
            mutex.withLock {
                ensureLoadedLocked()
                val current = pendingLogins[provider] ?: return@withLock false
                if (flowId != null && current.flowId != flowId) return@withLock false
                pendingLogins.remove(provider)
                publishLocked()
                true
            }
        }

    private fun applyMutationLocked(
        next: ProviderSessionSnapshot,
        onSuccess: () -> Unit,
    ): ProviderSessionMutation = when (val write = repository.write(next)) {
        is ProviderSessionWrite.Written -> {
            replaceSnapshotLocked(next)
            // A successful persist proves the store is readable again; a restore error left over
            // from an earlier corrupt or key-less state must not keep warning the UI.
            restoreFailure = null
            onSuccess()
            publishLocked()
            ProviderSessionMutation.Applied(currentStateLocked())
        }
        is ProviderSessionWrite.Failed -> {
            // A partially applied write cannot be assumed away: read back and reconcile if the
            // result is conclusive. If the store is unreadable, report refusal because commit status
            // is unknown; callers must not claim that nothing was persisted.
            val read = reconcileAfterFailedWriteLocked()
            val persisted = when (read) {
                is ProviderSessionRead.Loaded ->
                    read.snapshot.sessions == next.sessions &&
                        read.snapshot.activeProvider == next.activeProvider
                // A genuinely empty record proves an empty intended state. An unreadable record is
                // not evidence of anything, even when reconciliation maps it to empty memory.
                ProviderSessionRead.Empty ->
                    next.sessions.isEmpty() && next.activeProvider == null
                is ProviderSessionRead.Unreadable -> false
            }
            if (persisted) {
                // The read-back proves the intended snapshot is what a restart would load, even
                // though the write reported a failure. Report the persisted outcome, not a
                // "nothing was saved" error that would invite a conflicting retry.
                onSuccess()
                publishLocked()
                ProviderSessionMutation.Applied(currentStateLocked())
            } else {
                ProviderSessionMutation.Rejected(ProviderSessionMutationFailure.WRITE_FAILED, write.failure)
            }
        }
    }

    private fun reconcileAfterFailedWriteLocked(): ProviderSessionRead {
        val read = repository.read()
        when (read) {
            is ProviderSessionRead.Loaded -> {
                replaceSnapshotLocked(read.snapshot)
                restoreFailure = null
            }
            is ProviderSessionRead.Empty -> {
                // The store genuinely holds nothing (for example a failed first write): a restart
                // would load no sessions, so stop showing any.
                replaceSnapshotLocked(ProviderSessionSnapshot())
                restoreFailure = null
            }
            is ProviderSessionRead.Unreadable -> {
                restoreFailure = read.failure
                // An I/O or key-lookup failure may be transient and the previous record may still
                // be there; keep showing what was already valid. A missing, invalid or corrupt
                // record is what a restart would read as empty, so reconcile to that state.
                if (read.failure != SessionReadFailure.IO_ERROR &&
                    read.failure != SessionReadFailure.KEY_UNAVAILABLE
                ) {
                    replaceSnapshotLocked(ProviderSessionSnapshot())
                } else {
                    loaded = false
                }
            }
        }
        publishLocked()
        return read
    }

    /**
     * Applies a persisted snapshot and advances the active generation only when the effective
     * active session changed. Pending-login edits publish through [publishLocked] instead and never
     * bump the generation.
     */
    private fun replaceSnapshotLocked(next: ProviderSessionSnapshot) {
        val previous = snapshot
        snapshot = next
        val previousActive = previous.activeProvider
        val nextActive = next.activeProvider
        val changed = if (previousActive != nextActive) {
            true
        } else if (previousActive == null) {
            false
        } else {
            previous.sessions[previousActive] != next.sessions[nextActive]
        }
        if (changed) revision++
    }

    private fun updatePendingLocked(
        provider: ProviderId,
        flowId: Long,
        update: (PendingProviderLogin) -> PendingProviderLogin,
    ): PendingProviderLogin? {
        val current = pendingLogins[provider] ?: return null
        if (current.flowId != flowId) return null
        val next = update(current)
        pendingLogins[provider] = next
        publishLocked()
        return next
    }

    private fun ensureLoadedLocked() {
        if (!loaded) loadRepositoryLocked()
    }

    private fun loadRepositoryLocked(): ProviderSessionRead {
        val read = repository.read()
        when (read) {
            is ProviderSessionRead.Loaded -> {
                loaded = true
                replaceSnapshotLocked(read.snapshot)
                restoreFailure = null
            }
            is ProviderSessionRead.Empty -> {
                loaded = true
                replaceSnapshotLocked(ProviderSessionSnapshot())
                restoreFailure = null
            }
            is ProviderSessionRead.Unreadable -> {
                restoreFailure = read.failure
                loaded = read.failure != SessionReadFailure.IO_ERROR &&
                    read.failure != SessionReadFailure.KEY_UNAVAILABLE
                if (loaded) replaceSnapshotLocked(ProviderSessionSnapshot())
            }
        }
        publishLocked()
        return read
    }

    private fun unresolvedReadRejectionLocked(): ProviderSessionMutation.Rejected? {
        if (loaded) return null
        val cause = when (restoreFailure) {
            SessionReadFailure.IO_ERROR -> SessionWriteFailure.IO_ERROR
            SessionReadFailure.KEY_UNAVAILABLE -> SessionWriteFailure.KEY_UNAVAILABLE
            else -> SessionWriteFailure.IO_ERROR
        }
        return ProviderSessionMutation.Rejected(ProviderSessionMutationFailure.WRITE_FAILED, cause)
    }

    private fun currentStateLocked() = ProviderSessionState(
        activeProvider = snapshot.activeProvider,
        authenticated = snapshot.sessions.values
            .sortedBy { it.provider.ordinal }
            .map { it.summary() },
        pendingLogins = pendingLogins.toMap(),
        restoreFailure = restoreFailure,
        revision = revision,
    )

    private fun publishLocked() {
        _state.value = currentStateLocked()
    }

    private suspend fun <T> readLocked(block: () -> T): T = withContext(ioDispatcher) {
        mutex.withLock {
            ensureLoadedLocked()
            block()
        }
    }

    companion object {
        private const val SESSION_FILE_NAME = "provider_sessions.bin"

        /**
         * The production wiring: the encrypted store lives in the app-private directory that
         * Android never backs up — session material must not leave the device it was keyed on.
         */
        fun create(context: Context): ProviderSessionManager = ProviderSessionManager(
            EncryptedProviderSessionRepository(
                file = File(context.noBackupFilesDir, SESSION_FILE_NAME),
                cipher = AesGcmSessionCipher(AndroidKeystoreSessionKeys()),
            ),
        )
    }
}
