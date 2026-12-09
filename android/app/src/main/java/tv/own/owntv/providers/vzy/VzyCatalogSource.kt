package tv.own.owntv.providers.vzy

import java.io.IOException
import java.time.LocalDate
import java.time.ZoneId
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import tv.own.owntv.providers.ProviderId
import tv.own.owntv.providers.ProviderSession
import tv.own.owntv.providers.catalog.CatalogHttp
import tv.own.owntv.providers.catalog.ProviderCatalogSource
import tv.own.owntv.providers.catalog.ProviderChannel
import tv.own.owntv.providers.catalog.ProviderProgramme

/**
 * VZY's anonymous free-tier catalogue and guide, ported from `src/vzy.rs` and
 * `src/vzy_state.rs`.
 *
 * The catalogue is the Kaltura `KalturaChannelFilter` collection the DMS bootstrap selected,
 * paged 200 rows at a time up to the Rust client's 20-page quota. Only assets whose
 * `EntitlementType` is exactly `Free` are exposed; premium and login-required rows are never
 * advertised. Asset detail/playback is deliberately out of scope, so no media URL is resolved.
 *
 * The session's Kaltura service base comes from an upstream bootstrap response, so it is passed
 * through the same `allowedServiceBase` check the login uses before the anonymous `ks` is sent.
 * A rejected or non-Kaltura base falls back to the compiled-in provider host. The guide uses the
 * separately verified cache host from `src/vzy.rs`; the `ks` travels in the Authorization header
 * there, never in a URL.
 */
