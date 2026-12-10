package tv.own.owntv.features.home

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.tv.material3.Text
import tv.own.owntv.R
import tv.own.owntv.core.database.entity.ChannelEntity
import tv.own.owntv.core.database.entity.EpgProgrammeEntity
import tv.own.owntv.core.epg.displayLogoUrl
import tv.own.owntv.core.parser.XtEpgEntry
import tv.own.owntv.ui.components.ChannelLogoTile
import tv.own.owntv.ui.components.OwnTVIcon
import tv.own.owntv.ui.format.rememberSystemTimeFormatter
import tv.own.owntv.ui.stage.StageProgress
import tv.own.owntv.ui.theme.StageColors
import tv.own.owntv.ui.theme.mpx
import tv.own.owntv.ui.theme.StageRadii
import tv.own.owntv.ui.stage.stageStillBack
import tv.own.owntv.ui.theme.stageText

internal data class HomeSpotlightProgramme(val current: XtEpgEntry?, val next: XtEpgEntry?)

internal fun hasUsableSpotlightProgramme(programme: HomeSpotlightProgramme, now: Long): Boolean =
    programme.current?.let { it.startMs <= now && now < it.stopMs }
        ?: programme.next?.let { now < it.startMs && it.startMs < it.stopMs }
        ?: false

private fun followsSpotlightBoundary(boundary: Long, start: Long, stop: Long): Boolean =
    start >= boundary && stop > start

internal fun homeSpotlightProgramme(programmes: List<EpgProgrammeEntity>, now: Long): HomeSpotlightProgramme {
    val current = programmes.filter { now in it.startMs until it.stopMs }.maxByOrNull { it.startMs }
    val boundary = current?.stopMs ?: now
    val next = programmes.filter { followsSpotlightBoundary(boundary, it.startMs, it.stopMs) }
        .minByOrNull { it.startMs }
    fun EpgProgrammeEntity.summary() = XtEpgEntry(title, description.orEmpty(), startMs, stopMs, id)
    return HomeSpotlightProgramme(current?.summary(), next?.summary())
}

internal suspend fun resolveHomeSpotlightNext(
    current: XtEpgEntry?,
    compactNext: XtEpgEntry?,
    nextAtOrAfter: suspend (Long) -> XtEpgEntry?,
): XtEpgEntry? {
    if (current == null) return compactNext
    val boundary = current.stopMs
    fun valid(programme: XtEpgEntry) = followsSpotlightBoundary(boundary, programme.startMs, programme.stopMs)
    // The compact lookup normally suffices. If it includes an overlap, seek past the
    // end of the current programme rather than discarding the next slot altogether.
    return compactNext?.takeIf(::valid) ?: nextAtOrAfter(boundary)?.takeIf(::valid)
}

/** Read-only channel lead; focus and tuning remain on the history/favourites shelves below. */
@Composable
internal fun HomeChannelSpotlight(
    channel: ChannelEntity,
    programme: HomeSpotlightProgramme,
    now: Long,
    start: Dp,
    modifier: Modifier = Modifier,
) {
    val format = rememberSystemTimeFormatter()
    val current = programme.current
    // Let the shell backdrop run continuously behind the clock, spotlight and shelves.
    // A minimum (not a fixed height) lets a wrapped title grow without clipping its time or next line.
    Row(
        modifier.fillMaxWidth().heightIn(min = 304.mpx)
            .padding(start = start, end = 64.mpx, top = 28.mpx, bottom = 32.mpx),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(38.mpx),
    ) {
        Column(Modifier.weight(0.62f), verticalArrangement = Arrangement.spacedBy(14.mpx)) {
            if (current != null) {
                Text(channel.name, style = stageText(22, 750), color = StageColors.Text, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Text(current?.title ?: channel.name, style = stageText(54, 850), color = StageColors.Text,
                maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (current != null) {
                Text(
                    stringResource(R.string.content_live_time_range_plain, format(current.startMs), format(current.stopMs)),
                    style = stageText(23, 500), color = StageColors.Muted,
                )
                StageProgress(
                    ((now - current.startMs).toDouble() / (current.stopMs - current.startMs)).toFloat().coerceIn(0f, 1f),
                    modifier = Modifier.fillMaxWidth(0.76f), flat = true,
                )
            }
            programme.next?.let { next ->
                Text(
                    stringResource(R.string.ost_home_programme_next, format(next.startMs), next.title),
                    style = stageText(21, 500), color = StageColors.Muted, maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Box(Modifier.weight(0.38f), contentAlignment = Alignment.CenterEnd) {
            HomeChannelLogoStill(channel, Modifier.widthIn(max = 256.mpx).fillMaxWidth().aspectRatio(16f / 9f))
        }
    }
}

@Composable
internal fun HomeChannelLogoStill(channel: ChannelEntity, modifier: Modifier = Modifier) {
    // Fit (never crop) logos, including baked-in opaque provider backgrounds. Size the
    // plate itself, rather than drawing a small rectangular thumbnail inside another card.
    ChannelLogoTile(
        logoUrl = channel.displayLogoUrl,
        modifier = modifier.fillMaxSize().clip(RoundedCornerShape(StageRadii.Poster)).background(stageStillBack),
        fill = stageStillBack,
    ) { OwnTVIcon(OwnTVIcon.LIVE_TV, tint = StageColors.Dim, modifier = Modifier.size(32.mpx)) }
}
