package tv.own.owntv.providers.jiotvplus

import android.util.Log
import java.io.IOException
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONException
import org.json.JSONObject
import tv.own.owntv.BuildConfig
import tv.own.owntv.providers.ProviderCredentials
import tv.own.owntv.providers.ProviderId
import tv.own.owntv.providers.ProviderSession
import tv.own.owntv.providers.catalog.CatalogHttp
import tv.own.owntv.providers.playback.NativePlayback
import tv.own.owntv.providers.playback.PlaybackDrm
import tv.own.owntv.providers.playback.PlaybackDrmScheme
import tv.own.owntv.providers.playback.PlaybackFailure
import tv.own.owntv.providers.playback.PlaybackKeyRequest
import tv.own.owntv.providers.playback.PlaybackProtocol
import tv.own.owntv.providers.playback.PlaybackResolutionException
import tv.own.owntv.providers.playback.ProviderPlaybackSource

/**
 * Resolves a JioTV+ channel to native playback, ported from `Client::playback` in `src/extras.rs`,
 * `PlaybackResponse::to_live_url_output`, and the extras branches of `src/stream.rs`/`src/dash.rs`.
 *
 * The playback call posts the official TV+ device body and the account headers (`rmn`, `deviceId`,
 * `ssotoken`, `uniqueid`, `subId`, `x-accesstoken`) that authorize it. The resolver prefers DASH,
 * retaining HLS for channels without DASH; a DASH response with a `keyURL` becomes Widevine with the
 * separate license header set, and a response with no license is not given one. Both containers
 * renew their provider-issued media URL on a CDN denial instead of rotating the account.
 *
 * Only the JioTV+ player user-agent and the media session cookie are sent to the CDN; account
 * headers go only to the provider API, the AES-128 key request bound to the provider's key
 * origin/path, and the license endpoint. A catalogue-only session that has
 * no device identity does not get one invented: it cannot authorize playback or a refresh and is
 * reported as unauthorized. Nothing here logs, and [NativePlayback] never renders its URL or
 * headers.
 */
