package tv.own.owntv.providers.airtel

import android.os.Build
import java.io.IOException
import java.security.SecureRandom
import java.util.Base64
import java.util.Locale
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONObject
import tv.own.owntv.providers.ProviderAccount
import tv.own.owntv.providers.ProviderCredentials
import tv.own.owntv.providers.ProviderId
import tv.own.owntv.providers.ProviderSession

/**
 * The device identity the middleware binds the account to: the app-persisted UDID, the display
 * name, the model reported as `deviceType`, and the OS version in `x-atv-did`. Airtel ties the
 * account's device slot to the UDID+model pair, so the session persists both and they must stay
 * stable for as long as the session is refreshed.
 */
class AirtelDeviceIdentity(
    val udid: String,
    val name: String,
    val model: String,
    val osVersionInt: Int,
) {
    init {
        require(udid.isNotBlank()) { "udid must not be blank" }
        require(model.isNotBlank()) { "model must not be blank" }
    }

    /**
     * `RetrofitClient.getDeviceIdentifierHeader`:
     * `deviceID:deviceType:platform:osVersionInt:appVersionCode:appVersionName:deviceName:deviceModel`.
     */
    val identifier: String
        get() = "$udid:${AirtelProtocol.deviceTypeFor(model)}:Android:$osVersionInt:${AirtelProtocol.VERSION_CODE}:${AirtelProtocol.VERSION_NAME}:$name:$model"

    /** `DeviceIdentifier.getDeviceModelName`: what the login body sends as `deviceType`. */
    val loginDeviceType: String
        get() = model

    /** Never renders the UDID: it is the account's device credential. */
    override fun toString(): String = "AirtelDeviceIdentity(model=$model, os=$osVersionInt)"

    companion object {
        /** The device name the Rust client reports; stable across versions. */
        const val DEVICE_NAME = "openstream"

        /** JVM-unit-test fallbacks when `Build` fields are absent. */
        const val FALLBACK_MODEL = "Airtel Xstream"
        const val FALLBACK_OS_VERSION = 34

        private val random = SecureRandom()

        /**
         * The identity this device reports: locally generated UDID plus the hardware's own
         * manufacturer/model. Nothing is read from or shared with another device — the identity
         * is minted here, on first construction, and persisted only inside the session.
         */
        fun fromBuild(
            manufacturer: String? = Build.MANUFACTURER,
            model: String? = Build.MODEL,
            osVersion: Int = Build.VERSION.SDK_INT,
            udid: String = newUdid(),
        ): AirtelDeviceIdentity {
            val mfg = manufacturer?.trim().orEmpty()
            val hardwareModel = model?.trim().orEmpty()
            val resolvedModel = when {
                mfg.isNotEmpty() && hardwareModel.isNotEmpty() ->
                    "${mfg.lowercase(Locale.US).replaceFirstChar { it.uppercase(Locale.US) }} $hardwareModel"
                hardwareModel.isNotEmpty() -> hardwareModel
                mfg.isNotEmpty() -> mfg
                else -> FALLBACK_MODEL
            }
            return AirtelDeviceIdentity(
                udid = udid,
                name = DEVICE_NAME,
                model = resolvedModel,
                osVersionInt = if (osVersion > 0) osVersion else FALLBACK_OS_VERSION,
            )
        }

        private fun newUdid(): String {
            val bytes = ByteArray(8)
            random.nextBytes(bytes)
            return bytes.joinToString("") { "%02x".format(it) }
        }
    }
}


/**
 * Airtel Xstream Play middleware protocol, ported from the Rust provider client (`src/airtel.rs`,
 * recovered from the shipped `tv.accedo.airtel.wynk` APK and confirmed against
 * `https://content.airtel.tv`). Only the OTP login half lives here: catalogue, EPG, playback and
 * the anonymous `appConfig` tier are later slices and are deliberately not ported.
 *
 * Every middleware call carries `appId=MOBILITY` and an `x-atv-utkn` header:
 * `uid + ":" + base64(HMAC-SHA1(uid's token, METHOD + path + "?" + encodedQuery + body))`.
 * Before login the request is signed with the app's own fallback identity; the OTP endpoints are
 * the only ones this adapter calls, and both are anonymous in exactly that sense.
 */
internal object AirtelProtocol {

    /** `Constants.APP_ID`; appended as `appId` to every request. */
    const val APP_ID = "MOBILITY"

