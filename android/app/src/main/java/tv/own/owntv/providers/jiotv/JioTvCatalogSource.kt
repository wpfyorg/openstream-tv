package tv.own.owntv.providers.jiotv

import java.io.IOException
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.time.temporal.ChronoUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import org.json.JSONException
import org.json.JSONObject
import tv.own.owntv.providers.ProviderId
import tv.own.owntv.providers.ProviderSession
import tv.own.owntv.providers.catalog.CatalogHttp
import tv.own.owntv.providers.catalog.ProviderCatalogSource
import tv.own.owntv.providers.catalog.ProviderChannel
import tv.own.owntv.providers.catalog.ProviderProgramme

/**
 * The active JioTV catalogue and guide, ported from `src/television.rs` (`channels`) and
 * `src/epg.rs` (`getepg`).
 *
 * The channel list is public in the upstream integration but still carries the account's auth
 * headers when a session has them, exactly as `Television::channels_from` does. The guide endpoint
 * is a CDN path that takes no account headers in the Rust implementation, so none are added here
 * either: a logo or programme request can never forward a token to a new origin.
 *
 * A guide fetch reproduces the Rust day correction. The `offset` query parameter counts days from
 * the API's own "today", which can lag the real IST date; the response's first `serverDate` is
 * compared in IST day boundaries and the request retried once with the corrected offset. If that
 * retry fails the original response is used, matching `web_epg_handler`.
 *
 * One channel's read failure — an HTTP refusal or a body that is not the expected JSON — is
 * isolated to that channel: its successful siblings are still returned. Coroutine cancellation is
 * never treated as a channel failure, and a guide call where every attempted channel failed becomes
 * an [IOException] rather than a silently empty guide.
 *
 * Channel ids are canonical (the numeric upstream id), programme times are the API's own epoch
 * milliseconds, and channel rows are returned even when the account cannot play them: the live
 * list requires no auth and playback entitlement is enforced by the upstream playback call.
 *
 * @param nowMillis injectable clock; the guide day offset and the server-date correction both
 *   depend on "today", so tests pin it without touching the wall clock.
 */