internal class JioTvPlusPlaybackSource(
    private val http: CatalogHttp,
    private val clock: () -> Long = System::currentTimeMillis,
) : ProviderPlaybackSource {

    override val provider: ProviderId = ProviderId.JIOTV_PLUS

    override suspend fun resolve(session: ProviderSession, channelId: String): NativePlayback {
        require(session.provider == provider) { "JioTV+ playback needs a JioTV+ session" }
        val contentId = contentId(channelId)
        if (contentId.isEmpty()) throw PlaybackResolutionException(PlaybackFailure.UNAVAILABLE)

        val credentials = session.credentials
        val authToken = credentials.value(CRED_AUTH_TOKEN).orEmpty()
        val device = deviceIdentity(credentials)
        if (authToken.isEmpty() || device == null) {
            JioTvPlusPlaybackDiagnostics.marker(
                if (authToken.isEmpty()) JioTvPlusPlaybackMarker.PLAYBACK_AUTH_MISSING
                else JioTvPlusPlaybackMarker.PLAYBACK_DEVICE_IDENTITY_INCOMPLETE,
            )
            throw PlaybackResolutionException(PlaybackFailure.UNAUTHORIZED)
        }

        val body = try {
            http.read(playbackRequest(credentials, contentId, authToken, device))
        } catch (failure: IOException) {
            JioTvPlusPlaybackDiagnostics.httpFailure(
                JioTvPlusPlaybackMarker.PLAYBACK_HTTP_FAILURE,
                httpStatus(failure),
            )
            throw PlaybackResolutionException(playbackFailure(httpStatus(failure), session))
        }
        val root = try {
            JSONObject(body)
        } catch (_: JSONException) {
            throw PlaybackResolutionException(PlaybackFailure.UNAVAILABLE)
        }
        val code = intValue(root.opt(KEY_CODE))
        if (code == 401 || code == 403 || code == 419) {
            JioTvPlusPlaybackDiagnostics.providerCode(code)
            throw PlaybackResolutionException(playbackFailure(code, session))
        }
        val data = root.optJSONObject(KEY_DATA)
            ?: throw PlaybackResolutionException(PlaybackFailure.UNAVAILABLE)
        val links = parseLinks(data)
        // Rust prefers playback.data.extID, then a catalogue extId. This Android source has no
        // scoped catalogue lookup, so unknown/missing response IDs stay empty rather than substituting
        // the playback content ID or adding another request/cache.
        val externalId = externalId(data)

        val hls = links.hlsCandidate()
        val dash = links.dashCandidate()
        JioTvPlusPlaybackDiagnostics.candidates(hls.isNotEmpty(), dash.isNotEmpty(), dash.isNotEmpty() && links.keyUrl.isNotBlank())
        val rawLicense = links.keyUrl.trim()
        if (dash.isNotEmpty() && dash.toHttpUrlOrNull() != null &&
            (rawLicense.isEmpty() || rawLicense.toHttpUrlOrNull() != null)
        ) {
            val manifest = absoluteHttpUrl(withCommonHdnea(dash, links.dashUrls))
            val license = rawLicense
            val drm = if (license.isNotEmpty()) {
                PlaybackDrm(
                    scheme = PlaybackDrmScheme.WIDEVINE,
                    licenseUrl = absoluteHttpUrl(license),
                    // The live license URL already carries the playback token; the Rust live
                    // branch therefore sends an empty playbackToken header.
                    headers = licenseHeaders(contentId, "", credentials),
                )
            } else {
                null
            }
            return NativePlayback(
                manifestUrl = manifest,
                protocol = PlaybackProtocol.DASH,
                headers = mediaHeaders(manifest),
                drm = drm,
                // A CDN 401/403 on this manifest or a DASH segment must renew the provider-issued
                // media URL, never rotate the account: the Rust reference re-resolves a fresh
                // `/render.mpd` URL from `get_drm_mpd` for every manifest read, so an expired
                // `keyURL`/`__hdnea__` is replaced rather than treated as a dead login. Rotating
                // instead would spend a single-use refresh token on a denial it cannot fix.
                renewMediaUrlOnDenial = true,
            )
        }

        if (hls.isNotEmpty()) {
            val manifest = absoluteHttpUrl(withCommonHdnea(hls, links.hlsUrls))
            return NativePlayback(
                manifestUrl = manifest,
                protocol = PlaybackProtocol.HLS,
                headers = mediaHeaders(manifest),
                diagnosticProvider = provider,
                renewMediaUrlOnDenial = true,
                // AES-128 key requests need the extras key header profile, but those credentials
                // must stay off the manifest and segment requests. The key request is bound to the
                // provider's fixed key origin and path.
                key = keyRequest(credentials, externalId, hdneaToken(manifest)),
            )
        }

        throw PlaybackResolutionException(PlaybackFailure.UNSUPPORTED)
    }

    /**
     * Refreshes the playback access token with the verified token-service endpoint. A catalogue-only
     * session lacks the refresh token and device id, so it is never refreshed and no request is
     * made.
     */
    override suspend fun refresh(session: ProviderSession): ProviderSession? {
        require(session.provider == provider) { "JioTV+ refresh needs a JioTV+ session" }
        val credentials = session.credentials
        val authToken = credentials.value(CRED_AUTH_TOKEN).orEmpty()
        val refreshToken = credentials.value(CRED_REFRESH_TOKEN).orEmpty()
        val deviceId = credentials.value(CRED_DEVICE_ANDROID_ID).orEmpty()
        if (authToken.isEmpty() || refreshToken.isEmpty() || deviceId.isEmpty()) {
            JioTvPlusPlaybackDiagnostics.marker(JioTvPlusPlaybackMarker.REFRESH_PREREQUISITE_MISSING)
            return null
        }

        val payload = JSONObject()
            .put(KEY_REFRESH_TOKEN, refreshToken)
            .put(KEY_APP_NAME_VALUE, APP_NAME)
            .put(KEY_DEVICE_ID_VALUE, deviceId)
        val request = Request.Builder()
            .url(REFRESH_URL)
            .header("accesstoken", authToken)
            .header("x-platform", PLATFORM)
            .header("os", OS_ANDROID)
            .header("devicetype", DEVICE_TYPE_TV)
            .post(payload.toString().toRequestBody(JSON_MEDIA_TYPE))
            .build()
        val body = try {
            http.read(request)
        } catch (failure: IOException) {
            JioTvPlusPlaybackDiagnostics.httpFailure(
                JioTvPlusPlaybackMarker.REFRESH_HTTP_FAILURE,
                httpStatus(failure),
            )
            if (isRejectedRefresh(failure)) return null
            throw PlaybackResolutionException(PlaybackFailure.UNAVAILABLE)
        }
        val parsed = try {
            JSONObject(body)
        } catch (_: JSONException) {
            JioTvPlusPlaybackDiagnostics.marker(JioTvPlusPlaybackMarker.REFRESH_INVALID_RESPONSE)
            throw PlaybackResolutionException(PlaybackFailure.UNAVAILABLE)
        }
        val newToken = stringValue(parsed.opt(KEY_AUTH_TOKEN)) ?: run {
            JioTvPlusPlaybackDiagnostics.marker(JioTvPlusPlaybackMarker.REFRESH_MISSING_ACCESS_TOKEN)
            return null
        }
        val newRefresh = stringValue(parsed.opt(KEY_REFRESH_TOKEN))

        val now = clock()
        val expiry = tokenExpiry(newToken, now)
        if (expiry is TokenExpiry.Expired) {
            JioTvPlusPlaybackDiagnostics.marker(JioTvPlusPlaybackMarker.REFRESH_EXPIRED_ACCESS_TOKEN)
            return null
        }
        val updated = credentials.asMap().toMutableMap()
        updated[CRED_AUTH_TOKEN] = newToken
        if (!newRefresh.isNullOrEmpty()) updated[CRED_REFRESH_TOKEN] = newRefresh
        // The previous access token's expiry does not apply to this newly issued token.
        val newExpiry = (expiry as? TokenExpiry.At)?.epochMillis
        JioTvPlusPlaybackDiagnostics.marker(JioTvPlusPlaybackMarker.REFRESH_ACCEPTED)
        return session.copy(
            credentials = ProviderCredentials.of(updated),
            issuedAtEpochMillis = now,
            expiresAtEpochMillis = newExpiry,
        )
    }

    private fun playbackRequest(
        credentials: ProviderCredentials,
        contentId: String,
        authToken: String,
        device: PlusDeviceIdentity,
    ): Request {
        val url = PLAYBACK_URL.toHttpUrl().newBuilder()
            .addPathSegment(contentId)
            .build()
        val payload = JSONObject()
            .put(KEY_BITRATE_PROFILE, BITRATE_PROFILE)
            .put(KEY_MODEL, device.model)
            .put(KEY_MANUFACTURER, device.manufacturer)
            .put(KEY_OS_VERSION, device.osVersion)
            .put(KEY_SERIAL_NO, device.androidId)
            .put(KEY_IS_4K_SUPPORT, true)
            .put(KEY_HEVC_SUPPORT, true)
        val builder = Request.Builder()
            .url(url)
            .header("x-apisignatures", API_SIGNATURE)
            .header("x-feature-code", FEATURE_CODE)
            .header("x-platform", PLATFORM)
            .header("x-page", PAGE_PLAYER)
            .header("rmn", credentials.value(CRED_NUMBER).orEmpty())
            .header("deviceId", device.androidId)
            .header("ssotoken", credentials.value(CRED_SSO_TOKEN).orEmpty())
            .header("uniqueid", credentials.value(CRED_USER_ID).orEmpty())
            .header("subId", credentials.value(CRED_SUBSCRIBER_ID).orEmpty())
            .header("x-accesstoken", authToken)
        return builder
            .post(payload.toString().toRequestBody(JSON_MEDIA_TYPE))
            .build()
    }

    /**
     * Manifest and segment requests carry only the player agent and media session cookie; the
     * AES-key request has its own policy in [keyRequest].
     */
    private fun mediaHeaders(manifest: HttpUrl): Map<String, String> = buildMap {
        put(HEADER_USER_AGENT, PLAYER_USER_AGENT)
        hdneaToken(manifest)?.let { token ->
            if (token.isNotEmpty() && isSafeHeaderValue(token)) {
                put(HEADER_COOKIE, "__hdnea__=$token")
            }
        }
    }

    /**
     * The HLS AES-128 key request, ported from `Client::key_headers` in `src/extras.rs`: the extras
     * key endpoint requires the account's `ssotoken`, `accesstoken`, `subscriberid`, `crmid`,
     * `uniqueId`, `deviceId`, `appkey`, `usergroup`, `os`, `devicetype` and `versionCode` alongside
     * `srno` and `channelId`. [externalId] is the provider's playback response `data.extID`, the
     * same external id the Rust client supplies. These headers are scoped to the exact key origin
     * and path in [PlaybackKeyRequest] and never reach a manifest, segment or licence request.
     */
    private fun keyRequest(
        credentials: ProviderCredentials,
        externalId: String,
        hdneaToken: String?,
    ): PlaybackKeyRequest {
        val subscriberId = credentials.value(CRED_SUBSCRIBER_ID).orEmpty()
        return PlaybackKeyRequest(
            keyUrl = KEY_ENDPOINT,
            headers = buildMap {
                put(HEADER_USER_AGENT, PLAYER_USER_AGENT)
                hdneaToken?.let { token ->
                    if (token.isNotEmpty() && isSafeHeaderValue(token)) {
                        put(HEADER_COOKIE, "__hdnea__=$token")
                    }
                }
                put(KEY_HEADER_SSO_TOKEN, credentials.value(CRED_SSO_TOKEN).orEmpty())
                put(KEY_HEADER_ACCESS_TOKEN, credentials.value(CRED_AUTH_TOKEN).orEmpty())
                put(KEY_HEADER_SRNO, KEY_SRNO)
                put(KEY_HEADER_CHANNEL_ID, externalId)
                put(KEY_HEADER_SUBSCRIBER_ID, subscriberId)
                put(KEY_HEADER_CRM_ID, subscriberId)
                put(KEY_HEADER_UNIQUE_ID, credentials.value(CRED_UNIQUE).orEmpty())
                put(KEY_HEADER_DEVICE_ID, credentials.value(CRED_DEVICE_ANDROID_ID).orEmpty())
                put(KEY_HEADER_APP_KEY, KEY_APP_KEY)
                put(KEY_HEADER_USER_GROUP, KEY_USER_GROUP)
                put(KEY_HEADER_OS, OS_ANDROID)
                put(KEY_HEADER_DEVICE_TYPE, DEVICE_TYPE_PHONE)
                put(KEY_HEADER_VERSION_CODE, KEY_VERSION_CODE)
            },
        )
    }

    /** License headers, ported from the extras branch of `src/dash.rs`. */
    private fun licenseHeaders(
        contentId: String,
        playbackToken: String,
        credentials: ProviderCredentials,
    ): Map<String, String> {
        val subscriberId = credentials.value(CRED_SUBSCRIBER_ID).orEmpty()
        return linkedMapOf(
            "os" to OS_ANDROID,
            "playbackToken" to playbackToken,
            "srno" to LICENSE_SRNO,
            "usergroup" to LICENSE_USER_GROUP,
            "deviceid" to credentials.value(CRED_DEVICE_ANDROID_ID).orEmpty(),
            "channelid" to contentId,
            "versionCode" to VERSION_CODE,
            "devicetype" to DEVICE_TYPE_TV,
            "uniqueid" to credentials.value(CRED_USER_ID).orEmpty(),
            "ssotoken" to credentials.value(CRED_SSO_TOKEN).orEmpty(),
            "subscriberid" to subscriberId,
            "crmid" to subscriberId,
        )
    }

    private fun parseLinks(data: JSONObject): PlusLinks {
        val m3u8 = data.optJSONObject(KEY_M3U8)
        val mpd = data.optJSONObject(KEY_MPD)
        return PlusLinks(
            m3u8Auto = m3u8.string(KEY_AUTO),
            m3u8High = m3u8.string(KEY_HIGH),
            m3u8Medium = m3u8.string(KEY_MEDIUM),
            m3u8Low = m3u8.string(KEY_LOW),
            mpdAuto = mpd.string(KEY_AUTO),
            mpdHigh = mpd.string(KEY_HIGH),
            mpdMedium = mpd.string(KEY_MEDIUM),
            mpdLow = mpd.string(KEY_LOW),
            keyUrl = stringValue(data.opt(KEY_KEY_URL)).orEmpty(),
            playbackUrl = stringValue(data.opt(KEY_PLAYBACK_URL)).orEmpty(),
        )
    }

    private fun deviceIdentity(
        credentials: ProviderCredentials,
    ): PlusDeviceIdentity? {
        val androidId = credentials.value(CRED_DEVICE_ANDROID_ID).orEmpty()
        val model = credentials.value(CRED_DEVICE_MODEL).orEmpty()
        val manufacturer = credentials.value(CRED_DEVICE_MANUFACTURER).orEmpty()
        val osVersion = credentials.value(CRED_DEVICE_OS_VERSION).orEmpty()
        if (androidId.isEmpty() || model.isEmpty() || manufacturer.isEmpty() || osVersion.isEmpty()) {
            return null
        }
        return PlusDeviceIdentity(androidId, model, manufacturer, osVersion)
    }

    private fun isRejectedRefresh(failure: IOException): Boolean {
        val status = httpStatus(failure)
        return status == 401 || status == 403 || status == 419
    }

    // JioTV+ /playback/v2 uses 401 for a channel outside the plan (src/extras.rs).
    // An expired or undated access token may still need the existing single refresh.
    // This distinction never applies to the token endpoint or the media CDN.
    private fun playbackFailure(status: Int?, session: ProviderSession): PlaybackFailure = when (status) {
        401 -> if (session.expiresAtEpochMillis != null && !session.isExpiredAt(clock())) {
            PlaybackFailure.CHANNEL_DENIED
        } else {
            PlaybackFailure.UNAUTHORIZED
        }
        403, 419 -> PlaybackFailure.UNAUTHORIZED
        else -> PlaybackFailure.UNAVAILABLE
    }

    private fun httpStatus(failure: IOException): Int? = (failure as? CatalogHttp.CatalogFailure)?.status

    private companion object {
        const val PLAYBACK_URL = "https://api-jiotvplus.media.jio.com/playback/v2"
        const val REFRESH_URL =
            "https://auth.media.jio.com/tokenservice/apis/v1.1/refreshtoken"
        const val PLAYER_USER_AGENT =
            "JioTV.Plus/6.0.8 (Linux;Android 12) AndroidXMedia3/1.4.1"
        const val APP_NAME = "RJIL_JioTVPlus"
        const val API_SIGNATURE = "37ca682625d7"
        const val FEATURE_CODE = "ce1eb674jdkc"
        const val PLATFORM = "androidtv"
        const val PAGE_PLAYER = "Player"
        const val VERSION_CODE = "6008"
        const val OS_ANDROID = "android"
        const val DEVICE_TYPE_TV = "tv"
        const val BITRATE_PROFILE = "xhdpi"
        const val LICENSE_SRNO = "230203144000"
        const val LICENSE_USER_GROUP = "474537347347373"

        const val HEADER_USER_AGENT = "User-Agent"
        const val HEADER_COOKIE = "Cookie"

        /** `Client::key_headers` in `src/extras.rs`. */
        const val KEY_HEADER_SSO_TOKEN = "ssotoken"
        const val KEY_HEADER_ACCESS_TOKEN = "accesstoken"
        const val KEY_HEADER_SRNO = "srno"
        const val KEY_HEADER_CHANNEL_ID = "channelId"
        const val KEY_HEADER_SUBSCRIBER_ID = "subscriberid"
        const val KEY_HEADER_CRM_ID = "crmid"
        const val KEY_HEADER_UNIQUE_ID = "uniqueId"
        const val KEY_HEADER_DEVICE_ID = "deviceId"
        const val KEY_HEADER_APP_KEY = "appkey"
        const val KEY_HEADER_USER_GROUP = "usergroup"
        const val KEY_HEADER_OS = "os"
        const val KEY_HEADER_DEVICE_TYPE = "devicetype"
        const val KEY_HEADER_VERSION_CODE = "versionCode"
        const val KEY_SRNO = "230203144000"
        const val KEY_APP_KEY = "NzNiMDhlYzQyNjJm"
        const val KEY_USER_GROUP = "tvYR7NSNn7rymo3F"
        const val KEY_VERSION_CODE = "422"
        const val DEVICE_TYPE_PHONE = "phone"

        /** The Jio key server origin and path; see `TVMediaDomain` in the Go tree. */
        val KEY_ENDPOINT: HttpUrl = "https://tv.media.jio.com/key.pkey".toHttpUrl()

        const val KEY_CODE = "code"
        const val KEY_DATA = "data"
        const val KEY_EXT_ID = "extID"
        const val KEY_M3U8 = "m3u8"
        const val KEY_MPD = "mpd"
        const val KEY_AUTO = "auto"
        const val KEY_HIGH = "high"
        const val KEY_MEDIUM = "medium"
        const val KEY_LOW = "low"
        const val KEY_KEY_URL = "keyURL"
        const val KEY_PLAYBACK_URL = "playbackUrl"
        const val KEY_BITRATE_PROFILE = "bitrateProfile"
        const val KEY_MODEL = "model"
        const val KEY_MANUFACTURER = "manufacturer"
        const val KEY_OS_VERSION = "osVersion"
        const val KEY_SERIAL_NO = "serialNo"
        const val KEY_IS_4K_SUPPORT = "is4kSupport"
        const val KEY_HEVC_SUPPORT = "hevcSupport"

        const val KEY_REFRESH_TOKEN = "refreshToken"
        const val KEY_APP_NAME_VALUE = "appName"
        const val KEY_DEVICE_ID_VALUE = "deviceId"
        const val KEY_AUTH_TOKEN = "authToken"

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

        const val QUERY_HDNEA = "hdnea"
        const val QUERY_HDNEA_LEGACY = "__hdnea__"

        val JSON_MEDIA_TYPE = "application/json".toMediaType()

        fun contentId(channelId: String): String =
            channelId.trim().removePrefix(JIO_TV_PLUS_CHANNEL_PREFIX).trim()

        fun absoluteHttpUrl(raw: String): HttpUrl =
            raw.trim().toHttpUrlOrNull()
                ?: throw PlaybackResolutionException(PlaybackFailure.UNAVAILABLE)

        fun hdneaToken(url: HttpUrl): String? {
            val direct = url.queryParameter(QUERY_HDNEA)
            if (!direct.isNullOrEmpty()) return direct
            val legacy = url.queryParameter(QUERY_HDNEA_LEGACY)
            return legacy?.takeIf { it.isNotEmpty() }
        }

        fun isSafeHeaderValue(value: String): Boolean =
            value.none { it == '\r' || it == '\n' || it == '\u0000' }

        fun withCommonHdnea(selected: String, candidates: List<String>): String {
            val tokens = candidates
                .mapNotNull { candidate ->
                    candidate.trim().toHttpUrlOrNull()?.let(::hdneaToken)
                }
                .filter { it.isNotEmpty() }
                .distinct()
            if (tokens.size != 1) return selected
            val parsed = selected.trim().toHttpUrlOrNull() ?: return selected
            if (hdneaToken(parsed) != null) return selected
            val builder = parsed.newBuilder()
            if (parsed.queryParameter(QUERY_HDNEA).isNullOrEmpty()) {
                builder.removeAllQueryParameters(QUERY_HDNEA)
            }
            if (parsed.queryParameter(QUERY_HDNEA_LEGACY).isNullOrEmpty()) {
                builder.removeAllQueryParameters(QUERY_HDNEA_LEGACY)
            }
            return builder.addQueryParameter(QUERY_HDNEA, tokens.single()).build().toString()
        }

        fun stringValue(value: Any?): String? =
            (value as? String)?.trim()?.takeIf { it.isNotEmpty() }

        fun externalId(data: JSONObject): String =
            (data.opt(KEY_EXT_ID) as? String)?.takeIf { it.isNotEmpty() }.orEmpty()

        fun intValue(value: Any?): Int? = when (value) {
            is Number -> value.toInt()
            is String -> value.trim().toIntOrNull()
            else -> null
        }

    }
}