    /** `Constants.VALUE_DEVICE_KEY`; the fixed `deviceKey` in the login body. */
    const val DEVICE_KEY = "APADdd8231gg"

    /** The middleware's own agent string; the shipped app negotiates with `okhttp/4.12.0`. */
    const val USER_AGENT = "okhttp/4.12.0"

    const val VERSION_NAME = "1.124.6"
    const val VERSION_CODE = 13164

    /** `NetworkConstants.UserConstants.FALLBACK_UID`: the identity used before login. */
    const val FALLBACK_UID = "v72UE-WQrmdaed_gi53xZLV5pa02"

    /** `NetworkConstants.UserConstants.FALLBACK_TOKEN`. */
    const val FALLBACK_TOKEN = "FKmr3XQti5C8WyRi4tRNgzgVeMk="

    /** `Keys.OTP_MESSAGE_TO_USER`'s default; the signature in it only enables SMS autofill. */
    const val OTP_MESSAGE = "<#> Use {OTP} as your login OTP. OTP is confidential"

    const val BASE_API = "https://api.airtel.tv"

    const val PATH_GENERATE_OTP = "/v2/user/profile/generateOtp"

    /** Airtel toggles between `v8` and `v5` login paths via remote config; both are tried, in the app's order. */
    val LOGIN_PATHS = listOf("/v8/user/login", "/v5/user/login")

    /** Provider-facing headers the login call adds on top of the signed middleware set. */
    val LOGIN_HEADERS = listOf(
        "x-atv-imsi" to "",
        "x-atv-network-type" to "1",
        "x-atv-last-purge" to "0",
    )

    /** Rust `REQUEST_TIMEOUT`; one middleware call may not outlive half a minute. */
    const val REQUEST_TIMEOUT_MILLIS = 30_000L

    /**
     * A login/OTP response is a few kilobytes; `appConfig` (not called here) is ~244 KB. Anything
     * larger than this is not a response this adapter is willing to parse or hold in memory.
     */
    const val MAX_RESPONSE_BYTES = 256L * 1024L

    /** Provider session credential keys (names are part of the stored session format). */
    const val KEY_UID = "uid"
    const val KEY_TOKEN = "token"
    const val KEY_AUTH_TOKEN = "auth_token"
    const val KEY_MSISDN = "msisdn"
    const val KEY_DEVICE_UDID = "device_udid"
    const val KEY_DEVICE_NAME = "device_name"
    const val KEY_DEVICE_MODEL = "device_model"
    const val KEY_DEVICE_OS_VERSION = "device_os_version"

    /**
     * Prefix under which the account's `userContentProperties` (`cp`, `cl`, `ln`, ...) are stored.
     * They are the entitlement keys the account-scoped hosts require, so they belong with the
     * session; the prefix keeps provider-chosen names clear of this adapter's own keys.
     */
    const val PROPERTY_PREFIX = "prop."

    private val JSON_MEDIA_TYPE = "application/json".toMediaType()

    // --- identity -------------------------------------------------------------------------

    /** `device_type_for`: the coarse device class embedded in `x-atv-did`. */
    internal fun deviceTypeFor(model: String): String {
        val lower = model.lowercase(Locale.US)
        return when {
            lower.contains("tv") -> "TV"
            lower.contains("pad") || lower.contains("tab") -> "Tablet"
            else -> "Phone"
        }
    }

    // --- challenge ------------------------------------------------------------------------

    /**
     * One in-memory OTP challenge: the normalized msisdn and the moment Airtel accepted the OTP
     * request. Never persisted, never rendered (the continuation's `toString` already redacts it,
     * and this class redacts itself too), and it never carries an OTP — the code the user types is
     * an argument to `verifyOtp` only. [mutex] plus [consumed] serialize verification so a replayed
     * or concurrent verify against a spent challenge cannot produce a second session.
     */
    internal class AirtelChallenge(
        internal val device: AirtelDeviceIdentity,
        internal val msisdn: String,
        internal val createdAtEpochMillis: Long,
    ) {
        internal val mutex = Mutex()

        @Volatile
        private var consumed = false

        /** Only meaningful under [mutex]. */
        internal val isConsumed: Boolean
            get() = consumed

        /** Only called under [mutex], after a login has been accepted. */
        internal fun consume() {
            consumed = true
        }

        /** True while the challenge is within its lifetime; `now` comes from the injected clock. */
        internal fun isLiveAt(nowEpochMillis: Long, ttlMillis: Long): Boolean {
            val age = nowEpochMillis - createdAtEpochMillis
            return age >= 0 && age < ttlMillis
        }

        override fun toString(): String = "AirtelChallenge(redacted)"
    }

