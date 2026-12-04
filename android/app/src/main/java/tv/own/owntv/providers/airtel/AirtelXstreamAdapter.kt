package tv.own.owntv.providers.airtel

import java.util.concurrent.TimeUnit
import kotlinx.coroutines.sync.withLock
import okhttp3.OkHttpClient
import tv.own.owntv.providers.ProviderAdapter
import tv.own.owntv.providers.ProviderId
import tv.own.owntv.providers.ProviderLoginContinuation
import tv.own.owntv.providers.ProviderLoginFailure
import tv.own.owntv.providers.ProviderLoginResult

/**
 * Airtel Xstream Play's OTP login. The adapter owns only the login exchange: it asks Airtel to SMS
 * an OTP, exchanges that OTP for the account's middleware tokens, and returns the resulting
 * [tv.own.owntv.providers.ProviderSession]. Catalogue, EPG, playback and the anonymous free tier
 * are separate slices and are not ported here; the manager, persistence and UI own everything
 * after the adapter returns.
 *
 * The challenge (the normalized msisdn plus when Airtel accepted the OTP request) stays in memory,
 * is never persisted, and expires after [CHALLENGE_TTL_MILLIS]; the OTP itself never enters a
 * continuation. Redirects are never followed and every provider call is bounded, so a hostile or
 * misconfigured response cannot move credentials to another origin or run past the timeout.
 *
 * @param okHttpClient the app's client; this adapter derives its own copy to disable redirects and
 *   impose a call timeout without altering the shared instance.
 * @param device the identity Airtel binds the account to; the session persists it for refresh.
 * @param clock wall clock in epoch millis, injectable so tests can age a challenge deterministically.
 */
