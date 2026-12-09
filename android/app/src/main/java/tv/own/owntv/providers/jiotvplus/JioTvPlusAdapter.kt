package tv.own.owntv.providers.jiotvplus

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
import org.json.JSONArray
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
 * The device identity the JioTV+ client presents (Go/Rust `Device`, `src/extras.rs`). A new
 * [JioTvPlusAdapter] generates a fresh one; the signed-in session persists it so the later
 * catalogue/playback work keeps using the device slot the login used.
 */
data class JioTvPlusDevice(
    val androidId: String,
    val model: String = JioTvPlusDeviceDefaults.MODEL,
    val manufacturer: String = JioTvPlusDeviceDefaults.MANUFACTURER,
    val osVersion: String = JioTvPlusDeviceDefaults.OS_VERSION,
) {
    /** Device identity is credential-adjacent: never rendered. */
    override fun toString(): String = "JioTvPlusDevice(redacted)"

    private object JioTvPlusDeviceDefaults {
        const val MODEL = "AFTKA"
        const val MANUFACTURER = "Amazon"
        const val OS_VERSION = "9"
    }

    companion object {
        /** Matches `Device::new` in src/extras.rs: an 8-byte hex android id, Fire TV profile. */
        fun new(): JioTvPlusDevice {
            val bytes = ByteArray(8)
            SecureRandom().nextBytes(bytes)
            val androidId = bytes.joinToString(separator = "") { byte ->
                (byte.toInt() and 0xFF).toString(16).padStart(2, '0')
            }
            return JioTvPlusDevice(androidId = androidId)
        }
    }
}

/**
 * Signs a viewer in to JioTV+ with an OTP and the post-verification token exchange, porting
 * `src/extras.rs` (`Client::send_otp`/`Client::verify_otp`/`Client::exchange_token`) and the
 * pending-connection flow of `src/extras_state.rs`. The adapter only talks to the provider: the UI
 * owns the [tv.own.owntv.providers.ProviderSessionManager] flow and commits the returned session.
 *
 * The [OkHttpClient] the app already builds is reused, but every call runs on a derived client that
 * refuses redirects (so credentials can never be replayed against another origin), bounds the
 * whole call to [REQUEST_TIMEOUT_SECONDS] seconds and reads at most [MAX_BODY_BYTES] of the reply.
 * Calls are enqueued asynchronously and cancelled with the coroutine, so leaving the login screen
 * cannot leave a request running.
 *
 * Flow: [requestOtp] sends the OTP for the number; when the number has several fibre connections
 * the result is an account selection first (the same MSISDN/FLN choice the Rust server offers) and
 * [selectAccount] sends the OTP for the chosen connection; [verifyOtp] then verifies the code and
 * exchanges the verified SSO token for the playback tokens.
 *
 * Nothing here logs. Challenges are transient in-memory objects that redact their content, the OTP
 * the user types lives only in the [verifyOtp] argument, and failures are coarse reasons — never an
 * upstream message. A returned [ProviderSession] carries the credential keys the Rust server stores
 * (Go `Credentials` tags: `ssoToken`, `subscriberId`, `unique`, `userId`, `authToken`,
 * `refreshToken`, plus `number`) together with the device identity the subscription entitlement
 * check and playback need, so the later catalogue/playback/refresh work reads one stable schema.
 */
