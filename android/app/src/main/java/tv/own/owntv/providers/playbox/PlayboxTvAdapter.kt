package tv.own.owntv.providers.playbox

import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONException
import org.json.JSONObject
import tv.own.owntv.providers.ProviderAdapter
import tv.own.owntv.providers.ProviderCredentials
import tv.own.owntv.providers.ProviderId
import tv.own.owntv.providers.ProviderLoginContinuation
import tv.own.owntv.providers.ProviderLoginFailure
import tv.own.owntv.providers.ProviderLoginResult
import tv.own.owntv.providers.ProviderSession

/**
 * PlayboxTV sign-in, ported from `src/playbox.rs` / `src/playbox_state.rs`
 * (`playboxtv.tv.android.in`, 5.20.1/128).
 *
 * PlayboxTV authenticates with a mobile number and an OTP ([ProviderId.PLAYBOX_TV] advertises
 * `OTP`); password and anonymous sign-in keep the shared `UNSUPPORTED_LOGIN` default. The
 * verification response carries an opaque session token and no refresh method exists anywhere in
 * the shipped app, so the session is issued without an invented expiry: when the provider stops
 * honoring the token, the only honest path is a fresh sign-in. The token, phone and customer id
 * travel only inside the returned [ProviderSession], committed by the Provider Manager through the
 * shared encrypted session flow; this adapter persists nothing itself and never reads or mutates
 * the session manager.
 *
 * The OTP the user types is an argument to [verifyOtp] and is never stored: the in-memory
 * continuation between the two steps holds only the challenged phone number. Requests are bounded
 * by a whole-call timeout and cancellable, and redirect following is disabled outright so a
 * credential-bearing request can never be re-sent to another origin.
 */
