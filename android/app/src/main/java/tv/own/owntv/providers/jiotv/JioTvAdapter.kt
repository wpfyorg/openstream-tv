package tv.own.owntv.providers.jiotv

import java.io.IOException
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.Buffer
import org.json.JSONException
import org.json.JSONObject
import tv.own.owntv.providers.ProviderAccount
import tv.own.owntv.providers.ProviderAdapter
import tv.own.owntv.providers.ProviderCredentials
import tv.own.owntv.providers.ProviderId
import tv.own.owntv.providers.ProviderLoginContinuation
import tv.own.owntv.providers.ProviderLoginFailure
import tv.own.owntv.providers.ProviderLoginResult
import tv.own.owntv.providers.ProviderSession

/**
 * Signs a viewer in to JioTV with an OTP, porting `src/login.rs` (the Go tree's
 * `LoginSendOTP`/`LoginVerifyOTP` shapes). The adapter only talks to the provider: the UI owns the
 * [tv.own.owntv.providers.ProviderSessionManager] flow and commits the returned session itself.
 *
 * The [OkHttpClient] the app already builds is reused, but every call runs on a derived client that
 * refuses redirects (so credentials can never be replayed against another origin), bounds the
 * whole call to [REQUEST_TIMEOUT_SECONDS] seconds and reads at most [MAX_BODY_BYTES] of the reply.
 * Calls are enqueued asynchronously and cancelled with the coroutine, so leaving the login screen
 * cannot leave a request running.
 *
 * Nothing here logs. Challenges are transient in-memory objects that redact their content, the OTP
 * the user types lives only in the [verifyOtp] argument, and failures are coarse reasons — never an
 * upstream message. A returned [ProviderSession] carries the same credential keys the Rust server
 * stores (`ssoToken`, `crm`, `uniqueId`, `accessToken`, `refreshToken`) plus the per-install device
 * id, so the later catalogue/playback/refresh work reads one stable schema.
 */
