package tv.own.owntv.providers.fastway

import java.io.IOException
import java.util.Base64
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import tv.own.owntv.providers.ProviderId
import tv.own.owntv.providers.ProviderSession
import tv.own.owntv.providers.catalog.CatalogHttp
import tv.own.owntv.providers.playback.NativePlayback
import tv.own.owntv.providers.playback.PlaybackDrm
import tv.own.owntv.providers.playback.PlaybackDrmScheme
import tv.own.owntv.providers.playback.PlaybackFailure
import tv.own.owntv.providers.playback.PlaybackProtocol
import tv.own.owntv.providers.playback.PlaybackResolutionException
import tv.own.owntv.providers.playback.ProviderPlaybackSource

/**
 * Resolves a Fastway live channel to its DASH manifest and, for protected rows, the PallyCon
 * Widevine license endpoint, ported from `FastwayState::live`/`license_token` in
 * `src/fastway_state.rs`, `FastwayChannel::token_issue_url` in `src/fastway.rs`, and the Fastway
 * branches of `src/dash.rs`/`src/state.rs`.
 *
 * Unlike VZY, Fastway carries the complete playback row in `channels/list`: `stream_url` is the
 * DASH manifest and `encryption_url` is the PallyCon content id for a protected channel. The
 * subscribed list is the entitlement boundary, so a row that is absent from it is refused rather
 * than resolved; only a live row with a non-empty stream URL can play. Every catalogue row is
 * DASH, so no HLS fallback is invented.
 *
 * Clear rows return the manifest with the player user agent the Fastway CDN expects
 * (`UlkaExoPlayer/...`, from `src/fastway.rs`). Encrypted rows first exchange
 * `encryption_url` for a short-lived PallyCon token at the provider's own token-issue endpoint,
 * then return the PallyCon license URL with the token and client-meta headers the Rust license
 * proxy sends. The legacy Fastway API has no TLS listener and therefore still needs plain HTTP
 * (issue #63), while the license itself is acquired over TLS on the same PallyCon host and path;
 * this source adds no endpoint, bypass or fallback.
 *
 * The access token has no refresh endpoint separate from a full username/password login, so
 * [refresh] keeps the default and the session is preserved. Nothing here logs, and
 * [NativePlayback] never renders the manifest URL, headers or license token.
 */
