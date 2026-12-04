package tv.own.owntv.providers.vzy

import java.io.IOException
import java.security.SecureRandom
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.Buffer
import org.json.JSONException
import org.json.JSONObject
import tv.own.owntv.providers.ProviderAdapter
import tv.own.owntv.providers.ProviderCredentials
import tv.own.owntv.providers.ProviderId
import tv.own.owntv.providers.ProviderLoginFailure
import tv.own.owntv.providers.ProviderLoginResult
import tv.own.owntv.providers.ProviderSession

/**
 * Signs a viewer in to VZY (the Dish/Watcho white-label OTT app, `com.vzy.one.atv`) anonymously,
 * porting the free-tier device bootstrap and session creation from `src/vzy.rs` / `src/vzy_state.rs`.
 *
 * The flow is the same two calls the provider's own app makes before it can list anything:
 * `configurations/action/serveByDevice` registers the device and hands back the EPG collection id
 * (and, on some tenants, the Kaltura proxy base), then `ottuser/action/anonymousLogin` exchanges
 * that device id for an anonymous Kaltura session (`ks`). The adapter stops there: it requests no
 * catalogue, guide or playback URL, so it can only ever hold the anonymous free-tier entitlement.
 * Premium channels stay unreachable because nothing here asks for an asset.
 *
 * The [OkHttpClient] the app already builds is reused, but every call runs on a derived client that
 * refuses redirects (so the session and device id cannot be replayed against another origin) and
 * bounds the whole call to [REQUEST_TIMEOUT_SECONDS] seconds. Calls are enqueued asynchronously and
 * cancelled with the coroutine, so leaving the login surface cannot leave a request running. An
 * upstream-supplied proxy base is honoured only when it is https on the provider's own Kaltura
 * domain; anything else falls back to the base recovered from the app's `BuildConfig`.
 *
 * Nothing here logs. Failures are coarse reasons, never an upstream message, and the returned
 * [ProviderSession] carries the fields later VZY slices need (`ks`, device id, EPG collection id,
 * resolved service base) instead of the raw response.
 */
