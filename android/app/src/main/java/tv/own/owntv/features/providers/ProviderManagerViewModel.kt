package tv.own.owntv.features.providers

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import tv.own.owntv.providers.ProviderAccount
import tv.own.owntv.providers.ProviderAdapter
import tv.own.owntv.providers.ProviderId
import tv.own.owntv.providers.ProviderLoginContinuation
import tv.own.owntv.providers.ProviderLoginFailure
import tv.own.owntv.providers.ProviderLoginMethod
import tv.own.owntv.providers.ProviderLoginResult
import tv.own.owntv.providers.ProviderSession
import tv.own.owntv.providers.ProviderSessionManager
import tv.own.owntv.providers.ProviderSessionMutation
import tv.own.owntv.providers.ProviderSessionMutationFailure
import tv.own.owntv.providers.ProviderSessionState
import tv.own.owntv.providers.SessionReadFailure
import tv.own.owntv.providers.SessionWriteFailure

/**
 * One provider as the Provider Manager list shows it: whether an adapter is bound (support is only
 * ever claimed for what is actually wired in), how it signs in, and — from the session boundary —
 * whether it is authenticated and active, with a masked account hint. Never a credential.
 */
data class ProviderRow(
    val provider: ProviderId,
    val supported: Boolean,
    val method: ProviderLoginMethod?,
    val signedIn: Boolean,
    val accountHint: String?,
    val active: Boolean,
    /** Beta providers are listed but disabled until they are ready for daily use. */
    val beta: Boolean,
)

/** The whole Provider Manager screen state: the provider list plus the login flow in progress. */
data class ProviderManagerUiState(
    val rows: List<ProviderRow> = emptyList(),
    val activeProvider: ProviderId? = null,
    val restoreFailure: SessionReadFailure? = null,
    val login: LoginState? = null,
    /** Feedback for a row action (sign out, make active) whose persistent write was refused. */
    val mutationNotice: ProviderMutationNotice? = null,
)

/** The two row actions that mutate the stored session boundary. */
enum class ProviderMutationAction { SIGN_OUT, ACTIVATE }

/**
 * A refused row mutation, kept inline under its provider. Row status comes from the manager after
 * it has reconciled the result with storage.
 */
data class ProviderMutationNotice(
    val provider: ProviderId,
    val action: ProviderMutationAction,
    val failure: ProviderMutationFailure,
)

sealed interface ProviderMutationFailure {
    /** The store could not confirm the sign-out or switch. */
    data class Write(val reason: SessionWriteFailure) : ProviderMutationFailure

    /** The switch target has no stored session; there is nothing to activate. */
    data object NoSession : ProviderMutationFailure
}

/**
 * Where the login flow for one provider is standing. The credentials and code fields live only in
 * the Compose popups that collect them — no [LoginState] ever carries a typed secret.
 */
sealed interface LoginState {
    val provider: ProviderId

    /** The identity (and, for password providers, the password) form. */
    data class Credentials(override val provider: ProviderId, val method: ProviderLoginMethod) : LoginState

    /** The adapter challenged; the viewer types the one-time code it sent. */
    data class Otp(override val provider: ProviderId) : LoginState

    /** The adapter listed subscriber accounts; one must be chosen. */
    data class AccountChoice(override val provider: ProviderId, val accounts: List<ProviderAccount>) : LoginState

    /** An adapter call or the persistent commit is running; Back/Cancel stay available. */
    data class Working(override val provider: ProviderId, val step: LoginStep) : LoginState

    /** The last step failed. [failure] is coarse on purpose: no provider message is trusted. */
    data class Failed(override val provider: ProviderId, val failure: LoginFailure) : LoginState
}

/** Which call a [LoginState.Working] step is waiting on. */
enum class LoginStep { REQUEST_OTP, VERIFY_OTP, RESEND_OTP, SELECT_ACCOUNT, PASSWORD, GUEST, COMMIT }

/**
 * Why a login step failed. Provider steps map to [Provider]; the session boundary's rejections get
 * their own cases so a persistence problem never reads as "wrong password".
 */
