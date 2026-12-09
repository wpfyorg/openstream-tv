package tv.own.owntv.providers.tataplay

import java.io.IOException
import java.time.LocalDate
import java.util.Locale
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import tv.own.owntv.providers.ProviderId
import tv.own.owntv.providers.ProviderSession
import tv.own.owntv.providers.catalog.CatalogHttp
import tv.own.owntv.providers.catalog.ProviderCatalogSource
import tv.own.owntv.providers.catalog.ProviderChannel
import tv.own.owntv.providers.catalog.ProviderProgramme

/**
 * Tata Play Smart's authenticated live catalogue, ported from the `LIT_LIVETV` hierarchy reader in
 * `src/tataplay.rs`.
 *
 * `channels/all` only carries document ids, so the hierarchy is the document that pairs a channel
 * with its display name, logo, number and genres. Every rail's `contentList` is flattened and
 * deduplicated by upstream id, matching the Rust parser. The account's bearer token, `sid`,
 * profile id, the login-bound synthetic device id and the app-version headers are the recovered
 * request contract.
 *
 * The guide is deliberately unsupported (`null`). The merged Rust provider refuses to publish
 * Tata Play programmes because `epgStartTime`/`epgEndTime` use an epoch-millisecond encoding that
 * was not proven against the live API; inventing a date/time encoding here would be worse than
 * telling the caller there is no verified schedule.
 */
internal class TataPlayCatalogSource(
    private val http: CatalogHttp,
) : ProviderCatalogSource {

    override val provider: ProviderId = ProviderId.TATA_PLAY

    override suspend fun channels(session: ProviderSession): List<ProviderChannel> {
        val access = access(session)
        val url = BASE_URL.toHttpUrl().newBuilder()
            .addPathSegments("homescreen/pub/api/v1/lit/hierarchy/$HIERARCHY_PAGE")
            .addQueryParameter("locale", LOCALE)
            .build()
        val builder = Request.Builder()
            .url(url)
            .header("appVersion", VERSION_NAME)
            .header("platform", PLATFORM)
            .header("Content-Type", "application/json")
            .header("devicetoken", "")
            .header("sid", access.sid)
            .header("Authorization", "bearer ${access.accessToken}")
            .header("x-authenticated-userid", access.sid)
            .header("profileId", access.sid)
        // The adapter persists the synthetic device id it bound during verification, so the
        // catalogue presents the identity the login bound (the Rust client sends its stored
        // `deviceId` on every catalogue request). A session with no stored id — restored from a
        // build that did not record one, or imported — omits the header rather than inventing a
        // second device identity the login never bound.
        access.deviceId?.let { builder.header("deviceId", it) }
        val root = parse(http.read(builder.get().build()), "catalogue")
        val payload = if (root is JSONObject) {
            root.opt("data").takeUnless { it == null || it === JSONObject.NULL } ?: root
        } else {
            root
        }
        val rails = payload as? JSONArray ?: return emptyList()
        val seen = HashSet<String>()
        val result = ArrayList<ProviderChannel>()
        for (railIndex in 0 until rails.length()) {
            val rail = rails.optJSONObject(railIndex) ?: continue
            val entries = rail.optJSONArray("contentList") ?: continue
            for (entryIndex in 0 until entries.length()) {
                val entry = entries.optJSONObject(entryIndex) ?: continue
                val upstreamId = idOf(entry.opt("id")) ?: continue
                if (!seen.add(upstreamId)) continue
                val name = entry.string("channelName").ifEmpty { entry.string("name") }
                val logo = entry.string("logo").ifEmpty { entry.string("channelPosterImage") }
                result += ProviderChannel(
                    id = "$CHANNEL_PREFIX$upstreamId",
                    name = name,
                    category = entry.category(),
                    logoUrl = logo.takeIf { it.isNotBlank() },
                    guideId = upstreamId,
                    number = intValue(entry.opt("channelNumber")),
                )
            }
        }
        return result.sortedBy { it.name.lowercase(Locale.ROOT) }
    }

    override suspend fun guide(
        session: ProviderSession,
        channels: List<ProviderChannel>,
        day: LocalDate,
    ): List<ProviderProgramme>? {
        if (session.provider != provider) throw IOException("tataplay: session provider mismatch")
        // The guide bounds encoding is intentionally not guessed (see the class comment).
        return null
    }

    private fun access(session: ProviderSession): TataAccess {
        if (session.provider != provider) throw IOException("tataplay: session provider mismatch")
        val credentials = session.credentials
        val accessToken = credentials.value("access_token")?.trim().orEmpty()
        if (accessToken.isEmpty()) throw IOException("tataplay: session has no access token")
        return TataAccess(
            accessToken = accessToken,
            sid = credentials.value("sid").orEmpty(),
            deviceId = credentials.value("device_id")?.takeIf { it.isNotBlank() },
        )
    }

    private fun parse(body: String, operation: String): Any {
        val root = try {
            JSONTokener(body).nextValue()
        } catch (_: Exception) {
            throw IOException("tataplay: $operation failed")
        }
        // The verified hierarchy is either an object envelope or a bare rail array. Treat any
        // other JSON root (including a scalar) as the same protocol failure as before.
        if (root !is JSONObject && root !is JSONArray) {
            throw IOException("tataplay: $operation failed")
        }
        return root
    }

    /** The hierarchy carries `genres`/`primaryGenre` on some documents; use what is present. */
    private fun JSONObject.category(): String? {
        string("primaryGenre").takeIf { it.isNotBlank() }?.let { return it }
        val genres = optJSONArray("genres") ?: return null
        for (index in 0 until genres.length()) {
            val value = when (val raw = genres.opt(index)) {
                is String -> raw
                is Number -> raw.toString()
                else -> continue
            }
            if (value.isNotBlank()) return value
        }
        return null
    }

    private class TataAccess(
        val accessToken: String,
        val sid: String,
        val deviceId: String?,
    )

    private companion object {
        const val BASE_URL = "https://tm.tapi.videoready.tv/"
        const val VERSION_NAME = "1.0.10"
        const val PLATFORM = "STV"
        const val HIERARCHY_PAGE = "LIT_LIVETV"
        const val LOCALE = "eng"
        const val CHANNEL_PREFIX = "tp_"

        fun idOf(value: Any?): String? = when (value) {
            is String -> value.trim().takeIf { it.isNotEmpty() }
            is Number -> value.toLong().toString()
            else -> null
        }

        fun intValue(value: Any?): Int? = when (value) {
            is Number -> value.toLong().takeIf { it in Int.MIN_VALUE..Int.MAX_VALUE }?.toInt()
            is String -> value.trim().toIntOrNull()
            else -> null
        }
    }
}

private fun JSONObject.string(key: String): String = opt(key)?.let { it as? String }.orEmpty()