internal class FastwayPlaybackSource(
    private val http: CatalogHttp,
) : ProviderPlaybackSource {

    override val provider: ProviderId = ProviderId.FASTWAY

    override suspend fun resolve(session: ProviderSession, channelId: String): NativePlayback {
        require(session.provider == provider) { "Fastway playback needs a Fastway session" }
        val providerChannelId = contentId(channelId)
            ?: throw PlaybackResolutionException(PlaybackFailure.UNAVAILABLE)
        val accessToken = session.credentials.value(CRED_ACCESS_TOKEN)?.trim().orEmpty()
        if (accessToken.isEmpty()) {
            throw PlaybackResolutionException(PlaybackFailure.UNAUTHORIZED)
        }
        val auth = AUTH_PREFIX + accessToken

        val row = fetchChannelRow(auth, providerChannelId)
            ?: throw PlaybackResolutionException(PlaybackFailure.UNAVAILABLE)
        if (!isSubscribed(auth, row.id)) {
            throw PlaybackResolutionException(PlaybackFailure.UNAUTHORIZED)
        }
        if (row.channelMode.isNotEmpty() &&
            !row.channelMode.equals(CHANNEL_MODE_LIVE, ignoreCase = true)
        ) {
            throw PlaybackResolutionException(PlaybackFailure.UNSUPPORTED)
        }
        val manifest = row.streamUrl.trim().toHttpUrlOrNull()
            ?.takeIf { it.scheme == SCHEME_HTTPS || it.scheme == SCHEME_HTTP }
            ?: throw PlaybackResolutionException(PlaybackFailure.UNSUPPORTED)

        val drm = row.encryptionUrl.trim()
            .takeIf { it.isNotEmpty() }
            ?.let { contentId -> license(auth, contentId) }
        return NativePlayback(
            manifestUrl = manifest,
            protocol = PlaybackProtocol.DASH,
            headers = MEDIA_HEADERS,
            drm = drm,
        )
    }

    /**
     * Fetches the catalogue row for [contentId]. A missing row is reported by the caller as
     * unavailable; the row itself is not proof of entitlement, which only the subscribed list is.
     */
    private suspend fun fetchChannelRow(auth: String, contentId: Long): ChannelRow? {
        val rows = envelopeRows(read(channelsRequest(auth)))
        for (index in 0 until rows.length()) {
            val row = rows.optJSONObject(index) ?: continue
            if (longValue(row.opt(KEY_ID)) != contentId) continue
            return ChannelRow(
                id = contentId,
                streamUrl = stringValue(row.opt(KEY_STREAM_URL)).orEmpty(),
                channelMode = stringValue(row.opt(KEY_CHANNEL_MODE)).orEmpty(),
                encryptionUrl = stringValue(row.opt(KEY_ENCRYPTION_URL)).orEmpty(),
            )
        }
        return null
    }

    /** The account-scoped subscribed list; `channels/list` also contains unsubscribed rows. */
    private suspend fun isSubscribed(auth: String, contentId: Long): Boolean {
        val rows = envelopeRows(read(subscribedRequest(auth)))
        for (index in 0 until rows.length()) {
            val row = rows.optJSONObject(index) ?: continue
            if (longValue(row.opt(KEY_ID)) == contentId) return true
        }
        return false
    }

    /**
     * Exchanges a protected row's content id for a PallyCon license token. The provider-issued
     * token names the site, so the license URL is the PallyCon host and path the Rust client uses,
     * acquired over TLS.
     */
    private suspend fun license(auth: String, contentId: String): PlaybackDrm {
        val request = Request.Builder()
            .url(API_BASE + TOKEN_ISSUE_PATH + encode(contentId))
            .header(HEADER_AUTH, auth)
            .get()
            .build()
        val root = parse(read(request))
        val status = root.optLong(KEY_STATUS_CODE, 0L)
        if (status == BAD_TOKEN_STATUS || root.optString(KEY_ERROR_DESCRIPTION)
                .equals(BAD_TOKEN, ignoreCase = true)
        ) {
            throw PlaybackResolutionException(PlaybackFailure.UNAUTHORIZED)
        }
        if (status != 0L && status !in 200L..202L) {
            throw PlaybackResolutionException(PlaybackFailure.UNAVAILABLE)
        }
        val token = root.optJSONArray(KEY_RESPONSE_OBJECT)
            ?.optJSONObject(0)
            ?.stringValue(KEY_BASE64_TOKEN)
            ?.trim()
            .orEmpty()
        if (token.isEmpty()) {
            // A 200 without a token is how the provider declines to authorize this content.
            throw PlaybackResolutionException(PlaybackFailure.UNAUTHORIZED)
        }
        return PlaybackDrm(
            scheme = PlaybackDrmScheme.WIDEVINE,
            licenseUrl = PALLYCON_LICENSE_URL.toHttpUrl(),
            headers = linkedMapOf(
                HEADER_USER_AGENT to LICENSE_USER_AGENT,
                HEADER_CONTENT_TYPE to OCTET_STREAM,
                HEADER_PALLYCON_TOKEN to token,
                HEADER_PALLYCON_META to clientMeta(),
            ),
        )
    }

    private fun channelsRequest(auth: String): Request = Request.Builder()
        .url(API_BASE + CHANNELS_PATH)
        .header(HEADER_AUTH, auth)
        .post(EMPTY_BODY)
        .build()

    private fun subscribedRequest(auth: String): Request = Request.Builder()
        .url(API_BASE + SUBSCRIBED_PATH)
        .header(HEADER_AUTH, auth)
        .get()
        .build()

    private suspend fun read(request: Request): String = try {
        http.read(request)
    } catch (failure: IOException) {
        throw PlaybackResolutionException(failureFor(failure))
    }

    private fun envelopeRows(body: String): JSONArray {
        val root = parse(body)
        val status = root.optLong(KEY_STATUS_CODE, 0L)
        if (status == BAD_TOKEN_STATUS || root.optString(KEY_ERROR_DESCRIPTION)
                .equals(BAD_TOKEN, ignoreCase = true)
        ) {
            throw PlaybackResolutionException(PlaybackFailure.UNAUTHORIZED)
        }
        if (status != 0L && status !in 200L..202L) {
            throw PlaybackResolutionException(PlaybackFailure.UNAVAILABLE)
        }
        return root.optJSONArray(KEY_RESPONSE_OBJECT) ?: JSONArray()
    }

    private fun parse(body: String): JSONObject = try {
        JSONObject(body)
    } catch (_: JSONException) {
        throw PlaybackResolutionException(PlaybackFailure.UNAVAILABLE)
    }

    private fun failureFor(failure: IOException): PlaybackFailure {
        val status = HTTP_STATUS.find(failure.message.orEmpty())
            ?.groupValues
            ?.getOrNull(1)
            ?.toIntOrNull()
        return if (status == STATUS_UNAUTHORIZED || status == STATUS_FORBIDDEN) {
            PlaybackFailure.UNAUTHORIZED
        } else {
            PlaybackFailure.UNAVAILABLE
        }
    }

    private fun JSONObject.stringValue(key: String): String? =
        when (val value = opt(key)) {
            is String -> value.trim().takeIf { it.isNotEmpty() }
            is Number -> value.toString()
            is Boolean -> value.toString()
            null -> null
            else -> null
        }

    private class ChannelRow(
        val id: Long,
        val streamUrl: String,
        val channelMode: String,
        val encryptionUrl: String,
    )

    private companion object {
        /**
         * The Fastway client endpoints. The legacy provider API is plain HTTP in the shipped
         * client and has no TLS listener, so it stays HTTP (issue #63); the PallyCon license is the
         * same host and path the provider token targets, acquired over TLS. The source contacts
         * nothing else except the provider-supplied manifest CDN.
         */
        const val API_BASE = "http://fwlivetvapp.netplus.co.in:8080"
        const val PALLYCON_LICENSE_URL = "https://license.pallycon.com/ri/licenseManager.do"
        const val CHANNELS_PATH = "/apiv2/channels/list"
        const val SUBSCRIBED_PATH = "/apiv2/channels/sublist?platform=2"
        const val TOKEN_ISSUE_PATH = "/apiv2/pallycon/TokenIssueV3?contentId="

        /** `PLAYER_USER_AGENT` from `src/fastway.rs`; the Fastway CDN expects this agent. */
        const val PLAYER_USER_AGENT =
            "UlkaExoPlayer/2.13.3 (Linux;Android 14) ExoPlayerLib/2.13.3"
        /** `LICENSE_USER_AGENT` from `src/fastway.rs`; the PallyCon sample player's agent. */
        const val LICENSE_USER_AGENT =
            "ExoPlayerSample/2.13.3 (Linux;Android 14) ExoPlayerLib/2.13.3"

        /** `Device::new` values the verified `client_meta` payload reports. */
        const val CLIENT_META_DEVICE_ID = ""
        const val CLIENT_META_MODEL = "AFTKA"
        const val CLIENT_META_OS_VERSION = "14(34)"

        const val CRED_ACCESS_TOKEN = "access_token"
        const val CHANNEL_PREFIX = "fw_"
        const val CHANNEL_MODE_LIVE = "live"
        const val AUTH_PREFIX = "auth="

        const val HEADER_AUTH = "auth"
        const val HEADER_USER_AGENT = "User-Agent"
        const val HEADER_CONTENT_TYPE = "Content-Type"
        const val HEADER_PALLYCON_TOKEN = "pallycon-customdata-v2"
        const val HEADER_PALLYCON_META = "pallycon-client-meta"
        const val OCTET_STREAM = "application/octet-stream"

        const val KEY_STATUS_CODE = "status_code"
        const val KEY_ERROR_DESCRIPTION = "error_description"
        const val KEY_RESPONSE_OBJECT = "response_object"
        const val KEY_BASE64_TOKEN = "base64Token"
        const val KEY_ID = "id"
        const val KEY_STREAM_URL = "stream_url"
        const val KEY_CHANNEL_MODE = "channel_mode"
        const val KEY_ENCRYPTION_URL = "encryption_url"

        const val BAD_TOKEN_STATUS = 888L
        const val BAD_TOKEN = "BAD_TOKEN"
        const val STATUS_UNAUTHORIZED = 401
        const val STATUS_FORBIDDEN = 403

        const val SCHEME_HTTPS = "https"
        const val SCHEME_HTTP = "http"

        val HTTP_STATUS = Regex("\\(HTTP (\\d{3})\\)")
        val EMPTY_BODY: RequestBody = ByteArray(0).toRequestBody(null)

        /**
         * The Fastway media request header from `src/state.rs`: the CDN asks for the native
         * player's user agent.
         */
        val MEDIA_HEADERS: Map<String, String> = mapOf(HEADER_USER_AGENT to PLAYER_USER_AGENT)

        private const val HEX = "0123456789ABCDEF"

        fun contentId(channelId: String): Long? {
            val trimmed = channelId.trim()
            if (!trimmed.startsWith(CHANNEL_PREFIX)) return null
            return trimmed.removePrefix(CHANNEL_PREFIX)
                .toLongOrNull()
                ?.takeIf { it > 0L }
        }

        /** `urlencoding::encode`: keep RFC 3986 unreserved bytes, percent-encode the rest. */
        fun encode(value: String): String = buildString {
            for (byte in value.toByteArray(Charsets.UTF_8)) {
                val code = byte.toInt() and 0xFF
                val char = code.toChar()
                if (char in 'A'..'Z' || char in 'a'..'z' || char in '0'..'9' ||
                    char == '-' || char == '_' || char == '.' || char == '~'
                ) {
                    append(char)
                } else {
                    append('%')
                    append(HEX[code shr 4])
                    append(HEX[code and 0x0F])
                }
            }
        }

        /**
         * `Client::client_meta`: base64 of the fixed device JSON the native SDK sends. The string
         * is built explicitly so key order matches the verified Rust payload.
         */
        fun clientMeta(): String {
            val json = "{\"device_info\":{\"device_id\":\"$CLIENT_META_DEVICE_ID\"," +
                "\"device_model\":\"$CLIENT_META_MODEL\"," +
                "\"os_version\":\"$CLIENT_META_OS_VERSION\"}}"
            return Base64.getEncoder().encodeToString(json.toByteArray(Charsets.UTF_8))
        }

        fun stringValue(value: Any?): String? =
            (value as? String)?.trim()?.takeIf { it.isNotEmpty() }

        /**
         * A provider id is an exact integer. JSON numbers arrive as `Int`, `Long` or `Double`, so a
         * fractional row id (for example `42.5`) must be rejected rather than truncated to `42`,
         * which could match a different subscription row. Numeric `42` and string `"42"` stay equal.
         */
        fun longValue(value: Any?): Long? = when (value) {
            is Byte -> value.toLong()
            is Short -> value.toLong()
            is Int -> value.toLong()
            is Long -> value
            is Double -> value.exactLongOrNull()
            is Float -> value.toDouble().exactLongOrNull()
            is String -> value.trim().toLongOrNull()
            null -> null
            else -> null
        }

        fun Double.exactLongOrNull(): Long? = this
            .takeIf {
                it.isFinite() &&
                    it % 1.0 == 0.0 &&
                    it >= Long.MIN_VALUE.toDouble() &&
                    it < Long.MAX_VALUE.toDouble()
            }
            ?.toLong()
    }
}
