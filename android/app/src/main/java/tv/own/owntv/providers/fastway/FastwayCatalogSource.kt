package tv.own.owntv.providers.fastway

import java.io.IOException
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.util.Locale
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import tv.own.owntv.providers.ProviderId
import tv.own.owntv.providers.ProviderSession
import tv.own.owntv.providers.catalog.CatalogHttp
import tv.own.owntv.providers.catalog.ProviderCatalogSource
import tv.own.owntv.providers.catalog.ProviderChannel
import tv.own.owntv.providers.catalog.ProviderProgramme

/**
 * The active Fastway catalogue and guide, ported from `src/fastway.rs` and
 * `src/fastway_state.rs`.
 *
 * Fastway's catalogue is account-scoped: every request carries `auth=<access token>`, and the
 * subscribed list is authoritative. The full `channels/list` response includes rows the account
 * cannot play, radio stations and the pseudo "Favorites" genre, so those are removed exactly as
 * `Catalogue::build` does. Rows keep their catalogue channel number for the EPG lookup and expose
 * the canonical `fw_<id>` id.
 *
 * The EPG endpoint takes channel numbers, not ids. Requests are batched 100 numbers at a time with
 * the fixed `device_timezone`/`timeshift` body from `Client::epg`, and the provider's
 * `programstart`/`programend` wall-clock values are parsed as IST when no zone is present. The
 * parsed epochs are whole seconds; [ProviderProgramme] carries milliseconds, so the conversion is
 * done once with saturation. A requested guide day keeps only programmes that overlap that IST
 * day, so a channel whose response has no coverage for the requested day contributes nothing.
 *
 * The source deliberately does not call the login or token-issue endpoints. A rejected access token
 * surfaces as an [IOException]; re-authentication remains the session layer's concern.
 */