internal class JioTvCatalogSource(
    private val http: CatalogHttp,
    private val nowMillis: () -> Long = System::currentTimeMillis,
    private val planReader: JioTvPlanReader? = null,
) : ProviderCatalogSource {

    override val provider: ProviderId = ProviderId.JIOTV

    override suspend fun channels(session: ProviderSession): List<ProviderChannel> {
        require(session.provider == provider) { "JioTV catalogue needs a JioTV session" }
        val builder = Request.Builder().url(CHANNELS_API_URL)
        jioAuthHeaders(session).forEach { (name, value) -> builder.header(name, value) }
        val channels = parseChannels(http.read(builder.build()))
        // Positive plan evidence is advisory and must never make a catalogue read fail. The
        // plans endpoint is the only additional account-scoped request; no channel probing occurs.
        planReader?.refresh(session)
        return channels
    }

    override suspend fun guide(
        session: ProviderSession,
        channels: List<ProviderChannel>,
        day: LocalDate,
    ): List<ProviderProgramme> {
        require(session.provider == provider) { "JioTV guide needs a JioTV session" }
        if (channels.isEmpty()) return emptyList()
        val now = nowMillis()
        val offset = ChronoUnit.DAYS.between(istDate(now), day)
        val gate = Semaphore(GUIDE_CHANNEL_CONCURRENCY)
        val outcomes = coroutineScope {
            channels.map { channel ->
                async { gate.withPermit { loadChannelGuide(channel, offset, now) } }
            }.awaitAll()
        }
        val loaded = outcomes.filterIsInstance<ChannelGuide.Programmes>()
        if (loaded.isNotEmpty()) return loaded.flatMap { it.programmes }
        if (outcomes.any { it is ChannelGuide.Failed }) {
            throw IOException("JioTV guide failed for every channel")
        }
        return emptyList()
    }

    /**
     * One channel's outcome, with its own read isolated from its siblings'. Only an [IOException] is
     * a channel failure; cancellation (and every other throwable) propagates so the whole guide call
     * stops with it.
     */
    private suspend fun loadChannelGuide(
        channel: ProviderChannel,
        offset: Long,
        now: Long,
    ): ChannelGuide {
        val upstreamId = channel.guideId?.trim().orEmpty()
        if (upstreamId.isEmpty()) return ChannelGuide.Skipped
        return try {
            ChannelGuide.Programmes(fetchChannelGuide(channel, upstreamId, offset, now))
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (_: IOException) {
            ChannelGuide.Failed
        }
    }

    /**
     * One channel's day, corrected once for a stale provider "today". [now] is the instant the
     * surrounding guide call started, so every channel in one call uses the same day boundary.
     */
    private suspend fun fetchChannelGuide(
        channel: ProviderChannel,
        upstreamId: String,
        offset: Long,
        now: Long,
    ): List<ProviderProgramme> {
        val first = readGuide(upstreamId, offset)
        val correction = serverDayOffset(first, now)
        if (correction <= 0) return parseGuide(channel.id, first)
        return try {
            parseGuide(channel.id, readGuide(upstreamId, offset + correction))
        } catch (_: IOException) {
            // A failed correction read, or a corrected body that is not the guide's JSON, keeps
            // the original schedule, exactly as the Rust proxy falls back to the response it
            // already has.
            parseGuide(channel.id, first)
        }
    }

    /** The result of one channel's isolated guide read. */
    private sealed interface ChannelGuide {
        data class Programmes(val programmes: List<ProviderProgramme>) : ChannelGuide

        data object Failed : ChannelGuide

        /** The channel carries no upstream guide id, so no request was made and none could fail. */
        data object Skipped : ChannelGuide
    }

    private suspend fun readGuide(channelId: String, offset: Long): String {
        val url = EPG_URL.toHttpUrl().newBuilder()
            .addQueryParameter("offset", offset.toString())
            .addQueryParameter("channel_id", channelId)
            .build()
        val request = Request.Builder()
            .url(url)
            .header(USER_AGENT, OKHTTP_USER_AGENT)
            .build()
        return http.read(request)
    }

    private companion object {
        /**
         * The channel list is the only JioTV catalogue request that carries the account headers;
         * values are inserted even when empty, mirroring `Television::auth_headers`.
         */
        fun jioAuthHeaders(session: ProviderSession): List<Pair<String, String>> {
            if (session.credentials.isEmpty) return emptyList()
            val credentials = session.credentials
            return listOf(
                "ssoToken" to credentials.value(CREDENTIAL_SSO_TOKEN).orEmpty(),
                "crmid" to credentials.value(CREDENTIAL_CRM).orEmpty(),
                "uniqueId" to credentials.value(CREDENTIAL_UNIQUE_ID).orEmpty(),
                "accesstoken" to credentials.value(CREDENTIAL_ACCESS_TOKEN).orEmpty(),
            )
        }

        fun istDate(epochMillis: Long): LocalDate =
            Instant.ofEpochMilli(epochMillis).atOffset(IST_OFFSET).toLocalDate()

        /** The API's "today" lags the real IST date by this many whole days; never negative. */
        fun serverDayOffset(body: String, nowMillis: Long): Long {
            val epg = try {
                JSONObject(body).optJSONArray("epg")
            } catch (_: JSONException) {
                null
            } ?: return 0
            val first = epg.optJSONObject(0) ?: return 0
            val serverMillis = parseServerDateMillis(stringValue(first.opt("serverDate"))) ?: return 0
            val epgDay = floorDiv(serverMillis + IST_OFFSET_MILLIS, DAY_MILLIS)
            val today = floorDiv(nowMillis + IST_OFFSET_MILLIS, DAY_MILLIS)
            return (today - epgDay).coerceAtLeast(0)
        }

        fun parseServerDateMillis(value: String?): Long? {
            val trimmed = value?.trim().orEmpty()
            if (trimmed.isEmpty()) return null
            return try {
                OffsetDateTime.parse(trimmed, DateTimeFormatter.ISO_OFFSET_DATE_TIME)
                    .toInstant()
                    .toEpochMilli()
            } catch (_: DateTimeParseException) {
                try {
                    LocalDateTime.parse(trimmed, DateTimeFormatter.ISO_LOCAL_DATE_TIME)
                        .toInstant(ZoneOffset.UTC)
                        .toEpochMilli()
                } catch (_: DateTimeParseException) {
                    null
                }
            }
        }

        fun parseChannels(body: String): List<ProviderChannel> {
            val result = try {
                JSONObject(body).optJSONArray("result")
            } catch (failure: JSONException) {
                throw IOException("JioTV channel list was not valid JSON", failure)
            } ?: return emptyList()
            return buildList {
                for (index in 0 until result.length()) {
                    val row = result.optJSONObject(index) ?: continue
                    val id = channelId(row.opt("channel_id")) ?: continue
                    val categoryId = intValue(row.opt("channelCategoryId"))
                    add(
                        ProviderChannel(
                            id = id,
                            name = stringValue(row.opt("channel_name")).orEmpty(),
                            category = categoryName(categoryId),
                            logoUrl = resolveLogoUrl(stringValue(row.opt("logoUrl"))),
                        ),
                    )
                }
            }
        }

        fun parseGuide(channelId: String, body: String): List<ProviderProgramme> {
            val epg = try {
                JSONObject(body).optJSONArray("epg")
            } catch (failure: JSONException) {
                throw IOException("JioTV guide response was not valid JSON", failure)
            } ?: return emptyList()
            return buildList {
                for (index in 0 until epg.length()) {
                    val row = epg.optJSONObject(index) ?: continue
                    val title = stringValue(row.opt("showname")).orEmpty()
                    val start = longValue(row.opt("startEpoch")) ?: continue
                    val end = longValue(row.opt("endEpoch")) ?: continue
                    if (title.isBlank() || end <= start) continue
                    add(
                        ProviderProgramme(
                            channelId = channelId,
                            title = title,
                            startMillis = start,
                            endMillis = end,
                            description = stringValue(row.opt("description")),
                        ),
                    )
                }
            }
        }

        fun channelId(value: Any?): String? = when (value) {
            is String -> value.trim().takeIf { it.isNotEmpty() }
            is Number -> value.toString()
            else -> null
        }

        fun stringValue(value: Any?): String? =
            (value as? String)?.trim()?.takeIf { it.isNotEmpty() }

        /**
         * A JioTV row's `logoUrl` is either an absolute URL or just a filename. Relative filenames
         * are the Rust integration's `/jtvimage/` shape (`src/api.rs`) and `src/server.rs::jtvimage`
         * serves them from [LOGO_CDN_BASE], so resolve them against that base. [okhttp3.HttpUrl]
         * only parses `http://` and `https://` URLs, exactly the absolute values `src/api.rs`
         * preserves, so those are returned unchanged (including plain HTTP).
         *
         * Every relative value is resolved against the pinned HTTPS CDN and must stay on the CDN
         * host and beneath its image path. That rejects a slash-only directory, a query-only
         * value, an off-host scheme-relative URL such as `//other.example/x.png`, and `..`
         * segments that climb out of the image path, instead of inventing a CDN path for them.
         */
        fun resolveLogoUrl(value: String?): String? {
            val raw = value?.trim().orEmpty()
            if (raw.isEmpty()) return null
            if (raw.toHttpUrlOrNull() != null) return raw
            if (raw.all { it == '/' } || raw.startsWith('?') || raw.startsWith('#')) return null
            val base = LOGO_CDN_BASE.toHttpUrl()
            val resolved = base.resolve(raw) ?: return null
            val underImagePath = resolved.encodedPath.startsWith(base.encodedPath) &&
                resolved.encodedPath.length > base.encodedPath.length
            return resolved.takeIf {
                it.scheme == base.scheme &&
                    it.host == base.host &&
                    it.port == base.port &&
                    underImagePath
            }?.toString()
        }

        fun intValue(value: Any?): Int? = when (value) {
            is Number -> value.toInt()
            is String -> value.trim().toIntOrNull()
            else -> null
        }

        fun longValue(value: Any?): Long? = when (value) {
            is Number -> value.toLong()
            is String -> value.trim().toLongOrNull()
            else -> null
        }

        /** `CATEGORY_MAP` from `television.rs`; an unknown id has no display category. */
        fun categoryName(id: Int?): String? = when (id) {
            5 -> "Entertainment"
            6 -> "Movies"
            7 -> "Kids"
            8 -> "Sports"
            9 -> "Lifestyle"
            10 -> "Infotainment"
            12 -> "News"
            13 -> "Music"
            15 -> "Devotional"
            16 -> "Business"
            17 -> "Educational"
            18 -> "Shopping"
            19 -> "JioDarshan"
            20 -> "Regional"
            else -> null
        }

        fun floorDiv(value: Long, divisor: Long): Long = Math.floorDiv(value, divisor)

        const val CHANNELS_API_URL =
            "https://jiotvapi.cdn.jio.com/apis/v3.1/getMobileChannelList/get/" +
                "?langId=6&os=android&devicetype=phone&usertype=JIO&version=315&langId=6"
        const val EPG_URL =
            "https://jiotv.data.cdn.jio.com/apis/v1.3/getepg/get"
        const val LOGO_CDN_BASE =
            "https://jiotv.catchup.cdn.jio.com/dare_images/images/"
        const val USER_AGENT = "User-Agent"
        const val OKHTTP_USER_AGENT = "okhttp/4.12.0"

        /** Matches `EPG_FETCH_CONCURRENCY` in `epg.rs`. */
        const val GUIDE_CHANNEL_CONCURRENCY = 20

        // Credential keys written by JioTvAdapter and `src/login.rs`.
        const val CREDENTIAL_SSO_TOKEN = "ssoToken"
        const val CREDENTIAL_CRM = "crm"
        const val CREDENTIAL_UNIQUE_ID = "uniqueId"
        const val CREDENTIAL_ACCESS_TOKEN = "accessToken"

        const val DAY_MILLIS = 24L * 60L * 60L * 1000L
        const val IST_OFFSET_MILLIS = 5L * 60L * 60L * 1000L + 30L * 60L * 1000L
        val IST_OFFSET: ZoneOffset = ZoneOffset.ofHoursMinutes(5, 30)
    }
}
