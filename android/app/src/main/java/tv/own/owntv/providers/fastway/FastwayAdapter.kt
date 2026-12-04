package tv.own.owntv.providers.fastway

import java.io.IOException
import java.security.SecureRandom
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import tv.own.owntv.providers.ProviderAdapter
import tv.own.owntv.providers.ProviderCredentials
import tv.own.owntv.providers.ProviderId
import tv.own.owntv.providers.ProviderLoginFailure
import tv.own.owntv.providers.ProviderLoginResult
import tv.own.owntv.providers.ProviderSession

/**
 * Fastway Live TV sign-in, ported from `src/fastway.rs` / `src/fastway_state.rs`.
 *
 * Fastway authenticates with a subscriber username and password only
 * ([ProviderId.FASTWAY] advertises `PASSWORD`); every other login method keeps the shared
 * `UNSUPPORTED_LOGIN` default. The provider has no refresh endpoint, so the credentials a later
 * authorized re-login needs — username, password, access token and the device identity the account
 * occupies — travel only inside the returned [ProviderSession], which the Provider Manager commits
 * through the shared encrypted session flow. This adapter persists nothing itself and never reads
 * or mutates the session manager.
 *
 * Requests are bounded by a whole-call timeout and cancellable: abandoning the coroutine cancels
 * the in-flight OkHttp call. Redirect following is disabled outright, so a credential-bearing
 * request can never be re-sent to another origin.
 */