class JioTvPlusAdapter(
    client: OkHttpClient,
    private val device: JioTvPlusDevice = JioTvPlusDevice.new(),
    private val clock: () -> Long = { System.currentTimeMillis() },
) : ProviderAdapter {

    private val http = client.newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .callTimeout(REQUEST_TIMEOUT_SECONDS.toLong(), TimeUnit.SECONDS)
        .build()

    override val provider: ProviderId = ProviderId.JIOTV_PLUS

    init {
        require(device.androidId.isNotBlank()) { "device androidId must not be blank" }
    }

    /**
     * A pending JioTV+ login: the normalized number, the challenge identifier the last send
     * returned (empty until an OTP is actually sent), and the connections on the number.
     * Memory-only and redacted in logs; never an OTP.
     */
    private class LoginChallenge(
        val number: String,
        val identifier: String,
        val connections: List<Connection> = emptyList(),
    ) {
        override fun toString(): String = "LoginChallenge(redacted)"
    }

    /** One selectable fibre connection (Go/Rust `Connection`, `src/extras.rs`). */
    private class Connection(val identifier: String, val productName: String)

    override suspend fun requestOtp(identity: String): ProviderLoginResult {
        val number = normalizeNumber(identity)
            ?: return ProviderLoginResult.Failed(ProviderLoginFailure.INVALID_CREDENTIALS)
        return when (val outcome = sendOtp(number, identifierId = "")) {
            is CallOutcome.Http -> {
                if (!outcome.isSuccessful) {
                    return ProviderLoginResult.Failed(outcome.sendOtpFailure())
                }
                val body = outcome.body
                    ?: return ProviderLoginResult.Failed(ProviderLoginFailure.SESSION_REJECTED)
                val parsed = parseSendOtp(body)
                    ?: return ProviderLoginResult.Failed(ProviderLoginFailure.SESSION_REJECTED)
                if (parsed.connections.isNotEmpty()) {
                    ProviderLoginResult.Continue(
                        ProviderLoginContinuation(
                            provider = provider,
                            kind = ProviderLoginContinuation.Kind.ACCOUNT_SELECTION,
                            accounts = parsed.connections.map { connection ->
                                ProviderAccount(
                                    id = connection.identifier,
                                    label = connection.productName.takeIf { it.isNotBlank() },
                                )
                            },
                            adapterState = LoginChallenge(
                                number = number,
                                identifier = parsed.identifier,
                                connections = parsed.connections,
                            ),
                        ),
                    )
                } else if (parsed.identifier.isEmpty()) {
                    // The provider neither listed connections nor actually sent an OTP.
                    ProviderLoginResult.Failed(ProviderLoginFailure.PROVIDER_UNAVAILABLE)
                } else {
                    ProviderLoginResult.Continue(
                        ProviderLoginContinuation(
                            provider = provider,
                            kind = ProviderLoginContinuation.Kind.CHALLENGE,
                            adapterState = LoginChallenge(number, parsed.identifier),
                        ),
                    )
                }
            }
            is CallOutcome.Failed -> ProviderLoginResult.Failed(outcome.failure)
        }
    }

    override suspend fun selectAccount(
        continuation: ProviderLoginContinuation,
        account: ProviderAccount,
    ): ProviderLoginResult {
        if (continuation.provider != provider) {
            return ProviderLoginResult.Failed(ProviderLoginFailure.SESSION_REJECTED)
        }
        if (continuation.kind != ProviderLoginContinuation.Kind.ACCOUNT_SELECTION) {
            return ProviderLoginResult.Failed(ProviderLoginFailure.SESSION_REJECTED)
        }
        val challenge = continuation.adapterState as? LoginChallenge
            ?: return ProviderLoginResult.Failed(ProviderLoginFailure.SESSION_REJECTED)
        if (challenge.connections.none { it.identifier == account.id }) {
            return ProviderLoginResult.Failed(ProviderLoginFailure.ACCOUNT_NOT_FOUND)
        }
        return when (val outcome = sendOtp(challenge.number, identifierId = account.id)) {
            is CallOutcome.Http -> {
                if (!outcome.isSuccessful) {
                    return ProviderLoginResult.Failed(outcome.sendOtpFailure())
                }
                val body = outcome.body
                    ?: return ProviderLoginResult.Failed(ProviderLoginFailure.SESSION_REJECTED)
                val parsed = parseSendOtp(body)
                    ?: return ProviderLoginResult.Failed(ProviderLoginFailure.SESSION_REJECTED)
                if (parsed.identifier.isEmpty()) {
                    ProviderLoginResult.Failed(ProviderLoginFailure.PROVIDER_UNAVAILABLE)
                } else {
                    ProviderLoginResult.Continue(
                        ProviderLoginContinuation(
                            provider = provider,
                            kind = ProviderLoginContinuation.Kind.CHALLENGE,
                            adapterState = LoginChallenge(challenge.number, parsed.identifier),
                        ),
                    )
                }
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
        if (continuation.kind != ProviderLoginContinuation.Kind.CHALLENGE) {
            return ProviderLoginResult.Failed(ProviderLoginFailure.SESSION_REJECTED)
        }
        val challenge = continuation.adapterState as? LoginChallenge
            ?: return ProviderLoginResult.Failed(ProviderLoginFailure.SESSION_REJECTED)
        val code = otp.trim()
        if (code.isEmpty() || challenge.identifier.isEmpty()) {
            return ProviderLoginResult.Failed(ProviderLoginFailure.OTP_REJECTED)
        }
        val payload = JSONObject()
            .put(
                KEY_DEVICE_INFO,
                JSONObject()
                    .put(KEY_CONSUMPTION_DEVICE_NAME, device.model)
                    .put(
                        KEY_INFO,
                        JSONObject()
                            .put(KEY_ANDROID_ID, device.androidId)
                            .put(KEY_PLATFORM, JSONObject().put(KEY_NAME, device.model))
                            .put(KEY_TYPE, OS_ANDROID),
                    ),
            )
            .put(KEY_IDENTIFIER, challenge.identifier)
            .put(KEY_OTP, code)
            .put(KEY_REMEMBER_USER, REMEMBER_USER)
            .put(KEY_UPGRADE_AUTH, UPGRADE_AUTH)
        val request = Request.Builder()
            .url(VERIFY_OTP_URL)
            .header(HEADER_USER_AGENT, CLIENT_USER_AGENT)
            .apply { LOGIN_HEADERS.forEach { (name, value) -> header(name, value(device)) } }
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
        val verifiedBody = httpOutcome.body
            ?: return ProviderLoginResult.Failed(ProviderLoginFailure.SESSION_REJECTED)
        val verified = parseVerifiedCredentials(verifiedBody)
            ?: return ProviderLoginResult.Failed(ProviderLoginFailure.SESSION_REJECTED)
        if (verified.ssoToken.isBlank()) {
            return ProviderLoginResult.Failed(ProviderLoginFailure.OTP_REJECTED)
        }
        val exchanged = when (val exchange = exchangeToken(challenge.number, verified.ssoToken, verified.subscriberId)) {
            is CallOutcome.Failed -> return ProviderLoginResult.Failed(ProviderLoginFailure.VERIFIED_SIGN_IN_UNAVAILABLE)
            is CallOutcome.Http -> exchange
        }
        if (!exchanged.isSuccessful) {
            // Verification already succeeded. Neither a service outage nor an exchange refusal
            // is evidence of a bad code. Do not reuse the code or install a partial session.
            val unavailable = exchanged.code in 300..399 || exchanged.code in setOf(408, 429) || exchanged.code >= 500
            return ProviderLoginResult.Failed(if (unavailable) ProviderLoginFailure.VERIFIED_SIGN_IN_UNAVAILABLE
                else ProviderLoginFailure.VERIFIED_SIGN_IN_INCOMPLETE)
        }
        val tokens = exchanged.body?.let(::parseExchangedTokens)
            ?: return ProviderLoginResult.Failed(ProviderLoginFailure.VERIFIED_SIGN_IN_INCOMPLETE)
        if (tokens.authToken.isBlank()) {
            return ProviderLoginResult.Failed(ProviderLoginFailure.VERIFIED_SIGN_IN_INCOMPLETE)
        }
        val now = clock()
        val expiry = tokenExpiry(tokens.authToken, now)
        if (expiry is TokenExpiry.Expired) {
            // A token the provider already considers expired never becomes a session: the
            // boundary requires the expiry to be at or after the issue time.
            return ProviderLoginResult.Failed(ProviderLoginFailure.VERIFIED_SIGN_IN_INCOMPLETE)
        }
        val subscriberId = tokens.subscriberId.ifEmpty { verified.subscriberId }
        return ProviderLoginResult.Authenticated(
            ProviderSession(
                provider = provider,
                credentials = ProviderCredentials.of(
                    mapOf(
                        CRED_NUMBER to challenge.number,
                        CRED_SSO_TOKEN to verified.ssoToken,
                        CRED_SUBSCRIBER_ID to subscriberId,
                        CRED_UNIQUE to verified.unique,
                        CRED_USER_ID to tokens.userId,
                        CRED_AUTH_TOKEN to tokens.authToken,
                        CRED_REFRESH_TOKEN to tokens.refreshToken,
                        CRED_DEVICE_ANDROID_ID to device.androidId,
                        CRED_DEVICE_MODEL to device.model,
                        CRED_DEVICE_MANUFACTURER to device.manufacturer,
                        CRED_DEVICE_OS_VERSION to device.osVersion,
                    ),
                ),
                account = subscriberId.takeIf { it.isNotBlank() }?.let { ProviderAccount(it) },
                issuedAtEpochMillis = now,
                expiresAtEpochMillis = (expiry as? TokenExpiry.At)?.epochMillis,
            ),
        )
    }

    /** A verified login body: the SSO-level credentials the exchange builds on. Never logged. */
    private class VerifiedCredentials(
        val ssoToken: String,
        val subscriberId: String,
        val unique: String,
    )

    private fun parseVerifiedCredentials(body: String): VerifiedCredentials? = try {
        val json = JSONObject(body)
        val user = json.optJSONObject(KEY_SESSION_ATTRIBUTES)?.optJSONObject(KEY_USER)
        VerifiedCredentials(
            ssoToken = json.stringOrEmpty(KEY_SSO_TOKEN),
            subscriberId = user?.stringOrEmpty(KEY_SUBSCRIBER_ID).orEmpty(),
            unique = user?.stringOrEmpty(KEY_UNIQUE).orEmpty(),
        )
    } catch (_: JSONException) {
        // Not a rejected OTP: a body that never arrived in one piece is a protocol failure.
        null
    }

    private fun verifyFailure(status: Int): ProviderLoginFailure = when {
        status in 300..399 || status == 408 || status == 429 || status >= 500 ->
            ProviderLoginFailure.PROVIDER_UNAVAILABLE
        status == 410 -> ProviderLoginFailure.OTP_EXPIRED
        else -> ProviderLoginFailure.OTP_REJECTED
    }

    private fun parseSendOtp(body: String): ParsedSendOtp? = try {
        val json = JSONObject(body)
        val connections = mutableListOf<Connection>()
        val fttxIds = json.optJSONArray(KEY_FTTX_IDS) ?: JSONArray()
        for (f in 0 until fttxIds.length()) {
            val fttxId = fttxIds.getJSONObject(f)
            val firstName = fttxId.optString(KEY_FIRST_NAME)
            val products = fttxId.optJSONArray(KEY_PRODUCTS) ?: JSONArray()
            for (p in 0 until products.length()) {
                val product = products.getJSONObject(p)
                val productName = product.optString(KEY_PRODUCT_NAME)
                val identifiers = product.optJSONArray(KEY_IDENTIFIER) ?: JSONArray()
                for (i in 0 until identifiers.length()) {
                    val identifier = identifiers.getJSONObject(i)
                    val name = identifier.optString(KEY_NAME).uppercase()
                    val value = identifier.optString(KEY_VALUE)
                    // The same MSISDN/FLN identifiers the official app offers (Rust
                    // `SendOtpResponse::connections`).
                    if ((name == CONNECTION_MSISDN || name == CONNECTION_FLN) && value.isNotEmpty()) {
                        connections.add(Connection(identifier = value, productName = productName.ifBlank { firstName }))
                    }
                }
            }
        }
        ParsedSendOtp(identifier = json.stringOrEmpty(KEY_IDENTIFIER), connections = connections)
    } catch (_: JSONException) {
        null
    }

    private class ParsedSendOtp(val identifier: String, val connections: List<Connection>)

    /** A token-exchange body: the playback tokens. Never logged. */
    private class ExchangedTokens(
        val authToken: String,
        val refreshToken: String,
        val userId: String,
        val subscriberId: String,
    )

    private fun parseExchangedTokens(body: String): ExchangedTokens? = try {
        val json = JSONObject(body)
        ExchangedTokens(
            authToken = json.stringOrEmpty(KEY_AUTH_TOKEN),
            refreshToken = json.stringOrEmpty(KEY_REFRESH_TOKEN),
            userId = json.stringOrEmpty(KEY_USER_ID),
            subscriberId = json.stringOrEmpty(KEY_SUBSCRIBER_ID),
        )
    } catch (_: JSONException) {
        null
    }

    private fun JSONObject.stringOrEmpty(key: String): String = opt(key)?.let { it as? String }.orEmpty()

    private suspend fun sendOtp(number: String, identifierId: String): CallOutcome {
        val request = Request.Builder()
            .url(SEND_OTP_URL)
            .header(HEADER_USER_AGENT, CLIENT_USER_AGENT)
            .header(HEADER_NUMBER, number)
            .header(HEADER_IDENTIFIER_ID, identifierId)
            .apply { LOGIN_HEADERS.forEach { (name, value) -> header(name, value(device)) } }
            .post(ByteArray(0).toRequestBody(FORM_MEDIA_TYPE))
            .build()
        return callProvider(http, request)
    }

    private suspend fun exchangeToken(
        number: String,
        ssoToken: String,
        subscriberId: String,
    ): CallOutcome {
        val payload = JSONObject().put(KEY_NUMBER, encodeNumber("+91$number"))
        val request = Request.Builder()
            .url(EXCHANGE_TOKEN_URL)
            .header(HEADER_SSO_TOKEN, ssoToken)
            .header(HEADER_APP_NAME, APP_NAME)
            .header(HEADER_DEVICE_ID, device.androidId)
            .header(HEADER_DEVICE_TYPE, DEVICE_TYPE_TV)
            .header(HEADER_OS, OS_ANDROID)
            .header(HEADER_SUBSCRIBER_ID, subscriberId)
            .header(HEADER_PERSISTENT_REFRESH_TOKEN, PERSISTENT_REFRESH_TRUE)
            .header(HEADER_X_PLATFORM, PLATFORM)
            .post(payload.toString().toRequestBody(JSON_MEDIA_TYPE))
            .build()
        return callProvider(http, request)
    }

    private companion object {
        // Endpoints and payload shapes copied from src/extras.rs (Go tags preserved for store
        // compatibility).
        const val REQUEST_TIMEOUT_SECONDS = 20
        const val SEND_OTP_URL = "https://tv.media.jio.com/apis/v3.2/stbotplogin/sendotp"
        const val VERIFY_OTP_URL = "https://tv.media.jio.com/apis/v3.2/stbotplogin/verifyotp"
        const val EXCHANGE_TOKEN_URL = "https://jiotvapi.media.jio.com/userservice/apis/v1/loginotp/exchangetoken"
        const val CLIENT_USER_AGENT = "ktor-client"
        const val PLATFORM = "androidtv"
        const val APP_NAME = "RJIL_JioTVPlus"
        const val VERSION_CODE = "6008"
        const val LOGIN_API_KEY = "l7xx61fae40fe3af4c93b02792ae12422a82"
        const val LOGIN_APP_KEY = "NzNiMDhlYzQyNjJm"
        const val LOGIN_USER_GROUP = "tvYR7NSNn7rymo3F"
        const val LOGIN_SESSION_ID = "fa06b053-5b38-4c5b-b9f0-6459827b"
        const val REMEMBER_USER = "T"
        const val UPGRADE_AUTH = "Y"
        const val CONNECTION_MSISDN = "MSISDN"
        const val CONNECTION_FLN = "FLN"

        // Credential keys match the Rust server's store schema (src/extras.rs `Credentials` tags)
        // so the later catalogue/playback/refresh slices — including the subscription entitlement
        // check — read one stable schema.
        const val CRED_NUMBER = "number"
        const val CRED_SSO_TOKEN = "ssoToken"
        const val CRED_SUBSCRIBER_ID = "subscriberId"
        const val CRED_UNIQUE = "unique"
        const val CRED_USER_ID = "userId"
        const val CRED_AUTH_TOKEN = "authToken"
        const val CRED_REFRESH_TOKEN = "refreshToken"
        const val CRED_DEVICE_ANDROID_ID = "deviceAndroidId"
        const val CRED_DEVICE_MODEL = "deviceModel"
        const val CRED_DEVICE_MANUFACTURER = "deviceManufacturer"
        const val CRED_DEVICE_OS_VERSION = "deviceOsVersion"

        const val KEY_DEVICE_INFO = "deviceInfo"
        const val KEY_CONSUMPTION_DEVICE_NAME = "consumptionDeviceName"
        const val KEY_INFO = "info"
        const val KEY_TYPE = "type"
        const val KEY_PLATFORM = "platform"
        const val KEY_NAME = "name"
        const val KEY_ANDROID_ID = "androidId"
        const val KEY_IDENTIFIER = "identifier"
        const val KEY_OTP = "otp"
        const val KEY_REMEMBER_USER = "rememberUser"
        const val KEY_UPGRADE_AUTH = "upgradeAuth"
        const val KEY_NUMBER = "number"
        const val KEY_AUTH_TOKEN = "authToken"
        const val KEY_REFRESH_TOKEN = "refreshToken"
        const val KEY_USER_ID = "userId"
        const val KEY_SSO_TOKEN = "ssoToken"
        const val KEY_SUBSCRIBER_ID = "subscriberId"
        const val KEY_UNIQUE = "unique"
        const val KEY_SESSION_ATTRIBUTES = "sessionAttributes"
        const val KEY_USER = "user"
        const val KEY_FTTX_IDS = "fttxIds"
        const val KEY_FIRST_NAME = "firstName"
        const val KEY_PRODUCTS = "products"
        const val KEY_PRODUCT_NAME = "productName"
        const val KEY_VALUE = "value"

        const val HEADER_USER_AGENT = "User-Agent"
        const val HEADER_NUMBER = "number"
        const val HEADER_IDENTIFIER_ID = "identifierid"
        const val HEADER_SSO_TOKEN = "ssotoken"
        const val HEADER_APP_NAME = "appname"
        const val HEADER_DEVICE_ID = "deviceid"
        const val HEADER_DEVICE_TYPE = "devicetype"
        const val HEADER_OS = "os"
        const val HEADER_SUBSCRIBER_ID = "subscriberid"
        const val HEADER_PERSISTENT_REFRESH_TOKEN = "persistentRefreshToken"
        const val HEADER_X_PLATFORM = "x-platform"
        const val OS_ANDROID = "android"
        const val DEVICE_TYPE_PHONE = "phone"
        const val DEVICE_TYPE_TV = "tv"
        const val PERSISTENT_REFRESH_TRUE = "true"

        val JSON_MEDIA_TYPE = "application/json".toMediaType()
        val FORM_MEDIA_TYPE = "application/x-www-form-urlencoded".toMediaType()

        /**
         * The login header profile of `Client::login_headers` (src/extras.rs), evaluated against
         * the device so the device identity stays in one place.
         */
        val LOGIN_HEADERS: List<Pair<String, (JioTvPlusDevice) -> String>> = listOf(
            "app-name" to { APP_NAME },
            "x-api-key" to { LOGIN_API_KEY },
            "x-platform" to { PLATFORM },
            "appkey" to { LOGIN_APP_KEY },
            "devicetype" to { DEVICE_TYPE_PHONE },
            "os" to { OS_ANDROID },
            "deviceId" to { it.androidId },
            "uniqueId" to { it.androidId },
            "osVersion" to { it.osVersion },
            "dm" to { it.model },
            "usergroup" to { LOGIN_USER_GROUP },
            "languageId" to { "6" },
            "userId" to { "" },
            "sid" to { LOGIN_SESSION_ID },
            "crmid" to { "" },
            "isott" to { "false" },
            "channel_id" to { "-1" },
            "langid" to { "" },
            "camid" to { "1" },
            "m-rating" to { "100" },
            "ssotoken" to { "" },
            "subscriberId" to { "" },
            "lbcookie" to { "1" },
            "versionCode" to { VERSION_CODE },
        )

        fun encodeNumber(number: String): String =
            Base64.getEncoder().encodeToString(number.toByteArray(Charsets.UTF_8))
    }
}

/** Mirrors `normalize_number`: exactly 10 digits, with an optional +91 prefix stripped. */
internal fun normalizeNumber(identity: String): String? {
    val trimmed = identity.trim().removePrefix("+91")
    if (trimmed.length != 10 || trimmed.any { it !in '0'..'9' }) return null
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
 * Reads the auth token's `exp` claim, in epoch millis, against [nowMillis]. Opaque tokens and
 * claims that cannot be trusted stay [TokenExpiry.Unknown]; `exp * 1000` is only computed for
 * values that fit without overflow, so no representable claim can turn into a bogus past expiry.
 */
internal fun tokenExpiry(token: String, nowMillis: Long): TokenExpiry = try {
    val parts = token.split('.')
    if (parts.size < 2) {
        TokenExpiry.Unknown
    } else {
        val payload = parts[1]
        val padded = payload + "=".repeat((4 - payload.length % 4) % 4)
        val decoded = Base64.getUrlDecoder().decode(padded)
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

private const val MILLIS_PER_SECOND = 1000L

/** `exp` values above this would overflow when converted to epoch millis. */
private const val MAX_EXP_SECONDS = Long.MAX_VALUE / MILLIS_PER_SECOND

/** The outcome of one provider call, already read off the network thread. */
private sealed interface CallOutcome {
    /** [body] is null when the response exceeded [MAX_BODY_BYTES]; callers treat that as unusable. */
    class Http(val code: Int, val body: String?) : CallOutcome {
        val isSuccessful: Boolean get() = code in 200..299
    }

    class Failed(val failure: ProviderLoginFailure) : CallOutcome
}

private fun CallOutcome.Http.sendOtpFailure(): ProviderLoginFailure = when {
    code in 300..399 || code == 408 || code == 429 || code >= 500 ->
        ProviderLoginFailure.PROVIDER_UNAVAILABLE
    else -> ProviderLoginFailure.INVALID_CREDENTIALS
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
