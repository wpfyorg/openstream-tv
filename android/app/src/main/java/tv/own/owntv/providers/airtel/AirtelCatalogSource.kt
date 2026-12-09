package tv.own.owntv.providers.airtel

import java.io.IOException
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import okhttp3.Request
import org.json.JSONObject
import tv.own.owntv.providers.ProviderId
import tv.own.owntv.providers.ProviderSession
import tv.own.owntv.providers.catalog.CatalogHttp
import tv.own.owntv.providers.catalog.ProviderCatalogSource
import tv.own.owntv.providers.catalog.ProviderChannel
import tv.own.owntv.providers.catalog.ProviderProgramme

/**
 * Airtel Xstream Play's account catalogue and guide, ported from `src/airtel.rs` and
 * `src/airtel_state.rs`.
 *
 * The channel list is the account's entitled lineup: the middleware returns it already scoped to
 * the signed-in account, so no additional package filtering is invented here. Every call carries
 * the same `appId`, account content properties and `x-atv-utkn` signature the app's interceptor
 * builds. The guide is one account-wide window, keyed by the upstream content id; rows are
 * converted to canonical `airtel_<id>` channel ids. A guide day is an India calendar day (IST),
 * exactly like the Rust `web_epg` window arithmetic and the other India sources here.
 *
 * Only the verified hosts are used: catalogue and guide live on `epg.airtel.tv`. There is no
 * attempt to resolve logos or playable media, so no credential ever travels to an image or stream
 * origin.
 */