class FastwayAdapter(
    client: OkHttpClient,
    private val clock: () -> Long = System::currentTimeMillis,
    requestTimeoutMillis: Long = DEFAULT_REQUEST_TIMEOUT_MILLIS,
) : ProviderAdapter {

    override val provider: ProviderId = ProviderId.FASTWAY

    private val http: OkHttpClient = client.newBuilder()
        // No Fastway login step legitimately redirects; refusing them all is the guarantee that
        // the username/password body cannot be forwarded to a different origin.
        .followRedirects(false)
        .followSslRedirects(false)
        .callTimeout(requestTimeoutMillis, TimeUnit.MILLISECONDS)
        .build()

    /**
     * The stable identity Fastway binds an account to: `boxid` is the account's device slot and
     * `mac` its reported hardware address, exactly as `fastway::Device` generates them. It is
     * returned with the session so a later authorized re-login can reuse the same device slot.
     */
    private class DeviceIdentity(val boxId: String, val mac: String) {
        companion object {
            fun generate(): DeviceIdentity {
                val random = SecureRandom()
                val box = ByteArray(BOX_ID_BYTES).also(random::nextBytes)
                val mac = ByteArray(MAC_BYTES).also(random::nextBytes)
                return DeviceIdentity(hex(box), hex(mac))
            }

            private fun hex(bytes: ByteArray): String = buildString(bytes.size * 2) {
                for (byte in bytes) {
                    append(HEX_DIGITS[byte.toInt() shr 4 and 0xF])
                    append(HEX_DIGITS[byte.toInt() and 0xF])
                }
            }
        }
    }

    /** One completed HTTP exchange: either a received reply or a transport-level failure. */
    private sealed interface Reply {
        data class Received(val code: Int, val body: String) : Reply
        data object Transport : Reply
    }

    override suspend fun signInWithPassword(identity: String, password: String): ProviderLoginResult {
        val username = identity.trim()
        if (username.isEmpty() || password.isEmpty()) {
            return ProviderLoginResult.Failed(ProviderLoginFailure.INVALID_CREDENTIALS)
        }
        val device = DeviceIdentity.generate()
        val issuedAt = clock()
        val body = JSONObject()
            .put("appid", 1)
            .put("ntype", "1")
            .put("device_timezone", "6")
            .put("hdmi", "false")
            .put("language", "eng")
            .put("devicebrand", DEVICE_BRAND)
            .put("os", OS_NAME)
            .put("firmwareversion", FIRMWARE_VERSION)
            .put("app_name", APP_NAME)
            .put("api_version", API_VERSION)
            .put("appversion", APP_VERSION)
            .put("device_ip", DEVICE_IP)
            .put("macaddress", device.mac)
            .put("googleappid", GOOGLE_APP_ID)
            .put("screensize", SCREEN_SIZE)
            .put(
                "auth",
                "username=$username;password=$password;boxid=${device.boxId};appid=1;timestamp=$issuedAt",
            )
            .toString()
        val request = Request.Builder()
            .url(API_BASE + LOGIN_PATH)
            .header(CONTENT_TYPE, JSON_MEDIA_TYPE.toString())
            .post(body.toRequestBody(JSON_MEDIA_TYPE))
            .build()
        return when (val reply = exchange(request)) {
            Reply.Transport -> ProviderLoginResult.Failed(ProviderLoginFailure.NETWORK)
            is Reply.Received -> parseLogin(reply, username, password, device, issuedAt)
        }
    }

    private fun parseLogin(
        reply: Reply.Received,
        username: String,
        password: String,
        device: DeviceIdentity,
        issuedAt: Long,
    ): ProviderLoginResult {
        if (reply.code in 300..399) {
            // Redirects are refused, so this is a refusal, not a hop; the body is never re-sent.
            return ProviderLoginResult.Failed(ProviderLoginFailure.PROVIDER_UNAVAILABLE)
        }
        if (reply.code !in 200..299) {
            return if (reply.code == 401 || reply.code == 403) {
                ProviderLoginResult.Failed(ProviderLoginFailure.INVALID_CREDENTIALS)
            } else {
                ProviderLoginResult.Failed(ProviderLoginFailure.PROVIDER_UNAVAILABLE)
            }
        }
        val envelope = try {
            JSONObject(reply.body)
        } catch (_: JSONException) {
            return ProviderLoginResult.Failed(ProviderLoginFailure.PROVIDER_UNAVAILABLE)
        }
        val statusCode = envelope.optLong(STATUS_CODE, 0L)
        val errorDescription = envelope.optString(ERROR_DESCRIPTION)
        if (statusCode == BAD_TOKEN_STATUS || errorDescription.equals(BAD_TOKEN, ignoreCase = true)) {
            return ProviderLoginResult.Failed(ProviderLoginFailure.SESSION_REJECTED)
        }
        if (statusCode != 0L && statusCode !in 200L..202L) {
            return if (statusCode == WRONG_CREDENTIALS_STATUS) {
                ProviderLoginResult.Failed(ProviderLoginFailure.INVALID_CREDENTIALS)
            } else {
                ProviderLoginResult.Failed(ProviderLoginFailure.PROVIDER_UNAVAILABLE)
            }
        }
        val rows: JSONArray = envelope.optJSONArray(RESPONSE_OBJECT) ?: JSONArray()
        val token = rows.optJSONObject(0)?.opt(ACCESS_TOKEN) as? String
            ?: return ProviderLoginResult.Failed(ProviderLoginFailure.PROVIDER_UNAVAILABLE)
        if (token.isEmpty()) {
            return ProviderLoginResult.Failed(ProviderLoginFailure.PROVIDER_UNAVAILABLE)
        }
        val session = ProviderSession(
            provider = ProviderId.FASTWAY,
            credentials = ProviderCredentials.of(
                mapOf(
                    CREDENTIAL_USERNAME to username,
                    CREDENTIAL_PASSWORD to password,
                    CREDENTIAL_ACCESS_TOKEN to token,
                    CREDENTIAL_DEVICE_BOX_ID to device.boxId,
                    CREDENTIAL_DEVICE_MAC to device.mac,
                ),
            ),
            account = null,
            issuedAtEpochMillis = issuedAt,
            // Fastway never reports a token lifetime and offers no refresh endpoint.
            expiresAtEpochMillis = null,
        )
        return ProviderLoginResult.Authenticated(session)
    }

    private suspend fun exchange(request: Request): Reply = try {
        val response = http.newCall(request).awaitResponse()
        withContext(Dispatchers.IO) {
            response.use { Reply.Received(it.code, it.body.string()) }
        }
    } catch (cancellation: CancellationException) {
        throw cancellation
    } catch (_: IOException) {
        Reply.Transport
    }

    private suspend fun Call.awaitResponse(): Response = suspendCancellableCoroutine { continuation ->
        enqueue(
            object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (continuation.isCancelled) return
                    continuation.resumeWith(Result.failure(e))
                }

                override fun onResponse(call: Call, response: Response) {
                    if (continuation.isCancelled) {
                        response.close()
                        return
                    }
                    continuation.resumeWith(Result.success(response))
                }
            },
        )
        // Abandoning the coroutine cancels the call: the provider request stops, not just the awaiter.
        continuation.invokeOnCancellation { cancel() }
    }

    private companion object {
        const val DEFAULT_REQUEST_TIMEOUT_MILLIS = 20_000L
        const val BOX_ID_BYTES = 16
        const val MAC_BYTES = 6
        const val HEX_DIGITS = "0123456789abcdef"

        const val API_BASE = "http://fwlivetvapp.netplus.co.in:8080"
        const val LOGIN_PATH = "/apiv2/credentials/loginMini"
        const val CONTENT_TYPE = "Content-Type"
        val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        // Device/body constants mirror the native Fastway client (`fastway::login`).
        const val DEVICE_BRAND = "JioTV Go"
        const val OS_NAME = "Android"
        const val FIRMWARE_VERSION = "unknown"
        const val APP_NAME = "Fastway Live TV"
        const val API_VERSION = "34"
        const val APP_VERSION = "2.1"
        const val DEVICE_IP = "127.0.0.1"
        const val GOOGLE_APP_ID = ""
        const val SCREEN_SIZE = "1920x1080"

        // Envelope field names from `fastway::Envelope`.
        const val STATUS_CODE = "status_code"
        const val ERROR_DESCRIPTION = "error_description"
        const val RESPONSE_OBJECT = "response_object"
        const val ACCESS_TOKEN = "access_token"
        const val BAD_TOKEN_STATUS = 888L
        const val WRONG_CREDENTIALS_STATUS = 704L
        const val BAD_TOKEN = "BAD_TOKEN"

        // Session credential keys (names only in diagnostics; values are secrets).
        const val CREDENTIAL_USERNAME = "username"
        const val CREDENTIAL_PASSWORD = "password"
        const val CREDENTIAL_ACCESS_TOKEN = "access_token"
        const val CREDENTIAL_DEVICE_BOX_ID = "device_boxid"
        const val CREDENTIAL_DEVICE_MAC = "device_mac"
    }
}
