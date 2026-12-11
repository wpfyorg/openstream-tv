package tv.own.owntv.player

import tv.own.owntv.core.database.dao.ChannelWithWatchedAt
import tv.own.owntv.core.database.entity.ChannelEntity

internal const val RECENT_LIVE_COLUMNS = 6
internal const val RECENT_LIVE_CAPACITY = RECENT_LIVE_COLUMNS * 2

/** Both in-player history surfaces are shortcuts back to a different channel.
 * Keep the latest watch of each eligible Room row; equal times retain the source order.
 * Never remove the active channel from the underlying history used by Home and resume.
 */
internal fun previousLiveHistory(
    eligible: List<ChannelWithWatchedAt>,
    playingId: Long?,
): List<ChannelWithWatchedAt> = if (playingId == null) emptyList() else eligible
    .filterNot { it.channel.id == playingId }
    .sortedByDescending { it.watchedAt }
    .distinctBy { it.channel.id }

/** Vertical D-pad moves stay in the same logical column, or the last real card of a short row. */
internal fun lowerRecentSlot(column: Int, lowerRowSize: Int): Int? =
    if (column in 0 until RECENT_LIVE_COLUMNS && lowerRowSize in 1..RECENT_LIVE_COLUMNS) {
        RECENT_LIVE_COLUMNS + column.coerceAtMost(lowerRowSize - 1)
    } else null

internal fun recentLiveRows(previous: List<ChannelEntity>, expanded: Boolean): List<List<ChannelEntity>> =
    previous.take(if (expanded) RECENT_LIVE_CAPACITY else RECENT_LIVE_COLUMNS).chunked(RECENT_LIVE_COLUMNS)
