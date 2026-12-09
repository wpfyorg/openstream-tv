package tv.own.owntv.providers.jiotvplus

import java.io.IOException
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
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
 * JioTV+'s live catalogue and programme guide, ported from `Client::channels` and `Client::epg` in
 * `src/extras.rs`.
 *
 * The livechannels and EPG reads have no account headers in the Rust provider, so this source sends
 * only the shared content-api headers those calls send. The separate subscription map (the Rust
 * entitlement filter) is the one read that uses the account headers. This source never fetches a
 * logo and never adds an origin: channel artwork is just the normalized URL the catalogue supplied,
 * for Coil to load.
 *
 * Channels keep the Rust server's `ex_<contentId>` canonical id and sort order (channel number,
 * then content id). [ProviderChannel.guideId] is the bare upstream content id the EPG endpoint
 * expects. Only rows the Rust server actually exposes are returned: a test feed row and a
 * deep-link row are dropped, exactly as `catalogue_channels`/`contains_catalogue_channel` do,
 * because this provider's live route cannot play them.
 *
 * Guide reads batch at most [JIO_TV_PLUS_GUIDE_BATCH] ids and request one day offset per batch. A
 * batch whose valid programmes cover the requested IST day is kept as-is; a midnight programme
 * that overlaps the requested day counts as coverage, so it is never mistaken for a stale reply.
 * Only a batch with valid programmes and no requested-day overlap is refetched once at the
 * lag-corrected offset, and that replacement is accepted only if it too overlaps the requested day.
 */
