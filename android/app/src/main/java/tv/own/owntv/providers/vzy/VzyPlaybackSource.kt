package tv.own.owntv.providers.vzy

import java.io.IOException
import java.util.Locale
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import tv.own.owntv.providers.ProviderCredentials
import tv.own.owntv.providers.ProviderId
import tv.own.owntv.providers.ProviderSession
import tv.own.owntv.providers.catalog.CatalogHttp
import tv.own.owntv.providers.playback.NativePlayback
import tv.own.owntv.providers.playback.PlaybackFailure
import tv.own.owntv.providers.playback.PlaybackProtocol
import tv.own.owntv.providers.playback.PlaybackResolutionException
import tv.own.owntv.providers.playback.ProviderPlaybackSource

/**
 * Resolves a VZY free-tier channel to its clear native manifest, ported from `Client::playback` in
 * `src/vzy.rs` and the VZY branch of `src/stream.rs`.
 *
 * The asset detail call is the same `asset/action/get` request the Rust client makes: the channel's
 * `vzy_<assetId>` id, `assetReferenceType: MEDIA`, the anonymous Kaltura session (`ks`) and the
 * provider's API version travel in one JSON body to the bootstrap-selected Kaltura service base.
 * Only an asset whose `EntitlementType` is exactly `Free` resolves; a premium or login-required
 * asset is a refusal, never a fallback, because the anonymous session has no entitlement for it.
 * No DRM is attached: the verified free renditions are clear `hls_fta`/`dash_fta` media, and the
 * Rust resolver forwards no license for them.
 *
 * Keep native DASH-first playback when both clear renditions exist; HLS-only assets still play. The manifest URL keeps every provider query parameter exactly as returned, and the only
 * headers handed to the CDN are the user agent and accept header the Rust proxy sends. Nothing
 * here logs, and [NativePlayback] never renders the URL or headers.
 *
 * The anonymous Kaltura flow has no separate refresh token, but `Client::ensure_session` in
 * `src/vzy.rs` still re-runs `anonymousLogin` for the persisted device id when the stored KS is
 * stale. [refresh] is that same bounded exchange, so a denied or expired anonymous session recovers
 * without a new bootstrap and without touching the persisted installation identity.
 */