    // --- credentials ----------------------------------------------------------------------

    /**
     * One authenticated account as `v8/user/login` returns it: the signing pair (`uid`, `token`),
     * the `x-atv-stkn` playback token, the msisdn, and the account's entitlement properties. The
     * `toString` renders nothing: every field is credential material.
     */
    internal class AirtelCredentials(
        val uid: String,
        val token: String,
        val authToken: String,
        val msisdn: String,
        val properties: Map<String, String>,
    ) {
        override fun toString(): String = "AirtelCredentials(redacted)"

        /**
         * The session this login produces. Credential keys: `uid`, `token` (request signing),
         * `auth_token` (`x-atv-stkn`), `msisdn`, `device_udid`/`device_name`/`device_model`/
         * `device_os_version` (the identity refresh must keep using) and `prop.<name>` for every
         * non-empty `userContentProperties` entry, with `ln` defaulted and `cl` carried so the
         * account's entitlement rules survive the restart. No expiry: Airtel rotates tokens without
         * publishing a lifetime, so the session is treated as valid until the provider rejects it.
         */
        fun toProviderSession(
            device: AirtelDeviceIdentity,
            issuedAtEpochMillis: Long,
        ): ProviderSession {
            val stored = LinkedHashMap<String, String>()
            stored[KEY_UID] = uid
            stored[KEY_TOKEN] = token
            if (authToken.isNotEmpty()) stored[KEY_AUTH_TOKEN] = authToken
            stored[KEY_MSISDN] = msisdn
            stored[KEY_DEVICE_UDID] = device.udid
            stored[KEY_DEVICE_NAME] = device.name
            stored[KEY_DEVICE_MODEL] = device.model
            stored[KEY_DEVICE_OS_VERSION] = device.osVersionInt.toString()
            val entitlement = properties.toSortedMap()
            // Airtel omits `ln` on some accounts and sends a blank/whitespace value on others;
            // both mean "unset", so the account bootstraps in the default language instead of
            // an empty one that would blank the UI's language selection.
            if (entitlement["ln"].isNullOrBlank()) entitlement["ln"] = "hi"
            entitlement.forEach { (key, value) ->
                if (key.isNotBlank() && value.isNotBlank()) stored[PROPERTY_PREFIX + key] = value
            }
            return ProviderSession(
                provider = ProviderId.AIRTEL_XSTREAM,
                credentials = ProviderCredentials.of(stored),
                account = ProviderAccount(id = uid, label = maskMsisdn(msisdn)),
                issuedAtEpochMillis = issuedAtEpochMillis,
                expiresAtEpochMillis = null,
            )
        }
    }

    /** `+91` + six redaction marks + the last four digits: a display hint, never the full number. */
    internal fun maskMsisdn(msisdn: String): String {
        val digits = msisdn.filter { it.isDigit() }
        val last4 = digits.takeLast(4).ifEmpty { return "" }
        return "+91" + "*".repeat(6) + last4
    }

    /**
     * Airtel's middleware stores the number as `+91XXXXXXXXXX`; accept a bare 10-digit number and
     * the `91`-prefixed spelling too, and reject anything else before an SMS is spent.
     *
     * The text is validated before it is reduced to digits: a letter, symbol or second `+` makes
     * the input not a phone number at all, even when enough digits are embedded in it to look
     * like one. The visual separators a person actually types — whitespace and hyphens — are the
     * only non-digits accepted, so `+91 98765-43210` still normalizes while `+91abc9876543210`
     * does not. An explicit `+` promises an international number, so it is only accepted with
     * the India prefix: `+9876543210` is not a local number wearing a plus.
     */
    fun normalizeMsisdn(raw: String): String? {
        val text = raw.trim()
        if (text.isEmpty()) return null
        val hasPlus = text.startsWith('+')
        val local = if (hasPlus) text.substring(1) else text
        if (local.isEmpty()) return null
        if (local.any { it !in '0'..'9' && !it.isWhitespace() && it != '-' }) return null
        val digits = local.filter { it in '0'..'9' }
        val subscriber = when {
            hasPlus -> if (digits.length == 12 && digits.startsWith("91")) digits.substring(2) else return null
            digits.length == 10 -> digits
            digits.length == 12 && digits.startsWith("91") -> digits.substring(2)
            else -> return null
        }
        if (subscriber.firstOrNull() !in '6'..'9') return null
        return "+91$subscriber"
    }

