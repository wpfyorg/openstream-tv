package tv.own.owntv.providers.tataplay

import java.io.IOException
import java.security.SecureRandom
import java.util.Base64
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resumeWithException
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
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
 * Tata Play Smart sign-in, the OTP + subscriber-selection flow ported from `src/tataplay.rs`.
 *
 * The upstream contract comes from the `com.tataplay.livetv` 1.0.10 Retrofit layer, so the header
 * names are not the obvious guesses: the app version travels as `appVersion`, and
 * `device_details` carries the serialized `DeviceDetails` model.
 *
 * The flow is three adapter calls, driven by the UI's pending login:
 * 1. [requestOtp] posts the RMN and returns a [ProviderLoginContinuation.Kind.ACCOUNT_SELECTION]
 *    continuation listing only the LIT/DTH subscribers the login JWT authorizes;
 * 2. [selectAccount] accepts one of those accounts and returns a
 *    [ProviderLoginContinuation.Kind.CHALLENGE] continuation that binds it to the OTP challenge;
 * 3. [verifyOtp] validates the OTP for that subscriber and returns the session.
 *
 * The pending challenge (RMN, login JWT, offered subscribers) lives only inside the continuation's
 * opaque adapter state. It is never persisted, never rendered, and never carries the OTP: the OTP
 * is a [verifyOtp] argument that the adapter does not keep after the request.
 *
 * The synthetic device identity is per adapter instance, and verification binds it upstream inside
 * `device_details`. The session therefore carries that same `device_id`, so the authenticated
 * catalogue presents the identity the login bound instead of a second one (the Rust client keeps
 * its `Device` in the store and presents it on each catalogue, playback and session request for
 * the same reason).
 *
 * Network I/O is bounded by [HTTP_TIMEOUT_SECONDS] and cancellable: cancelling the calling
 * coroutine cancels the in-flight OkHttp call. Each login reply is read off the wire up to
 * [MAX_BODY_BYTES] before it is buffered, so an oversized envelope is refused on both endpoints
 * (including a non-2xx, which is still classified by status) instead of being loaded whole. The
 * adapter derives its own client with redirects
 * disabled so a 3xx from the provider can never forward the bearer credentials it sends to
 * another origin.
 */