class PlayboxTvAdapter(
    client: OkHttpClient,
    private val clock: () -> Long = System::currentTimeMillis,
    requestTimeoutMillis: Long = DEFAULT_REQUEST_TIMEOUT_MILLIS,
) : ProviderAdapter {

    override val provider: ProviderId = ProviderId.PLAYBOX_TV

    private val http: OkHttpClient = client.newBuilder()
        // No PlayboxTV login step legitimately redirects; refusing them all is the guarantee that
        // the phone/OTP form cannot be forwarded to a different origin.
        .followRedirects(false)
        .followSslRedirects(false)
        .callTimeout(requestTimeoutMillis, TimeUnit.MILLISECONDS)
        .build()

    /**
     * The transient, memory-only state between `requestOtp` and `verifyOtp`: the challenged phone
     * number and nothing else. It never contains the OTP, is never persisted, and is dropped when
     * the login flow is abandoned.
     */
    internal class OtpChallenge(val phone: String)

    /** One completed HTTP exchange: either a received reply or a transport-level failure. */
    private sealed interface Reply {
        data class Received(val code: Int, val body: String?) : Reply
        data object Transport : Reply
    }

    override suspend fun requestOtp(identity: String): ProviderLoginResult {
        val phone = normalizeMobileNumber(identity)
        if (phone == null) {
            return ProviderLoginResult.Failed(ProviderLoginFailure.INVALID_CREDENTIALS)
        }
        val form = FormBody.Builder()
            .add(FORM_APP_CODE, APP_CODE)
            .add(FORM_MOBILE, phone)
            .add(FORM_MESSAGE_ID, MESSAGE_ID)
            .add(FORM_COUNTRY, COUNTRY_CODE)
            .build()
        val request = Request.Builder()
            .url(LOGIN_BASE + SEND_OTP_PATH)
            .header(API_KEY_HEADER, COMMUNICATION_KEY)
            .post(form)
            .build()
        return when (val reply = exchange(request)) {
            Reply.Transport -> ProviderLoginResult.Failed(ProviderLoginFailure.NETWORK)
            is Reply.Received -> parseOtpRequest(reply, phone)
        }
    }

    override suspend fun verifyOtp(
        continuation: ProviderLoginContinuation,
        otp: String,
    ): ProviderLoginResult {
        val challenge = continuation.adapterState as? OtpChallenge
        if (continuation.provider != ProviderId.PLAYBOX_TV ||
            continuation.kind != ProviderLoginContinuation.Kind.CHALLENGE ||
            challenge == null
        ) {
            return ProviderLoginResult.Failed(ProviderLoginFailure.SESSION_REJECTED)
        }
        val code = otp.trim()
        if (code.isEmpty()) {
            return ProviderLoginResult.Failed(ProviderLoginFailure.OTP_REJECTED)
        }
        val form = FormBody.Builder()
            .add(FORM_APP_CODE, APP_CODE)
            .add(FORM_MOBILE, challenge.phone)
            .add(FORM_OTP, code)
            .build()
        val request = Request.Builder()
            .url(LOGIN_BASE + VERIFY_OTP_PATH)
            .header(API_KEY_HEADER, COMMUNICATION_KEY)
            .post(form)
            .build()
        return when (val reply = exchange(request)) {
            Reply.Transport -> ProviderLoginResult.Failed(ProviderLoginFailure.NETWORK)
            is Reply.Received -> parseVerification(reply, challenge)
        }
    }

    private fun parseOtpRequest(reply: Reply.Received, phone: String): ProviderLoginResult {
        if (reply.code in 300..399) {
            // Redirects are refused, so this is a refusal, not a hop; the form is never re-sent.
            return ProviderLoginResult.Failed(ProviderLoginFailure.PROVIDER_UNAVAILABLE)
        }
        if (reply.code !in 200..299) {
            return sendRefusal(reply.code.toLong())
        }
        val envelope = try {
            JSONObject(reply.body ?: return ProviderLoginResult.Failed(ProviderLoginFailure.PROVIDER_UNAVAILABLE))
        } catch (_: JSONException) {
            return ProviderLoginResult.Failed(ProviderLoginFailure.PROVIDER_UNAVAILABLE)
        }
        // `playboxgetOTP` starts a challenge only for `statusCode == 200` (`src/playbox.rs`
        // `Client::send_otp`, which reports success only for that status). Any other value - a
        // rejection, a redirect-shaped envelope, an unexpected 2xx, or a status the response does
        // not carry - means no OTP was sent, so the viewer must not be sent to an OTP screen that
        // can never succeed.
        val statusCode = envelope.optLong(STATUS_CODE, 0L)
        if (statusCode != SUCCESS_STATUS) {
            return sendRefusal(statusCode)
        }
        return ProviderLoginResult.Continue(
            ProviderLoginContinuation(
                provider = ProviderId.PLAYBOX_TV,
                kind = ProviderLoginContinuation.Kind.CHALLENGE,
                adapterState = OtpChallenge(phone),
            ),
        )
    }

    private fun parseVerification(
        reply: Reply.Received,
        challenge: OtpChallenge,
    ): ProviderLoginResult {
        if (reply.code in 300..399) {
            return ProviderLoginResult.Failed(ProviderLoginFailure.PROVIDER_UNAVAILABLE)
        }
        val envelope = try {
            JSONObject(reply.body ?: return ProviderLoginResult.Failed(ProviderLoginFailure.PROVIDER_UNAVAILABLE))
        } catch (_: JSONException) {
            if (reply.code !in 200..299) {
                return refused(reply.code, JSONObject())
            }
            return ProviderLoginResult.Failed(ProviderLoginFailure.PROVIDER_UNAVAILABLE)
        }
        if (reply.code !in 200..299) {
            return refused(reply.code, envelope)
        }
        val statusCode = envelope.optLong(STATUS_CODE, 0L)
        if (statusCode >= 400) {
            return refused(statusCode.toInt(), envelope)
        }
        val session = listOfNotNull(
            envelope.optJSONObject(DATA),
            envelope.optJSONObject(RESULT),
        ).firstOrNull { !token(it).isNullOrBlank() }
        if (statusCode != SUCCESS_STATUS || session == null) {
            return ProviderLoginResult.Failed(ProviderLoginFailure.OTP_REJECTED)
        }
        val token = token(session) ?: return ProviderLoginResult.Failed(ProviderLoginFailure.OTP_REJECTED)
        val phone = (session.opt(PHONE) as? String)?.takeIf { it.isNotBlank() } ?: challenge.phone
        val customerId = session.opt(CUSTOMER_ID).let { value ->
            when (value) {
                is String -> value.takeIf { it.isNotBlank() }
                is Number -> value.toString()
                else -> null
            }
        } ?: (session.opt(ID) as? Number)?.toString().orEmpty()
        // The OTP is spent: nothing below carries it, and the challenge is dropped with the flow.
        val providerSession = ProviderSession(
            provider = ProviderId.PLAYBOX_TV,
            credentials = ProviderCredentials.of(
                mapOf(
                    CREDENTIAL_PHONE to phone,
                    CREDENTIAL_TOKEN to token,
                    CREDENTIAL_CUSTOMER_ID to customerId,
                ),
            ),
            account = null,
            issuedAtEpochMillis = clock(),
            // PlayboxTV reports no token lifetime and ships no refresh endpoint; an expired
            // session means a fresh sign-in, which is why no expiry is invented here.
            expiresAtEpochMillis = null,
        )
        return ProviderLoginResult.Authenticated(providerSession)
    }

    private fun refused(status: Int, envelope: JSONObject): ProviderLoginResult {
        if (status == 408 || status == 429 || status >= 500) {
            return ProviderLoginResult.Failed(ProviderLoginFailure.PROVIDER_UNAVAILABLE)
        }
        val message = envelope.optString(MESSAGE)
        return if (message.contains(EXPIRED_MARKER, ignoreCase = true)) {
            ProviderLoginResult.Failed(ProviderLoginFailure.OTP_EXPIRED)
        } else {
            ProviderLoginResult.Failed(ProviderLoginFailure.OTP_REJECTED)
        }
    }

    private fun token(session: JSONObject): String? =
        (session.opt(TOKEN) as? String)?.takeIf { it.isNotBlank() }

    private fun normalizeMobileNumber(identity: String): String? {
        var number = identity.trim()
        if (number.startsWith("+91")) number = number.removePrefix("+91").trim()
        return number.takeIf { it.length == 10 && it.all { digit -> digit in '0'..'9' } }
    }

    /**
     * Coarse mapping for a refused OTP *send*. Only a 4xx that rejects the number itself is the
     * viewer's to fix; a transient status (408/429/5xx), a redirect-shaped envelope status and a
     * status the response does not carry are retryable provider failures instead.
     */
    private fun sendRefusal(status: Long): ProviderLoginResult.Failed =
        ProviderLoginResult.Failed(
            if (status in 400L..499L && status != 408L && status != 429L) {
                ProviderLoginFailure.INVALID_CREDENTIALS
            } else {
                ProviderLoginFailure.PROVIDER_UNAVAILABLE
            },
        )

    private suspend fun exchange(request: Request): Reply = try {
        http.newCall(request).awaitReply()
    } catch (cancellation: CancellationException) {
        throw cancellation
    } catch (_: IOException) {
        Reply.Transport
    }

    private suspend fun Call.awaitReply(): Reply = suspendCancellableCoroutine { continuation ->
        enqueue(
            object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (continuation.isCancelled) return
                    continuation.resumeWith(Result.failure(e))
                }

                override fun onResponse(call: Call, response: Response) {
                    val reply = try {
                        response.use { open ->
                            val text = open.body.source().let { source ->
                                val buffer = okio.Buffer()
                                while (buffer.size <= MAX_BODY_BYTES) {
                                    val count = source.read(buffer, minOf(MAX_BODY_BYTES + 1L - buffer.size, READ_CHUNK_BYTES))
                                    if (count == -1L) break
                                }
                                if (buffer.size > MAX_BODY_BYTES) null else buffer.readUtf8()
                            }
                            Reply.Received(open.code, text)
                        }
                    } catch (_: IOException) {
                        Reply.Transport
                    }
                    if (continuation.isActive) continuation.resumeWith(Result.success(reply))
                }
            },
        )
        // Abandoning the coroutine cancels the call: the provider request stops, not just the awaiter.
        continuation.invokeOnCancellation { cancel() }
    }

    private companion object {
        const val DEFAULT_REQUEST_TIMEOUT_MILLIS = 20_000L
        const val MAX_BODY_BYTES = 64L * 1024L
        const val READ_CHUNK_BYTES = 8L * 1024L

        // Bases recovered from the shipped app's `LoginAPIService` (see `src/playbox.rs`).
        const val LOGIN_BASE = "https://h6el578034.execute-api.ap-south-1.amazonaws.com/prod/v2/"
        const val SEND_OTP_PATH = "communication"
        const val VERIFY_OTP_PATH = "communication/otp/verify"
        const val API_KEY_HEADER = "X-API-Key"
        const val COMMUNICATION_KEY = "3NpDTqFKDC1WILqOcoS6b28IJyfETN9M6gXM4Kba"

        // `playboxgetOTP` form values (`PlayEvent.TYPE`, literal 10, `checkCountryCode` "in").
        const val FORM_APP_CODE = "appCode"
        const val FORM_MOBILE = "mobileNo"
        const val FORM_MESSAGE_ID = "messageId"
        const val FORM_COUNTRY = "countryCode"
        const val FORM_OTP = "otp"
        const val APP_CODE = "play"
        const val MESSAGE_ID = "10"
        const val COUNTRY_CODE = "in"

        // Envelope field names from `playbox::OtpEnvelope` / `SessionData`.
        const val STATUS_CODE = "statusCode"
        const val MESSAGE = "message"
        const val DATA = "data"
        const val RESULT = "result"
        const val TOKEN = "token"
        const val PHONE = "phone"
        const val CUSTOMER_ID = "customer_id"
        const val ID = "id"
        const val SUCCESS_STATUS = 200L
        const val EXPIRED_MARKER = "expire"

        // Session credential keys (names only in diagnostics; values are secrets).
        const val CREDENTIAL_PHONE = "phone"
        const val CREDENTIAL_TOKEN = "token"
        const val CREDENTIAL_CUSTOMER_ID = "customer_id"
    }
}