internal class AirtelCatalogSource(
    private val http: CatalogHttp,
) : ProviderCatalogSource {

    override val provider: ProviderId = ProviderId.AIRTEL_XSTREAM

    override suspend fun channels(session: ProviderSession): List<ProviderChannel> {
        val access = access(session)
        val request = access.signedGet(PATH_CHANNELS)
        val root = parse(http.read(request), "channel list")
        val rows = root.optJSONArray("channels")
        if (!root.optBoolean("success", true) && (rows == null || rows.length() == 0)) {
            // A 200 without a usable channel array is how the middleware reports some refusals
            // (`{"success":false,...}`). Treat that as a failure, but keep a genuinely empty
            // entitled lineup (`{"etag":...}`) empty.
            throw unavailable("channel list")
        }
        if (rows == null) return emptyList()
        return buildList {
            for (index in 0 until rows.length()) {
                rows.optJSONObject(index)?.toChannel()?.let { add(it) }
            }
        }.sortedWith(
            compareBy<ProviderChannel> { it.number ?: Int.MAX_VALUE }.thenBy { it.name },
        )
    }

    override suspend fun guide(
        session: ProviderSession,
        channels: List<ProviderChannel>,
        day: LocalDate,
    ): List<ProviderProgramme> {
        if (channels.isEmpty()) return emptyList()
        val access = access(session)
        // The guide UI selects a device-local calendar day. Fetch each IST provider window that
        // overlaps that exact local interval; a single IST day would mark the local day covered
        // while silently omitting its late-afternoon/evening portion outside India.
        val windows = airtelGuideWindows(day, ZoneId.systemDefault())
        val programmes = LinkedHashMap<String, ProviderProgramme>()
        for ((start, end) in windows) {
            val request = access.signedGet(
                PATH_EPG,
                listOf("startTime" to start.toString(), "endTime" to end.toString()),
            )
            val root = parse(http.read(request), "guide")
            if (!root.optBoolean("success", true)) throw unavailable("guide")
            val guide = root.optJSONObject("programGuide") ?: continue
            for (channel in channels) {
                val upstreamId = upstreamId(channel) ?: continue
                val rows = guide.optJSONArray(upstreamId) ?: continue
                for (index in 0 until rows.length()) {
                    val row = rows.optJSONObject(index) ?: continue
                    val title = row.string("title").trim()
                    if (title.isEmpty()) continue
                    val programmeStart = epochMillis(row.optLong("startTime", 0L))
                    val programmeEnd = epochMillis(row.optLong("endTime", 0L))
                    if (programmeStart <= 0L || programmeEnd <= programmeStart) continue
                    val programme = ProviderProgramme(
                        channelId = channel.id,
                        title = title,
                        startMillis = programmeStart,
                        endMillis = programmeEnd,
                        description = row.optionalString("subtitle"),
                    )
                    programmes.putIfAbsent("${channel.id}|$programmeStart|$programmeEnd|$title", programme)
                }
            }
        }
        return programmes.values.toList()
    }

    private fun access(session: ProviderSession): AirtelAccess {
        if (session.provider != provider) throw IOException("airtel: session provider mismatch")
        val credentials = session.credentials
        val uid = credentials.value(AirtelProtocol.KEY_UID)?.trim().orEmpty()
        val token = credentials.value(AirtelProtocol.KEY_TOKEN)?.trim().orEmpty()
        val udid = credentials.value(AirtelProtocol.KEY_DEVICE_UDID)?.trim().orEmpty()
        val name = credentials.value(AirtelProtocol.KEY_DEVICE_NAME)?.trim().orEmpty()
        val model = credentials.value(AirtelProtocol.KEY_DEVICE_MODEL)?.trim().orEmpty()
        val osVersion = credentials.value(AirtelProtocol.KEY_DEVICE_OS_VERSION)?.toIntOrNull()
        if (uid.isEmpty() || token.isEmpty() || udid.isEmpty() ||
            name.isEmpty() || model.isEmpty() || osVersion == null
        ) {
            throw IOException("airtel: session is incomplete")
        }
        val properties = LinkedHashMap<String, String>()
        credentials.keys
            .filter { it.startsWith(AirtelProtocol.PROPERTY_PREFIX) }
            .sorted()
            .forEach { key ->
                val value = credentials.value(key).orEmpty()
                if (value.isNotBlank()) {
                    properties[key.removePrefix(AirtelProtocol.PROPERTY_PREFIX)] = value
                }
            }
        return AirtelAccess(
            device = AirtelDeviceIdentity(
                udid = udid,
                name = name,
                model = model,
                osVersionInt = osVersion,
            ),
            credentials = AirtelProtocol.AirtelCredentials(
                uid = uid,
                token = token,
                authToken = credentials.value(AirtelProtocol.KEY_AUTH_TOKEN).orEmpty(),
                msisdn = credentials.value(AirtelProtocol.KEY_MSISDN).orEmpty(),
                properties = properties,
            ),
            properties = properties,
        )
    }

    private fun parse(body: String, operation: String): JSONObject =
        try {
            JSONObject(body)
        } catch (_: Exception) {
            throw unavailable(operation)
        }

    private fun JSONObject.toChannel(): ProviderChannel? {
        val id = string("id")
        if (id.isEmpty()) return null
        val title = string("title")
        if (title.isEmpty()) return null
        return ProviderChannel(
            id = "$CHANNEL_PREFIX$id",
            name = title,
            category = null,
            logoUrl = logo(),
            guideId = id,
            number = intValue(opt("channelNo")),
        )
    }

    /**
     * `ImagesApiModel` keys, best first: the HD logo, then the standard logo, then the square and
     * landscape crops the app falls back to. Only a non-empty URL is treated as a logo.
     */
    private fun JSONObject.logo(): String? {
        val images = optJSONObject("imgs") ?: return null
        for (key in LOGO_KEYS) {
            val url = images.optionalString(key) ?: continue
            if (url.isNotBlank()) return url
        }
        return null
    }

    private fun upstreamId(channel: ProviderChannel): String? {
        val raw = channel.guideId ?: channel.id
        return raw.removePrefix(CHANNEL_PREFIX).takeIf { it.isNotEmpty() }
    }

    private class AirtelAccess(
        val device: AirtelDeviceIdentity,
        val credentials: AirtelProtocol.AirtelCredentials,
        val properties: Map<String, String>,
    ) {
        fun signedGet(
            path: String,
            query: List<Pair<String, String>> = emptyList(),
        ): Request {
            // The middleware only appends the account's content properties to the catalogue and
            // EPG hosts. They are sorted exactly as the Rust client sorts them before signing.
            val propertyQuery = properties.entries
                .filter { (key, value) -> key != "appId" && value.isNotBlank() }
                .sortedBy { (key, _) -> key }
                .map { (key, value) -> key to value }
            val headers = buildList {
                properties["ln"]?.takeIf { it.isNotBlank() }?.let { add("x-atv-lang" to it) }
            }
            return AirtelProtocol.signedRequest(
                device = device,
                credentials = credentials,
                method = "GET",
                baseUrl = BASE_EPG,
                path = path,
                query = query + propertyQuery,
                headers = headers,
            )
        }
    }

    private companion object {
        /** `Environment` production catalogue/EPG host from `src/airtel.rs`. */
        const val BASE_EPG = "https://epg.airtel.tv"
        const val PATH_CHANNELS = "/app/v3/content/channels"
        const val PATH_EPG = "/app/v3/content/epg"
        const val CHANNEL_PREFIX = "airtel_"
        val LOGO_KEYS = listOf("LOGO_HD", "LOGO", "SQUARE", "LANDSCAPE")

        fun unavailable(operation: String): IOException = IOException("airtel: $operation failed")

        /** Airtel sends epoch millis, with older middleware revisions using seconds. */
        fun epochMillis(value: Long): Long =
            if (value != 0L && value > -10_000_000_000L && value < 10_000_000_000L) {
                value * 1_000L
            } else {
                value
            }

        fun intValue(value: Any?): Int? = when (value) {
            is Number -> value.toLong().takeIf { it in Int.MIN_VALUE..Int.MAX_VALUE }?.toInt()
            is String -> value.trim().toIntOrNull()
            else -> null
        }
    }
}

