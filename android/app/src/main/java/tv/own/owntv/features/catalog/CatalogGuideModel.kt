package tv.own.owntv.features.catalog

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import tv.own.owntv.providers.catalog.ProviderChannel
import tv.own.owntv.providers.catalog.ProviderProgramme

/**
 * Pure catalogue/guide shaping used by the native Channels and Guide screens.
 *
 * Keeping this out of Compose makes the tricky parts — category stability, the guide's local day
 * boundaries, "now"/"up next" and the bounded time window — testable without a device. The
 * programme intervals are the contract's epoch milliseconds; the only conversion here is the
 * user's local calendar day.
 */

/** Categories in the order the provider listed them, without blanks or duplicates. */
internal fun categoriesFor(channels: List<ProviderChannel>): List<String> =
    channels.mapNotNull { it.category?.trim()?.takeIf(String::isNotEmpty) }.distinct()

/** The channels under [category]; null means the whole catalogue. */
internal fun channelsInCategory(channels: List<ProviderChannel>, category: String?): List<ProviderChannel> =
    if (category == null) channels else channels.filter { it.category?.trim() == category }

/**
 * The channel the screen should keep selected after a category filter or catalogue update.
 * A still-valid current choice wins; otherwise the first channel in the category.
 */
internal fun resolveSelectedChannelId(
    channels: List<ProviderChannel>,
    category: String?,
    current: String?,
): String? {
    val shown = channelsInCategory(channels, category)
    return current?.takeIf { id -> shown.any { it.id == id } } ?: shown.firstOrNull()?.id
}

/** Local midnight at the start of [day]. */
internal fun dayStartMillis(day: LocalDate, zone: ZoneId): Long =
    day.atStartOfDay(zone).toInstant().toEpochMilli()

/** Local midnight at the start of the next day (23/25-hour days included). */
internal fun dayEndMillis(day: LocalDate, zone: ZoneId): Long =
    day.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()

/**
 * The programmes of one channel that overlap [day]. The result is chronological; a programme that
 * crosses midnight stays visible on both days it touches.
 */
internal fun channelProgrammesForDay(
    programmes: List<ProviderProgramme>,
    channelId: String,
    day: LocalDate,
    zone: ZoneId,
): List<ProviderProgramme> {
    val start = dayStartMillis(day, zone)
    val end = dayEndMillis(day, zone)
    return programmes
        .filter { it.channelId == channelId && it.endMillis > start && it.startMillis < end }
        .sortedBy { it.startMillis }
}

/**
 * The whole day's programmes grouped by canonical channel id, each channel's list chronological.
 *
 * The guide draws and steps many rows per frame, so callers build this once per
 * `(programmes, day)` and read a channel's list from the map instead of re-filtering and re-sorting
 * the entire catalogue for every row or D-pad move.
 */
internal fun programmesByChannelForDay(
    programmes: List<ProviderProgramme>,
    day: LocalDate,
    zone: ZoneId,
): Map<String, List<ProviderProgramme>> {
    val start = dayStartMillis(day, zone)
    val end = dayEndMillis(day, zone)
    return programmes
        .filter { it.endMillis > start && it.startMillis < end }
        .groupBy { it.channelId }
        .mapValues { (_, list) -> list.sortedBy { it.startMillis } }
}

/** The programme covering [now], end exclusive; null in a gap or when the list is for another day. */
internal fun programmeAt(programmes: List<ProviderProgramme>, now: Long): ProviderProgramme? =
    programmes.firstOrNull { now >= it.startMillis && now < it.endMillis }

/**
 * The next programme to start at or after [after]. When [after] is inside a programme, its own end
 * is the natural starting point, so callers pass the current programme's end for "Up next".
 */
internal fun nextProgramme(programmes: List<ProviderProgramme>, after: Long): ProviderProgramme? =
    programmes.filter { it.startMillis >= after }.minByOrNull { it.startMillis }

/**
 * The programme a cursor should sit on inside the visible window.
 *
 * The window comes first on purpose. A cursor left at an earlier anchor after the user pressed
 * Earlier/Later, or any preferred time that no longer overlaps the window, must not pull an
 * off-screen programme back into the highlight or snap the window back to it: the cursor anchors to
 * the first programme starting at or after [preferred] inside the window, then the last one ending
 * before it, then the first in the window. When nothing overlaps the window the result is null, so
 * the footer shows its select prompt instead of a programme the lane never drew.
 */
internal fun cursorProgramme(
    programmes: List<ProviderProgramme>,
    preferred: Long,
    windowStart: Long,
    windowEnd: Long,
): ProviderProgramme? {
    programmeAt(programmes, preferred)
        ?.takeIf { overlapsWindow(it, windowStart, windowEnd) }
        ?.let { return it }
    programmes.firstOrNull { overlapsWindow(it, windowStart, windowEnd) && it.startMillis >= preferred }
        ?.let { return it }
    programmes.lastOrNull { overlapsWindow(it, windowStart, windowEnd) && it.endMillis <= preferred }
        ?.let { return it }
    return programmes.firstOrNull { overlapsWindow(it, windowStart, windowEnd) }
}

/**
 * One channel's cursor programme; the convenience form that flattens the day first. Callers that
 * already hold [programmesByChannelForDay] should use the list overload.
 */