internal class JioTvPlusCatalogSource(
    private val http: CatalogHttp,
    private val clock: () -> Long = { System.currentTimeMillis() },
) : ProviderCatalogSource {

    override val provider: ProviderId = ProviderId.JIOTV_PLUS

    override suspend fun channels(session: ProviderSession): List<ProviderChannel> {
        requireProvider(session)
        // The livechannels read itself is account-free, but the Rust client gates the final list on
        // its separate subscription map when that map is available. A missing/unknown map keeps
        // every channel (the Rust `allowed_by_subscriptions` default) instead of inventing a tier.
        val subscriptions = readSubscriptions(session)
        val rows = parseJioTvPlusChannelRows(http.read(channelsRequest()))
            ?: throw IOException(MALFORMED_RESPONSE)
        return rows.asSequence()
            .filter(::jioTvPlusCatalogueVisible)
            .filter { subscriptions == null || jioTvPlusAllowed(it.subProvider, subscriptions) }
            .map { it.channel }
            .toList()
    }

    override suspend fun guide(
        session: ProviderSession,
        channels: List<ProviderChannel>,
        day: LocalDate,
    ): List<ProviderProgramme>? {
        requireProvider(session)
        if (channels.isEmpty()) return emptyList()

        val now = clock()
        val offset = jioTvPlusDayOffset(day, now)
        // The upstream endpoint takes a forward day offset from "today"; the Rust server rejects
        // negative offsets rather than inventing a past schedule.
        if (offset < 0) return emptyList()

        val byGuideId = LinkedHashMap<String, MutableList<ProviderChannel>>()
        for (channel in channels) {
            val guideId = (channel.guideId ?: channel.id).trim()
            if (guideId.isEmpty()) continue
            byGuideId.getOrPut(guideId) { mutableListOf() }.add(channel)
        }
        if (byGuideId.isEmpty()) return emptyList()

        val programmes = mutableListOf<ProviderProgramme>()
        for (chunk in byGuideId.keys.toList().chunked(JIO_TV_PLUS_GUIDE_BATCH)) {
            programmes += fetchJioTvPlusGuideForDay(offset, day) { candidateOffset ->
                fetchGuide(chunk, candidateOffset, byGuideId)
            }
        }
        return programmes.sortedWith(
            compareBy({ it.startMillis }, { it.endMillis }, { it.channelId }, { it.title }),
        )
    }

    private suspend fun fetchGuide(
        guideIds: List<String>,
        dayOffset: Long,
        byGuideId: Map<String, List<ProviderChannel>>,
    ): List<ProviderProgramme> {
        val body = http.read(guideRequest(guideIds, dayOffset))
        return parseJioTvPlusGuide(body, byGuideId)
            ?: throw IOException(MALFORMED_RESPONSE)
    }

    /**
     * The account-scoped subscription map. Any unavailable/unknown outcome is null and therefore
     * means "do not filter", matching extras_state's refresh path; only a successfully parsed map
     * can remove channels.
     */
    private suspend fun readSubscriptions(session: ProviderSession): Map<String, Boolean>? {
        val authToken = session.credentials.value(CRED_AUTH_TOKEN).orEmpty()
        if (authToken.isEmpty()) return null
        return try {
            parseJioTvPlusSubscriptions(
                http.read(
                    subscriptionsRequest(
                        ssoToken = session.credentials.value(CRED_SSO_TOKEN).orEmpty(),
                        subscriberId = session.credentials.value(CRED_SUBSCRIBER_ID).orEmpty(),
                        userId = session.credentials.value(CRED_USER_ID).orEmpty(),
                        authToken = authToken,
                    ),
                ),
            )
        } catch (_: IOException) {
            null
        }
    }

    private fun requireProvider(session: ProviderSession) {
        require(session.provider == provider) { "session does not belong to JioTV+" }
    }

    internal fun channelsRequest(): Request = Request.Builder()
        .url(CHANNELS_URL)
        .apply { CATALOG_HEADERS.forEach { (name, value) -> header(name, value) } }
        .header(HEADER_PAGE, PAGE_LIVE_TV)
        .get()
        .build()

    internal fun subscriptionsRequest(
        ssoToken: String,
        subscriberId: String,
        userId: String,
        authToken: String,
    ): Request = Request.Builder()
        .url(SUBSCRIPTIONS_URL)
        .apply { CATALOG_HEADERS.forEach { (name, value) -> header(name, value) } }
        .header("ssotoken", ssoToken)
        .header("subId", subscriberId)
        .header("uniqueid", userId)
        .header("x-accesstoken", authToken)
        .header(HEADER_PAGE, PAGE_LIVE_TV)
        .get()
        .build()

    internal fun guideRequest(guideIds: List<String>, dayOffset: Long): Request {
        val ids = JSONArray().apply { guideIds.forEach { put(it) } }.toString()
        val url = GUIDE_URL.toHttpUrl().newBuilder()
            .addQueryParameter(QUERY_CONTENT_IDS, ids)
            .addQueryParameter(QUERY_OFFSETS, "[$dayOffset]")
            .build()
        return Request.Builder()
            .url(url)
            .apply { CATALOG_HEADERS.forEach { (name, value) -> header(name, value) } }
            .header(HEADER_PAGE, PAGE_PLAYER)
            .get()
            .build()
    }

    private companion object {
        const val CHANNELS_URL = "https://content-jiotvplus.media.jio.com/metadata/v2/livechannels"
        const val GUIDE_URL = "https://content-jiotvplus.media.jio.com/metadata/v2/livechannels/epg"
        const val SUBSCRIPTIONS_URL = "https://api-jiotvplus.media.jio.com/user/v2/subscription"
        const val API_SIGNATURE = "37ca682625d7"
        const val FEATURE_CODE = "ce1eb674jdkc"
        const val PLATFORM = "androidtv"
        const val HEADER_PAGE = "x-page"
        const val PAGE_LIVE_TV = "LiveTv"
        const val PAGE_PLAYER = "Player"
        const val QUERY_CONTENT_IDS = "contentIds"
        const val QUERY_OFFSETS = "offsets"
        const val MALFORMED_RESPONSE = "catalog response malformed"

        // Credential-key names match JioTvPlusAdapter / the Rust `Credentials` tags.
        const val CRED_SSO_TOKEN = "ssoToken"
        const val CRED_SUBSCRIBER_ID = "subscriberId"
        const val CRED_USER_ID = "userId"
        const val CRED_AUTH_TOKEN = "authToken"

        val CATALOG_HEADERS = listOf(
            "x-apisignatures" to API_SIGNATURE,
            "x-feature-code" to FEATURE_CODE,
            "x-platform" to PLATFORM,
        )
    }
}