    // --- signing and requests -------------------------------------------------------------

    /**
     * `x-atv-utkn`: `uid + ":" + base64(HMAC-SHA1(token, METHOD + path + "?" + encodedQuery +
     * body))`, exactly as `Utility.getSignatureString` + `Signature.calculateRFC2104HMAC` build it.
     * The query must be the wire-encoded one, so the signature and the URL can never disagree.
     */
    fun signatureHeader(
        uid: String,
        token: String,
        method: String,
        path: String,
        encodedQuery: String,
        body: String,
    ): String {
        val signed = StringBuilder()
            .append(method.uppercase(Locale.US))
            .append(path)
        if (encodedQuery.isNotEmpty()) {
            signed.append('?').append(encodedQuery)
        }
        signed.append(body)
        val mac = Mac.getInstance("HmacSHA1")
        mac.init(SecretKeySpec(token.toByteArray(Charsets.UTF_8), "HmacSHA1"))
        val digest = mac.doFinal(signed.toString().toByteArray(Charsets.UTF_8))
        return uid + ":" + Base64.getEncoder().encodeToString(digest)
    }

    /**
     * One signed middleware request. The URL is built from constant bases and paths only, so
     * identity material can never travel in a URL; it stays in the JSON body and the headers.
     */
    fun signedRequest(
        device: AirtelDeviceIdentity,
        credentials: AirtelCredentials?,
        method: String,
        baseUrl: String,
        path: String,
        query: List<Pair<String, String>> = emptyList(),
        body: String? = null,
        headers: List<Pair<String, String>> = emptyList(),
    ): Request {
        val url = (baseUrl + path).toHttpUrl().newBuilder().apply {
            addQueryParameter("appId", APP_ID)
            query.forEach { (key, value) -> addQueryParameter(key, value) }
        }.build()
        val uid = credentials?.uid?.takeIf { it.isNotEmpty() } ?: FALLBACK_UID
        val token = credentials?.token?.takeIf { it.isNotEmpty() } ?: FALLBACK_TOKEN
        val payload = body.orEmpty()
        val requestBody = body?.toRequestBody(JSON_MEDIA_TYPE)
        val builder = Request.Builder()
            .url(url)
            .method(method, requestBody)
            .header("Content-Type", "application/json")
            .header("x-atv-utkn", signatureHeader(uid, token, method, path, url.encodedQuery.orEmpty(), payload))
            .header("x-atv-did", device.identifier)
            .header("x-atv-traceid", traceId())
            .header("User-Agent", USER_AGENT)
        headers.forEach { (name, value) -> builder.header(name, value) }
        return builder.build()
    }

    /** A fresh opaque trace id; the middleware only requires uniqueness per request. */
    private fun traceId(): String = UUID.randomUUID().toString()

    /** `v2/user/profile/generateOtp` body. */
    fun otpRequestBody(msisdn: String): String = JSONObject()
        .put("msisdn", msisdn)
        .put("msgTxt", OTP_MESSAGE)
        .toString()

    /** `v8`/`v5` `user/login` body, identical on both paths. */
    fun loginRequestBody(device: AirtelDeviceIdentity, msisdn: String, otp: String): String =
        JSONObject()
            .put("deviceType", device.loginDeviceType)
            .put("deviceKey", DEVICE_KEY)
            .put("requireOtp", "false")
            .put("msisdn", msisdn)
            .put("otp", otp)
            .put("wifi", "1")
            .toString()

    // --- responses ------------------------------------------------------------------------

    /**
     * One completed middleware call. [NetworkError] is transport (DNS, connect, timeout, a body
     * that died mid-read); [UnusableResponse] is a response this adapter refuses to trust or even
     * buffer (oversized). Neither carries detail: failures handed to the UI stay coarse.
     */
    internal sealed interface CallOutcome {
        data class Replied(val status: Int, val body: String) : CallOutcome
        data object NetworkError : CallOutcome
        data object UnusableResponse : CallOutcome
    }