internal fun cursorProgramme(
    programmes: List<ProviderProgramme>,
    channelId: String,
    day: LocalDate,
    zone: ZoneId,
    preferred: Long,
    windowStart: Long,
    windowEnd: Long,
): ProviderProgramme? = cursorProgramme(
    programmes = channelProgrammesForDay(programmes, channelId, day, zone),
    preferred = preferred,
    windowStart = windowStart,
    windowEnd = windowEnd,
)

/** The start of the programme before/after the cursor in an already day-filtered channel list. */
internal fun stepProgrammeStart(
    programmes: List<ProviderProgramme>,
    cursor: Long,
    delta: Int,
): Long? {
    if (programmes.isEmpty()) return null
    val index = programmes.indexOfLast { it.startMillis <= cursor }.takeIf { it >= 0 } ?: 0
    return programmes.getOrNull((index + delta).coerceIn(0, programmes.lastIndex))?.startMillis
}

/** The start of the programme before/after the cursor, or null at the end of the day. */
internal fun stepProgrammeStart(
    programmes: List<ProviderProgramme>,
    channelId: String,
    day: LocalDate,
    zone: ZoneId,
    cursor: Long,
    delta: Int,
): Long? = stepProgrammeStart(
    programmes = channelProgrammesForDay(programmes, channelId, day, zone),
    cursor = cursor,
    delta = delta,
)

/** True when [programme] overlaps the half-open [windowStart, windowEnd) range. */
internal fun overlapsWindow(programme: ProviderProgramme, windowStart: Long, windowEnd: Long): Boolean =
    programme.endMillis > windowStart && programme.startMillis < windowEnd

/** The guide's visible span, in minutes. Four hours is the design's aligned 30-minute grid. */
internal const val GUIDE_WINDOW_MINUTES = 240L

/** The guide moves in two-hour jumps (and can always be kept on the selected day). */
internal const val GUIDE_WINDOW_SHIFT_MINUTES = 120L

/**
 * The initial window for [day]. Today starts half an hour before the current half-hour so the
 * programme on now has room on both sides; another day starts at 06:00, a conventional broadcast
 * day start. The result is clamped so the whole window stays on the selected day.
 */
internal fun guideWindowStart(
    day: LocalDate,
    now: Long,
    zone: ZoneId,
    windowMinutes: Long = GUIDE_WINDOW_MINUTES,
): Long {
    val start = dayStartMillis(day, zone)
    val end = dayEndMillis(day, zone)
    val preferred = if (day == Instant.ofEpochMilli(now).atZone(zone).toLocalDate()) {
        // Half an hour before now, floored to the local half-hour. Doing this in the zone matters:
        // an epoch-modulo floor lands off the hour in zones whose offset is not a whole hour.
        val halfHourAgo = Instant.ofEpochMilli(now).atZone(zone).minusMinutes(30)
        halfHourAgo
            .withMinute((halfHourAgo.minute / 30) * 30)
            .withSecond(0)
            .withNano(0)
            .toInstant()
            .toEpochMilli()
    } else {
        start + 6L * 60L * 60L * 1000L
    }
    return clampWindowStart(preferred, day, zone, windowMinutes)
}

/**
 * The cursor a guide opens with for [day]. Today anchors on the real clock; another day anchors on
 * that day's first window, so a tomorrow view never carries a today instant (which would clamp the
 * window back to midnight and match no programme).
 */
internal fun initialGuideCursor(
    day: LocalDate,
    now: Long,
    zone: ZoneId,
): Long = if (day == Instant.ofEpochMilli(now).atZone(zone).toLocalDate()) {
    now
} else {
    guideWindowStart(day, now, zone)
}

/** Keeps a window start inside its day, even when a local day is shorter than the window. */
internal fun clampWindowStart(
    start: Long,
    day: LocalDate,
    zone: ZoneId,
    windowMinutes: Long = GUIDE_WINDOW_MINUTES,
): Long {
    val dayStart = dayStartMillis(day, zone)
    val dayEnd = dayEndMillis(day, zone)
    val window = windowMinutes * 60_000L
    if (dayEnd - dayStart <= window) return dayStart
    return start.coerceIn(dayStart, dayEnd - window)
}

/** The window's end, never past the selected local day. */
internal fun guideWindowEnd(
    start: Long,
    day: LocalDate,
    zone: ZoneId,
    windowMinutes: Long = GUIDE_WINDOW_MINUTES,
): Long = minOf(start + windowMinutes * 60_000L, dayEndMillis(day, zone))

/** Moves the window by whole minutes, clamped to the day. */
internal fun shiftGuideWindow(
    start: Long,
    minutes: Long,
    day: LocalDate,
    zone: ZoneId,
    windowMinutes: Long = GUIDE_WINDOW_MINUTES,
): Long = clampWindowStart(start + minutes * 60_000L, day, zone, windowMinutes)

/** Rounds [time] up to the next local half-hour boundary, used for the ruler's first label. */
internal fun firstHalfHourAtOrAfter(time: Long, zone: ZoneId): Long {
    val zoned = Instant.ofEpochMilli(time).atZone(zone)
    val onBoundary = zoned.minute % 30 == 0 && zoned.second == 0 && zoned.nano == 0
    val nextMinute = if (onBoundary) zoned.minute else ((zoned.minute / 30) + 1) * 30
    return zoned
        .withMinute(nextMinute % 60)
        .withSecond(0)
        .withNano(0)
        .plusHours((nextMinute / 60).toLong())
        .toInstant()
        .toEpochMilli()
}
