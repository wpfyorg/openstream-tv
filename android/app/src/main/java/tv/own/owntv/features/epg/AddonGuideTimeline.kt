package tv.own.owntv.features.epg

import tv.own.owntv.core.database.entity.ChannelEntity
import tv.own.owntv.core.database.entity.EpgProgrammeEntity
import tv.own.owntv.features.addons.AddonGuideProgramme
import tv.own.owntv.features.addons.AddonLivePlaylist

/**
 * Guide-only projection of the cached add-on channels.
 *
 * The add-on list itself is ephemeral: its rows carry negative ids and no Room source. This file
 * is the narrow reader the Guide needs — it never asks a provider or playlist guide for a row,
 * never queries Room, and never fetches metadata or XMLTV. Programme cells exist only for channels
 * whose facet carries an exact per-preset XMLTV binding, and the programmes themselves come from
 * the opted-in `AddonGuideReader` snapshots.
 */
// The combined preview holds at most 5,000 rows and a processed collection at most 12,000; the
// Guide materialises a bit above the preview ceiling so a normal processed list is fully covered
// without ever presenting the whole candidate cap as a grid.
internal const val ADDON_GUIDE_MAX_CHANNELS = 6_000
// The importer keeps the current window plus 48 hours, so the Guide draws exactly that horizon.
internal const val ADDON_GUIDE_FORWARD_MS = 48L * 60 * 60 * 1000
internal const val ADDON_GUIDE_WINDOW_PAST_MS = 2L * 60 * 60 * 1000

/** The add-on rows are display-only, negative ids; they are not a Room channel or a provider row. */
internal fun ChannelEntity.isAddonGuideRow(): Boolean = sourceId == 0L && id < 0L

/**
 * What the Guide renders for the selected add-on source: bounded rows, the window around the real
 * clock, and the schedule rows that exact per-preset bindings produced.
 */
internal data class AddonGuideTimeline(
    val channels: List<ChannelEntity>,
    val schedules: Map<Long, List<EpgProgrammeEntity>>,
    val windowStart: Long,
    val windowEnd: Long,
    val now: Long,
) {
    fun programmes(channel: ChannelEntity): List<EpgProgrammeEntity> = schedules[channel.id].orEmpty()
}

/**
 * Holds the projection for the currently loaded Guide. Replacing it with another add-on source (or
 * with null when the selection leaves the add-ons) drops the previous rows instead of letting a
 * late load serve a channel id that is no longer on screen.
 */
internal class AddonGuideCache {
    private var current: AddonGuideTimeline? = null
    private var channelIds: Set<Long> = emptySet()

    fun replace(timeline: AddonGuideTimeline?) {
        current = timeline
        channelIds = timeline?.channels?.mapTo(HashSet()) { it.id } ?: emptySet()
    }

    fun programmes(channel: ChannelEntity): List<EpgProgrammeEntity> =
        current?.takeIf { channel.id in channelIds }?.programmes(channel).orEmpty()
}

/**
 * The rows the Guide may draw, in the add-on list's own order. [query] is matched locally against
 * the projected names; [limit] bounds what is materialised for a very large processed list.
 */
internal fun addonGuideChannels(
    playlist: AddonLivePlaylist,
    query: String,
    limit: Int = ADDON_GUIDE_MAX_CHANNELS,
): List<ChannelEntity> {
    val text = query.trim()
    val rows = if (text.isEmpty()) playlist.channels else playlist.channels.filter { it.name.contains(text, ignoreCase = true) }
    return rows.take(limit.coerceAtLeast(0))
}

/**
 * Only rows carrying an exact per-preset binding are candidates for a programme read. A row with
 * no binding stays a row — it is shown as no information, never as a made-up schedule.
 */
internal fun addonGuideBindings(
    playlist: AddonLivePlaylist,
    channels: List<ChannelEntity>,
): Map<Long, Map<String, String>> = channels.mapNotNull { channel ->
    playlist.facets[channel.id]?.guide?.takeIf { it.isNotEmpty() }?.let { channel.id to it }
}.toMap()