    /**
     * Sends one request and cancels it the moment the caller's coroutine is cancelled, so an
     * abandoned login screen never leaves a provider call running to its timeout. Redirects are
     * the caller's client's concern: this adapter's client never follows them.
     */
    suspend fun execute(client: OkHttpClient, request: Request): CallOutcome =
        suspendCancellableCoroutine { continuation ->
            val call = client.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (continuation.isCancelled) return
                    continuation.resume(CallOutcome.NetworkError) { _, _, _ -> call.cancel() }
                }

                override fun onResponse(call: Call, response: Response) {
                    val outcome = response.use { replied(it) }
                    if (continuation.isCancelled) return
                    continuation.resume(outcome) { _, _, _ -> call.cancel() }
                }

                private fun replied(response: Response): CallOutcome {
                    val status = response.code
                    val httpBody = response.body
                    if (httpBody.contentLength() > MAX_RESPONSE_BYTES) {
                        return CallOutcome.UnusableResponse
                    }
                    return try {
                        val source = httpBody.source()
                        source.request(MAX_RESPONSE_BYTES + 1)
                        val buffer = source.buffer
                        if (buffer.size > MAX_RESPONSE_BYTES) {
                            CallOutcome.UnusableResponse
                        } else {
                            val charset = httpBody.contentType()?.charset() ?: Charsets.UTF_8
                            CallOutcome.Replied(status, buffer.readString(charset))
                        }
                    } catch (_: IOException) {
                        CallOutcome.NetworkError
                    }
                }
            })
        }

    /** `generateOtp` succeeded only when the middleware answered 2xx with `success: true`. */
    fun otpRequestAccepted(status: Int, body: String): Boolean {
        if (status !in 200..299) return false
        val root = runCatching { JSONObject(body) }.getOrNull() ?: return false
        return root.optBoolean("success", false)
    }

    /**
     * A real successful login only: 2xx, `success: true`, and both the signing `uid` and `token`
     * present. A 200 without a usable pair is not a session and is never accepted.
     */
    fun parseLoginSuccess(status: Int, body: String, msisdn: String): AirtelCredentials? {
        if (status !in 200..299) return null
        val root = runCatching { JSONObject(body) }.getOrNull() ?: return null
        if (!root.optBoolean("success", false)) return null
        // uid may be a provider numeric identifier; credentials must be JSON strings.
        val uidValue = root.opt("uid")
        val uid = when (uidValue) {
            is String -> uidValue
            is Number -> uidValue.toString()
            else -> return null
        }
        val token = (root.opt("token") as? String).orEmpty()
        if (uid.isEmpty() || token.isEmpty()) return null
        val config = root.optJSONObject("userConfig") ?: root.optJSONObject("userconfig")
        return AirtelCredentials(
            uid = uid,
            token = token,
            authToken = (root.opt("authToken") as? String).orEmpty(),
            // The submitted number is authoritative; the middleware does not always echo it.
            msisdn = msisdn,
            properties = config?.let(::flattenProperties) ?: emptyMap(),
        )
    }

    /**
     * `userConfig.userContentProperties` (older revisions: `userconfig` / `contentProperties`):
     * either a JSON object of scalars or a query-string serialization of one. Nested values and
     * empty strings are dropped, exactly as the Rust flattener does.
     */
    private fun flattenProperties(config: JSONObject): Map<String, String> {
        val node = config.opt("userContentProperties")
            .takeUnless { it == null || it === JSONObject.NULL }
            ?: config.opt("contentProperties")
        val out = LinkedHashMap<String, String>()
        when (node) {
            is JSONObject -> {
                val keys = mutableListOf<String>()
                val iterator = node.keys()
                while (iterator.hasNext()) keys += iterator.next()
                keys.sorted().forEach { key ->
                    when (val value = node.opt(key)) {
                        is String -> if (value.isNotEmpty()) out[key] = value
                        is Int -> out[key] = value.toString()
                        is Long -> out[key] = value.toString()
                        is Double -> out[key] = value.toString()
                        is Boolean -> out[key] = value.toString()
                        null -> Unit
                        else -> Unit
                    }
                }
            }
            is String ->
                node.split('&').forEach { pair ->
                    val key = pair.substringBefore('=', "")
                    val value = pair.substringAfter('=', "")
                    if (key.isNotEmpty() && value.isNotEmpty()) out[key] = value
                }
            else -> Unit
        }
        return out
    }
}
