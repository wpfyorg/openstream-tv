package tv.own.owntv.providers.jiotv

import java.io.IOException
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import okhttp3.FormBody
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONException
import org.json.JSONObject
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
import tv.own.owntv.providers.playback.jiotvSsoRenewalDue
import tv.own.owntv.providers.playback.providerAccessRenewalDue

/**
 * Resolves a JioTV live channel to native playback, ported from `Television::live` and
 * `finish_live_result` in `src/television.rs`.
 *
 * The playback call posts the verified form fields and app header profile, and the returned
 * manifests keep their provider query parameters (including the `hdnea` session token) exactly as
 * the Rust resolver builds them: a single token common to one stream family is propagated to that
 * family's selected URL, and the media request carries the same `__hdnea__` cookie the proxy sends.
 * Only the player user-agent and that media cookie are handed to the CDN; account headers stay on
 * the provider playback call, the AES-128 key request bound to the provider's key origin/path, and
 * the Widevine license request.
 *
 * Prefer an offered DASH presentation; HLS-only channels keep their adaptive HLS route. DASH is returned with a license only when the provider supplied one;
 * a response that claims DRM without a license fails as unsupported instead of being played clear.
 * Nothing here logs, and [NativePlayback] never renders its URL or headers.
 */
internal class JioTvPlaybackSource(
    private val http: CatalogHttp,
    private val clock: () -> Long = System::currentTimeMillis,
    private val availability: JioTvAvailabilityStore? = null,
) : ProviderPlaybackSource {

    override val provider: ProviderId = ProviderId.JIOTV

    override suspend fun resolve(session: ProviderSession, channelId: String): NativePlayback {
        return try {
            resolveLive(session, channelId).also { availability?.record(session, channelId.trim(), true) }
        } catch (failure: PlaybackResolutionException) {
            if (failure.reason == PlaybackFailure.CHANNEL_DENIED) availability?.record(session, channelId.trim(), false)
            throw failure
        }
    }

    private suspend fun resolveLive(session: ProviderSession, channelId: String): NativePlayback {
        require(session.provider == provider) { "JioTV playback needs a JioTV session" }
        val channel = channelId.trim()
        if (channel.isEmpty()) throw PlaybackResolutionException(PlaybackFailure.UNAVAILABLE)
        val accessToken = session.credentials.value(CRED_ACCESS_TOKEN).orEmpty()
        if (accessToken.isEmpty()) {
            throw PlaybackResolutionException(PlaybackFailure.UNAUTHORIZED)
        }

        val body = try {
            http.read(liveRequest(session, channel, accessToken))
        } catch (failure: IOException) {
            throw PlaybackResolutionException(failureFor(failure))
        }
        val root = try {
            JSONObject(body)
        } catch (_: JSONException) {
            throw PlaybackResolutionException(PlaybackFailure.UNAVAILABLE)
        }
        val code = intValue(root.opt(KEY_CODE))
        if (code == 403) throw PlaybackResolutionException(PlaybackFailure.CHANNEL_DENIED)
        if (code == 401) {
            throw PlaybackResolutionException(PlaybackFailure.UNAUTHORIZED)
        }
        val links = parseLinks(root)

        val dash = links.dashCandidate()
        val rawLicense = links.licenseUrl()
        val license = rawLicense.toHttpUrlOrNull()
        if (dash.toHttpUrlOrNull() != null && (license != null || rawLicense.isEmpty() && !links.isDrm)) {
            val manifest = absoluteHttpUrl(withCommonHdnea(dash, links.dashUrls))
            val drm = license?.let {
                PlaybackDrm(
                    scheme = PlaybackDrmScheme.WIDEVINE,
                    licenseUrl = it,
                    headers = licenseHeaders(session, channel),
                )
            }
            return NativePlayback(
                manifestUrl = manifest,
                protocol = PlaybackProtocol.DASH,
                renewMediaUrlOnDenial = true,
                headers = mediaHeaders(manifest),
                drm = drm,
            )
        }

        val hls = links.hlsCandidate()
        if (hls.isNotEmpty()) {
            val manifest = absoluteHttpUrl(withCommonHdnea(hls, links.hlsUrls))
            return NativePlayback(
                manifestUrl = manifest,
                protocol = PlaybackProtocol.HLS,
                // A signed playlist or segment can expire independently of the account.
                renewMediaUrlOnDenial = true,
                headers = mediaHeaders(manifest),
                diagnosticProvider = provider,
                // AES-128 manifests carry key URIs that reject a UA/cookie-only request, but the
                // account profile must still stay off the manifest and segment requests. The key
                // request is bound to the provider's fixed key origin and path.
                key = keyRequest(session, channel, hdneaToken(manifest)),
            )
        }

        // An incomplete protected DASH candidate doesn't invalidate a separately issued HLS
        // candidate, but must never be played as clear DASH if there's no usable fallback.
        if (dash.isNotEmpty() && links.isDrm && license == null) {
            throw PlaybackResolutionException(PlaybackFailure.UNSUPPORTED)
        }
        throw PlaybackResolutionException(PlaybackFailure.UNAVAILABLE)
    }

    /**
     * A playback API denial always goes to the access endpoint, not the SSO endpoint.
     */
    override suspend fun refresh(session: ProviderSession): ProviderSession? {
        require(session.provider == provider) { "JioTV refresh needs a JioTV session" }
        val credentials = session.credentials
        val accessToken = credentials.value(CRED_ACCESS_TOKEN).orEmpty()
        val refreshToken = credentials.value(CRED_REFRESH_TOKEN).orEmpty()
        val deviceId = credentials.value(CRED_DEVICE_ID).orEmpty()
        if (accessToken.isEmpty() || refreshToken.isEmpty() || deviceId.isEmpty()) return null

        val payload = JSONObject()
            .put(KEY_APP_NAME_VALUE, APP_NAME)
            .put(KEY_DEVICE_ID_VALUE, deviceId)
            .put(KEY_REFRESH_TOKEN_VALUE, refreshToken)
        val request = Request.Builder()
            .url(REFRESH_URL)
            .header("devicetype", DEVICE_TYPE_PHONE)
            .header("versionCode", VERSION_CODE)
            .header("os", OS_ANDROID)
            .header(HEADER_USER_AGENT, LOGIN_USER_AGENT)
            .header("accesstoken", accessToken)
            .post(payload.toString().toRequestBody(JSON_MEDIA_TYPE))
            .build()
        val body = try {
            http.read(request)
        } catch (failure: IOException) {
            if (isRejectedRefresh(failure)) return null
            throw PlaybackResolutionException(PlaybackFailure.UNAVAILABLE)
        }
        val parsed = try {
            JSONObject(body)
        } catch (_: JSONException) {
            throw PlaybackResolutionException(PlaybackFailure.UNAVAILABLE)
        }
        val token = stringValue(parsed.opt(KEY_AUTH_TOKEN))
            ?: return null // A successful response without authToken is a rejected refresh.
        if (token.isEmpty()) return null

        val now = clock()
        val expiry = tokenExpiry(token, now)
        if (expiry is TokenExpiry.Expired) return null
        val updated = credentials.asMap().toMutableMap()
        updated[CRED_ACCESS_TOKEN] = token
        updated[CRED_LAST_ACCESS_REFRESH] = (now / MILLIS_PER_SECOND).toString()
        return session.copy(
            credentials = ProviderCredentials.of(updated),
            issuedAtEpochMillis = now,
            expiresAtEpochMillis = (expiry as? TokenExpiry.At)?.epochMillis,
        )
    }

    override suspend fun refreshDue(session: ProviderSession, nowMillis: Long): ProviderSession? {
        // Rotate only one credential per tune. If both are due, commit access first; SSO stays
        // due for the next deliberate tune. Never lose a successful rotation to a second call.
        if (providerAccessRenewalDue(session, nowMillis)) return refresh(session)
        if (!jiotvSsoRenewalDue(session, nowMillis)) return null
        val access = session.credentials.value(CRED_ACCESS_TOKEN).orEmpty()
        val accessExpired = session.isExpiredAt(nowMillis) || tokenExpiry(access, nowMillis) == TokenExpiry.Expired
        val sso = session.credentials.value(CRED_SSO_TOKEN).orEmpty()
        val unique = session.credentials.value(CRED_UNIQUE_ID).orEmpty()
        val deviceId = session.credentials.value(CRED_DEVICE_ID).orEmpty()
        val ssoRequest = Request.Builder()
            .url(SSO_REFRESH_URL)
            .header("devicetype", DEVICE_TYPE_PHONE)
            .header("versionCode", VERSION_CODE)
            .header("os", OS_ANDROID)
            .header(HEADER_USER_AGENT, LOGIN_USER_AGENT)
            .header("ssoToken", sso)
            .header("uniqueid", unique)
            .header("deviceid", deviceId)
            .get()
            .build()
        val ssoBody = try {
            http.read(ssoRequest)
        } catch (failure: IOException) {
            // SSO renewal is not proof that playback access was refused. Keep a valid access
            // token usable; only an explicit SSO 401 plus expired access warrants sign-in.
            val status = (failure as? CatalogHttp.CatalogFailure)?.status
            throw PlaybackResolutionException(
                if (status == 401 && accessExpired) PlaybackFailure.UNAUTHORIZED
                else PlaybackFailure.UNAVAILABLE,
            )
        }
        val newSso = try {
            stringValue(JSONObject(ssoBody).opt(KEY_SSO_TOKEN))
        } catch (_: JSONException) {
            null
        } ?: throw PlaybackResolutionException(PlaybackFailure.UNAVAILABLE)
        if (newSso.isEmpty() || tokenExpiry(newSso, clock()) == TokenExpiry.Expired) {
            throw PlaybackResolutionException(
                if (accessExpired) PlaybackFailure.UNAUTHORIZED
                else PlaybackFailure.UNAVAILABLE,
            )
        }
        val ssoUpdated = session.credentials.asMap().toMutableMap()
        ssoUpdated[CRED_SSO_TOKEN] = newSso
        ssoUpdated[CRED_LAST_SSO_REFRESH] = (clock() / MILLIS_PER_SECOND).toString()
        return session.copy(credentials = ProviderCredentials.of(ssoUpdated))
    }

    private fun liveRequest(
        session: ProviderSession,
        channelId: String,
        accessToken: String,
    ): Request {
        val now = clock()
        val form = FormBody.Builder()
            .add(KEY_CHANNEL_ID, channelId)
            .add(KEY_STREAM_TYPE, STREAM_TYPE_SEEK)
            .add(KEY_BEGIN, BEGIN_FORMAT.format(Instant.ofEpochMilli(now)))
            .add(KEY_SRNO, SRNO_FORMAT.format(Instant.ofEpochMilli(now)))
            .build()
        val builder = Request.Builder()
            .url(PLAYBACK_URL)
            .header(HEADER_ACCESS_TOKEN, accessToken)
        playbackHeaders(session).forEach { (name, value) -> builder.header(name, value) }
        return builder.post(form).build()
    }

    /** The app header profile `Television::playback_headers` sends with the playback call. */
    private fun playbackHeaders(session: ProviderSession): List<Pair<String, String>> {
        val credentials = session.credentials
        val crm = credentials.value(CRED_CRM).orEmpty()
        return listOf(
            "appkey" to PLAYBACK_APP_KEY,
            "crmid" to crm,
            "userId" to crm,
            "deviceId" to credentials.value(CRED_DEVICE_ID).orEmpty(),
            "devicetype" to DEVICE_TYPE_PHONE,
            "isott" to "false",
            "languageId" to "6",
            "lbcookie" to "1",
            "os" to OS_ANDROID,
            "osVersion" to "13",
            "subscriberId" to crm,
            "uniqueId" to credentials.value(CRED_UNIQUE_ID).orEmpty(),
            "usergroup" to PLAYBACK_USER_GROUP,
            "versionCode" to VERSION_CODE,
            "accessToken" to credentials.value(CRED_ACCESS_TOKEN).orEmpty(),
        )
    }

    /**
     * Headers for the manifest and segment requests. Credentials stay off the CDN; the player
     * user-agent and the media session cookie are all the Rust proxy sends. The AES-key request has
     * its own policy in [keyRequest].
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
     * The HLS AES-128 key request. Jio's key endpoint validates the full playback header profile
     * plus `ssotoken`, `srno` and `channelId` (see `build_render_key_request` in `src/stream.rs`);
     * a UA/cookie-only request returns 403. These headers are therefore scoped to the exact key
     * origin and path in [PlaybackKeyRequest] and never reach a manifest, segment or licence request.
     */
    private fun keyRequest(
        session: ProviderSession,
        channelId: String,
        hdneaToken: String?,
    ): PlaybackKeyRequest = PlaybackKeyRequest(
        keyUrl = KEY_ENDPOINT,
        headers = buildMap {
            put(HEADER_USER_AGENT, PLAYER_USER_AGENT)
            hdneaToken?.let { token ->
                if (token.isNotEmpty() && isSafeHeaderValue(token)) {
                    put(HEADER_COOKIE, "__hdnea__=$token")
                }
            }
            playbackHeaders(session).forEach { (name, value) -> put(name, value) }
            put(KEY_HEADER_CONTENT_TYPE, KEY_CONTENT_TYPE)
            put(KEY_HEADER_SRNO, HLS_KEY_SRNO)
            put(KEY_HEADER_SSO_TOKEN, session.credentials.value(CRED_SSO_TOKEN).orEmpty())
            put(KEY_HEADER_CHANNEL_ID, channelId)
        },
    )

    /** Widevine license headers, ported from the JioTV fallback branch in `src/dash.rs`. */
    private fun licenseHeaders(session: ProviderSession, channelId: String): Map<String, String> {
        val credentials = session.credentials
        val crm = credentials.value(CRED_CRM).orEmpty()
        return linkedMapOf(
            "accesstoken" to credentials.value(CRED_ACCESS_TOKEN).orEmpty(),
            "Connection" to "keep-alive",
            "os" to OS_ANDROID,
            "appName" to APP_NAME,
            "subscriberId" to crm,
            HEADER_USER_AGENT to PLAYER_USER_AGENT,
            "ssotoken" to credentials.value(CRED_SSO_TOKEN).orEmpty(),
            "x-platform" to "android",
            "srno" to generateDateTime(clock()),
            "crmid" to crm,
            "channelid" to channelId,
            "uniqueId" to credentials.value(CRED_UNIQUE_ID).orEmpty(),
            "versionCode" to VERSION_CODE,
            "usergroup" to PLAYBACK_USER_GROUP,
            "devicetype" to DEVICE_TYPE_PHONE,
            "Accept-Encoding" to "gzip, deflate",
            "osVersion" to "13",
            "deviceId" to credentials.value(CRED_DEVICE_ID).orEmpty(),
            "Content-Type" to "application/octet-stream",
        )
    }

    private fun parseLinks(root: JSONObject): LiveLinks {
        val bitrates = root.optJSONObject(KEY_BITRATES)
        val m3u8 = root.optJSONObject(KEY_M3U8)
        val mpd = root.optJSONObject(KEY_MPD)
        val mpdBitrates = mpd?.optJSONObject(KEY_BITRATES)
        return LiveLinks(
            result = stringValue(root.opt(KEY_RESULT)).orEmpty(),
            bitratesAuto = bitrates.string(KEY_AUTO),
            bitratesHigh = bitrates.string(KEY_HIGH),
            bitratesMedium = bitrates.string(KEY_MEDIUM),
            bitratesLow = bitrates.string(KEY_LOW),
            m3u8Auto = m3u8.string(KEY_AUTO),
            m3u8High = m3u8.string(KEY_HIGH),
            m3u8Medium = m3u8.string(KEY_MEDIUM),
            m3u8Low = m3u8.string(KEY_LOW),
            mpdResult = mpd.string(KEY_RESULT),
            mpdKey = mpd.string(KEY_KEY),
            mpdBitratesAuto = mpdBitrates.string(KEY_AUTO),
            mpdBitratesHigh = mpdBitrates.string(KEY_HIGH),
            mpdBitratesMedium = mpdBitrates.string(KEY_MEDIUM),
            mpdBitratesLow = mpdBitrates.string(KEY_LOW),
            mpdAuto = mpd.string(KEY_AUTO),
            mpdHigh = mpd.string(KEY_HIGH),
            mpdMedium = mpd.string(KEY_MEDIUM),
            mpdLow = mpd.string(KEY_LOW),
            keyUrl = stringValue(root.opt(KEY_KEY_URL)).orEmpty(),
            isDrm = root.optBoolean(KEY_IS_DRM, false),
        )
    }

    private fun isRejectedRefresh(failure: IOException): Boolean {
        val status = (failure as? CatalogHttp.CatalogFailure)?.status
        return status == 401 || status == 403
    }

    private fun failureFor(failure: IOException): PlaybackFailure {
        val status = HTTP_STATUS.find(failure.message.orEmpty())
            ?.groupValues
            ?.getOrNull(1)
            ?.toIntOrNull()
        return when (status) {
            401 -> PlaybackFailure.UNAUTHORIZED
            403 -> PlaybackFailure.CHANNEL_DENIED
            else -> PlaybackFailure.UNAVAILABLE
        }
    }

    private companion object {
        const val PLAYBACK_URL =
            "https://jiotvapi.media.jio.com/playback/apis/v1.1/geturl?langId=6"
        const val REFRESH_URL =
            "https://auth.media.jio.com/tokenservice/apis/v1/refreshtoken?langId=6"
        const val SSO_REFRESH_URL =
            "https://tv.media.jio.com/apis/v2.0/loginotp/refresh?langId=6"
        const val PLAYER_USER_AGENT =
            "plaYtv/7.1.8 (Linux;Android 8.1.0) ExoPlayerLib/2.11.7"
        const val LOGIN_USER_AGENT = "okhttp/4.12.0"
        const val APP_NAME = "RJIL_JioTV"
        const val PLAYBACK_APP_KEY = "NzNiMDhlYzQyNjJm"
        const val PLAYBACK_USER_GROUP = "tvYR7NSNn7rymo3F"
        const val VERSION_CODE = "422"
        const val OS_ANDROID = "android"
        const val DEVICE_TYPE_PHONE = "phone"
        const val STREAM_TYPE_SEEK = "Seek"

        const val HEADER_USER_AGENT = "User-Agent"
        const val HEADER_COOKIE = "Cookie"
        const val HEADER_ACCESS_TOKEN = "accessToken"

        /** `build_render_key_request` / `RenderKeyHandler` key headers. */
        const val KEY_HEADER_CONTENT_TYPE = "Content-Type"
        const val KEY_HEADER_SRNO = "srno"
        const val KEY_HEADER_SSO_TOKEN = "ssotoken"
        const val KEY_HEADER_CHANNEL_ID = "channelId"
        const val KEY_CONTENT_TYPE = "application/x-www-form-urlencoded"
        const val HLS_KEY_SRNO = "230203144000"

        /** The Jio key server origin and path; see `TVMediaDomain` in the Go tree. */
        val KEY_ENDPOINT: HttpUrl = "https://tv.media.jio.com/key.pkey".toHttpUrl()

        const val KEY_CODE = "code"
        const val KEY_RESULT = "result"
        const val KEY_BITRATES = "bitrates"
        const val KEY_M3U8 = "m3u8"
        const val KEY_MPD = "mpd"
        const val KEY_AUTO = "auto"
        const val KEY_HIGH = "high"
        const val KEY_MEDIUM = "medium"
        const val KEY_LOW = "low"
        const val KEY_KEY = "key"
        const val KEY_KEY_URL = "keyUrl"
        const val KEY_IS_DRM = "isDRM"
        const val KEY_CHANNEL_ID = "channel_id"
        const val KEY_STREAM_TYPE = "stream_type"
        const val KEY_BEGIN = "begin"
        const val KEY_SRNO = "srno"

        const val KEY_APP_NAME_VALUE = "appName"
        const val KEY_DEVICE_ID_VALUE = "deviceId"
        const val KEY_REFRESH_TOKEN_VALUE = "refreshToken"
        const val KEY_AUTH_TOKEN = "authToken"
        const val KEY_SSO_TOKEN = "ssoToken"

        const val CRED_ACCESS_TOKEN = "accessToken"
        const val CRED_REFRESH_TOKEN = "refreshToken"
        const val CRED_SSO_TOKEN = "ssoToken"
        const val CRED_CRM = "crm"
        const val CRED_UNIQUE_ID = "uniqueId"
        const val CRED_DEVICE_ID = "deviceId"
        const val CRED_LAST_ACCESS_REFRESH = "lastTokenRefreshTime"
        const val CRED_LAST_SSO_REFRESH = "lastSSOTokenRefreshTime"

        const val QUERY_HDNEA = "hdnea"
        const val QUERY_HDNEA_LEGACY = "__hdnea__"
        const val MILLIS_PER_SECOND = 1000L

        val JSON_MEDIA_TYPE = "application/json".toMediaType()

        val BEGIN_FORMAT: DateTimeFormatter =
            DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss", Locale.US).withZone(ZoneOffset.UTC)
        val SRNO_FORMAT: DateTimeFormatter =
            DateTimeFormatter.ofPattern("yyyyMMdd", Locale.US).withZone(ZoneOffset.UTC)

        val HTTP_STATUS = Regex("\\(HTTP (\\d{3})\\)")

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

        /** Mirrors `finish_live_result`'s single-token propagation within one stream family. */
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

        /**
         * `generate_date_time` in `src/dash.rs`: UTC `yymmddHHmm` plus a three-digit
         * millisecond field, always exactly 13 digits (for example `2311142213000`).
         */
        fun generateDateTime(epochMillis: Long): String {
            val time = Instant.ofEpochMilli(epochMillis).atOffset(ZoneOffset.UTC)
            return String.format(
                Locale.US,
                "%02d%02d%02d%02d%02d%03d",
                time.year % 100,
                time.monthValue,
                time.dayOfMonth,
                time.hour,
                time.minute,
                Math.floorMod(epochMillis, MILLIS_PER_SECOND),
            )
        }

        fun stringValue(value: Any?): String? =
            (value as? String)?.trim()?.takeIf { it.isNotEmpty() }

        fun intValue(value: Any?): Int? = when (value) {
            is Number -> value.toInt()
            is String -> value.trim().toIntOrNull()
            else -> null
        }

    }
}