internal class VzyCatalogSource(
    private val http: CatalogHttp,
) : ProviderCatalogSource {

    override val provider: ProviderId = ProviderId.VZY

    override suspend fun channels(session: ProviderSession): List<ProviderChannel> {
        val access = access(session)
        val all = ArrayList<ProviderChannel>()
        var page = 1
        var fetchedTotal = 0L
        while (page <= MAX_CATALOGUE_PAGES) {
            val response = parse(http.read(assetListRequest(access, page)), "catalogue")
            val result = response.optJSONObject("result")
                ?: throw unavailable("catalogue")
            val objects = result.optJSONArray("objects") ?: JSONArray()
            val fetched = objects.length()
            fetchedTotal += fetched
            for (index in 0 until fetched) {
                val asset = objects.optJSONObject(index) ?: continue
                if (!asset.isFree()) continue
                all += asset.toChannel() ?: continue
            }
            val total = result.optLong("totalCount", 0L)
            if (fetched == 0 || fetchedTotal >= total || page >= MAX_CATALOGUE_PAGES) break
            page += 1
        }
        return all
    }

    override suspend fun guide(
        session: ProviderSession,
        channels: List<ProviderChannel>,
        day: LocalDate,
    ): List<ProviderProgramme> {
        if (channels.isEmpty()) return emptyList()
        val access = access(session)
        val requested = channels.mapNotNull { channel ->
            upstreamId(channel)?.let { it to channel }
        }.distinctBy { (id, _) -> id }
        if (requested.isEmpty()) return emptyList()

        val epoch = day.toEpochDay() * SECONDS_PER_DAY
        val zone = ZoneId.systemDefault()
        val offsetMinutes = zone.rules
            .getOffset(day.atStartOfDay(zone).toInstant())
            .totalSeconds / SECONDS_PER_MINUTE
        val url = EPG_BASE.newBuilder()
            .addPathSegments("service/epg/action/get/date/$epoch/slots/all")
            .addQueryParameter("channels", requested.joinToString(",") { (id, _) -> id })
            .addQueryParameter("pageIndex", "1")
            .addQueryParameter("pageSize", "100")
            .addQueryParameter("offsetInMin", offsetMinutes.toString())
            .build()
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", USER_AGENT)
            .header("Authorization", "Bearer ${access.ks}")
            .get()
            .build()
        val root = parse(http.read(request), "guide")
        val guide = root.optJSONObject("epgChunk") ?: return emptyList()
        val programmes = ArrayList<ProviderProgramme>()
        for ((upstreamId, channel) in requested) {
            val rows = guide.optJSONArray(upstreamId) ?: continue
            for (index in 0 until rows.length()) {
                val row = rows.optJSONObject(index) ?: continue
                val start = epochMillis(row.optLong("startDate", 0L))
                val end = epochMillis(row.optLong("endDate", 0L))
                if (start <= 0L || end <= start) continue
                programmes += ProviderProgramme(
                    channelId = channel.id,
                    title = row.string("name"),
                    startMillis = start,
                    endMillis = end,
                    description = row.optionalString("description"),
                )
            }
        }
        return programmes
    }

    private fun access(session: ProviderSession): VzyAccess {
        if (session.provider != provider) throw IOException("vzy: session provider mismatch")
        if (session.isExpiredAt(System.currentTimeMillis())) {
            throw IOException("vzy: session has expired")
        }
        val credentials = session.credentials
        val ks = credentials.value("ks")?.trim().orEmpty()
        if (ks.isEmpty()) throw IOException("vzy: session has no Kaltura session")
        val rawBase = credentials.value("serviceBase").orEmpty()
        val serviceBase = allowedServiceBase(rawBase) ?: DEFAULT_SERVICE_BASE
        val collectionId = credentials.value("epgCollectionId")
            ?.trim()
            ?.toLongOrNull()
            ?.takeIf { it > 0L }
            ?: DEFAULT_COLLECTION_ID
        return VzyAccess(serviceBase, ks, collectionId)
    }

    private fun assetListRequest(access: VzyAccess, page: Int): Request {
        val body = JSONObject()
            .put(
                "filter",
                JSONObject()
                    .put("objectType", "KalturaChannelFilter")
                    .put("idEqual", access.collectionId)
                    .put(
                        "dynamicOrderBy",
                        JSONObject()
                            .put("objectType", "KalturaDynamicOrderBy")
                            .put("name", "ChannelNumber")
                            .put("orderBy", "META_ASC"),
                    ),
            )
            .put(
                "pager",
                JSONObject()
                    .put("pageSize", PAGE_SIZE)
                    .put("pageIndex", page),
            )
            .put("ks", access.ks)
            .put("apiVersion", API_VERSION)
        return Request.Builder()
            .url(access.serviceBase.newBuilder().addPathSegments("asset/action/list").build())
            .header("User-Agent", USER_AGENT)
            .header("Content-Type", "application/json")
            .post(body.toString().toRequestBody(JSON))
            .build()
    }

    private fun parse(body: String, operation: String): JSONObject {
        val root = try {
            JSONObject(body)
        } catch (_: Exception) {
            throw unavailable(operation)
        }
        // Kaltura reports application failures with HTTP 200 and an exception object: at the root
        // (`objectType`/`code`) or as `result.error`, which is the shape `Client::post_ks` in
        // `src/vzy.rs` treats as a failed call (and re-authenticates for). A denied session must be
        // a FAILED read, never a successful-but-empty catalogue: the shared sync deletes the
        // channels that an empty answer omits.
        val applicationError = root.optJSONObject("error") != null ||
            root.optJSONObject("result")?.optJSONObject("error") != null
        if (applicationError ||
            root.optString("objectType") == "KalturaAPIException" ||
            (root.opt("code") != null && root.optJSONObject("result") == null)
        ) {
            throw unavailable(operation)
        }
        return root
    }

    /** `Metas` can be an object or an array; only the scalar `value` is meaningful here. */
    private fun JSONObject.meta(key: String): String? {
        val metas = optJSONObject("metas") ?: return null
        val entry = metas.optJSONObject(key) ?: return null
        return when (val value = entry.opt("value")) {
            is String -> value
            is Number -> value.toString()
            is Boolean -> value.toString()
            else -> null
        }
    }

    /** `EntitlementType == "Free"` is the only tier this anonymous session may expose. */
    private fun JSONObject.isFree(): Boolean = meta("EntitlementType") == "Free"

    private fun JSONObject.toChannel(): ProviderChannel? {
        val id = when (val raw = opt("id")) {
            is Number -> raw.toLong()
            is String -> raw.trim().toLongOrNull()
            else -> null
        }?.takeIf { it > 0L } ?: return null
        val name = string("name")
        return ProviderChannel(
            id = "$CHANNEL_PREFIX$id",
            name = name,
            category = null,
            logoUrl = logo(),
            guideId = id.toString(),
            number = number(),
        )
    }

    /** The app's preferred crops, then any populated image. */
    private fun JSONObject.logo(): String? {
        val images = optJSONArray("images") ?: return null
        for (wanted in LOGO_TYPES) {
            for (index in 0 until images.length()) {
                val image = images.optJSONObject(index) ?: continue
                if (image.string("imageTypeName") != wanted) continue
                val url = image.string("url")
                if (url.isNotBlank()) return url
            }
        }
        for (index in 0 until images.length()) {
            val url = images.optJSONObject(index)?.string("url").orEmpty()
            if (url.isNotBlank()) return url
        }
        return null
    }

    private fun JSONObject.number(): Int? {
        val text = meta("ChannelNumber")?.trim() ?: return null
        return text.toDoubleOrNull()
            ?.takeIf { it.isFinite() }
            ?.toInt()
    }

    private fun upstreamId(channel: ProviderChannel): String? {
        val raw = (channel.guideId ?: channel.id).removePrefix(CHANNEL_PREFIX)
        return raw.trim().toLongOrNull()?.takeIf { it > 0L }?.toString()
    }

    private class VzyAccess(
        val serviceBase: HttpUrl,
        val ks: String,
        val collectionId: Long,
    )

    private companion object {
        /** `BuildConfig.KALTURA_BASE_URL` from the shipped app. */
        val DEFAULT_SERVICE_BASE: HttpUrl =
            "https://5093.dsp1.ott.kaltura.com/api_v3/service/".toHttpUrl()

        /** `BuildConfig.EPG_BASE_URL` from the shipped app; separate from the DMS proxy base. */
        val EPG_BASE: HttpUrl = "https://cache.dsp1.ott.kaltura.com/api_v3/".toHttpUrl()

        const val API_VERSION = "11.0.2.1"
        const val USER_AGENT = "okhttp/4.12.0"
        const val DEFAULT_COLLECTION_ID = 366_800L
        const val PAGE_SIZE = 200
        const val MAX_CATALOGUE_PAGES = 20
        const val CHANNEL_PREFIX = "vzy_"
        const val SECONDS_PER_DAY = 86_400L
        const val SECONDS_PER_MINUTE = 60
        val LOGO_TYPES = listOf("16x9", "1x1", "2x3")
        val JSON = "application/json; charset=utf-8".toMediaType()

        fun unavailable(operation: String): IOException = IOException("vzy: $operation failed")

        /** VZY sends seconds; keep already-millisecond values untouched. */
        fun epochMillis(value: Long): Long =
            if (value != 0L && value > -10_000_000_000L && value < 10_000_000_000L) {
                value * 1_000L
            } else {
                value
            }
    }
}

private fun JSONObject.string(key: String): String = opt(key)?.let { it as? String }.orEmpty()

private fun JSONObject.optionalString(key: String): String? =
    string(key).takeIf { it.isNotBlank() }