class VzyAdapter(
    client: OkHttpClient,
    private val deviceId: String = newDeviceId(),
    private val clock: () -> Long = { System.currentTimeMillis() },
) : ProviderAdapter {

    private val http = client.newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .callTimeout(REQUEST_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .build()

    override val provider: ProviderId = ProviderId.VZY

    init {
        require(deviceId.isNotBlank()) { "deviceId must not be blank" }
    }

    /** Device registration output the login needs: where to call, and which EPG collection. */
    private class Bootstrap(val serviceBase: HttpUrl, val collectionId: String)

    private sealed interface BootstrapOutcome {
        class Ready(val bootstrap: Bootstrap) : BootstrapOutcome

        class Failed(val failure: ProviderLoginFailure) : BootstrapOutcome
    }

    override suspend fun signInAnonymously(): ProviderLoginResult {
        val bootstrap = when (val outcome = requestBootstrap()) {
            is BootstrapOutcome.Failed -> return ProviderLoginResult.Failed(outcome.failure)
            is BootstrapOutcome.Ready -> outcome.bootstrap
        }
        val request = Request.Builder()
            .url(serviceUrl(bootstrap.serviceBase, ANONYMOUS_LOGIN_PATH))
            .header(HEADER_USER_AGENT, USER_AGENT)
            .post(loginPayload().toString().toRequestBody(JSON_MEDIA_TYPE))
            .build()
        val body = when (val outcome = callProvider(http, request)) {
            is CallOutcome.Failed -> return ProviderLoginResult.Failed(outcome.failure)
            is CallOutcome.Http ->
                if (outcome.isSuccessful) {
                    outcome.body
                } else {
                    return ProviderLoginResult.Failed(loginFailure(outcome.code))
                }
        } ?: return ProviderLoginResult.Failed(ProviderLoginFailure.PROVIDER_UNAVAILABLE)

        val json = try {
            JSONObject(body)
        } catch (_: JSONException) {
            // A body that never arrived in one piece is a transport/protocol problem, not a
            // refused login: reporting a rejected session here would invite a pointless retry path.
            return ProviderLoginResult.Failed(ProviderLoginFailure.PROVIDER_UNAVAILABLE)
        }
        val result = json.optJSONObject(KEY_RESULT)
            ?: return ProviderLoginResult.Failed(ProviderLoginFailure.SESSION_REJECTED)
        val ks = (result.opt(KEY_KS) as? String).orEmpty()
        if (ks.isEmpty()) {
            // A 200 without a KS is how the endpoint says no anonymous session was issued.
            return ProviderLoginResult.Failed(ProviderLoginFailure.SESSION_REJECTED)
        }
        val now = clock()
        val expirySeconds = result.optLong(KEY_EXPIRY, NO_EXPIRY)
        val expiresAt = if (expirySeconds > NO_EXPIRY) {
            val millis = expirySeconds * MILLIS_PER_SECOND
            // A session that is already past its own expiry is unusable; never store it with an
            // expiry in the past (ProviderSession rejects that) and never drop the expiry instead.
            if (millis <= now) return ProviderLoginResult.Failed(ProviderLoginFailure.SESSION_REJECTED)
            millis
        } else {
            null
        }
        return ProviderLoginResult.Authenticated(
            ProviderSession(
                provider = provider,
                credentials = ProviderCredentials.of(
                    mapOf(
                        CRED_KS to ks,
                        CRED_DEVICE_ID to deviceId,
                        CRED_EPG_COLLECTION_ID to bootstrap.collectionId,
                        CRED_SERVICE_BASE to bootstrap.serviceBase.toString(),
                    ),
                ),
                issuedAtEpochMillis = now,
                expiresAtEpochMillis = expiresAt,
            ),
        )
    }

    private suspend fun requestBootstrap(): BootstrapOutcome {
        val request = Request.Builder()
            .url(serviceUrl(DEFAULT_SERVICE_BASE, BOOTSTRAP_PATH))
            .header(HEADER_USER_AGENT, USER_AGENT)
            .post(bootstrapPayload().toString().toRequestBody(JSON_MEDIA_TYPE))
            .build()
        val body = when (val outcome = callProvider(http, request)) {
            is CallOutcome.Failed -> return BootstrapOutcome.Failed(outcome.failure)
            is CallOutcome.Http ->
                if (outcome.isSuccessful) {
                    outcome.body
                } else {
                    return BootstrapOutcome.Failed(ProviderLoginFailure.PROVIDER_UNAVAILABLE)
                }
        } ?: return BootstrapOutcome.Failed(ProviderLoginFailure.PROVIDER_UNAVAILABLE)

        val params = try {
            JSONObject(body).optJSONObject(KEY_PARAMS)
        } catch (_: JSONException) {
            return BootstrapOutcome.Failed(ProviderLoginFailure.PROVIDER_UNAVAILABLE)
        }
        val collectionId = params?.opt(KEY_COLLECTION_ID)?.let { collectionIdText(it) }
            ?: DEFAULT_COLLECTION_ID
        val serviceBase = params?.optString(KEY_API_PROXY_URL).orEmpty()
            .let(::allowedServiceBase)
            ?: DEFAULT_SERVICE_BASE
        return BootstrapOutcome.Ready(Bootstrap(serviceBase, collectionId))
    }

    private fun bootstrapPayload(): JSONObject = JSONObject()
        .put(KEY_API_VERSION, API_VERSION)
        .put(KEY_APPLICATION_NAME, APPLICATION_NAME)
        .put(KEY_CLIENT_VERSION, CLIENT_VERSION)
        .put(KEY_PARTNER_ID, PARTNER_ID)
        .put(KEY_PLATFORM, PLATFORM)
        .put(KEY_TAG, "")
        .put(KEY_UDID, deviceId)

    private fun loginPayload(): JSONObject = JSONObject()
        .put(KEY_PARTNER_ID, PARTNER_ID)
        .put(KEY_UDID, deviceId)
        .put(KEY_LANGUAGE, LANGUAGE_ENGLISH)

    private fun serviceUrl(base: HttpUrl, path: String): HttpUrl =
        base.newBuilder().addPathSegments(path).build()

    /** Login non-2xx: only transport-shaped answers are "try later"; the rest reject the login. */
    private fun loginFailure(status: Int): ProviderLoginFailure = when {
        status in 300..399 || status == 408 || status == 429 || status >= 500 ->
            ProviderLoginFailure.PROVIDER_UNAVAILABLE
        else -> ProviderLoginFailure.SESSION_REJECTED
    }

    private companion object {
        // Endpoints, identifiers and payload shapes copied from src/vzy.rs, which recovered them
        // from the app's own BuildConfig and verified them with live anonymous requests.
        const val REQUEST_TIMEOUT_SECONDS = 30L
        const val PARTNER_ID = 5093L
        const val API_VERSION = "11.0.2.1"
        const val APPLICATION_NAME = "com.Kaltura.dishtv.androidTV"
        const val CLIENT_VERSION = "1.0.0"
        const val PLATFORM = "STB"
        const val USER_AGENT = "okhttp/4.12.0"
        const val DEFAULT_COLLECTION_ID = "366800"
        const val BOOTSTRAP_PATH = "configurations/action/serveByDevice"
        const val ANONYMOUS_LOGIN_PATH = "ottuser/action/anonymousLogin"
        const val LANGUAGE_ENGLISH = "en"

        /** `BuildConfig.KALTURA_BASE_URL`; the only origin this slice ever sends anything to. */
        val DEFAULT_SERVICE_BASE: HttpUrl =
            "https://5093.dsp1.ott.kaltura.com/api_v3/service/".toHttpUrl()

        const val NO_EXPIRY = 0L
        const val MILLIS_PER_SECOND = 1000L

        const val DEVICE_ID_PREFIX = "ATV_"
        const val DEVICE_ID_BYTES = 8

        // Credential keys freeze the Rust server's per-session VZY schema (src/vzy.rs Store rows)
        // so the later catalogue/playback/EPG slices read one stable shape.
        const val CRED_KS = "ks"
        const val CRED_DEVICE_ID = "udid"
        const val CRED_EPG_COLLECTION_ID = "epgCollectionId"
        const val CRED_SERVICE_BASE = "serviceBase"

        const val KEY_API_VERSION = "apiVersion"
        const val KEY_APPLICATION_NAME = "applicationName"
        const val KEY_CLIENT_VERSION = "clientVersion"
        const val KEY_PARTNER_ID = "partnerId"
        const val KEY_PLATFORM = "platform"
        const val KEY_TAG = "tag"
        const val KEY_UDID = "udid"
        const val KEY_LANGUAGE = "language"
        const val KEY_RESULT = "result"
        const val KEY_KS = "ks"
        const val KEY_EXPIRY = "expiry"
        const val KEY_PARAMS = "params"
        const val KEY_COLLECTION_ID = "miniEPGCollectionId"
        const val KEY_API_PROXY_URL = "apiProxyUrlKaltura"

        const val HEADER_USER_AGENT = "User-Agent"

        val JSON_MEDIA_TYPE = "application/json".toMediaType()

        /** A per-install id in the Rust server's `ATV_` + 16 hex characters shape. */
        fun newDeviceId(): String {
            val bytes = ByteArray(DEVICE_ID_BYTES)
            SecureRandom().nextBytes(bytes)
            return DEVICE_ID_PREFIX + bytes.joinToString(separator = "") { byte ->
                (byte.toInt() and 0xFF).toString(16).padStart(2, '0')
            }
        }
    }
}

/** `miniEPGCollectionId` is a string on some tenants and a number on others. */
private fun collectionIdText(value: Any): String? = when (value) {
    is String -> value.trim().takeIf { it.isNotEmpty() }
    is Number -> value.toLong().toString()
    else -> null
}

/**
 * The service base a bootstrap response may switch us to, or null to keep the compiled-in one.
 * Restricting it to https on `*.ott.kaltura.com` (no credentials, no query) keeps the anonymous
 * session and the device id from ever being posted to an origin the provider does not control.
 */
internal fun allowedServiceBase(raw: String): HttpUrl? {
    if (raw.isEmpty()) return null
    val url = raw.toHttpUrlOrNull() ?: return null
    if (url.scheme != SCHEME_HTTPS) return null
    if (url.port != HTTPS_PORT) return null
    if (url.username.isNotEmpty() || url.password.isNotEmpty()) return null
    if (url.query != null || url.fragment != null) return null
    if (!url.host.endsWith(ALLOWED_HOST_SUFFIX)) return null
    return url
}

/** The outcome of one provider call, already read off the network thread. */
private sealed interface CallOutcome {
    /** [body] is null when the response exceeded the bounded read; callers treat that as unusable. */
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
                    // Network/transport trouble only: never a verdict about the session.
                    if (continuation.isActive) {
                        continuation.resume(CallOutcome.Failed(ProviderLoginFailure.NETWORK))
                    }
                }

                override fun onResponse(call: Call, response: Response) {
                    val outcome = try {
                        response.use { open ->
                            val read = readBounded(open)
                            CallOutcome.Http(open.code, read)
                        }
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

/** Reads at most [MAX_BODY_BYTES]; null when the provider sent more than this slice can trust. */
private fun readBounded(response: Response): String? {
    val source = response.body.source()
    val buffer = Buffer()
    while (buffer.size <= MAX_BODY_BYTES) {
        val read = source.read(buffer, minOf(MAX_BODY_BYTES + 1L - buffer.size, READ_CHUNK_BYTES))
        if (read == -1L) break
    }
    return if (buffer.size > MAX_BODY_BYTES) null else buffer.readUtf8()
}

private const val MAX_BODY_BYTES = 64L * 1024L
private const val READ_CHUNK_BYTES = 8L * 1024L

/** Only Kaltura's provider-hosted origins may replace the compiled-in service base. */
private const val ALLOWED_HOST_SUFFIX = ".ott.kaltura.com"
private const val SCHEME_HTTPS = "https"
private const val HTTPS_PORT = 443