class JioTvAdapter(
    client: OkHttpClient,
    private val deviceId: String = newDeviceId(),
    private val clock: () -> Long = { System.currentTimeMillis() },
) : ProviderAdapter {

    private val http = client.newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .callTimeout(REQUEST_TIMEOUT_SECONDS.toLong(), TimeUnit.SECONDS)
        .build()

    override val provider: ProviderId = ProviderId.JIOTV

    init {
        require(deviceId.isNotBlank()) { "deviceId must not be blank" }
    }

    /** The number an OTP was sent to — challenge state, memory-only and redacted in logs. */
    private class OtpChallenge(val number: String) {
        override fun toString(): String = "OtpChallenge(redacted)"
    }

    override suspend fun requestOtp(identity: String): ProviderLoginResult {
        val number = normalizeIndianMobile(identity)
            ?: return ProviderLoginResult.Failed(ProviderLoginFailure.INVALID_CREDENTIALS)
        val payload = JSONObject().put(KEY_NUMBER, encodeNumber(number))
        val request = Request.Builder()
            .url(SEND_OTP_URL)
            .header(HEADER_APP_NAME, APP_NAME)
            .header(HEADER_OS, OS_ANDROID)
            .header(HEADER_DEVICE_TYPE, DEVICE_TYPE_PHONE)
            .post(payload.toString().toRequestBody(JSON_MEDIA_TYPE))
            .build()
        return when (val outcome = callProvider(http, request)) {
            is CallOutcome.Http -> when {
                !outcome.isSuccessful -> ProviderLoginResult.Failed(sendFailure(outcome.code))
                // A 2xx the bounded read could not trust is a protocol failure, not a challenge.
                outcome.body == null -> ProviderLoginResult.Failed(ProviderLoginFailure.SESSION_REJECTED)
                else -> ProviderLoginResult.Continue(
                    ProviderLoginContinuation(
                        provider = provider,
                        kind = ProviderLoginContinuation.Kind.CHALLENGE,
                        adapterState = OtpChallenge(number),
                    ),
                )
            }
            is CallOutcome.Failed -> ProviderLoginResult.Failed(outcome.failure)
        }
    }

    override suspend fun verifyOtp(
        continuation: ProviderLoginContinuation,
        otp: String,
    ): ProviderLoginResult {
        if (continuation.provider != provider) {
            return ProviderLoginResult.Failed(ProviderLoginFailure.SESSION_REJECTED)
        }
        val challenge = continuation.adapterState as? OtpChallenge
            ?: return ProviderLoginResult.Failed(ProviderLoginFailure.SESSION_REJECTED)
        val code = otp.trim()
        if (code.isEmpty()) {
            return ProviderLoginResult.Failed(ProviderLoginFailure.OTP_REJECTED)
        }
        val payload = JSONObject()
            .put(KEY_NUMBER, encodeNumber(challenge.number))
            .put(KEY_OTP, code)
            .put(
                KEY_DEVICE_INFO,
                JSONObject()
                    .put(KEY_CONSUMPTION_DEVICE_NAME, DEVICE_NAME)
                    .put(
                        KEY_INFO,
                        JSONObject()
                            .put(KEY_TYPE, OS_ANDROID)
                            .put(KEY_PLATFORM, JSONObject().put(KEY_NAME, DEVICE_NAME))
                            .put(KEY_ANDROID_ID, deviceId),
                    ),
            )
        val request = Request.Builder()
            .url(VERIFY_OTP_URL)
            .header(HEADER_APP_NAME, APP_NAME)
            .header(HEADER_OS, OS_ANDROID)
            .header(HEADER_DEVICE_TYPE, DEVICE_TYPE_PHONE)
            .post(payload.toString().toRequestBody(JSON_MEDIA_TYPE))
            .build()
        val outcome = callProvider(http, request)
        if (outcome is CallOutcome.Failed) {
            return ProviderLoginResult.Failed(outcome.failure)
        }
        val httpOutcome = outcome as CallOutcome.Http
        if (!httpOutcome.isSuccessful) {
            return ProviderLoginResult.Failed(verifyFailure(httpOutcome.code))
        }
        val body = httpOutcome.body
            ?: return ProviderLoginResult.Failed(ProviderLoginFailure.SESSION_REJECTED)
        val parsed = parseVerifiedCredentials(body)
            ?: return ProviderLoginResult.Failed(ProviderLoginFailure.SESSION_REJECTED)
        if (parsed.authToken.isEmpty()) {
            // A 200 without an authToken is how the endpoint says the OTP was wrong.
            return ProviderLoginResult.Failed(ProviderLoginFailure.OTP_REJECTED)
        }
        val now = clock()
        val expiry = tokenExpiry(parsed.authToken, now)
        if (expiry is TokenExpiry.Expired) {
            // A token the provider already considers expired never becomes a session: the
            // boundary requires the expiry to be at or after the issue time.
            return ProviderLoginResult.Failed(ProviderLoginFailure.SESSION_REJECTED)
        }
        return ProviderLoginResult.Authenticated(
            ProviderSession(
                provider = provider,
                credentials = ProviderCredentials.of(
                    mapOf(
                        CRED_ACCESS_TOKEN to parsed.authToken,
                        CRED_REFRESH_TOKEN to parsed.refreshToken,
                        CRED_SSO_TOKEN to parsed.ssoToken,
                        CRED_CRM to parsed.subscriberId,
                        CRED_UNIQUE_ID to parsed.unique,
                        CRED_DEVICE_ID to deviceId,
                        CRED_LAST_TOKEN_REFRESH to (now / MILLIS_PER_SECOND).toString(),
                        CRED_LAST_SSO_REFRESH to (now / MILLIS_PER_SECOND).toString(),
                    ),
                ),
                account = parsed.subscriberId.takeIf { it.isNotBlank() }?.let { ProviderAccount(it) },
                issuedAtEpochMillis = now,
                expiresAtEpochMillis = (expiry as? TokenExpiry.At)?.epochMillis,
            ),
        )
    }

    /** A verified login body: the tokens the session carries. Never logged. */
    private class VerifiedCredentials(
        val authToken: String,
        val refreshToken: String,
        val ssoToken: String,
        val subscriberId: String,
        val unique: String,
    )

    private fun parseVerifiedCredentials(body: String): VerifiedCredentials? = try {
        val json = JSONObject(body)
        val user = json.optJSONObject(KEY_SESSION_ATTRIBUTES)?.optJSONObject(KEY_USER)
        VerifiedCredentials(
            authToken = json.stringOrEmpty(KEY_AUTH_TOKEN),
            refreshToken = json.stringOrEmpty(KEY_REFRESH_TOKEN),
            ssoToken = json.stringOrEmpty(KEY_SSO_TOKEN),
            subscriberId = user?.stringOrEmpty(KEY_SUBSCRIBER_ID).orEmpty(),
            unique = user?.stringOrEmpty(KEY_UNIQUE).orEmpty(),
        )
    } catch (_: JSONException) {
        // A body that never arrived in one piece is a transport/protocol problem, not a
        // rejected OTP: reporting "invalid OTP" here would send the user to retype a good code.
        null
    }

    private fun JSONObject.stringOrEmpty(key: String): String = opt(key)?.let { it as? String }.orEmpty()

    private fun sendFailure(status: Int): ProviderLoginFailure = when {
        status in 300..399 || status == 408 || status == 429 || status >= 500 ->
            ProviderLoginFailure.PROVIDER_UNAVAILABLE
        else -> ProviderLoginFailure.INVALID_CREDENTIALS
    }

    private fun verifyFailure(status: Int): ProviderLoginFailure = when {
        status in 300..399 || status == 408 || status == 429 || status >= 500 ->
            ProviderLoginFailure.PROVIDER_UNAVAILABLE
        status == 410 -> ProviderLoginFailure.OTP_EXPIRED
        else -> ProviderLoginFailure.OTP_REJECTED
    }

    private companion object {
        // Endpoints and payload shapes copied from src/login.rs (Go: urls.go, utils.go).
        const val REQUEST_TIMEOUT_SECONDS = 20
        const val SEND_OTP_URL = "https://jiotvapi.media.jio.com/userservice/apis/v1/loginotp/send"
        const val VERIFY_OTP_URL = "https://jiotvapi.media.jio.com/userservice/apis/v1/loginotp/verify"
        const val DEVICE_NAME = "SM-G930F"
        const val APP_NAME = "RJIL_JioTV"

        // Credential keys match the Rust server's store schema (src/login.rs `save`) so the later
        // catalogue/playback/refresh slices read one stable schema.
        const val CRED_ACCESS_TOKEN = "accessToken"
        const val CRED_REFRESH_TOKEN = "refreshToken"
        const val CRED_SSO_TOKEN = "ssoToken"
        const val CRED_CRM = "crm"
        const val CRED_UNIQUE_ID = "uniqueId"
        const val CRED_DEVICE_ID = "deviceId"
        const val CRED_LAST_TOKEN_REFRESH = "lastTokenRefreshTime"
        const val CRED_LAST_SSO_REFRESH = "lastSSOTokenRefreshTime"

        const val KEY_NUMBER = "number"
        const val KEY_OTP = "otp"
        const val KEY_DEVICE_INFO = "deviceInfo"
        const val KEY_CONSUMPTION_DEVICE_NAME = "consumptionDeviceName"
        const val KEY_INFO = "info"
        const val KEY_TYPE = "type"
        const val KEY_PLATFORM = "platform"
        const val KEY_NAME = "name"
        const val KEY_ANDROID_ID = "androidId"
        const val KEY_AUTH_TOKEN = "authToken"
        const val KEY_REFRESH_TOKEN = "refreshToken"
        const val KEY_SSO_TOKEN = "ssoToken"
        const val KEY_SESSION_ATTRIBUTES = "sessionAttributes"
        const val KEY_USER = "user"
        const val KEY_SUBSCRIBER_ID = "subscriberId"
        const val KEY_UNIQUE = "unique"

        const val HEADER_APP_NAME = "appname"
        const val HEADER_OS = "os"
        const val HEADER_DEVICE_TYPE = "devicetype"
        const val OS_ANDROID = "android"
        const val DEVICE_TYPE_PHONE = "phone"

        val JSON_MEDIA_TYPE = "application/json".toMediaType()

        /** A stable per-install id, matching the Go/Rust `deviceId` (16 hex characters). */
        fun newDeviceId(): String {
            val bytes = ByteArray(8)
            SecureRandom().nextBytes(bytes)
            return bytes.joinToString(separator = "") { byte ->
                (byte.toInt() and 0xFF).toString(16).padStart(2, '0')
            }
        }

        fun encodeNumber(value: String): String =
            Base64.getEncoder().encodeToString(value.toByteArray(Charsets.UTF_8))
    }
}

