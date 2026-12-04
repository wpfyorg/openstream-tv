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
 * HLS wins when the asset has both, matching the live route; DASH is used only when no HLS
 * rendition exists. The manifest URL keeps every provider query parameter exactly as returned, and
 * the only headers handed to the CDN are the user agent and accept header the Rust proxy sends.
 * Nothing here logs, and [NativePlayback] never renders the URL or headers.
 *
 * The anonymous Kaltura flow has no credential rotation separate from a fresh anonymous login, so
 * [refresh] keeps the default: the session is preserved and the lifecycle owner decides what to do.
 */
internal class VzyPlaybackSource(
    private val http: CatalogHttp,
) : ProviderPlaybackSource {

    override val provider: ProviderId = ProviderId.VZY

    override suspend fun resolve(session: ProviderSession, channelId: String): NativePlayback {
        require(session.provider == provider) { "VZY playback needs a VZY session" }
        val assetId = assetId(channelId)
            ?: throw PlaybackResolutionException(PlaybackFailure.UNAVAILABLE)
        if (session.isExpiredAt(System.currentTimeMillis())) {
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
            // The anonymous session may only ever play the free tier; asking for anything else is
            // a refused entitlement rather than a temporary failure.
            throw PlaybackResolutionException(PlaybackFailure.UNAUTHORIZED)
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
        val manifest = hls ?: dash
            ?: throw PlaybackResolutionException(PlaybackFailure.UNSUPPORTED)
        return NativePlayback(
            manifestUrl = manifest,
            protocol = if (hls != null) PlaybackProtocol.HLS else PlaybackProtocol.DASH,
            headers = MEDIA_HEADERS,
        )
    }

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
        const val API_VERSION = "11.0.2.1"
        const val USER_AGENT = "okhttp/4.12.0"
        const val CHANNEL_PREFIX = "vzy_"

        const val CRED_KS = "ks"
        const val CRED_SERVICE_BASE = "serviceBase"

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