/** The stream URL fields one JioTV playback response carries. */
private class LiveLinks(
    val result: String,
    val bitratesAuto: String,
    val bitratesHigh: String,
    val bitratesMedium: String,
    val bitratesLow: String,
    val m3u8Auto: String,
    val m3u8High: String,
    val m3u8Medium: String,
    val m3u8Low: String,
    val mpdResult: String,
    val mpdKey: String,
    val mpdBitratesAuto: String,
    val mpdBitratesHigh: String,
    val mpdBitratesMedium: String,
    val mpdBitratesLow: String,
    val mpdAuto: String,
    val mpdHigh: String,
    val mpdMedium: String,
    val mpdLow: String,
    val keyUrl: String,
    val isDrm: Boolean,
) {
    val hlsUrls: List<String>
        get() = listOf(
            bitratesAuto,
            bitratesHigh,
            bitratesMedium,
            bitratesLow,
            m3u8Auto,
            m3u8High,
            m3u8Medium,
            m3u8Low,
        ) + listOfNotNull(
            result.takeIf { hasPathSuffix(it, HLS_SUFFIX) },
            mpdResult.takeIf { hasPathSuffix(it, HLS_SUFFIX) },
        )

    val dashUrls: List<String>
        get() = listOf(
            mpdBitratesAuto,
            mpdBitratesHigh,
            mpdBitratesMedium,
            mpdBitratesLow,
            mpdAuto,
            mpdHigh,
            mpdMedium,
            mpdLow,
        ) + listOfNotNull(
            result.takeIf { hasPathSuffix(it, DASH_SUFFIX) },
            mpdResult.takeIf {
                it.isNotEmpty() && !hasPathSuffix(it, HLS_SUFFIX)
            },
        )

    fun hlsCandidate(): String {
        // Prefer the provider's adaptive entry in either HLS map before a fixed
        // rendition. A fixed low URL cannot upgrade even if bandwidth recovers.
        val selected = firstNonEmpty(
            bitratesAuto, m3u8Auto, bitratesHigh, m3u8High,
            bitratesMedium, m3u8Medium, bitratesLow, m3u8Low,
        )
        if (selected.isNotEmpty()) return selected
        if (hasPathSuffix(result, HLS_SUFFIX)) return result
        if (hasPathSuffix(mpdResult, HLS_SUFFIX)) return mpdResult
        return ""
    }

    /** `Mpd::resolved_bitrates`: a nested bitrate wins, otherwise the top-level field. */
    fun dashCandidate(): String {
        val bitrate = dashUrls.firstOrNull { it.toHttpUrlOrNull() != null }
        if (bitrate != null) return bitrate
        if (mpdResult.toHttpUrlOrNull() != null && !hasPathSuffix(mpdResult, HLS_SUFFIX)) return mpdResult
        return result.takeIf { hasPathSuffix(it, DASH_SUFFIX) }.orEmpty()
    }

    /** Live channels carry the license in `mpd.key`; premium content uses top-level `keyUrl`. */
    fun licenseUrl(): String = keyUrl.ifEmpty { mpdKey.trim() }
}

private fun firstNonEmpty(vararg values: String): String =
    values.firstOrNull { it.isNotEmpty() }.orEmpty()

private const val HLS_SUFFIX = ".m3u8"
private const val DASH_SUFFIX = ".mpd"

/**
 * The stream family is decided by the URL's path, never its query: a DASH URL such as
 * `/live.mpd?name=preview.m3u8` must not be selected as HLS. The full URL, query included, is
 * still what gets handed to the player. Unparseable or relative URLs fall back to their
 * query-stripped text so a path check never rewrites a provider URL.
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