/** Mirrors `normalize_indian_mobile`: a bare 10-digit number gains the +91 country code. */
internal fun normalizeIndianMobile(identity: String): String? {
    val trimmed = identity.trim()
    if (trimmed.isEmpty()) return null
    if (trimmed.length == 10 && trimmed.all { it in '0'..'9' }) return "+91$trimmed"
    return trimmed
}

/**
 * What the access token's `exp` claim says about the session's expiry. An opaque token, or an
 * `exp` that is not a positive value representable as epoch millis, has no known expiry; a
 * positive, representable `exp` that has already passed makes the token expired.
 */
internal sealed interface TokenExpiry {
    object Unknown : TokenExpiry

    object Expired : TokenExpiry

    data class At(val epochMillis: Long) : TokenExpiry
}

/**
 * Reads the access token's `exp` claim, in epoch millis, against [nowMillis]. Opaque tokens and
 * claims that cannot be trusted stay [TokenExpiry.Unknown]; `exp * 1000` is only computed for
 * values that fit without overflow, so no representable claim can turn into a bogus past expiry.
 */
internal fun tokenExpiry(token: String, nowMillis: Long): TokenExpiry = try {
    val parts = token.split('.')
    if (parts.size < 3) {
        TokenExpiry.Unknown
    } else {
        val decoded = Base64.getUrlDecoder().decode(padBase64(parts[1]))
        val exp = JSONObject(String(decoded, Charsets.UTF_8)).optLong("exp")
        if (exp <= 0L || exp > MAX_EXP_SECONDS) {
            TokenExpiry.Unknown
        } else {
            val expiryMillis = exp * MILLIS_PER_SECOND
            if (expiryMillis <= nowMillis) TokenExpiry.Expired else TokenExpiry.At(expiryMillis)
        }
    }
} catch (_: IllegalArgumentException) {
    TokenExpiry.Unknown
} catch (_: JSONException) {
    TokenExpiry.Unknown
}