internal class FastwayCatalogSource(
    private val http: CatalogHttp,
) : ProviderCatalogSource {

    override val provider: ProviderId = ProviderId.FASTWAY

    override suspend fun channels(session: ProviderSession): List<ProviderChannel> {
        require(session.provider == provider) { "Fastway catalogue needs a Fastway session" }
        val auth = authHeader(session)
        val genres = fetchGenres(auth)
        val rows = fetchChannelRows(auth)
        val subscribed = fetchSubscribedIds(auth)
        return buildChannels(rows, subscribed, genres)
    }

    override suspend fun guide(
        session: ProviderSession,
        channels: List<ProviderChannel>,
        day: LocalDate,
    ): List<ProviderProgramme> {
        require(session.provider == provider) { "Fastway guide needs a Fastway session" }
        val auth = authHeader(session)
        val channelIdsByNumber = channels
            .mapNotNull { channel -> channel.number?.let { it to channel.id } }
            .groupBy({ it.first }, { it.second })
        if (channelIdsByNumber.isEmpty()) return emptyList()

        val rawByNumber = mutableMapOf<Int, MutableList<RawProgramme>>()
        for (batch in channelIdsByNumber.keys.sorted().chunked(EPG_BATCH_SIZE)) {
            fetchEpgBatch(auth, batch, rawByNumber)
        }

        val targetDay = day.toEpochDay()
        val dayStartSeconds = targetDay * DAY_SECONDS - IST_OFFSET_SECONDS
        val dayEndSeconds = dayStartSeconds + DAY_SECONDS
        return buildList {
            for ((number, ids) in channelIdsByNumber) {
                val all = rawByNumber[number].orEmpty()
                if (all.isEmpty()) continue
                val overlapping = all.filter { programme ->
                    programme.startSeconds < dayEndSeconds && programme.endSeconds > dayStartSeconds
                }
                for (programme in overlapping.sortedBy { it.startSeconds }) {
                    for (channelId in ids) {
                        add(
                            ProviderProgramme(
                                channelId = channelId,
                                title = programme.title,
                                startMillis = secondsToMillis(programme.startSeconds),
                                endMillis = secondsToMillis(programme.endSeconds),
                                description = programme.description,
                            ),
                        )
                    }
                }
            }
        }
    }

    private suspend fun fetchGenres(auth: String): Map<Long, String> {
        val rows = readEnvelopeRows(get(API_BASE + GENRE_PATH, auth), "genres")
        val genres = mutableMapOf<Long, String>()
        for (index in 0 until rows.length()) {
            val row = rows.optJSONObject(index) ?: continue
            val id = longValue(row.opt("id")) ?: continue
            genres[id] = stringValue(row.opt("name")).orEmpty()
        }
        return genres
    }

    private suspend fun fetchChannelRows(auth: String): List<CatalogueRow> {
        val rows = readEnvelopeRows(postEmpty(API_BASE + CHANNELS_PATH, auth), "channels")
        return buildList {
            for (index in 0 until rows.length()) {
                val row = rows.optJSONObject(index) ?: continue
                add(
                    CatalogueRow(
                        id = longValue(row.opt("id")) ?: 0L,
                        genreId = longValue(row.opt("genre_id")) ?: 0L,
                        channelNumber = longValue(row.opt("channel_number")) ?: 0L,
                        title = stringValue(row.opt("title")).orEmpty(),
                        iconUrl = stringValue(row.opt("icon_url")),
                        streamUrl = stringValue(row.opt("stream_url")).orEmpty(),
                        channelMode = stringValue(row.opt("channel_mode")).orEmpty(),
                    ),
                )
            }
        }
    }

    private suspend fun fetchSubscribedIds(auth: String): Set<Long> {
        val rows = readEnvelopeRows(get(API_BASE + SUBSCRIBED_PATH, auth), "subscribed channels")
        return buildSet {
            for (index in 0 until rows.length()) {
                val row = rows.optJSONObject(index) ?: continue
                longValue(row.opt("id"))?.let { add(it) }
            }
        }
    }

    private suspend fun fetchEpgBatch(
        auth: String,
        numbers: List<Int>,
        into: MutableMap<Int, MutableList<RawProgramme>>,
    ) {
        val numbersJson = JSONArray()
        numbers.forEach { numbersJson.put(it) }
        val body = JSONObject()
            .put("number", numbersJson)
            .put("device_timezone", DEVICE_TIMEZONE)
            .put("timeshift", TIMESHIFT)
        val rows = readEnvelopeRows(postJson(API_BASE + EPG_PATH, auth, body), "epg")
        for (index in 0 until rows.length()) {
            val row = rows.optJSONObject(index) ?: continue
            val number = longValue(row.opt("number")) ?: continue
            if (number !in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong()) continue
            val title = row.opt("title") as? String ?: continue
            if (title.trim().isEmpty()) continue
            val start = parseFastwayEpochSeconds(
                (row.opt("programstart") as? String) ?: (row.opt("programStart") as? String).orEmpty(),
            ) ?: continue
            val end = parseFastwayEpochSeconds(
                (row.opt("programend") as? String) ?: (row.opt("programEnd") as? String).orEmpty(),
            ) ?: continue
            if (end <= start) continue
            val list = into.getOrPut(number.toInt()) { mutableListOf() }
            if (list.any { it.startSeconds == start && it.endSeconds == end && it.title == title }) {
                continue
            }
            list += RawProgramme(
                title = title,
                description = stringValue(row.opt("description")),
                startSeconds = start,
                endSeconds = end,
            )
        }
    }

    private suspend fun get(url: String, auth: String): String =
        http.read(Request.Builder().url(url).header(AUTH_HEADER, auth).get().build())

    private suspend fun postEmpty(url: String, auth: String): String =
        http.read(
            Request.Builder()
                .url(url)
                .header(AUTH_HEADER, auth)
                .post(EMPTY_BODY)
                .build(),
        )

    private suspend fun postJson(url: String, auth: String, body: JSONObject): String =
        http.read(
            Request.Builder()
                .url(url)
                .header(AUTH_HEADER, auth)
                .header(CONTENT_TYPE, JSON_MEDIA_TYPE.toString())
                .post(body.toString().toRequestBody(JSON_MEDIA_TYPE))
                .build(),
        )

    private fun readEnvelopeRows(body: String, name: String): JSONArray {
        val envelope = try {
            JSONObject(body)
        } catch (failure: JSONException) {
            throw IOException("Fastway $name response was not valid JSON", failure)
        }
        val statusCode = envelope.optLong("status_code", 0L)
        val errorDescription = envelope.opt("error_description") as? String ?: ""
        if (statusCode == BAD_TOKEN_STATUS || errorDescription.equals(BAD_TOKEN, ignoreCase = true)) {
            throw IOException("Fastway access token was rejected")
        }
        if (statusCode != 0L && statusCode !in 200L..202L) {
            throw IOException("Fastway $name request failed with status $statusCode")
        }
        return envelope.optJSONArray("response_object") ?: JSONArray()
    }

    private companion object {
        fun authHeader(session: ProviderSession): String {
            val token = session.credentials.value(CREDENTIAL_ACCESS_TOKEN)
                ?.takeIf { it.isNotBlank() }
                ?: throw IOException("Fastway session has no access token")
            return "auth=$token"
        }

        fun buildChannels(
            rows: List<CatalogueRow>,
            subscribed: Set<Long>,
            genres: Map<Long, String>,
        ): List<ProviderChannel> {
            val byId = LinkedHashMap<Long, CatalogueRow>()
            for (row in rows) {
                if (!subscribed.contains(row.id)) continue
                if (row.streamUrl.trim().isEmpty()) continue
                if (row.channelMode.isNotEmpty() && !row.channelMode.equals("live", ignoreCase = true)) {
                    continue
                }
                val genreName = genres[row.genreId].orEmpty()
                if (row.genreId == RADIO_GENRE_ID ||
                    row.genreId == FAVORITES_GENRE_ID ||
                    genreName.equals("radio", ignoreCase = true) ||
                    genreName.equals("favorites", ignoreCase = true)
                ) {
                    continue
                }
                byId[row.id] = row
            }
            return byId.values
                .sortedWith(compareBy({ it.channelNumber }, { it.title }))
                .map { row ->
                    ProviderChannel(
                        id = CHANNEL_PREFIX + row.id,
                        name = row.title,
                        category = categoryForGenre(genres[row.genreId].orEmpty()),
                        logoUrl = row.iconUrl,
                        number = row.channelNumber
                            .takeIf { it in 1L..Int.MAX_VALUE.toLong() }
                            ?.toInt(),
                    )
                }
        }

        /** `category_for_genre` from `fastway.rs`, rendered with the shared category names. */
        fun categoryForGenre(name: String): String? =
            when (name.trim().uppercase(Locale.ROOT)) {
                "SPORTS" -> "Sports"
                "ENTERTAINMENT" -> "Entertainment"
                "MOVIES" -> "Movies"
                "NEWS" -> "News"
                "MUSIC" -> "Music"
                "INFOTAINMENT" -> "Infotainment"
                "KIDS" -> "Kids"
                "DEVOTIONAL" -> "Devotional"
                "REGIONAL" -> "Regional"
                else -> null
            }

        fun stringValue(value: Any?): String? =
            (value as? String)?.trim()?.takeIf { it.isNotEmpty() }

        fun longValue(value: Any?): Long? = when (value) {
            is Number -> value.toLong()
            is String -> value.trim().toLongOrNull()
            else -> null
        }

        /** Fastway EPG epochs are seconds; the shared model is milliseconds. */
        fun secondsToMillis(seconds: Long): Long = when {
            seconds > Long.MAX_VALUE / 1000L -> Long.MAX_VALUE
            seconds < Long.MIN_VALUE / 1000L -> Long.MIN_VALUE
            else -> seconds * 1000L
        }

        const val API_BASE = "http://fwlivetvapp.netplus.co.in:8080"
        const val GENRE_PATH = "/apiv2/channels/genre"
        const val CHANNELS_PATH = "/apiv2/channels/list"
        const val SUBSCRIBED_PATH = "/apiv2/channels/sublist?platform=2"
        const val EPG_PATH = "/apiv2/channels/epg/"
        const val AUTH_HEADER = "auth"
        const val CONTENT_TYPE = "Content-Type"
        const val CHANNEL_PREFIX = "fw_"
        const val CREDENTIAL_ACCESS_TOKEN = "access_token"
        const val BAD_TOKEN_STATUS = 888L
        const val BAD_TOKEN = "BAD_TOKEN"
        const val RADIO_GENRE_ID = 52L
        const val FAVORITES_GENRE_ID = 666L

        /** `Client::epg` body constants. */
        const val DEVICE_TIMEZONE = 5.5
        const val TIMESHIFT = 2

        /** `Client::epg` chunks channel numbers 100 at a time. */
        const val EPG_BATCH_SIZE = 100

        const val DAY_SECONDS = 24L * 60L * 60L
        const val IST_OFFSET_SECONDS = 5L * 60L * 60L + 30L * 60L

        val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        val EMPTY_BODY: RequestBody = ByteArray(0).toRequestBody(null)
    }
}