internal const val JIO_TV_PLUS_CHANNEL_PREFIX = "ex_"
internal const val JIO_TV_PLUS_GUIDE_BATCH = 100

/** IST day boundaries, matching the Rust `epg_day_offset_from_epoch` correction. */
internal val JIO_TV_PLUS_ZONE: ZoneOffset = ZoneOffset.ofHoursMinutes(5, 30)

/**
 * The upstream `offsets` value for [day]: whole days from today in IST. Negative for a past day,
 * which the source turns into an empty schedule rather than an upstream request.
 */
internal fun jioTvPlusDayOffset(day: LocalDate, nowMillis: Long): Long =
    ChronoUnit.DAYS.between(todayInJioTvPlusZone(nowMillis), day)

/** IST midnight at the start of [day]. */
internal fun jioTvPlusDayStartMillis(day: LocalDate): Long =
    day.atStartOfDay(JIO_TV_PLUS_ZONE).toInstant().toEpochMilli()

/**
 * True when at least one valid programme overlaps the requested IST day. A programme that starts
 * before midnight and ends inside the day counts, so a midnight-overlapping entry is never treated
 * as stale coverage.
 */
internal fun jioTvPlusOverlapsDay(programmes: List<ProviderProgramme>, day: LocalDate): Boolean {
    if (programmes.isEmpty()) return false
    val dayStart = jioTvPlusDayStartMillis(day)
    val dayEnd = jioTvPlusDayStartMillis(day.plusDays(1))
    return programmes.any { it.startMillis < dayEnd && it.endMillis > dayStart }
}

/**
 * How many IST days behind [day] the batch's valid coverage ends, or 0 when the coverage is not
 * behind [day] (including a batch that is ahead of it). The returned value is the additional offset
 * the single correction request should add.
 */
internal fun jioTvPlusStaleDayCount(programmes: List<ProviderProgramme>, day: LocalDate): Long {
    if (programmes.isEmpty()) return 0
    val latestEnd = programmes.maxOf { it.endMillis }
    if (latestEnd <= 0L) return 0
    val coveredDay = Instant.ofEpochMilli(latestEnd - 1L)
        .atZone(JIO_TV_PLUS_ZONE)
        .toLocalDate()
    return ChronoUnit.DAYS.between(coveredDay, day).coerceAtLeast(0)
}

/** A replacement is trusted only when it actually covers the requested day. */
internal fun jioTvPlusGuideReplacement(
    initial: List<ProviderProgramme>,
    replacement: List<ProviderProgramme>?,
    day: LocalDate,
): List<ProviderProgramme> =
    if (replacement != null && jioTvPlusOverlapsDay(replacement, day)) replacement else initial

/**
 * Fetches one day's guide and applies at most one stale-day correction. A batch that already
 * overlaps [day] is returned untouched; otherwise the single refetch uses the lag-corrected offset
 * and replaces the first reply only if the replacement overlaps [day]. A failed replacement and a
 * non-overlapping replacement both leave the initial reply in place.
 */
internal suspend fun fetchJioTvPlusGuideForDay(
    offset: Long,
    day: LocalDate,
    fetch: suspend (Long) -> List<ProviderProgramme>,
): List<ProviderProgramme> {
    val initial = fetch(offset)
    if (initial.isEmpty() || jioTvPlusOverlapsDay(initial, day)) return initial
    val staleDays = jioTvPlusStaleDayCount(initial, day)
    if (staleDays <= 0L) return initial
    val replacement = try {
        fetch(offset + staleDays)
    } catch (_: IOException) {
        null
    }
    return jioTvPlusGuideReplacement(initial, replacement, day)
}

private fun todayInJioTvPlusZone(nowMillis: Long): LocalDate =
    Instant.ofEpochMilli(nowMillis).atZone(JIO_TV_PLUS_ZONE).toLocalDate()