/** IST (`epg::IST_OFFSET_MS` on the Rust side): Airtel's guide days are India calendar days. */
internal val AIRTEL_GUIDE_ZONE: ZoneOffset = ZoneOffset.ofHoursMinutes(5, 30)

/** IST midnight at the start of [day]: the window start the Rust `web_epg` requests. */
internal fun airtelGuideDayStartMillis(day: LocalDate): Long =
    day.atStartOfDay(AIRTEL_GUIDE_ZONE).toInstant().toEpochMilli()

/** IST provider windows intersecting the selected device-local calendar day. */
internal fun airtelGuideWindows(day: LocalDate, deviceZone: ZoneId): List<Pair<Long, Long>> {
    val localStart = day.atStartOfDay(deviceZone).toInstant().toEpochMilli()
    val localEnd = day.plusDays(1).atStartOfDay(deviceZone).toInstant().toEpochMilli()
    val firstIstDay = java.time.Instant.ofEpochMilli(localStart).atZone(AIRTEL_GUIDE_ZONE).toLocalDate()
    val lastIstDay = java.time.Instant.ofEpochMilli(localEnd - 1).atZone(AIRTEL_GUIDE_ZONE).toLocalDate()
    return generateSequence(firstIstDay) { it.plusDays(1) }
        .takeWhile { it <= lastIstDay }
        .mapNotNull { providerDay ->
            val start = maxOf(localStart, airtelGuideDayStartMillis(providerDay))
            val end = minOf(localEnd, airtelGuideDayStartMillis(providerDay.plusDays(1)))
            (start to end).takeIf { end > start }
        }.toList()
}

private fun JSONObject.string(key: String): String = opt(key)?.let { it as? String }.orEmpty()

private fun JSONObject.optionalString(key: String): String? =
    string(key).takeIf { it.isNotBlank() }
