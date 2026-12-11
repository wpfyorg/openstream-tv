package tv.own.owntv.providers

/**
 * An in-memory login that has started but produced no session yet: the provider sent its
 * challenge and may have listed the accounts a viewer can pick from.
 *
 * Deliberately memory-only and deliberately carrying no OTP: the OTP the user types stays with
 * the adapter (and the user) until it is verified, and a pending flow never reaches persistence —
 * a process restart simply drops it and the viewer starts the login again.
 *
 * [flowId] lets concurrent callers detect they are acting on a superseded flow: a second
 * [ProviderSessionManager.beginLogin] for the same provider replaces the first, and selections
 * made against the old id are refused instead of landing on the new flow.
 */
data class PendingProviderLogin(
    val flowId: Long,
    val provider: ProviderId,
    val method: ProviderLoginMethod,
    val accounts: List<ProviderAccount> = emptyList(),
    val selectedAccount: ProviderAccount? = null,
) {
    init {
        require(provider.loginCapabilities.supports(method))
        require(selectedAccount == null || accounts.contains(selectedAccount))
    }
}

/**
 * Why a login attempt did not produce a session. Provider-shaped enough for the shared login
 * surface, coarse enough that no upstream message has to be trusted with user data.
 */
enum class ProviderLoginFailure {
    INVALID_CREDENTIALS,
    OTP_REJECTED,
    OTP_EXPIRED,
    ACCOUNT_NOT_FOUND,
    SESSION_REJECTED,
    VERIFIED_SIGN_IN_UNAVAILABLE,
    VERIFIED_SIGN_IN_INCOMPLETE,
    NETWORK,
    PROVIDER_UNAVAILABLE,
    UNSUPPORTED_LOGIN,
}

/**
 * The result of one adapter step. `Authenticated` carries a session the UI commits through
 * [ProviderSessionManager.completeLogin]; `Continue` carries the adapter-owned, transient
 * continuation for another step; `Failed` never carries more than a coarse reason.
 */
sealed interface ProviderLoginResult {
    data class Authenticated(val session: ProviderSession) : ProviderLoginResult

    data class Continue(val continuation: ProviderLoginContinuation) : ProviderLoginResult

    data class Failed(val reason: ProviderLoginFailure) : ProviderLoginResult
}