/**
 * A parsed livechannels row: the normalized channel plus the two upstream fields the exposure and
 * entitlement filters need. [subProvider] is empty when the upstream row has none, and
 * [playbackType] is empty when the row carries no `playbackType`.
 */
internal data class JioTvPlusChannelRow(
    val channel: ProviderChannel,
    val subProvider: String,
    val playbackType: String = "",
) {
    /** Mirrors `LiveChannel::is_test_channel`: the name marks a test feed, not a viewable channel. */
    val isTestChannel: Boolean get() = channel.name.contains("test", ignoreCase = true)
}

/**
 * Mirrors the Rust catalogue's exposure filter (`catalogue_channels`, `contains_catalogue_channel`
 * and `mirrors` in `src/extras_state.rs`): a row whose name marks a test feed and a row that only
 * deep-links to another app are never exposed, because this provider's live route cannot play
 * them. Everything else stays, including a row with no `playbackType` at all.
 */
internal fun jioTvPlusCatalogueVisible(row: JioTvPlusChannelRow): Boolean =
    !row.isTestChannel && row.playbackType != PLAYBACK_TYPE_DEEPLINK

private const val PLAYBACK_TYPE_DEEPLINK = "deeplink"

/**
 * Parses the livechannels body into normalized rows, or null when the body is not the expected
 * JSON. Entries with no upstream content id are skipped because they cannot be given a stable id.
 */
internal fun parseJioTvPlusChannelRows(body: String): List<JioTvPlusChannelRow>? = try {
    val data = JSONObject(body).optJSONObject("data") ?: JSONObject()
    val rows = mutableListOf<JioTvPlusChannelRow>()
    val keys = data.keys()
    while (keys.hasNext()) {
        val key = keys.next()
        val item = data.optJSONObject(key) ?: continue
        // An explicit JSON null is absent, so the map key remains the content-id fallback.
        val contentId = item.stringOrNull("contentId")?.trim().orEmpty().ifBlank { key.trim() }
        if (contentId.isBlank()) continue
        val genres = item.optJSONArray("genres").stringList()
        val logo = item.stringOrNull("logoUrl")?.takeIf { it.isNotBlank() }
            ?: item.stringOrNull("thumbnail")?.takeIf { it.isNotBlank() }
        rows += JioTvPlusChannelRow(
            channel = ProviderChannel(
                id = "$JIO_TV_PLUS_CHANNEL_PREFIX$contentId",
                name = item.stringOrNull("name").orEmpty(),
                category = jioTvPlusCategory(genres),
                logoUrl = logo,
                guideId = contentId,
                number = item.intOrNull("channelNumber")?.takeIf { it != 0 },
            ),
            subProvider = item.stringOrNull("subProvider").orEmpty(),
            playbackType = item.stringOrNull("playbackType").orEmpty(),
        )
    }
    // Mirrors Rust's channel_number then content_id sort. An unnumbered channel has number 0 there,
    // so it sorts before numbered ones here too.
    rows.sortedWith(compareBy({ it.channel.number ?: 0 }, { it.channel.guideId.orEmpty() }))
} catch (_: JSONException) {
    null
}

internal fun parseJioTvPlusChannels(body: String): List<ProviderChannel>? =
    parseJioTvPlusChannelRows(body)?.map { it.channel }

/**
 * Parses the account subscription body. A body without a subscription map (or with a non-200
 * code) is null, which callers treat as "entitlements unknown" rather than "nothing allowed".
 */
internal fun parseJioTvPlusSubscriptions(body: String): Map<String, Boolean>? = try {
    val root = JSONObject(body)
    val code = (root.opt("code") as? Number)?.toInt() ?: 200
    if (code != 200) {
        null
    } else {
        val subscriptions = root.optJSONObject("data")?.optJSONObject("subscriptions")
        if (subscriptions == null) {
            null
        } else {
            val map = LinkedHashMap<String, Boolean>()
            val keys = subscriptions.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                // Explicit null (or any non-boolean) is absent rather than a false decision.
                (subscriptions.opt(key) as? Boolean)?.let { map[key] = it }
            }
            map
        }
    }
} catch (_: JSONException) {
    null
}

