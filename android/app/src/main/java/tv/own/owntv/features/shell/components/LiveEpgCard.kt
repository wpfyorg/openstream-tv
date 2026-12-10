package tv.own.owntv.features.shell.components

import tv.own.owntv.ui.theme.hudInk
import tv.own.owntv.player.NOW_PLAYING_DETAIL_ALPHA
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Text
import kotlinx.coroutines.delay
import tv.own.owntv.R
import tv.own.owntv.ui.format.rememberSystemTimeFormatter
import tv.own.owntv.ui.theme.mpx
import tv.own.owntv.core.live.EpgNowNext

/** Which pair of slots a [LiveEpgCard] is describing: what is on air now, or what was on air
 *  at the moment being replayed out of the archive. */
enum class EpgCardVariant { LIVE, ARCHIVE }

/** Replay guide intervals are half-open: the stop instant belongs to the following programme. */
internal fun replayProgrammeCoversInstant(startMs: Long, stopMs: Long, atMs: Long): Boolean =
    startMs <= atMs && atMs < stopMs

/**
 * Now / Next for the PLAYING live channel, laid out horizontally so it can live in the player's top
 * bar beside the channel identity (the older vertical Before/Now/Next card sat on the right edge,
 * where the history channel list now goes). Informational only: never focusable, and renders NOTHING
 * when the channel has no guide data — a permanent "no info" block would be noise on every unhide.
 */