/**
 * Parses Fastway's `programstart`/`programend` into epoch seconds. A value with no zone is the
 * provider's IST wall-clock time; `Z` and numeric offsets keep their own offset. Unparseable values
 * return null and are dropped, matching `fastway::parse_epoch`.
 */
internal fun parseFastwayEpochSeconds(value: String): Long? {
    val trimmed = value.trim()
    if (trimmed.isEmpty()) return null
    val normalized = trimmed.replaceFirst(' ', 'T')
    val offset = try {
        OffsetDateTime.parse(normalized, DateTimeFormatter.ISO_OFFSET_DATE_TIME)
    } catch (_: DateTimeParseException) {
        null
    }
    if (offset != null) return offset.toEpochSecond()
    return try {
        LocalDateTime.parse(normalized, DateTimeFormatter.ISO_LOCAL_DATE_TIME)
            .toEpochSecond(ZoneOffset.ofHoursMinutes(5, 30))
    } catch (_: DateTimeParseException) {
        null
    }
}

private data class CatalogueRow(
    val id: Long,
    val genreId: Long,
    val channelNumber: Long,
    val title: String,
    val iconUrl: String?,
    val streamUrl: String,
    val channelMode: String,
)

private data class RawProgramme(
    val title: String,
    val description: String?,
    val startSeconds: Long,
    val endSeconds: Long,
)