/**
 * Mirrors `LiveChannel::allowed_by_subscriptions`: an explicit `<subProvider>-Premium` decision
 * wins, then `<subProvider>`, and an absent provider entry stays allowed.
 */
internal fun jioTvPlusAllowed(
    subProvider: String,
    subscriptions: Map<String, Boolean>,
): Boolean {
    if (subProvider.isEmpty()) return true
    return subscriptions["$subProvider-Premium"]
        ?: subscriptions[subProvider]
        ?: true
}

/**
 * Parses the EPG body and expands each upstream content id onto every canonical channel that
 * shares that guide id. Programme times are already epoch milliseconds in the upstream payload.
 */
internal fun parseJioTvPlusGuide(
    body: String,
    channelsByGuideId: Map<String, List<ProviderChannel>>,
): List<ProviderProgramme>? = try {
    val data = JSONObject(body).optJSONObject("data") ?: JSONObject()
    val programmes = mutableListOf<ProviderProgramme>()
    val keys = data.keys()
    while (keys.hasNext()) {
        val guideId = keys.next()
        val targets = channelsByGuideId[guideId] ?: continue
        val entries = data.optJSONArray(guideId) ?: continue
        for (index in 0 until entries.length()) {
            val item = entries.optJSONObject(index) ?: continue
            // Blank/missing titles, missing or nonpositive timestamps, and reversed or zero-length
            // intervals are not programmes.
            val title = item.stringOrNull("title")?.takeIf { it.isNotBlank() } ?: continue
            val startMillis = item.longOrNull("startEpoch") ?: continue
            val endMillis = item.longOrNull("endEpoch") ?: continue
            if (startMillis <= 0L || endMillis <= 0L || endMillis <= startMillis) continue
            val description = item.stringOrNull("description")?.takeIf { it.isNotBlank() }
            for (channel in targets) {
                programmes += ProviderProgramme(
                    channelId = channel.id,
                    title = title,
                    startMillis = startMillis,
                    endMillis = endMillis,
                    description = description,
                )
            }
        }
    }
    programmes
} catch (_: JSONException) {
    null
}

/** The Rust `CATEGORY_MAP` display names, in lookup order, without the "All Categories" sentinel. */
private val JIO_TV_PLUS_CATEGORIES = listOf(
    "Entertainment",
    "Movies",
    "Kids",
    "Sports",
    "Lifestyle",
    "Infotainment",
    "News",
    "Music",
    "Devotional",
    "Business",
    "Educational",
    "Shopping",
    "JioDarshan",
    "Regional",
)

/** First genre recognized by the Rust category map, as its display name. */
internal fun jioTvPlusCategory(genres: List<String>): String? {
    for (genre in genres) {
        val trimmed = genre.trim()
        if (trimmed.isEmpty()) continue
        val match = JIO_TV_PLUS_CATEGORIES.firstOrNull { it.equals(trimmed, ignoreCase = true) }
        if (match != null) return match
    }
    return null
}

/** A JSON string value, or null for a missing property and for an explicit JSON null. */
private fun JSONObject.stringOrNull(key: String): String? = opt(key) as? String

/** A JSON number value, or null for a missing property and for an explicit JSON null. */
private fun JSONObject.longOrNull(key: String): Long? = (opt(key) as? Number)?.toLong()

/** A JSON number value, or null for a missing property and for an explicit JSON null. */
private fun JSONObject.intOrNull(key: String): Int? = (opt(key) as? Number)?.toInt()

private fun JSONArray?.stringList(): List<String> {
    if (this == null) return emptyList()
    val values = mutableListOf<String>()
    for (index in 0 until length()) {
        // A null element is absent, not the literal string "null".
        val value = opt(index) as? String ?: continue
        if (value.isNotEmpty()) values += value
    }
    return values
}