sealed interface LoginFailure {
    data class Provider(val reason: ProviderLoginFailure) : LoginFailure

    data class Persistence(val reason: SessionWriteFailure) : LoginFailure

    /** The provider returned a session for an account other than the one the viewer picked. */
    data object AccountMismatch : LoginFailure

    /** The flow was cancelled, logged out or superseded while the step ran. */
    data object Expired : LoginFailure
}

/**
 * The Provider Manager's flow owner. It binds [ProviderSessionManager] with every registered
 * [ProviderAdapter] and orchestrates each login end to end:
 *
 * 1. `beginLogin` in the manager (the UI owns the flow id), then the adapter call;
 * 2. a returned continuation is parked here — never persisted, never logged — and handed back to
 *    `verifyOtp` / `selectAccount`;
 * 3. on `Authenticated`, the session is committed through `completeLogin` with the current flow id;
 * 4. on cancel, logout or a newer login, the flow id and continuation are dropped, the manager's
 *    pending login is cancelled, and the provider call itself is cancelled — any result from the
 *    abandoned attempt is ignored.
 *
 * Providers that require it (Tata Play) have their selected account applied to the manager *before*
 * the adapter is asked, so `completeLogin` can verify the session against the viewer's choice.
 */
class ProviderManagerViewModel(
    private val manager: ProviderSessionManager,
    boundAdapters: List<ProviderAdapter>,
    /** Overridable for tests; production runs on [viewModelScope]. */
    private val scope: CoroutineScope? = null,
) : ViewModel() {

    private val work: CoroutineScope = scope ?: viewModelScope

    private val adapterByProvider: Map<ProviderId, ProviderAdapter> =
        boundAdapters.associateBy { it.provider }

    private val _state = MutableStateFlow(ProviderManagerUiState())
    val state: StateFlow<ProviderManagerUiState> = _state.asStateFlow()

    /** The parked continuation of the current flow; dropped on cancel, never persisted. */
    private var continuation: ProviderLoginContinuation? = null

    /** The identity of the current flow, kept only so "Resend code" can re-request an OTP. */
    private var flowIdentity: String? = null

    /** The session awaiting a `completeLogin` retry after a failed persistent write. */
    private var retrySession: ProviderSession? = null

    /** The stage to return to when a failed step is retried; null means re-run the step itself. */
    private var resumeStage: LoginState? = null

    private var flowProvider: ProviderId? = null
    private var flowId: Long? = null

    /** Bumped on every cancel/logout/supersede; results from older attempts are discarded. */
    private var attempt = 0L

    /**
     * Serializes opening a pending login with the ownership check that precedes it. Without this,
     * a superseded same-provider start could reach `beginLogin` after the current one, replacing
     * the current flow's pending login; cancelling its own abandoned flow would then leave the
     * viewer's live flow with nothing to commit against.
     */
    private val loginStart = Mutex()

    /**
     * The job running the current login attempt's provider-facing step. Back/cancel, applicable
     * logout and supersession cancel it so a suspended adapter call stops instead of running on
     * with its result merely ignored. Switch, logout and restore work stays outside this job.
     */
    private var loginJob: Job? = null

    init {
        work.launch {
            manager.state.collect { sessions -> publish(sessions) }
        }
        work.launch { manager.restore() }
    }

    // ------------------------------------------------------------------ provider list

    /** Opens a login for [provider]; a no-op when no adapter is bound (support is never faked). */
    fun startLogin(provider: ProviderId) {
        val adapter = adapterByProvider[provider] ?: return
        val method = preferredMethod(provider) ?: return
        cancelCurrentFlow()
        setLogin(null)
        val myAttempt = ++attempt
        // Claim ownership before beginLogin suspends so same-provider logout/cancel invalidates it.
        flowProvider = provider
        flowId = null
        work.launch {
            // Open the pending flow and publish the first stage under one gate. A start that was
            // superseded before it got here must never reach beginLogin, and one superseded while
            // beginLogin was in flight drops only its own flow: a newer start cannot have opened
            // one yet, because it is waiting on this same gate.
            loginStart.withLock {
                if (myAttempt != attempt) return@launch
                val opened = manager.beginLogin(provider, method)
                if (myAttempt != attempt) {
                    manager.cancelPendingLogin(provider, opened.flowId)
                    return@launch
                }
                flowId = opened.flowId
                flowIdentity = null
            }
            // Ownership can have been revoked on another dispatcher between releasing the gate
            // and publishing a stage; never show a stage for a flow that no longer owns the attempt.
            if (myAttempt != attempt) return@launch
            when (method) {
                // Guest providers have no form: the sign-in is the whole flow.
                ProviderLoginMethod.GUEST ->
                    launchLoginStep {
                        runStep(provider, myAttempt, LoginStep.GUEST) { adapter.signInAnonymously() }
                    }
                else -> setLogin(LoginState.Credentials(provider, method))
            }
        }
    }

    /** Submits the credentials form: identity (+ password for password providers). */
    fun submitCredentials(identity: String, password: String) {
        val credentials = _state.value.login as? LoginState.Credentials ?: return
        val adapter = adapterByProvider[credentials.provider] ?: return
        val trimmed = identity.trim()
        if (trimmed.isEmpty()) return
        if (credentials.method == ProviderLoginMethod.PASSWORD && password.isEmpty()) return
        if (credentials.method == ProviderLoginMethod.GUEST) return
        val myAttempt = attempt
        launchLoginStep {
            when (credentials.method) {
                ProviderLoginMethod.OTP -> {
                    flowIdentity = trimmed
                    runStep(credentials.provider, myAttempt, LoginStep.REQUEST_OTP) {
                        adapter.requestOtp(trimmed)
                    }
                }
                ProviderLoginMethod.PASSWORD ->
                    runStep(credentials.provider, myAttempt, LoginStep.PASSWORD) {
                        adapter.signInWithPassword(trimmed, password)
                    }
                ProviderLoginMethod.GUEST -> Unit
            }
        }
    }

    /** Submits the one-time code against the parked challenge. */
    fun submitOtp(otp: String) {
        val otpState = _state.value.login as? LoginState.Otp ?: return
        val adapter = adapterByProvider[otpState.provider] ?: return
        val parked = continuation ?: return
        val trimmed = otp.trim()
        if (trimmed.isEmpty()) return
        val myAttempt = attempt
        launchLoginStep {
            runStep(otpState.provider, myAttempt, LoginStep.VERIFY_OTP) {
                adapter.verifyOtp(parked, trimmed)
            }
        }
    }

    /** Asks the adapter for a fresh challenge for the identity already entered this flow. */
    fun resendOtp() {
        val otpState = _state.value.login as? LoginState.Otp ?: return
        val adapter = adapterByProvider[otpState.provider] ?: return
        val identity = flowIdentity ?: return
        val myAttempt = attempt
        launchLoginStep {
            runStep(otpState.provider, myAttempt, LoginStep.RESEND_OTP) {
                adapter.requestOtp(identity)
            }
        }
    }

    /**
     * Chooses one of the listed subscriber accounts. For providers that require the choice (Tata
     * Play), the selection is applied to the manager *before* the adapter is asked, so the pending
     * flow already carries it when `completeLogin` verifies the returned session.
     */
    fun chooseAccount(account: ProviderAccount) {
        val choice = _state.value.login as? LoginState.AccountChoice ?: return
        val adapter = adapterByProvider[choice.provider] ?: return
        val parked = continuation ?: return
        val id = flowId ?: return
        if (choice.accounts.none { it == account }) return
        val myAttempt = attempt
        launchLoginStep {
            val live = if (choice.provider.loginCapabilities.requiresAccountSelection) {
                manager.selectPendingAccount(choice.provider, id, account)
            } else {
                manager.pendingLogin(choice.provider)
            }
            if (myAttempt != attempt) return@launchLoginStep
            // Do not keep stale choices active when the manager no longer owns this flow.
            if (live?.flowId != id) {
                setLogin(LoginState.Failed(choice.provider, LoginFailure.Expired))
                return@launchLoginStep
            }
            runStep(choice.provider, myAttempt, LoginStep.SELECT_ACCOUNT) {
                adapter.selectAccount(parked, account)
            }
        }
    }

    /**
     * Retries the failed step. Secrets are never retained, so a failed code/password attempt goes
     * back to its form; a failed persistent write re-commits the session it was given; a guest
     * sign-in simply runs again.
     */
    fun retry() {
        val failed = _state.value.login as? LoginState.Failed ?: return
        when (val failure = failed.failure) {
            is LoginFailure.Persistence -> {
                val session = retrySession
                val id = flowId
                if (session == null || id == null) {
                    finishFlow()
                    return
                }
                val myAttempt = attempt
                setLogin(LoginState.Working(failed.provider, LoginStep.COMMIT))
                launchLoginStep {
                    val result = manager.completeLogin(id, session, makeActive = true)
                    if (myAttempt != attempt) return@launchLoginStep
                    applyCommit(failed.provider, result)
                }
            }
            is LoginFailure.AccountMismatch -> {
                val resume = resumeStage as? LoginState.AccountChoice
                if (resume != null) setLogin(resume) else finishFlow()
            }
            is LoginFailure.Provider -> {
                val resume = resumeStage
                if (resume != null) {
                    setLogin(resume)
                } else {
                    // A guest sign-in has no form: the step itself is the retry.
                    val adapter = adapterByProvider[failed.provider] ?: return
                    val myAttempt = attempt
                    launchLoginStep {
                        runStep(failed.provider, myAttempt, LoginStep.GUEST) { adapter.signInAnonymously() }
                    }
                }
            }
            is LoginFailure.Expired -> finishFlow()
        }
    }

    /** Cancels the flow in progress: the continuation is dropped and the pending login cancelled. */
    fun cancelLogin() {
        if (_state.value.login == null && flowProvider == null) return
        cancelCurrentFlow()
        setLogin(null)
    }

    /** Forgets [provider]'s session (and any pending login for it) through the manager. */
    fun logout(provider: ProviderId) {
        if (flowProvider == provider) {
            cancelCurrentFlow()
            setLogin(null)
        }
        work.launch {
            applyMutationNotice(
                manager.logout(provider),
                provider,
                ProviderMutationAction.SIGN_OUT,
            )
        }
    }

    /** Makes [provider] the active one; only authenticated providers can become active. */
    fun setActive(provider: ProviderId) {
        work.launch {
            applyMutationNotice(
                manager.switchActive(provider),
                provider,
                ProviderMutationAction.ACTIVATE,
            )
        }
    }

    /**
     * Turns a row mutation's result into inline feedback. A successful retry clears any earlier
     * notice. A refusal is surfaced on the targeted row alongside the manager's current state.
     */
    private fun applyMutationNotice(
        result: ProviderSessionMutation,
        provider: ProviderId,
        action: ProviderMutationAction,
    ) {
        val notice = when (result) {
            is ProviderSessionMutation.Applied -> null
            is ProviderSessionMutation.Rejected -> when (result.failure) {
                ProviderSessionMutationFailure.WRITE_FAILED -> ProviderMutationNotice(
                    provider = provider,
                    action = action,
                    failure = ProviderMutationFailure.Write(
                        result.writeFailure ?: SessionWriteFailure.IO_ERROR,
                    ),
                )
                ProviderSessionMutationFailure.NO_SESSION -> ProviderMutationNotice(
                    provider = provider,
                    action = action,
                    failure = ProviderMutationFailure.NoSession,
                )
                // Neither call opens a pending login, so these cannot occur; if one ever did, it
                // still must not be dressed up as a completed change.
                ProviderSessionMutationFailure.STALE_LOGIN,
                ProviderSessionMutationFailure.ACCOUNT_MISMATCH,
                ProviderSessionMutationFailure.INVALID_SESSION,
                ProviderSessionMutationFailure.EXISTING_SESSION,
                ProviderSessionMutationFailure.EXPIRED_SESSION,
                ProviderSessionMutationFailure.INVALID_CLOCK -> null
            }
        }
        _state.update { it.copy(mutationNotice = notice) }
    }

    // ------------------------------------------------------------------ flow plumbing

    /**
     * Runs one provider-facing step of the current login attempt in its own job so Back/cancel,
     * logout and supersession cancel the call itself rather than only discarding its result. The
     * previous step has always settled before a newer one is launched; cancelling it here only
     * guards against a duplicate submit racing the same stage.
     */
    private fun launchLoginStep(block: suspend CoroutineScope.() -> Unit) {
        loginJob?.cancel()
        loginJob = work.launch(block = block)
    }

    private suspend fun runStep(
        provider: ProviderId,
        myAttempt: Long,
        step: LoginStep,
        call: suspend () -> ProviderLoginResult,
    ) {
        // Only interactive forms can be resumed after a failed step. Saving a transient state
        // such as Failed would make a later retry restore that stale failure instead of rerunning
        // a form-less guest sign-in.
        resumeStage = when (val stage = _state.value.login) {
            is LoginState.Credentials,
            is LoginState.Otp,
            is LoginState.AccountChoice,
            -> stage
            else -> null
        }
        setLogin(LoginState.Working(provider, step))
        val result = try {
            call()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            ProviderLoginResult.Failed(ProviderLoginFailure.PROVIDER_UNAVAILABLE)
        }
        if (myAttempt != attempt) return
        handleResult(provider, myAttempt, result)
    }

    private suspend fun handleResult(provider: ProviderId, myAttempt: Long, result: ProviderLoginResult) {
        when (result) {
            is ProviderLoginResult.Authenticated -> commit(provider, myAttempt, result.session)
            is ProviderLoginResult.Continue -> park(provider, myAttempt, result.continuation)
            is ProviderLoginResult.Failed ->
                setLogin(LoginState.Failed(provider, LoginFailure.Provider(result.reason)))
        }
    }

    private suspend fun park(provider: ProviderId, myAttempt: Long, next: ProviderLoginContinuation) {
        val id = flowId
        if (next.provider != provider || id == null) {
            setLogin(LoginState.Failed(provider, LoginFailure.Expired))
            return
        }
        when (next.kind) {
            ProviderLoginContinuation.Kind.CHALLENGE -> {
                continuation = next
                setLogin(LoginState.Otp(provider))
            }
            ProviderLoginContinuation.Kind.ACCOUNT_SELECTION -> {
                val updated = manager.setPendingAccounts(provider, id, next.accounts)
                if (myAttempt != attempt) return
                if (updated == null) {
                    setLogin(LoginState.Failed(provider, LoginFailure.Expired))
                    return
                }
                continuation = next
                setLogin(LoginState.AccountChoice(provider, next.accounts))
            }
        }
    }

    /** The single path from an `Authenticated` result to storage: always `completeLogin`. */
    private suspend fun commit(provider: ProviderId, myAttempt: Long, session: ProviderSession) {
        val id = flowId
        if (id == null || session.provider != provider) {
            setLogin(LoginState.Failed(provider, LoginFailure.Expired))
            return
        }
        retrySession = session
        setLogin(LoginState.Working(provider, LoginStep.COMMIT))
        val result = manager.completeLogin(id, session, makeActive = true)
        if (myAttempt != attempt) return
        applyCommit(provider, result)
    }

    private fun applyCommit(provider: ProviderId, result: ProviderSessionMutation) {
        when (result) {
            is ProviderSessionMutation.Applied -> finishFlow()
            is ProviderSessionMutation.Rejected -> when (result.failure) {
                // Cancelled, logged out or superseded: nothing to show, the manager wrote nothing.
                ProviderSessionMutationFailure.STALE_LOGIN -> finishFlow()
                ProviderSessionMutationFailure.NO_SESSION ->
                    setLogin(LoginState.Failed(provider, LoginFailure.Expired))
                ProviderSessionMutationFailure.ACCOUNT_MISMATCH -> {
                    retrySession = null
                    setLogin(LoginState.Failed(provider, LoginFailure.AccountMismatch))
                }
                ProviderSessionMutationFailure.WRITE_FAILED ->
                    setLogin(
                        LoginState.Failed(
                            provider,
                            LoginFailure.Persistence(result.writeFailure ?: SessionWriteFailure.IO_ERROR),
                        ),
                    )
                ProviderSessionMutationFailure.INVALID_SESSION ->
                    setLogin(LoginState.Failed(provider, LoginFailure.Expired))
                ProviderSessionMutationFailure.EXISTING_SESSION,
                ProviderSessionMutationFailure.EXPIRED_SESSION,
                ProviderSessionMutationFailure.INVALID_CLOCK ->
                    setLogin(LoginState.Failed(provider, LoginFailure.Expired))
            }
        }
    }

    private fun cancelCurrentFlow() {
        attempt++
        // Stop the provider call itself, not just its result: a suspended OTP/guest request must
        // observe cancellation. The pending-login cancel below stays on its own job.
        loginJob?.cancel()
        loginJob = null
        val provider = flowProvider
        val id = flowId
        continuation = null
        flowIdentity = null
        retrySession = null
        resumeStage = null
        flowProvider = null
        flowId = null
        if (provider != null && id != null) {
            work.launch { manager.cancelPendingLogin(provider, id) }
        }
    }

    private fun finishFlow() {
        flowProvider = null
        flowId = null
        continuation = null
        flowIdentity = null
        retrySession = null
        resumeStage = null
        setLogin(null)
    }

    // ------------------------------------------------------------------ observation

    private fun setLogin(login: LoginState?) {
        _state.update { it.copy(login = login) }
    }

    private fun publish(sessions: ProviderSessionState) {
        _state.update { current ->
            current.copy(
                rows = ProviderId.entries.map { provider ->
                    val summary = sessions.authenticated.firstOrNull { it.provider == provider }
                    // Support is claimed only where an adapter is actually bound; a built-in
                    // capability without an adapter stays "not available in this build".
                    val method = preferredMethod(provider)
                        ?.takeIf { adapterByProvider.containsKey(provider) }
                    ProviderRow(
                        provider = provider,
                        supported = method != null,
                        method = method,
                        signedIn = summary != null,
                        accountHint = summary?.accountLabel?.let(::maskAccountHint),
                        active = sessions.activeProvider == provider,
                        beta = provider in BETA_PROVIDERS,
                    )
                },
                activeProvider = sessions.activeProvider,
                restoreFailure = sessions.restoreFailure,
            )
        }
    }

    private fun preferredMethod(provider: ProviderId): ProviderLoginMethod? =
        ProviderLoginMethod.entries.firstOrNull { provider.loginCapabilities.supports(it) }

    private companion object {
        /** Greyed out in the list for now: listed, but not offered as a sign-in target. */
        val BETA_PROVIDERS = setOf(
            ProviderId.AIRTEL_XSTREAM,
            ProviderId.TATA_PLAY,
            ProviderId.PLAYBOX_TV,
            ProviderId.VZY,
        )
    }
}

/**
 * A masked account hint for the summary row: only the tail of the label survives, so neither an
 * account id nor a subscriber name lands intact on screen or in a screenshot-based report.
 */
internal fun maskAccountHint(raw: String?): String? {
    val value = raw?.trim().orEmpty()
    if (value.isEmpty()) return null
    val mask = MASK_CHARACTER.toString()
    val keep = 4
    if (value.length <= keep) return mask.repeat(value.length)
    return mask.repeat(MASK_RUN) + value.takeLast(keep)
}

private const val MASK_RUN = 6
private const val MASK_CHARACTER = '\u2022'