@Composable
fun LiveEpgCard(
    epg: EpgNowNext?,
    modifier: Modifier = Modifier,
    // ARCHIVE renders the same two slots for a programme being replayed: different labels, a teal
    // frame matching the "watching" clock, and progress measured against the replayed instant rather
    // than against now. Two identically-labelled cards a few pixels apart would be unreadable.
    variant: EpgCardVariant = EpgCardVariant.LIVE,
    // ARCHIVE only: the wall-clock instant on screen, which drives the progress bar and "x min left".
    atMs: Long? = null,
) {
    if (epg == null || (epg.now == null && epg.next == null)) return
    val archive = variant == EpgCardVariant.ARCHIVE
    val formatTime = rememberSystemTimeFormatter()
    // Drives the "x min left" text and the progress bar; a slow tick is plenty for minute precision.
    var wallNow by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) { while (true) { delay(20_000); wallNow = System.currentTimeMillis() } }
    // On the archive card every "how far through are we" question is asked about the replayed moment,
    // not about the present — otherwise a programme from yesterday reads as 100% finished.
    val nowMs = if (archive) (atMs ?: wallNow) else wallNow

    Row(
        modifier = if (!archive) modifier else modifier
            .clip(RoundedCornerShape(8.dp))
            .background(tv.own.owntv.ui.theme.stageAccent.accent.copy(alpha = 0.09f))
            .border(1.dp, tv.own.owntv.ui.theme.stageAccent.accent.copy(alpha = 0.45f), RoundedCornerShape(8.dp))
            .padding(horizontal = 10.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        epg.now?.let { entry ->
            Column(Modifier.widthIn(max = 300.dp)) {
                SlotLabel(stringResource(if (archive) R.string.content_archive_playing else R.string.content_live_now), tv.own.owntv.ui.theme.stageAccent.accent)
                Text(
                    entry.title,
                    style = tv.own.owntv.ui.theme.stageText(25, 500),
                    color = hudInk,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                val remaining = ((entry.stopMs - nowMs) / 60_000L).toInt()
                Text(
                    if (remaining in 1..600) {
                        stringResource(
                            R.string.content_live_time_remaining,
                            // The whole slot, not the end alone: beside "Live next" (a start–end range)
                            // a lone end time read as the start.
                            stringResource(R.string.content_live_time_range, formatTime(entry.startMs), formatTime(entry.stopMs)),
                            remaining,
                        )
                    } else {
                        stringResource(
                            R.string.content_live_time_range,
                            formatTime(entry.startMs),
                            formatTime(entry.stopMs),
                        )
                    },
                    style = tv.own.owntv.ui.theme.stageText(20, 500),
                    color = hudInk.copy(alpha = 0.5f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                // What the programme actually IS, not just what it is called. The guide carries this
                // for both stored XMLTV rows and the providers' own short-EPG replies, and until now
                // the only place it surfaced was the Guide screen — so anyone watching live could read
                // a title and nothing else. Two lines: enough to tell an episode apart, short enough
                // that the card stays a strip across the top of the picture.
                entry.description?.takeIf { it.isNotBlank() }?.let { synopsis ->
                    Text(
                        synopsis,
                        style = tv.own.owntv.ui.theme.stageText(20, 500),
                        color = hudInk.copy(alpha = 0.62f),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(top = 2.dp),
                    )
                }
                val span = (entry.stopMs - entry.startMs).toFloat()
                if (span > 0f) {
                    val progress = ((nowMs - entry.startMs) / span).coerceIn(0f, 1f)
                    Spacer(Modifier.height(5.dp))
                    Box(
                        Modifier.fillMaxWidth().height(2.dp).clip(RoundedCornerShape(1.dp))
                            .background(hudInk.copy(alpha = 0.18f)),
                    ) {
                        Box(
                            Modifier.fillMaxWidth(progress).height(2.dp)
                                .clip(RoundedCornerShape(1.dp)).background(tv.own.owntv.ui.theme.stageAccent.accent),
                        )
                    }
                }
            }
        }
        // Hairline separator, only when both halves are present.
        if (epg.now != null && epg.next != null) {
            Box(Modifier.height(34.dp).widthIn(min = 1.dp, max = 1.dp).background(hudInk.copy(alpha = 0.18f)))
        }
        epg.next?.let { entry ->
            Column(Modifier.widthIn(max = 240.dp)) {
                SlotLabel(stringResource(if (archive) R.string.content_archive_then else R.string.content_live_next), hudInk.copy(alpha = 0.45f))
                Text(
                    entry.title,
                    style = tv.own.owntv.ui.theme.stageText(25, 400),
                    color = hudInk.copy(alpha = 0.72f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    stringResource(
                        R.string.content_live_time_range,
                        formatTime(entry.startMs),
                        formatTime(entry.stopMs),
                    ),
                    style = tv.own.owntv.ui.theme.stageText(20, 500),
                    color = hudInk.copy(alpha = 0.4f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

/**
 * The guide lines under the channel-change banner: what is on now, how far through it is, and what
 * comes next. The same labels, time formats and progress bar as [LiveEpgCard], packed to fit the
 * banner's width. Draws nothing for a channel without a guide, so the banner stays name and number.
 */
@Composable
fun ZapGuideLines(epg: EpgNowNext?, modifier: Modifier = Modifier) {
    if (epg == null) return
    val now = remember(epg) { System.currentTimeMillis() }
    Column(modifier, verticalArrangement = Arrangement.spacedBy(8.mpx)) {
        epg.now?.let { entry ->
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.mpx),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    entry.title,
                    style = tv.own.owntv.ui.theme.stageText(12, 500),
                    color = hudInk,
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                val remaining = (entry.stopMs - now).takeIf { it > 0 }
                if (remaining != null) {
                    Text(
                        tv.own.owntv.features.home.timeLeftText((remaining + 59_999L) / 60_000L),
                        style = tv.own.owntv.ui.theme.stageText(12, 500),
                        color = hudInk.copy(alpha = 0.78f),
                        maxLines = 1,
                    )
                }
            }
            val span = entry.stopMs - entry.startMs
            if (span > 0) {
                val progress = ((now - entry.startMs) / span.toFloat()).coerceIn(0f, 1f)
                Box(Modifier.fillMaxWidth().height(3.mpx).clip(RoundedCornerShape(2.mpx)).background(hudInk.copy(alpha = 0.22f))) {
                    Box(Modifier.fillMaxWidth(progress).height(3.mpx).background(tv.own.owntv.ui.theme.stageAccent.accent))
                }
            }
        }
        epg.next?.let { entry ->
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.mpx),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    stringResource(R.string.ost_player_zap_next),
                    style = tv.own.owntv.ui.theme.stageText(12, 700),
                    color = hudInk.copy(alpha = 0.78f),
                    maxLines = 1,
                )
                Text(
                    entry.title,
                    style = tv.own.owntv.ui.theme.stageText(12, 500),
                    color = hudInk,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun SlotLabel(text: String, color: Color) {
    Text(
        text.uppercase(),
        style = tv.own.owntv.ui.theme.stageText(20, 500).copy(letterSpacing = 1.2.sp),
        color = color,
        fontWeight = FontWeight.Bold,
        modifier = Modifier.padding(bottom = 1.dp),
    )
}

/**
 * The Final Player's Now Playing header: the programme title, its time range and remaining
 * minutes, a read-only programme progress row, its synopsis, and the next programme.
 *
 * This is the live guide data the player already owns, laid out for the panel that replaced the
 * top-bar guide card. It never draws a fake timeline: when the guide has no span, the progress row
 * is omitted. While an archive is on screen, [archive] is the programme being watched and [epg]'s
 * current row is shown on the right as "Live now", so a 10:00 archive does not read as 10:00 today.
 */
@Composable
fun LiveNowPlayingHeader(
    epg: EpgNowNext?,
    archive: EpgNowNext?,
    atMs: Long?,
    channelName: String,
    modifier: Modifier = Modifier,
    /** False when the panel draws a scrubbable timeline below this header; avoids two bars. */
    showProgress: Boolean = true,
) {
    // A replay's clock can arrive before its guide lookup. Never label it with a live show.
    val replaying = atMs != null
    val primary = if (replaying) {
        atMs?.let { replayAt ->
            archive?.now?.takeIf { entry -> replayProgrammeCoversInstant(entry.startMs, entry.stopMs, replayAt) }
        }
    } else {
        epg?.now
    }
    val next = if (replaying) null else epg?.next
    val liveNow = if (replaying && primary != null) epg?.now else null
    // Minute precision only; a 20 s tick keeps "12 min left" honest without a per-frame wake.
    var wallNow by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) { while (true) { delay(20_000); wallNow = System.currentTimeMillis() } }
    val nowMs = atMs ?: wallNow
    val formatTime = rememberSystemTimeFormatter()
    val accent = tv.own.owntv.ui.theme.stageAccent.accent
    val detailInk = hudInk.copy(alpha = NOW_PLAYING_DETAIL_ALPHA)

    Column(modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top) {
            Column(Modifier.weight(1f)) {
                Text(
                    primary?.title?.takeIf { it.isNotBlank() } ?: channelName,
                    style = tv.own.owntv.ui.theme.stageText(40, 700),
                    color = hudInk,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                val detail = primary?.let { entry ->
                    val span = stringResource(
                        R.string.content_live_time_range,
                        formatTime(entry.startMs),
                        formatTime(entry.stopMs),
                    )
                    val remaining = ((entry.stopMs - nowMs) / 60_000L).toInt()
                    if (remaining in 1..600) {
                        stringResource(R.string.content_live_time_remaining, span, remaining)
                    } else {
                        span
                    }
                }
                if (detail != null) {
                    Text(
                        detail,
                        style = tv.own.owntv.ui.theme.stageText(22, 400),
                        color = detailInk,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(top = 6.mpx),
                    )
                }
            }
            val side = next ?: liveNow
            if (side != null) {
                Column(
                    Modifier.padding(start = 32.mpx).widthIn(max = 420.mpx),
                    horizontalAlignment = Alignment.End,
                ) {
                    Text(
                        if (next != null) stringResource(R.string.content_live_next) else stringResource(R.string.content_live_now),
                        style = tv.own.owntv.ui.theme.stageText(13, 700).copy(letterSpacing = 1.4.sp),
                        color = detailInk,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                    )
                    Text(
                        side.title,
                        style = tv.own.owntv.ui.theme.stageText(26, 600),
                        color = hudInk,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(top = 3.mpx),
                    )
                    Text(
                        stringResource(
                            R.string.content_live_time_range,
                            formatTime(side.startMs),
                            formatTime(side.stopMs),
                        ),
                        style = tv.own.owntv.ui.theme.stageText(20, 400),
                        color = detailInk,
                        maxLines = 1,
                    )
                }
            }
        }
        primary?.takeIf { showProgress }?.let { entry ->
            val span = (entry.stopMs - entry.startMs).toFloat()
            if (span > 0f) {
                val progress = ((nowMs - entry.startMs) / span).coerceIn(0f, 1f)
                Row(
                    Modifier.fillMaxWidth().padding(top = 14.mpx),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        formatTime(entry.startMs),
                        style = tv.own.owntv.ui.theme.stageText(20, 400),
                        color = detailInk,
                        maxLines = 1,
                    )
                    Box(
                        Modifier.weight(1f).padding(horizontal = 14.mpx).height(6.mpx)
                            .clip(RoundedCornerShape(3.mpx)).background(hudInk.copy(alpha = 0.22f)),
                    ) {
                        Box(
                            Modifier.fillMaxWidth(progress).height(6.mpx)
                                .clip(RoundedCornerShape(3.mpx)).background(accent),
                        )
                        Box(Modifier.fillMaxWidth(progress), contentAlignment = Alignment.CenterEnd) {
                            Box(Modifier.size(18.mpx).clip(RoundedCornerShape(9.mpx)).background(accent))
                        }
                    }
                    Text(
                        formatTime(entry.stopMs),
                        style = tv.own.owntv.ui.theme.stageText(20, 400),
                        color = detailInk,
                        maxLines = 1,
                    )
                }
            }
            entry.description?.takeIf { it.isNotBlank() }?.let { synopsis ->
                Text(
                    synopsis,
                    style = tv.own.owntv.ui.theme.stageText(22, 400),
                    color = detailInk,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 12.mpx),
                )
            }
        }
    }
}
