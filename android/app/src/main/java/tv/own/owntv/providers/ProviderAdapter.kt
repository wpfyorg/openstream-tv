package tv.own.owntv.providers

/**
 * Opaque, transient state an adapter hands back while a login needs another step — a network
 * challenge or an account choice. The UI treats it as a token: it passes the same instance to the
 * next adapter call, never inspects [adapterState], and drops it if the flow is abandoned.
 *
 * A continuation is never persisted and never contains an OTP. [adapterState] belongs to the
 * adapter that created it and may hold provider challenge identifiers; [toString] renders only the
 * provider, kind and account count, so logging a continuation cannot leak provider material.
 */
class ProviderLoginContinuation(
    val provider: ProviderId,
    val kind: Kind,
    val accounts: List<ProviderAccount> = emptyList(),
    internal val adapterState: Any? = null,
) {
    enum class Kind {
        /** Another provider step is needed (an OTP challenge, a token exchange, ...). */
        CHALLENGE,

        /** The provider listed accounts and one must be chosen before the flow continues. */
        ACCOUNT_SELECTION,
    }

    init {
        require(kind != Kind.ACCOUNT_SELECTION || accounts.isNotEmpty())
    }

    override fun toString(): String =
        "ProviderLoginContinuation(provider=$provider, kind=$kind, accounts=${accounts.size})"
}

/**
 * One provider's login calls, in the shared vocabulary the UI orchestrates. Adapters perform
 * provider requests only: they never read or mutate [ProviderSessionManager], never persist a
 * session, and never see a manager flow id. The UI owns the manager flow:
 *
 * 1. `beginLogin` in the manager, then `requestOtp` / `signInWithPassword` / `signInAnonymously`;
 * 2. pass a returned [ProviderLoginContinuation] back to [verifyOtp] or [selectAccount];
 * 3. on [ProviderLoginResult.Authenticated], commit through
 *    [ProviderSessionManager.completeLogin] with the current flow id;
 * 4. on cancellation, `cancelPendingLogin` and drop any continuation.
 *
 * Methods a provider does not support keep the default [ProviderLoginResult.Failed] with
 * [ProviderLoginFailure.UNSUPPORTED_LOGIN]; an adapter only overrides what
 * [ProviderId.loginCapabilities] advertises. The OTP is an argument to [verifyOtp] and is never
 * stored in a continuation, a pending login, or the session manager.
 */
interface ProviderAdapter {
    val provider: ProviderId

    /** Requests an OTP for [identity] (phone, subscriber id, ... provider-defined). */
    suspend fun requestOtp(identity: String): ProviderLoginResult =
        ProviderLoginResult.Failed(ProviderLoginFailure.UNSUPPORTED_LOGIN)

    /** Verifies the OTP the user typed against the challenge in [continuation]. */
    suspend fun verifyOtp(continuation: ProviderLoginContinuation, otp: String): ProviderLoginResult =
        ProviderLoginResult.Failed(ProviderLoginFailure.UNSUPPORTED_LOGIN)

    /** Chooses one of the accounts a [ProviderLoginContinuation.Kind.ACCOUNT_SELECTION] listed. */
    suspend fun selectAccount(
        continuation: ProviderLoginContinuation,
        account: ProviderAccount,
    ): ProviderLoginResult = ProviderLoginResult.Failed(ProviderLoginFailure.UNSUPPORTED_LOGIN)

    /** Password sign-in for providers whose capabilities include `PASSWORD`. */
    suspend fun signInWithPassword(identity: String, password: String): ProviderLoginResult =
        ProviderLoginResult.Failed(ProviderLoginFailure.UNSUPPORTED_LOGIN)

    /** Anonymous/free-tier sign-in for providers whose capabilities include `GUEST`. */
    suspend fun signInAnonymously(): ProviderLoginResult =
        ProviderLoginResult.Failed(ProviderLoginFailure.UNSUPPORTED_LOGIN)
}