/** Fixed, credential-free markers that are available only in debug or opt-in diagnostic builds. */
internal object JioTvPlusPlaybackDiagnostics {
    private const val TAG = "OSTJioTvPlusPlayback"
    private val enabled = BuildConfig.DEBUG || BuildConfig.DIAGNOSTIC_BUILD

    fun marker(marker: JioTvPlusPlaybackMarker) {
        if (enabled) Log.d(TAG, marker.label)
    }

    fun httpFailure(marker: JioTvPlusPlaybackMarker, status: Int?) {
        if (enabled) Log.d(TAG, "${marker.label} status=${status ?: "none"}")
    }

    fun providerCode(code: Int) {
        if (enabled) Log.d(TAG, "playback response=provider_code code=$code")
    }

    // These describe offers in the current tune response, not codecs, manifest validity or DRM success.
    fun candidates(hls: Boolean, dash: Boolean, dashLicense: Boolean) {
        if (enabled) Log.d(TAG, "playback candidates hls=$hls dash=$dash dash_license=$dashLicense")
    }
}

internal enum class JioTvPlusPlaybackMarker(val label: String) {
    PLAYBACK_AUTH_MISSING("playback prerequisite=auth_token_missing"),
    PLAYBACK_DEVICE_IDENTITY_INCOMPLETE("playback prerequisite=device_identity_incomplete"),
    PLAYBACK_HTTP_FAILURE("playback request=http"),
    REFRESH_PREREQUISITE_MISSING("refresh outcome=local_prerequisite_missing"),
    REFRESH_HTTP_FAILURE("refresh outcome=http"),
    REFRESH_INVALID_RESPONSE("refresh outcome=invalid_response"),
    REFRESH_MISSING_ACCESS_TOKEN("refresh outcome=missing_access_token"),
    REFRESH_EXPIRED_ACCESS_TOKEN("refresh outcome=expired_access_token"),
    REFRESH_ACCEPTED("refresh outcome=accepted"),
}