class AirtelXstreamAdapter(
    okHttpClient: OkHttpClient,
    private val device: AirtelDeviceIdentity = AirtelDeviceIdentity.fromBuild(),
    private val clock: () -> Long = System::currentTimeMillis,
) : ProviderAdapter {

    override val provider: ProviderId = ProviderId.AIRTEL_XSTREAM

    private val http: OkHttpClient = okHttpClient.newBuilder()
        // A middleware redirect that carried the signed request elsewhere would hand a second
        // origin the account's headers; refuse to follow either scheme's redirects.
        .followRedirects(false)
        .followSslRedirects(false)
        .callTimeout(AirtelProtocol.REQUEST_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)
        .build()

    override suspend fun requestOtp(identity: String): ProviderLoginResult {
        val msisdn = AirtelProtocol.normalizeMsisdn(identity)
            ?: return ProviderLoginResult.Failed(ProviderLoginFailure.INVALID_CREDENTIALS)
        val request = AirtelProtocol.signedRequest(
            device = device,
            credentials = null,
            method = "POST",
            baseUrl = AirtelProtocol.BASE_API,
            path = AirtelProtocol.PATH_GENERATE_OTP,
            body = AirtelProtocol.otpRequestBody(msisdn),
        )
        return when (val outcome = AirtelProtocol.execute(http, request)) {
            is AirtelProtocol.CallOutcome.NetworkError ->
                ProviderLoginResult.Failed(ProviderLoginFailure.NETWORK)

            is AirtelProtocol.CallOutcome.UnusableResponse ->
                ProviderLoginResult.Failed(ProviderLoginFailure.PROVIDER_UNAVAILABLE)

            is AirtelProtocol.CallOutcome.Replied -> {
                if (AirtelProtocol.otpRequestAccepted(outcome.status, outcome.body)) {
                    ProviderLoginResult.Continue(
                        ProviderLoginContinuation(
                            provider = provider,
                            kind = ProviderLoginContinuation.Kind.CHALLENGE,
                            adapterState = AirtelProtocol.AirtelChallenge(device, msisdn, clock()),
                        ),
                    )
                } else {
                    ProviderLoginResult.Failed(otpRequestFailure(outcome.status))
                }
            }
        }
    }

    override suspend fun verifyOtp(
        continuation: ProviderLoginContinuation,
        otp: String,
    ): ProviderLoginResult {
        if (continuation.provider != provider) {
            return ProviderLoginResult.Failed(ProviderLoginFailure.UNSUPPORTED_LOGIN)
        }
        val challenge = continuation.adapterState as? AirtelProtocol.AirtelChallenge
            ?: return ProviderLoginResult.Failed(ProviderLoginFailure.OTP_EXPIRED)
        val code = otp.trim()
        if (code.isEmpty()) {
            return ProviderLoginResult.Failed(ProviderLoginFailure.OTP_REJECTED)
        }
        // One verification at a time per challenge: a double-submitted screen cannot exchange the
        // same challenge twice, and a spent challenge stays spent even under a race.
        challenge.mutex.withLock {
            if (challenge.isConsumed || !challenge.isLiveAt(clock(), CHALLENGE_TTL_MILLIS)) {
                return ProviderLoginResult.Failed(ProviderLoginFailure.OTP_EXPIRED)
            }
            var rejection: ProviderLoginFailure? = null
            for (path in AirtelProtocol.LOGIN_PATHS) {
                val request = AirtelProtocol.signedRequest(
                    device = challenge.device,
                    credentials = null,
                    method = "POST",
                    baseUrl = AirtelProtocol.BASE_API,
                    path = path,
                    body = AirtelProtocol.loginRequestBody(challenge.device, challenge.msisdn, code),
                    headers = AirtelProtocol.LOGIN_HEADERS,
                )
                val outcome = AirtelProtocol.execute(http, request)
                when (outcome) {
                    is AirtelProtocol.CallOutcome.NetworkError ->
                        return ProviderLoginResult.Failed(ProviderLoginFailure.NETWORK)

                    is AirtelProtocol.CallOutcome.UnusableResponse ->
                        return ProviderLoginResult.Failed(ProviderLoginFailure.PROVIDER_UNAVAILABLE)

                    is AirtelProtocol.CallOutcome.Replied -> {
                        val credentials = AirtelProtocol.parseLoginSuccess(outcome.status, outcome.body, challenge.msisdn)
                        if (credentials != null) {
                            challenge.consume()
                            return ProviderLoginResult.Authenticated(
                                credentials.toProviderSession(challenge.device, clock()),
                            )
                        }
                        // A definitive primary auth rejection must not spend the OTP again on v5.
                        // Keep that response as the user-visible result.
                        if (path == AirtelProtocol.LOGIN_PATHS.first() && outcome.status in 401..403) {
                            challenge.consume()
                            return ProviderLoginResult.Failed(loginFailure(outcome.status))
                        }
                        // v8 is known to lack service on some accounts; retain the v5 compatibility
                        // retry only for missing/unavailable primary routes.
                        if (path == AirtelProtocol.LOGIN_PATHS.first() && outcome.status !in setOf(404, 503)) {
                            return ProviderLoginResult.Failed(loginFailure(outcome.status))
                        }
                        // The legacy path answers an empty 404 when it has nothing to say; the
                        // primary path's rejection is the one worth reporting then.
                        if (rejection == null || outcome.status != 404) {
                            rejection = loginFailure(outcome.status)
                        }
                    }
                }
            }
            return ProviderLoginResult.Failed(rejection ?: ProviderLoginFailure.PROVIDER_UNAVAILABLE)
        }
    }

    private fun otpRequestFailure(status: Int): ProviderLoginFailure = when {
        status in 200..299 -> ProviderLoginFailure.ACCOUNT_NOT_FOUND
        status in 300..399 -> ProviderLoginFailure.SESSION_REJECTED
        status in 400..499 -> ProviderLoginFailure.ACCOUNT_NOT_FOUND
        else -> ProviderLoginFailure.PROVIDER_UNAVAILABLE
    }

    private fun loginFailure(status: Int): ProviderLoginFailure = when {
        status in 300..399 -> ProviderLoginFailure.SESSION_REJECTED
        status == 404 -> ProviderLoginFailure.ACCOUNT_NOT_FOUND
        status in 500..599 -> ProviderLoginFailure.PROVIDER_UNAVAILABLE
        // 2xx without a usable session, 401/403 and every other 4xx mean the provider refused
        // this OTP/account, never that a login succeeded.
        else -> ProviderLoginFailure.OTP_REJECTED
    }

    private companion object {
        /**
         * How long a requested OTP can still be verified. Bounded in memory only: a process
         * restart drops every challenge, and an abandoned screen cannot keep one alive.
         */
        const val CHALLENGE_TTL_MILLIS = 10L * 60L * 1000L
    }
}