internal class VzyPlaybackSource(
    private val http: CatalogHttp,
    private val clock: () -> Long = System::currentTimeMillis,
) : ProviderPlaybackSource {

    override val provider: ProviderId = ProviderId.VZY

    override suspend fun resolve(session: ProviderSession, channelId: String): NativePlayback {
        require(session.provider == provider) { "VZY playback needs a VZY session" }
        val assetId = assetId(channelId)
            ?: throw PlaybackResolutionException(PlaybackFailure.UNAVAILABLE)
        if (session.isExpiredAt(clock())) {
            throw PlaybackResolutionException(PlaybackFailure.UNAUTHORIZED)
        }

        val access = access(session)
        val body = try {
            http.read(assetRequest(access, assetId))
        } catch (failure: IOException) {
            throw PlaybackResolutionException(failureFor(failure))
        }
        val root = try {
            JSONObject(body)
        } catch (_: JSONException) {
            throw PlaybackResolutionException(PlaybackFailure.UNAVAILABLE)
        }
        failureReason(root)?.let { reason -> throw PlaybackResolutionException(reason) }
        val asset = root.optJSONObject(KEY_RESULT)
            ?: throw PlaybackResolutionException(PlaybackFailure.UNAVAILABLE)
        if (!asset.isFree()) {
            // The anonymous session may only ever play the free tier, so an asset that is no longer
            // free is a channel refusal, not a broken login: Rust answers `asset … is not in the
            // free tier` and offers no re-authentication for it. UNAUTHORIZED would spend the
            // resolver's one anonymous re-login on a refusal that can never succeed.
            throw PlaybackResolutionException(PlaybackFailure.CHANNEL_DENIED)
        }

        var hls: HttpUrl? = null
        var dash: HttpUrl? = null
        val mediaFiles = asset.optJSONArray(KEY_MEDIA_FILES) ?: JSONArray()
        for (index in 0 until mediaFiles.length()) {
            val url = mediaFiles.optJSONObject(index)?.optionalString(KEY_URL) ?: continue
            val parsed = url.toHttpUrlOrNull() ?: continue
            if (parsed.scheme != SCHEME_HTTPS && parsed.scheme != SCHEME_HTTP) continue
            if (hls == null && parsed.encodedPath.endsWith(HLS_SUFFIX, ignoreCase = true)) {
                hls = parsed
            } else if (dash == null && parsed.encodedPath.endsWith(DASH_SUFFIX, ignoreCase = true)) {
                dash = parsed
            }
        }
        val manifest = dash ?: hls
            ?: throw PlaybackResolutionException(PlaybackFailure.UNSUPPORTED)
        return NativePlayback(
            manifestUrl = manifest,
            protocol = if (dash != null) PlaybackProtocol.DASH else PlaybackProtocol.HLS,
            headers = MEDIA_HEADERS,
        )
    }

    /**
     * One replacement anonymous session after the provider denies the stored `ks`.
     *
     * This mirrors `Client::ensure_session` -> `anonymous_login` in `src/vzy.rs`: the persisted
     * device id is exchanged for a new anonymous Kaltura session at the already-allowlisted service
     * base, with no second DMS bootstrap (Rust bootstraps once per process, not per login). A
     * provider refusal or an unusable answer is `null`, which the resolver reports as the sanitized
     * denial it already has; a transport or parse failure is thrown so the caller sees a retryable
     * availability problem. Nothing is persisted here — the resolver commits the returned session
     * under compare-and-replace.
     */
    override suspend fun refresh(session: ProviderSession): ProviderSession? {
        require(session.provider == provider) { "VZY playback needs a VZY session" }
        val credentials = session.credentials
        val deviceId = credentials.value(CRED_DEVICE_ID)?.trim().orEmpty()
        // Without the device identity there is no anonymous login to repeat; the session cannot be
        // rotated by this source.
        if (deviceId.isEmpty()) return null
        val serviceBase = allowedServiceBase(credentials.value(CRED_SERVICE_BASE).orEmpty())
            ?: DEFAULT_SERVICE_BASE
        val request = Request.Builder()
            .url(serviceBase.newBuilder().addPathSegments(ANONYMOUS_LOGIN_PATH).build())
            .header(HEADER_USER_AGENT, USER_AGENT)
            .header(HEADER_CONTENT_TYPE, JSON_CONTENT_TYPE)
            .post(loginPayload(deviceId).toString().toRequestBody(JSON_MEDIA_TYPE))
            .build()
        val body = try {
            http.read(request)
        } catch (failure: CatalogHttp.CatalogFailure) {
            // A refused anonymous login leaves the stored session exactly as it is; the resolver
            // turns this null into the denial it already holds. Anything else is retryable.
            if (failure.status == STATUS_UNAUTHORIZED_INT || failure.status == STATUS_FORBIDDEN_INT) {
                return null
            }
            throw failure
        }
        val result = try {
            JSONObject(body).optJSONObject(KEY_RESULT)
        } catch (_: JSONException) {
            throw IOException(REFRESH_FAILED)
        } ?: return null
        val refreshedKs = (result.opt(KEY_KS) as? String)?.trim().orEmpty()
        // A 200 without a KS is how the endpoint says no anonymous session was issued.
        if (refreshedKs.isEmpty()) return null
        val now = clock()
        val expirySeconds = result.optLong(KEY_EXPIRY, NO_EXPIRY)
        val expiresAt = if (expirySeconds > NO_EXPIRY) {
            val millis = expirySeconds * MILLIS_PER_SECOND
            // An already expired session is not a rotation this source can offer.
            if (millis <= now) return null
            millis
        } else {
            null
        }
        val rotated = credentials.asMap().toMutableMap().apply { put(CRED_KS, refreshedKs) }
        return ProviderSession(
            provider = provider,
            credentials = ProviderCredentials.of(rotated),
            account = session.account,
            issuedAtEpochMillis = now,
            expiresAtEpochMillis = expiresAt,
        )
    }

    private fun loginPayload(deviceId: String): JSONObject = JSONObject()
        .put(KEY_PARTNER_ID, PARTNER_ID)
        .put(KEY_UDID, deviceId)
        .put(KEY_LANGUAGE, LANGUAGE_ENGLISH)

    private fun access(session: ProviderSession): Access {
        val ks = session.credentials.value(CRED_KS)?.trim().orEmpty()
        if (ks.isEmpty()) throw PlaybackResolutionException(PlaybackFailure.UNAUTHORIZED)
        // An upstream bootstrap may have switched the service base; reuse the login/catalogue
        // allowlist so the anonymous session is only sent to a Kaltura-hosted base.
        val serviceBase = allowedServiceBase(session.credentials.value(CRED_SERVICE_BASE).orEmpty())
            ?: DEFAULT_SERVICE_BASE
        return Access(serviceBase, ks)
    }

    private fun assetRequest(access: Access, assetId: Long): Request {
        val payload = JSONObject()
            .put(KEY_ID, assetId)
            .put(KEY_ASSET_REFERENCE_TYPE, ASSET_REFERENCE_TYPE_MEDIA)
            .put(KEY_KS, access.ks)
            .put(KEY_API_VERSION, API_VERSION)
        return Request.Builder()
            .url(access.serviceBase.newBuilder().addPathSegments(ASSET_GET_PATH).build())
            .header(HEADER_USER_AGENT, USER_AGENT)
            .header(HEADER_CONTENT_TYPE, JSON_CONTENT_TYPE)
            .post(payload.toString().toRequestBody(JSON_MEDIA_TYPE))
            .build()
    }

    /**
     * A Kaltura application error is reported with HTTP 200. The root-level `error` object and the
     * `result.error` shape both occur, and an invalid/expired `ks` is the one application error the
     * caller can act on; everything else is a provider failure.
     */
    private fun failureReason(root: JSONObject): PlaybackFailure? {
        val error = root.optJSONObject(KEY_ERROR)
            ?: root.optJSONObject(KEY_RESULT)?.optJSONObject(KEY_ERROR)
        if (error != null) {
            val code = error.optionalString(KEY_CODE).orEmpty().uppercase(Locale.ROOT)
            // Kaltura OTT reports an expired application session as the numeric code 500016,
            // which carries no "KS" substring; match it explicitly alongside the named errors.
            return if (code == KS_EXPIRED_CODE ||
                (code.contains(KS_MARKER) &&
                    (code.contains(INVALID_MARKER) || code.contains(EXPIRED_MARKER)))
            ) {
                PlaybackFailure.UNAUTHORIZED
            } else {
                PlaybackFailure.UNAVAILABLE
            }
        }
        if (root.optString(KEY_OBJECT_TYPE) == KALTURA_API_EXCEPTION) {
            return PlaybackFailure.UNAVAILABLE
        }
        if (root.opt(KEY_CODE) != null && root.optJSONObject(KEY_RESULT) == null) {
            val code = root.optionalString(KEY_CODE).orEmpty()
            return if (code == STATUS_UNAUTHORIZED || code == STATUS_FORBIDDEN) {
                PlaybackFailure.UNAUTHORIZED
            } else {
                PlaybackFailure.UNAVAILABLE
            }
        }
        return null
    }

    private fun failureFor(failure: IOException): PlaybackFailure {
        val status = HTTP_STATUS.find(failure.message.orEmpty())
            ?.groupValues
            ?.getOrNull(1)
            ?.toIntOrNull()
        return if (status == STATUS_UNAUTHORIZED_INT || status == STATUS_FORBIDDEN_INT) {
            PlaybackFailure.UNAUTHORIZED
        } else {
            PlaybackFailure.UNAVAILABLE
        }
    }

    private fun JSONObject.isFree(): Boolean {
        val metas = optJSONObject(KEY_METAS) ?: return false
        val entitlement = metas.optJSONObject(KEY_ENTITLEMENT_TYPE) ?: return false
        return when (val value = entitlement.opt(KEY_VALUE)) {
            is String -> value == ENTITLEMENT_FREE
            null -> false
            else -> false
        }
    }

    private fun assetId(channelId: String): Long? {
        val trimmed = channelId.trim()
        if (!trimmed.startsWith(CHANNEL_PREFIX)) return null
        return trimmed.removePrefix(CHANNEL_PREFIX)
            .toLongOrNull()
            ?.takeIf { it > 0L }
    }

    private class Access(val serviceBase: HttpUrl, val ks: String)

    private companion object {
        /** `BuildConfig.KALTURA_BASE_URL` from the shipped app. */
        val DEFAULT_SERVICE_BASE: HttpUrl =
            "https://5093.dsp1.ott.kaltura.com/api_v3/service/".toHttpUrl()

        const val ASSET_GET_PATH = "asset/action/get"
        const val ANONYMOUS_LOGIN_PATH = "ottuser/action/anonymousLogin"
        const val API_VERSION = "11.0.2.1"
        const val USER_AGENT = "okhttp/4.12.0"
        const val CHANNEL_PREFIX = "vzy_"
        const val PARTNER_ID = 5093L
        const val LANGUAGE_ENGLISH = "en"
        const val REFRESH_FAILED = "vzy: anonymous session refresh failed"

        const val CRED_KS = "ks"
        const val CRED_DEVICE_ID = "udid"
        const val CRED_SERVICE_BASE = "serviceBase"

        const val KEY_PARTNER_ID = "partnerId"
        const val KEY_UDID = "udid"
        const val KEY_LANGUAGE = "language"
        const val KEY_EXPIRY = "expiry"
        const val NO_EXPIRY = 0L
        const val MILLIS_PER_SECOND = 1000L

        const val KEY_ID = "id"
        const val KEY_ASSET_REFERENCE_TYPE = "assetReferenceType"
        const val ASSET_REFERENCE_TYPE_MEDIA = "MEDIA"
        const val KEY_KS = "ks"
        const val KEY_API_VERSION = "apiVersion"
        const val KEY_RESULT = "result"
        const val KEY_ERROR = "error"
        const val KEY_CODE = "code"
        const val KEY_OBJECT_TYPE = "objectType"
        const val KEY_METAS = "metas"
        const val KEY_ENTITLEMENT_TYPE = "EntitlementType"
        const val KEY_VALUE = "value"
        const val KEY_MEDIA_FILES = "mediaFiles"
        const val KEY_URL = "url"
        const val ENTITLEMENT_FREE = "Free"

        const val KALTURA_API_EXCEPTION = "KalturaAPIException"
        const val KS_MARKER = "KS"
        const val KS_EXPIRED_CODE = "500016"
        const val INVALID_MARKER = "INVALID"
        const val EXPIRED_MARKER = "EXPIRED"
        const val STATUS_UNAUTHORIZED = "401"
        const val STATUS_FORBIDDEN = "403"
        const val STATUS_UNAUTHORIZED_INT = 401
        const val STATUS_FORBIDDEN_INT = 403

        const val HLS_SUFFIX = ".m3u8"
        const val DASH_SUFFIX = ".mpd"
        const val SCHEME_HTTPS = "https"
        const val SCHEME_HTTP = "http"

        const val HEADER_USER_AGENT = "User-Agent"
        const val HEADER_CONTENT_TYPE = "Content-Type"
        const val JSON_CONTENT_TYPE = "application/json"
        val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        /**
         * The VZY media request headers from `src/stream.rs`: the manifest fetch uses the provider
         * user agent and the segment proxy adds an accept-anything header. One map serves both
         * because the native player sends it on every request in the stream.
         */
        val MEDIA_HEADERS: Map<String, String> = linkedMapOf(
            HEADER_USER_AGENT to USER_AGENT,
            "Accept" to "*/*",
        )

        val HTTP_STATUS = Regex("\\(HTTP (\\d{3})\\)")
    }
}

private fun JSONObject.optionalString(key: String): String? =
    when (val value = opt(key)) {
        is String -> value.trim().takeIf { it.isNotEmpty() }
        is Number -> value.toString()
        is Boolean -> value.toString()
        null -> null
        else -> null
    }