/** The verified device identity the TV+ playback body presents. Never rendered. */
private class PlusDeviceIdentity(
    val androidId: String,
    val model: String,
    val manufacturer: String,
    val osVersion: String,
)

/** The stream URL fields one TV+ playback response carries. */
private class PlusLinks(
    val m3u8Auto: String,
    val m3u8High: String,
    val m3u8Medium: String,
    val m3u8Low: String,
    val mpdAuto: String,
    val mpdHigh: String,
    val mpdMedium: String,
    val mpdLow: String,
    val keyUrl: String,
    val playbackUrl: String,
) {
    val hlsUrls: List<String>
        get() = listOf(m3u8Auto, m3u8High, m3u8Medium, m3u8Low)

    val dashUrls: List<String>
        get() = listOf(mpdAuto, mpdHigh, mpdMedium, mpdLow)

    fun hlsCandidate(): String {
        val selected = firstNonEmpty(m3u8Auto, m3u8High, m3u8Medium, m3u8Low)
        if (selected.isNotEmpty()) return selected
        return playbackUrl.takeIf { hasPathSuffix(it, HLS_SUFFIX) }.orEmpty()
    }

    fun dashCandidate(): String {
        val selected = dashUrls.firstOrNull { it.toHttpUrlOrNull() != null }
        if (selected != null) return selected
        return playbackUrl.takeIf { hasPathSuffix(it, DASH_SUFFIX) }.orEmpty()
    }
}

private fun firstNonEmpty(vararg values: String): String =
    values.firstOrNull { it.isNotEmpty() }.orEmpty()

private const val HLS_SUFFIX = ".m3u8"
private const val DASH_SUFFIX = ".mpd"

/**
 * The fallback format is decided by the URL's path, never its query: `/live.mpd?name=preview.m3u8`
 * must reach DASH license handling, not be handed to Media3 as HLS. The selected URL stays exactly
 * as returned, query included.
 */
private fun hasPathSuffix(raw: String, suffix: String): Boolean {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return false
    val path = trimmed.toHttpUrlOrNull()?.encodedPath
        ?: trimmed.substringBefore('?').substringBefore('#')
    return path.endsWith(suffix, ignoreCase = true)
}

private fun JSONObject?.string(key: String): String =
    (this?.opt(key) as? String)?.trim().orEmpty()