class TataPlayAdapter(
    client: OkHttpClient,
    private val nowEpochMillis: () -> Long = System::currentTimeMillis,
) : ProviderAdapter {

    override val provider: ProviderId = ProviderId.TATA_PLAY

    private val http: OkHttpClient = client.newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .callTimeout(HTTP_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .build()

    /** Synthetic device identity, mirroring the Rust client's `Device`. */
    private val deviceId: String = newDeviceId()

    override suspend fun requestOtp(identity: String): ProviderLoginResult {
        val rmn = identity.trim()
        if (rmn.isEmpty()) return ProviderLoginResult.Failed(ProviderLoginFailure.INVALID_CREDENTIALS)
        return runLogin {
            val response = post(
                path = "login-service/pub/api/v3/signin/generate/otp",
                body = JSONObject().put("rmn", rmn).put("sid", ""),
                headers = mapOf(HEADER_APP_VERSION to VERSION_NAME, HEADER_PLATFORM to PLATFORM),
                deviceDetails = false,
            )
            if (!response.isSuccessful) {
                return@runLogin ProviderLoginResult.Failed(statusFailure(response.statusCode, verifying = false))
            }
            val data = response.payload()
            val jwtToken = data.stringOrEmpty("jwtToken").trim()
            if (jwtToken.isEmpty()) {
                return@runLogin ProviderLoginResult.Failed(ProviderLoginFailure.SESSION_REJECTED)
            }
            val accounts = decodeLoginRefs(jwtToken)
            if (accounts.isEmpty()) {
                // No LIT/DTH subscriber means no account this app may play; never offer one.
                return@runLogin ProviderLoginResult.Failed(ProviderLoginFailure.SESSION_REJECTED)
            }
            ProviderLoginResult.Continue(
                ProviderLoginContinuation(
                    provider = ProviderId.TATA_PLAY,
                    kind = ProviderLoginContinuation.Kind.ACCOUNT_SELECTION,
                    accounts = accounts.map { account ->
                        ProviderAccount(
                            id = account.refId,
                            label = account.nativeName.takeIf { it.isNotBlank() },
                        )
                    },
                    adapterState = OtpChallenge(rmn = rmn, jwtToken = jwtToken, accounts = accounts),
                ),
            )
        }
    }

    override suspend fun selectAccount(
        continuation: ProviderLoginContinuation,
        account: ProviderAccount,
    ): ProviderLoginResult {
        val challenge = continuation
            .takeIf {
                it.provider == ProviderId.TATA_PLAY &&
                    it.kind == ProviderLoginContinuation.Kind.ACCOUNT_SELECTION
            }
            ?.adapterState as? OtpChallenge
            ?: return ProviderLoginResult.Failed(ProviderLoginFailure.SESSION_REJECTED)
        // The choice must be one the challenge actually authorised, not any account id a caller
        // passes in. An unrelated account is refused before any upstream request is made.
        val selected = challenge.accounts.firstOrNull { it.refId == account.id }
            ?: return ProviderLoginResult.Failed(ProviderLoginFailure.ACCOUNT_NOT_FOUND)
        return ProviderLoginResult.Continue(
            ProviderLoginContinuation(
                provider = ProviderId.TATA_PLAY,
                kind = ProviderLoginContinuation.Kind.CHALLENGE,
                adapterState = PendingSelection(challenge = challenge, selected = selected),
            ),
        )
    }

    override suspend fun verifyOtp(
        continuation: ProviderLoginContinuation,
        otp: String,
    ): ProviderLoginResult {
        val pending = continuation
            .takeIf {
                it.provider == ProviderId.TATA_PLAY &&
                    it.kind == ProviderLoginContinuation.Kind.CHALLENGE
            }
            ?.adapterState as? PendingSelection
            ?: return ProviderLoginResult.Failed(ProviderLoginFailure.SESSION_REJECTED)
        val authorization = otp.trim()
        if (authorization.isEmpty()) {
            return ProviderLoginResult.Failed(ProviderLoginFailure.OTP_REJECTED)
        }
        return runLogin {
            val body = JSONObject()
                .put("authorization", authorization)
                .put("rmn", pending.challenge.rmn)
                // The web login only ever verifies with refIdMode=false, so `sid` stays empty and
                // the chosen subscriber travels in `refId`.
                .put("sid", "")
                .put("refId", pending.selected.refId)
                .put("loginOption", "OTP")
                .put("jwtToken", pending.challenge.jwtToken)
                .put("litTestLoginFlow", true)
                .put("mixPanelId", "")
                .put("moEngageId", "")
            val response = post(
                path = "login-service/pub/api/v3/signin/validate/otp",
                body = body,
                headers = mapOf(HEADER_APP_VERSION to VERSION_NAME, HEADER_PLATFORM to PLATFORM),
                deviceDetails = true,
            )
            if (!response.isSuccessful) {
                // A wrong or spent OTP comes back as a non-2xx; the OTP is never echoed back.
                return@runLogin ProviderLoginResult.Failed(statusFailure(response.statusCode, verifying = true))
            }
            val session = sessionFromResponse(response.payload(), pending.selected)
                ?: return@runLogin ProviderLoginResult.Failed(ProviderLoginFailure.SESSION_REJECTED)
            ProviderLoginResult.Authenticated(session)
        }
    }

    /**
     * Runs one provider exchange on the IO dispatcher, translating transport and payload faults
     * into the coarse login failures. Provider text never reaches the caller.
     */
    private suspend fun runLogin(
        block: suspend () -> ProviderLoginResult,
    ): ProviderLoginResult = try {
        withContext(Dispatchers.IO) { block() }
    } catch (e: IOException) {
        ProviderLoginResult.Failed(ProviderLoginFailure.NETWORK)
    } catch (e: MalformedResponse) {
        ProviderLoginResult.Failed(ProviderLoginFailure.SESSION_REJECTED)
    } catch (e: JSONException) {
        ProviderLoginResult.Failed(ProviderLoginFailure.SESSION_REJECTED)
    } catch (e: IllegalArgumentException) {
        ProviderLoginResult.Failed(ProviderLoginFailure.SESSION_REJECTED)
    }

    private suspend fun post(
        path: String,
        body: JSONObject,
        headers: Map<String, String>,
        deviceDetails: Boolean,
    ): CompletedResponse {
        val builder = Request.Builder()
            .url(BASE_URL + path)
            .post(body.toString().toRequestBody(JSON))
        headers.forEach { (name, value) -> builder.header(name, value) }
        if (deviceDetails) {
            builder.header(HEADER_DEVICE_DETAILS, deviceDetails())
        } else {
            builder.header("deviceId", deviceId)
            builder.header("deviceName", DEVICE_NAME)
        }
        return execute(builder.build())
    }

    /** Enqueues the call so coroutine cancellation aborts it instead of leaking the exchange. */
    private suspend fun execute(request: Request): CompletedResponse =
        suspendCancellableCoroutine { continuation ->
            val call = http.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    continuation.resumeWithException(e)
                }

                override fun onResponse(call: Call, response: Response) {
                    val completed = try {
                        response.use { raw ->
                            CompletedResponse(raw.code, readBounded(raw))
                        }
                    } catch (e: IOException) {
                        continuation.resumeWithException(e)
                        return
                    }
                    // Resuming after cancellation is a no-op; the body above is already closed.
                    continuation.resume(completed) { _, _, _ -> }
                }
            })
        }

    /**
     * Reads at most [MAX_BODY_BYTES] of [response] before it is buffered, so a hostile or broken
     * provider cannot balloon memory on either login endpoint. The declared length is checked
     * first, then the stream is drained one byte past the cap so a reply without a
     * `Content-Length` is bounded too. Null means the reply was too large; the caller still
     * classifies a non-2xx by its status, and a 2xx as a coarse protocol failure.
     *
     * The capped bytes are decoded through `ResponseBody.string()`, so a byte-order mark is
     * stripped and the header charset is honoured exactly as the previous unbounded read did; the
     * live source itself is never read past the cap.
     */
    private fun readBounded(response: Response): String? {
        val body = response.body
        if (body.contentLength() > MAX_BODY_BYTES) return null
        val source = body.source()
        val buffer = Buffer()
        while (buffer.size <= MAX_BODY_BYTES) {
            val read = source.read(buffer, minOf(MAX_BODY_BYTES + 1L - buffer.size, READ_CHUNK_BYTES))
            if (read == -1L) break
        }
        if (buffer.size > MAX_BODY_BYTES) return null
        return buffer.readByteString().toResponseBody(body.contentType()).string()
    }

    private fun sessionFromResponse(data: JSONObject, selected: TataPlayLoginRef): ProviderSession? {
        val accessToken = data.stringOrEmpty("accessToken").trim()
        if (accessToken.isEmpty()) return null
        val sid = data.optJSONObject("userDetails")?.stringOrEmpty("sid")?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: data.stringOrEmpty("sid").trim()
        val credentials = linkedMapOf(
            "access_token" to accessToken,
            // The device id this login bound in `device_details`; later provider requests that carry
            // a device identity must present this one, not a freshly invented id.
            CRED_DEVICE_ID to deviceId,
        )
        data.stringOrEmpty("refreshToken").trim().takeIf { it.isNotEmpty() }
            ?.let { credentials["refresh_token"] = it }
        data.stringOrEmpty("subscriberId").trim().takeIf { it.isNotEmpty() }
            ?.let { credentials["subscriber_id"] = it }
        sid.takeIf { it.isNotEmpty() }?.let { credentials["sid"] = it }
        return ProviderSession(
            provider = ProviderId.TATA_PLAY,
            credentials = ProviderCredentials.of(credentials),
            account = ProviderAccount(
                id = selected.refId,
                label = selected.nativeName.takeIf { it.isNotBlank() },
            ),
            issuedAtEpochMillis = nowEpochMillis(),
            // The Tata Play login response does not state when the token stops being valid.
            expiresAtEpochMillis = null,
        )
    }

    private fun JSONObject.stringOrEmpty(key: String): String = opt(key)?.let { it as? String }.orEmpty()

    private fun deviceDetails(): String = JSONObject()
        .put("device_type", "android")
        .put("device_platform", "tv")
        .put("device_id", deviceId)
        .put("device_category", "open")
        .put("os_version", "13")
        .put("os", "13")
        .put("model_id", "PC")
        .put("model_name", "PC")
        .put("model_name_ascii", "PC")
        .put("screen_height", "1080")
        .put("screen_width", "1920")
        .put("manufacturer", "OpenStream")
        .put("location", "")
        .put("sname", "PC")
        .put("brand", "PC")
        .put("sdk_version", "33")
        .put("uhd", false)
        .put("app_version", VERSION_NAME)
        .put("app_version_name", VERSION_NAME)
        .put("app_version_code", VERSION_CODE.toString())
        .put("os_version_dot", "132")
        .put("os_version_major", "1111")
        .put("os_version_minor", "1212")
        .put("referer_platform", "chrome")
        .put("year_of_release", "1987")
        .put("pl", "ios")
        .put("lo", "en-us")
        .put("app", "11")
        .put("dn", "PC")
        .put("bv", 133)
        .put("bn", "CHROME")
        .put("model", "PC")
        .put("new_deviceID", "")
        .put("old_deviceID", "")
        .toString()

    /**
     * The subscriber choices encoded in the login JWT. Only accounts whose services include LIT or
     * DTH are playable in this app, matching the Rust client's filter.
     */
    private fun decodeLoginRefs(jwt: String): List<TataPlayLoginRef> {
        val encoded = jwt.split('.').getOrNull(1)?.takeIf { it.isNotEmpty() } ?: return emptyList()
        val decoded = try {
            Base64.getUrlDecoder().decode(encoded)
        } catch (e: IllegalArgumentException) {
            try {
                Base64.getMimeDecoder().decode(encoded)
            } catch (e: IllegalArgumentException) {
                return emptyList()
            }
        }
        val payload = try {
            JSONObject(String(decoded, Charsets.UTF_8))
        } catch (e: JSONException) {
            return emptyList()
        } catch (e: IllegalArgumentException) {
            return emptyList()
        }
        val refIds = payload.optJSONArray("refIds") ?: return emptyList()
        return buildList {
            for (index in 0 until refIds.length()) {
                val candidate = refIds.optJSONObject(index) ?: continue
                val services = candidate.optJSONArray("services")?.let { array ->
                    buildList {
                        for (serviceIndex in 0 until array.length()) {
                            array.opt(serviceIndex).credentialId()?.takeIf { it.isNotBlank() }?.let(::add)
                        }
                    }
                }.orEmpty()
                if (services.none { service ->
                        val upper = service.uppercase(Locale.ROOT)
                        AUTHORIZED_SERVICES.any(upper::contains)
                    }
                ) {
                    continue
                }
                val refId = candidate.opt("refId").credentialId()?.trim().orEmpty()
                if (refId.isEmpty()) continue
                add(
                    TataPlayLoginRef(
                        refId = refId,
                        services = services,
                        accountServiceType = candidate.optString("accountServiceType").trim(),
                        nativeName = candidate.optString("nativeName").trim(),
                    ),
                )
            }
        }
    }

    /** Rust accepts numeric subscriber identifiers; credentials/tokens must remain JSON strings. */
    private fun Any?.credentialId(): String? = when (this) {
        is String -> this
        is Number -> toString()
        else -> null
    }

    private val CompletedResponse.isSuccessful: Boolean get() = statusCode in 200..299

    /** An upstream refusal: a client error is an input/credential problem, anything else a fault. */
    private fun statusFailure(statusCode: Int, verifying: Boolean): ProviderLoginFailure = when {
        statusCode == 408 || statusCode == 429 || statusCode in 300..399 || statusCode >= 500 ->
            ProviderLoginFailure.PROVIDER_UNAVAILABLE
        verifying && statusCode in 400..499 -> ProviderLoginFailure.OTP_REJECTED
        statusCode in 400..499 -> ProviderLoginFailure.INVALID_CREDENTIALS
        else -> ProviderLoginFailure.PROVIDER_UNAVAILABLE
    }

    private fun CompletedResponse.payload(): JSONObject {
        // A reply over the body cap is never parsed: a 2xx is reported as the same coarse
        // protocol failure an unparsable payload produces.
        val text = body ?: throw MalformedResponse()
        val root = try {
            JSONObject(text)
        } catch (e: JSONException) {
            throw MalformedResponse()
        }
        return root.optJSONObject("data") ?: root
    }

    private class CompletedResponse(val statusCode: Int, val body: String?)

    private class MalformedResponse : Exception()

    private class OtpChallenge(
        val rmn: String,
        val jwtToken: String,
        val accounts: List<TataPlayLoginRef>,
    ) {
        override fun toString(): String = "OtpChallenge(redacted)"
    }

    private class PendingSelection(val challenge: OtpChallenge, val selected: TataPlayLoginRef) {
        override fun toString(): String = "PendingSelection(redacted)"
    }

    private companion object {
        const val BASE_URL = "https://tm.tapi.videoready.tv/"
        const val VERSION_NAME = "1.0.10"
        const val VERSION_CODE = 101
        const val PLATFORM = "STV"
        const val HEADER_APP_VERSION = "appVersion"
        const val HEADER_PLATFORM = "platform"
        const val HEADER_DEVICE_DETAILS = "device_details"
        const val DEVICE_NAME = "OpenStream TV"

        /** Credential key for the synthetic device id the login bound; non-secret identity. */
        const val CRED_DEVICE_ID = "device_id"
        const val HTTP_TIMEOUT_SECONDS = 15L

        /** Login envelopes are small; anything larger is not this endpoint's reply. */
        const val MAX_BODY_BYTES = 256L * 1024L
        const val READ_CHUNK_BYTES = 8L * 1024L
        val AUTHORIZED_SERVICES = listOf("LIT", "DTH")
        val JSON = "application/json; charset=utf-8".toMediaType()

        fun newDeviceId(): String {
            val bytes = ByteArray(8)
            SecureRandom().nextBytes(bytes)
            return bytes.joinToString("") { byte -> "%02x".format(byte) }
        }
    }
}

/** One subscriber entry decoded from the login JWT; [toString] keeps it out of logs. */
internal data class TataPlayLoginRef(
    val refId: String,
    val services: List<String>,
    val accountServiceType: String,
    val nativeName: String,
) {
    override fun toString(): String = "TataPlayLoginRef(redacted)"
}