/**
 * Reads one add-on Guide window. [loadPlaylist] is the cached projection for the active adult
 * profile; [loadSchedules] is the opted-in preset reader. Both are injected so the orchestration
 * can be tested without Android, a database, a WorkManager or a network.
 */
internal suspend fun loadAddonGuideTimeline(
    profile: Long,
    query: String,
    windowStart: Long,
    windowEnd: Long,
    now: Long,
    maxChannels: Int = ADDON_GUIDE_MAX_CHANNELS,
    loadPlaylist: suspend (Long) -> AddonLivePlaylist?,
    loadSchedules: suspend (
        AddonLivePlaylist,
        Map<Long, Map<String, String>>,
        Long,
        Long,
        Long,
    ) -> Map<Long, List<AddonGuideProgramme>>,
): AddonGuideTimeline? {
    val playlist = loadPlaylist(profile) ?: return null
    val channels = addonGuideChannels(playlist, query, maxChannels)
    val bindings = addonGuideBindings(playlist, channels)
    val nextWindowMs = (windowEnd - now).coerceAtLeast(0L)
    val read = if (bindings.isEmpty()) {
        emptyMap()
    } else {
        loadSchedules(playlist, bindings, now, nextWindowMs, windowStart)
    }
    val schedules = addonGuideSchedules(channels, read, windowStart, windowEnd)
    // Do not bury the handful of populated rows under thousands of empty catalogue rows.
    // Stable within each group; an unmapped channel stays visible and searchable.
    val ordered = if (schedules.isEmpty()) channels else {
        val (listed, unlisted) = channels.partition { it.id in schedules }
        listed + unlisted
    }
    return AddonGuideTimeline(
        channels = ordered,
        schedules = schedules,
        windowStart = windowStart,
        windowEnd = windowEnd,
        now = now,
    )
}

/** Maps the reader's programme rows to the Guide's entity, keeping only rows that meet the window. */
internal fun addonGuideSchedules(
    channels: List<ChannelEntity>,
    schedules: Map<Long, List<AddonGuideProgramme>>,
    windowStart: Long,
    windowEnd: Long,
): Map<Long, List<EpgProgrammeEntity>> = buildMap {
    for (channel in channels) {
        val programmes = addonGuideProgrammes(channel.id, schedules[channel.id].orEmpty(), windowStart, windowEnd)
        if (programmes.isNotEmpty()) put(channel.id, programmes)
    }
}

internal fun addonGuideProgrammes(
    channelId: Long,
    programmes: List<AddonGuideProgramme>,
    windowStart: Long,
    windowEnd: Long,
): List<EpgProgrammeEntity> = programmes.asSequence()
    .filter { it.stopMs > it.startMs && it.stopMs > windowStart && it.startMs < windowEnd }
    .sortedBy { it.startMs }
    .map { programme ->
        val description = programme.description.takeIf { it.isNotBlank() }
        EpgProgrammeEntity(
            id = addonGuideProgrammeId(channelId, programme.startMs),
            sourceId = 0L,
            epgChannelId = String(),
            startMs = programme.startMs,
            stopMs = programme.stopMs,
            title = programme.title,
            description = description,
            contentHash = (programme.title + '|' + programme.startMs + '|' + programme.stopMs + '|' + description.orEmpty()).hashCode(),
        )
    }
    .toList()

/** A stable negative id for a cell; the screen only uses it for equality and never looks it up. */
internal fun addonGuideProgrammeId(channelId: Long, startMs: Long): Long {
    val minute = startMs / 60_000L
    val id = ((channelId * 1_000_003L) xor minute xor (minute ushr 21)) or Long.MIN_VALUE
    return if (id == -1L) Long.MIN_VALUE else id
}

/**
 * Whether the video pane may play a focused row. The add-on rows never do: browsing the guide
 * must not open a stream, and OK is the only path into the add-on player.
 */
internal fun guideEffectivePreview(
    addonScope: Boolean,
    previewEnabled: Boolean,
    livePreview: Boolean,
    guidePreview: Boolean,
): Boolean = !addonScope && previewEnabled && livePreview && guidePreview