/** Non-JWT fallback refresh timestamps (epoch seconds), as src/token_refresh.rs reads them. */
private const val MILLIS_PER_SECOND = 1000L

/** `exp` values above this would overflow when converted to epoch millis. */
private const val MAX_EXP_SECONDS = Long.MAX_VALUE / MILLIS_PER_SECOND

private fun padBase64(value: String): String {
    val remainder = value.length % 4
    return if (remainder == 0) value else value + "=".repeat(4 - remainder)
}

/** The outcome of one provider call, already read off the network thread. */
private sealed interface CallOutcome {
    /** [body] is null when the response exceeded [MAX_BODY_BYTES]; callers treat that as unusable. */
    class Http(val code: Int, val body: String?) : CallOutcome {
        val isSuccessful: Boolean get() = code in 200..299
    }

    class Failed(val failure: ProviderLoginFailure) : CallOutcome
}

/**
 * Enqueues [request] and resumes with the status and a body capped at [MAX_BODY_BYTES], or a
 * coarse failure. Cancelling the coroutine cancels the call; the derived client's call timeout
 * bounds it either way.
 */
private suspend fun callProvider(client: OkHttpClient, request: Request): CallOutcome =
    suspendCancellableCoroutine { continuation ->
        val call = client.newCall(request)
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(
            object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    // Network/transport trouble only: never a verdict about the credentials.
                    if (continuation.isActive) {
                        continuation.resume(CallOutcome.Failed(ProviderLoginFailure.NETWORK))
                    }
                }

                override fun onResponse(call: Call, response: Response) {
                    val outcome = try {
                        response.use { open -> CallOutcome.Http(open.code, readBounded(open)) }
                    } catch (_: IOException) {
                        CallOutcome.Failed(ProviderLoginFailure.NETWORK)
                    }
                    if (continuation.isActive) {
                        continuation.resume(outcome)
                    }
                }
            },
        )
    }

/**
 * Reads at most [MAX_BODY_BYTES] off the wire, so a hostile or broken reply is never fully
 * buffered or decoded. Reads chunk by chunk from the source, so a chunked body without a
 * Content-Length is bounded the same way; null means the reply was larger than this slice trusts.
 */
private fun readBounded(response: Response): String? {
    val source = response.body.source()
    val buffer = Buffer()
    while (buffer.size <= MAX_BODY_BYTES) {
        val read = source.read(buffer, minOf(MAX_BODY_BYTES + 1L - buffer.size, READ_CHUNK_BYTES))
        if (read == -1L) break
    }
    return if (buffer.size > MAX_BODY_BYTES) null else buffer.readUtf8()
}

private const val MAX_BODY_BYTES = 256L * 1024L
private const val READ_CHUNK_BYTES = 8L * 1024L
