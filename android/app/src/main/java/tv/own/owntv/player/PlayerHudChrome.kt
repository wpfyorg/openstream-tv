package tv.own.owntv.player

import tv.own.owntv.ui.theme.hudAccent
import tv.own.owntv.ui.theme.hudOnAccent
import tv.own.owntv.ui.theme.hudShade
import tv.own.owntv.ui.theme.hudInk
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import tv.own.owntv.ui.theme.mpx
import tv.own.owntv.core.database.entity.ChannelEntity
import tv.own.owntv.core.epg.displayLogoUrl
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.tv.material3.Text
import tv.own.owntv.ui.components.ChannelLogoTile
import tv.own.owntv.R
import tv.own.owntv.core.player.PlayerControl
import tv.own.owntv.core.player.ControlCluster
import tv.own.owntv.ui.components.OwnTVIcon
import tv.own.owntv.ui.theme.OwnTVTheme
import tv.own.owntv.ui.theme.animationsOn

/**
 * The HUD's chrome: the top strip, the channel/direct-tune OSD cards, the centre transport and the
 * bottom bar. Split out of [PlayerHud] — behaviour unchanged; these are `internal` rather than
 * file-private only because [PlayerHud] now lives in a sibling file.
 */

// ---------------- Top bar ----------------

@Composable
internal fun TopBar(
    player: PlaybackEngine, isLive: Boolean, chips: List<String>, duration: Long,
    onBack: () -> Unit, modifier: Modifier = Modifier,
    // Live: one more line under the channel name (a Sports match's score).
    below: (@Composable () -> Unit)? = null,
    // Non-null while an archive is on screen: the clock card then carries both clocks.
    watchingMs: Long? = null,
    // Hidden behind an error overlay along with the rest of the chrome.
    showClock: Boolean = true,
) {
    // Reactive meta so the title row updates instantly on a channel zap (the plain vars aren't observed).
    val meta by player.currentMeta.collectAsStateWithLifecycle()
    val displayTitle = meta.title?.takeIf { it.isNotBlank() }
        ?: meta.episodeNumber?.let { stringResource(R.string.player_episode_number, it) }
        ?: ""
    val localizedSubtitle = meta.localizedSubtitle()
    val channelHeader = isLive || watchingMs != null
    // Films and series: the title art in place of the name, once it has arrived and loaded.
    val titleArt = meta.titleLogoUrl.takeUnless { channelHeader }
    var titleArtFailed by remember(titleArt) { mutableStateOf(false) }
    val showTitleArt = titleArt != null && !titleArtFailed
    // An episode carries its show's name as the subtitle; a film's name is the title.
    val episode = meta.seasonNumber != null || meta.episodeNumber != null
    val res by player.videoRes.collectAsStateWithLifecycle()
    val vodSubtitle = if (channelHeader) {
        meta.subtitle
    } else {
        buildList {
            localizedSubtitle?.takeIf { it.isNotBlank() && !(showTitleArt && episode) }?.let(::add)
            meta.seasonNumber?.let { add(stringResource(R.string.player_season_number, it)) }
        }.joinToString(stringResource(R.string.content_metadata_separator)).ifBlank { null }
    }
    Row(
        modifier.fillMaxWidth().padding(start = 57.mpx, end = 57.mpx, top = 44.mpx, bottom = 10.mpx),
        verticalAlignment = Alignment.Top,
    ) {
        // Identity: back, channel logo, channel/programme name and the live state. The clock is the
        // only thing on the right, exactly as the Final Player draws it.
        Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
            CircleButton(
                OwnTVIcon.BACK,
                size = 68.mpx,
                contentDescription = stringResource(R.string.common_back),
                onClick = onBack,
            )
            Spacer(Modifier.width(18.mpx))
            if (channelHeader) {
                ChannelLogo(meta.logoUrl, displayTitle, size = 82)
                Spacer(Modifier.width(18.mpx))
            }
            Column(Modifier.weight(1f)) {
                val chipRow: @Composable () -> Unit = {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.mpx)) {
                        // Films and episodes carry the tier badge here; live TV carries it in the status
                        // row under the channel name (design node R0fNp). Either way the badge IS the
                        // resolution, so the raw "1080p" chip is dropped rather than printed twice.
                        if (!channelHeader) PlayerQualityBadge(videoRes = res)
                        val durMin = (duration / 60000)
                        val parts = buildList {
                            meta.year?.takeIf { it.isNotBlank() }?.let { add(it) }
                            if (!channelHeader && durMin > 0) add(stringResource(R.string.player_duration_minutes, durMin))
                            // aspect · fps · audio (the resolution is the badge)
                            addAll(chips.filterNot { it == res })
                        }
                        parts.forEachIndexed { i, label ->
                            if (i > 0) Box(Modifier.size(3.mpx).clip(CircleShape).background(hudInk.copy(alpha = 0.3f)))
                            Text(label, style = tv.own.owntv.ui.theme.stageText(18, 700), color = hudInk.copy(alpha = 0.55f))
                        }
                    }
                }
                if (channelHeader) {
                    chipRow()
                    Spacer(Modifier.height(4.mpx))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        meta.subtitle?.takeIf { it.isNotBlank() }?.let {
                            Text(
                                it,
                                modifier = Modifier.widthIn(max = 240.mpx),
                                style = tv.own.owntv.ui.theme.stageText(32, 600),
                                color = hudInk.copy(alpha = 0.45f),
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Spacer(Modifier.width(10.mpx))
                        }
                        Text(
                            displayTitle,
                            style = tv.own.owntv.ui.theme.stageText(40, 700),
                            color = hudInk,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                    }
                    Spacer(Modifier.height(7.mpx))
                    // The design's Status Row: the live state, then the tier of the picture being
                    // decoded right now (SD · HD · FHD · 4K), which follows the engine's own resolution
                    // label — a quality pick or an adaptive switch moves it with no extra polling.
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.mpx),
                    ) {
                        LiveBadge(archive = watchingMs != null)
                        PlayerQualityBadge(videoRes = res)
                    }
                    below?.invoke()
                } else {
                    val art = titleArt
                    if (showTitleArt && art != null) {
                        tv.own.owntv.ui.stage.StageTitleArt(
                            url = art,
                            contentDescription = if (episode) meta.subtitle else displayTitle,
                            onFailed = { titleArtFailed = true },
                            modifier = Modifier.padding(bottom = 4.mpx).widthIn(max = 420.mpx).fillMaxWidth().height(72.dp),
                        )
                    }
                    vodSubtitle?.let {
                        Text(it, style = tv.own.owntv.ui.theme.stageText(22, 700), color = hudInk.copy(alpha = 0.45f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    // A film's art is its name; an episode keeps its own name under the show's art.
                    if (!showTitleArt || episode) {
                        Text(displayTitle, style = tv.own.owntv.ui.theme.stageText(40, 700), color = hudInk, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    Spacer(Modifier.height(4.mpx))
                    chipRow()
                }
            }
        }
        if (showClock) {
            Spacer(Modifier.width(24.mpx))
            PlayerClock(watchingMs = watchingMs)
        }
    }
}

internal const val PLAYER_HUD_BADGE_HEIGHT = 30
internal val PLAYER_HUD_ARCHIVE_INK = Color(0xFF382000)

internal fun playerHudBadgeForeground(archive: Boolean): Color =
    if (archive) PLAYER_HUD_ARCHIVE_INK else Color.White

/** The red LIVE badge, or amber ARCHIVE while a replayed picture is on screen. */
@Composable
private fun LiveBadge(archive: Boolean) {
    val tint = if (archive) Color(0xFFE8A33D) else Color(0xFFD8392F)
    val foreground = playerHudBadgeForeground(archive)
    Row(
        Modifier.height(PLAYER_HUD_BADGE_HEIGHT.mpx).clip(CircleShape).background(tint).padding(horizontal = 12.mpx),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.mpx),
    ) {
        Box(Modifier.size(9.mpx).clip(CircleShape).background(Color.White))
        Text(
            stringResource(if (archive) R.string.content_channel_archive else R.string.player_live),
            style = tv.own.owntv.ui.theme.stageText(14, 700).copy(letterSpacing = 1.2.sp),
            color = foreground,
            fontWeight = FontWeight.Bold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
internal fun RecentLiveChannelStrip(
    channels: List<ChannelEntity>,
    onSelect: (ChannelEntity) -> Unit,
    firstFocus: FocusRequester,
    returnFocus: FocusRequester,
    modifier: Modifier = Modifier,
) {
    if (channels.isEmpty()) return
    var expanded by remember { mutableStateOf(false) }
    val cardFocus = remember(firstFocus) { List(RECENT_LIVE_CAPACITY) { if (it == 0) firstFocus else FocusRequester() } }
    val visibleRows = remember(channels, expanded) { recentLiveRows(channels, expanded) }
    Column(
        modifier.fillMaxWidth()
            .onFocusChanged { expanded = it.hasFocus }
            .focusGroup(),
    ) {
        Text(
            stringResource(R.string.content_category_recently_watched),
            style = tv.own.owntv.ui.theme.stageText(15, 600).copy(letterSpacing = 2.4.sp),
            color = hudInk,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Spacer(Modifier.height(8.mpx))
        // The resting HUD offers a deliberate peek, not an accidental crop. Down focuses the first
        // card and expands the grid; it contracts again as soon as focus returns to the toolbar.
        Column(
            Modifier.fillMaxWidth()
                .height(if (expanded) (if (visibleRows.size > 1) 156 else 74).mpx else 37.mpx)
                .clipToBounds()
                // Measure complete cards inside the peek; clip instead of squeezing the logos/text.
                .wrapContentHeight(Alignment.Top, unbounded = true),
            verticalArrangement = Arrangement.spacedBy(8.mpx),
        ) {
            visibleRows.forEachIndexed { rowIndex, row ->
                Row(Modifier.fillMaxWidth().height(74.mpx).focusGroup(), horizontalArrangement = Arrangement.spacedBy(10.mpx)) {
                    row.forEachIndexed { columnIndex, channel ->
                        val index = rowIndex * RECENT_LIVE_COLUMNS + columnIndex
                        // Keep focus on this shortcut slot when a tune removes its old occupant.
                        key(index) {
                            tv.own.owntv.ui.stage.StageSurface(
                                onClick = { onSelect(channel) },
                                radius = 10.mpx,
                                modifier = Modifier.weight(1f).height(74.mpx)
                                    .playerGlass(10.mpx, PlayerGlassKind.RECENT)
                                    .focusRequester(cardFocus[index])
                                    .focusProperties {
                                        up = if (rowIndex == 0) returnFocus else cardFocus[index - RECENT_LIVE_COLUMNS]
                                        if (rowIndex == 0) {
                                            lowerRecentSlot(columnIndex, visibleRows.getOrNull(1)?.size ?: 0)?.let { down = cardFocus[it] }
                                        }
                                        if (columnIndex > 0) start = cardFocus[index - 1]
                                        if (columnIndex < row.lastIndex) end = cardFocus[index + 1]
                                    },
                                focusStyle = tv.own.owntv.ui.stage.StageFocus.FX,
                                accent = hudFocus(ring = hudAccent),
                            ) { focused ->
                                Row(
                                    modifier = Modifier.fillMaxSize().padding(horizontal = 12.mpx),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(12.mpx),
                                ) {
                                    ChannelLogoTile(
                                        logoUrl = channel.displayLogoUrl,
                                        modifier = Modifier.size(48.mpx).clip(RoundedCornerShape(8.mpx))
                                            .then(if (!expanded && !focused) Modifier.drawWithContent {
                                                drawContent()
                                                drawRect(Color.Black.copy(alpha = 0.36f))
                                            } else Modifier),
                                        fill = Color.White,
                                    ) {
                                        Text(channel.name.take(2).uppercase(), style = tv.own.owntv.ui.theme.stageText(16, 700), color = Color(0xFF17181A), fontWeight = FontWeight.Bold)
                                    }
                                    Text(channel.name, style = tv.own.owntv.ui.theme.stageText(19, 600), color = hudInk, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                                }
                            }
                        }
                    }
                    repeat(RECENT_LIVE_COLUMNS - row.size) { Spacer(Modifier.weight(1f)) }
                }
            }
        }
    }
}


/** The channel logo tile, falling back to the first letters of the channel name. */
@Composable
private fun ChannelLogo(logoUrl: String?, title: String?, size: Number, modifier: Modifier = Modifier) {
    ChannelLogoTile(
        logoUrl = logoUrl,
        modifier = modifier.size(size.mpx).clip(RoundedCornerShape(16.mpx)),
        fill = Color.White,
    ) {
        Text(
            (title ?: "?").take(3).uppercase(),
            style = tv.own.owntv.ui.theme.stageText(22, 700),
            color = Color(0xFF17181A),
            fontWeight = FontWeight.Bold,
        )
    }
}

/** The player's channel OSD: channel logo beside its name and number. */
@Composable
internal fun ChannelOsdCard(
    title: String?,
    logoUrl: String?,
    modifier: Modifier = Modifier,
    /** Now/next under the name on a zap; null (or a channel with no guide) keeps it name-only. */
    guide: (@Composable () -> Unit)? = null,
) {
    Column(
        modifier = modifier.width(300.mpx).playerGlass(14.mpx, PlayerGlassKind.CONTROL).padding(12.mpx),
        verticalArrangement = Arrangement.spacedBy(8.mpx),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.mpx)) {
            ChannelLogoTile(
                logoUrl = logoUrl,
                modifier = Modifier.size(28.mpx).clip(RoundedCornerShape(7.mpx)),
                fill = Color(0xFF004F46),
            ) {
                Text((title ?: "?").take(2).uppercase(), style = tv.own.owntv.ui.theme.stageText(12, 700), color = Color(0xFF6FF8E4), fontWeight = FontWeight.Bold)
            }
            Text(title ?: "", style = tv.own.owntv.ui.theme.stageText(15, 600), color = hudInk, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
            LiveBadge(archive = false)
        }
        guide?.invoke()
    }
}

@Composable
internal fun ChannelCard(player: PlaybackEngine, modifier: Modifier = Modifier, guide: (@Composable () -> Unit)? = null) {
    // Collect the reactive meta so the card refreshes the instant a zap changes the channel.
    val meta by player.currentMeta.collectAsStateWithLifecycle()
    val displayTitle = meta.title?.takeIf { it.isNotBlank() }
        ?: meta.episodeNumber?.let { stringResource(R.string.player_episode_number, it) }
        ?: ""
    ChannelOsdCard(title = displayTitle, logoUrl = meta.logoUrl, modifier = modifier, guide = guide)
}

/** Direct-tune entry OSD: the number as it's typed, on the same surface (position, radius, scrim) the
 *  channel card uses, so a resolved number simply becomes that card. A blinking caret says "still
 *  accepting digits" and the bar along the bottom drains over the auto-submit window, so the wait is
 *  visible instead of mysterious. [error] turns it into the failure readout for the same number. */
@Composable
internal fun ChannelNumberCard(digits: String, modifier: Modifier = Modifier, error: String? = null) {
    // Animations Off: a steady caret, with no infinite transition started (never a 0 ms one).
    val caretAlpha = if (!animationsOn) 1f else {
        val caret = rememberInfiniteTransition(label = "tuneCaret")
        val blink by caret.animateFloat(
            initialValue = 1f, targetValue = 0f,
            animationSpec = infiniteRepeatable(tween(600, easing = LinearEasing), RepeatMode.Reverse),
            label = "tuneCaretAlpha",
        )
        blink
    }
    val countdown = remember { Animatable(0f) }
    // Captured before the draw lambda: a DrawScope is not a composable, so it can't read the theme.
    val accent = hudAccent
    LaunchedEffect(digits, error) {
        if (error != null) { countdown.snapTo(0f); return@LaunchedEffect }
        countdown.snapTo(1f)
        countdown.animateTo(0f, tween(DIRECT_TUNE_TIMEOUT_MS.toInt(), easing = LinearEasing))
    }
    val track = hudInk.copy(alpha = 0.08f)
    Column(
        modifier.widthIn(min = 148.dp, max = 340.dp).playerGlass(14.mpx, PlayerGlassKind.CONTROL)
            // Painted, not laid out: a real bar would fillMaxWidth and stretch the card to its max width.
            .drawWithContent {
                drawContent()
                val barHeight = 3.dp.toPx()
                val top = Offset(0f, size.height - barHeight)
                drawRect(track, topLeft = top, size = Size(size.width, barHeight))
                drawRect(accent, topLeft = top, size = Size(size.width * countdown.value, barHeight))
            }
            .padding(bottom = 3.dp),
    ) {
        Column(Modifier.padding(start = 16.dp, end = 20.dp, top = 12.dp, bottom = 12.dp)) {
            Text(
                stringResource(R.string.player_channel_label),
                style = tv.own.owntv.ui.theme.stageText(20, 500), color = accent, fontWeight = FontWeight.Bold,
                letterSpacing = 2.sp,
            )
            Row(verticalAlignment = Alignment.Bottom) {
                Text(
                    digits,
                    style = tv.own.owntv.ui.theme.stageText(43, 400), color = hudInk, fontWeight = FontWeight.Bold,
                    letterSpacing = 3.sp,
                )
                if (error == null) {
                    Box(
                        Modifier.padding(start = 4.dp, bottom = 4.dp).width(3.dp).height(22.dp)
                            .clip(RoundedCornerShape(2.dp)).background(accent.copy(alpha = caretAlpha)),
                    )
                }
            }
            error?.let {
                Text(it, style = tv.own.owntv.ui.theme.stageText(22, 700), color = Color(0xFFFF8A80), maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

// ---------------- Center transport ----------------

/** Keep the transport centered unless the measured Now Playing dock would cover it. */
@Composable
internal fun PlayerHudControlLayout(transport: @Composable () -> Unit, dock: @Composable () -> Unit) {
    val clearance = 16.mpx
    Layout(
        modifier = Modifier.fillMaxSize(),
        content = {
            Box { transport() }
            Box { dock() }
        },
    ) { (transportSlot, dockSlot), constraints ->
        val width = constraints.maxWidth
        val height = constraints.maxHeight
        val loose = constraints.copy(minWidth = 0, minHeight = 0)
        val controls = transportSlot.measure(loose)
        val gap = clearance.roundToPx().coerceAtMost(height - controls.height)
        val panel = dockSlot.measure(loose.copy(maxHeight = height - controls.height - gap))
        val panelTop = height - panel.height
        layout(width, height) {
            controls.placeRelative((width - controls.width) / 2, playerHudTransportTop(height, controls.height, panelTop, gap))
            panel.placeRelative(0, panelTop)
        }
    }
}

internal fun playerHudTransportTop(height: Int, transportHeight: Int, panelTop: Int, gap: Int): Int =
    minOf((height - transportHeight) / 2, panelTop - gap - transportHeight).coerceAtLeast(0)

@Composable
internal fun CenterControls(
    player: PlaybackEngine, nav: NavState, isPlaying: Boolean, isLive: Boolean,
    onRewindLive: (() -> Unit)?, onForwardLive: (() -> Unit)?, timeshiftOffset: () -> Int?,
    playFocus: FocusRequester, volumeFocus: FocusRequester, modifier: Modifier = Modifier,
    loading: Boolean = false,
) {
    val seekStep by player.seekStepMs.collectAsStateWithLifecycle() // Settings -> Seek step
    val rewindMode = onRewindLive != null // this is a catch-up-capable Live channel
    // Read here, not in the HUD root: it ticks every second while rewound.
    val timeshiftOffsetSec = timeshiftOffset()
    val timeshifting = timeshiftOffsetSec != null
    val pauseLabel = stringResource(if (isPlaying) R.string.home_trending_pause else R.string.content_play)
    val loadingLabel = stringResource(R.string.native_playback_connecting)
    Column(modifier = modifier, horizontalAlignment = Alignment.CenterHorizontally) {
        if (timeshifting) {
            // Counts down as the archive catches up to the live edge; grows if you pause.
            Text(
                if (timeshiftOffsetSec <= 1) stringResource(R.string.player_at_live_edge) else stringResource(R.string.player_behind_live, mmss(timeshiftOffsetSec)),
                style = tv.own.owntv.ui.theme.stageText(25, 600),
                color = hudAccent,
            )
            Spacer(Modifier.height(12.mpx))
        }
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(20.mpx),
        ) {
            if (nav.hasPrev) {
                CircleButton(OwnTVIcon.SKIP_PREVIOUS, size = 64.mpx, contentDescription = stringResource(R.string.player_previous_channel)) { player.previous() }
            }
            when {
                rewindMode -> CircleButton(OwnTVIcon.REWIND, size = 64.mpx, contentDescription = stringResource(R.string.settings_remote_button_rewind)) { onRewindLive() } // step back into the archive
                !isLive -> CircleButton(OwnTVIcon.REWIND, size = 64.mpx, contentDescription = stringResource(R.string.settings_remote_button_rewind)) { player.seekBy(-seekStep) }
            }
            // The Final Player's pause/play core inside its Liquid Glass halo. The halo is decorative;
            // the accent core is the focusable primary control, so D-pad focus still lands where it did.
            Box(
                Modifier.size(176.mpx).playerGlass(88.mpx, PlayerGlassKind.CONTROL),
                contentAlignment = Alignment.Center,
            ) {
                tv.own.owntv.ui.stage.StageSurface(
                    onClick = { if (!loading) player.togglePlayPause() },
                    radius = 56.mpx,
                    modifier = Modifier
                        .size(112.mpx)
                        .focusRequester(playFocus)
                        .focusProperties { down = volumeFocus }
                        .semantics {
                            contentDescription = if (loading) loadingLabel else pauseLabel
                            if (loading) disabled()
                        },
                    focusStyle = tv.own.owntv.ui.stage.StageFocus.FILLED,
                    idle = Modifier.background(hudAccent, CircleShape),
                    accent = hudFocus(ring = hudInk),
                    contentAlignment = Alignment.Center,
                ) { focused ->
                    if (loading) {
                        tv.own.owntv.ui.components.OwnTVSpinner(
                            sizeDp = 36,
                            color = hudOnAccent,
                        )
                    } else {
                        OwnTVIcon(
                            if (isPlaying) OwnTVIcon.PAUSE else OwnTVIcon.PLAY,
                            tint = hudOnAccent,
                            filled = true,
                            modifier = Modifier.size(48.mpx),
                        )
                    }
                }
            }
            when {
                rewindMode && timeshifting -> CircleButton(OwnTVIcon.FORWARD, size = 64.mpx, contentDescription = stringResource(R.string.player_skip_forward)) { onForwardLive?.invoke() } // toward live
                !isLive && !rewindMode -> CircleButton(OwnTVIcon.FORWARD, size = 64.mpx, contentDescription = stringResource(R.string.player_skip_forward)) { player.seekBy(seekStep) }
            }
            // "Go to live" is no longer a transport button: it is the Go Live pill at the head of the
            // dock's left cluster, beside the timeline it acts on.
            if (nav.hasNext) {
                CircleButton(OwnTVIcon.SKIP_NEXT, size = 64.mpx, contentDescription = stringResource(R.string.player_next_channel_in_list)) { player.next() }
            }
        }
    }
}

// ---------------- Bottom bar ----------------

@Composable
internal fun BottomBar(
    player: PlaybackEngine, isLive: Boolean, position: () -> Long, duration: Long,
    volume: Int, audioCount: Int, subCount: Int, zoomMode: ZoomMode, speedLabel: String,
    onScrubLive: ((Int) -> Unit)?, timeshiftOffset: () -> Int?, onGoToLive: (() -> Unit)?, onOpenJumpBack: (() -> Unit)?,
    modifier: Modifier = Modifier,
    // The catch-up button opens the channel's archive page rather than the "Go back to…" list, and says so.
    jumpBackIsArchive: Boolean = false,
    liveProgrammes: List<LiveProgramme> = emptyList(),
    liveGaps: () -> List<LongRange> = { emptyList() },
    compatMode: Boolean?, onToggleCompatMode: (() -> Unit)?,
    vodOnExo: Boolean?, onToggleVodEngine: (() -> Unit)?,
    onInfo: (() -> Unit)? = null, infoOn: Boolean = false, onReport: (() -> Unit)? = null,
    favorite: Boolean = false, onToggleFavorite: (() -> Unit)? = null,
    onPreviousChannel: (() -> Unit)? = null,
    onOtherChannels: (() -> Unit)? = null, otherChannelsCount: Int = 0,
    hasSources: Boolean = false,
    onOpenDialog: (HudDialog) -> Unit, onPip: (() -> Unit)?, onAudioMode: (() -> Unit)?,
    nativeControlsLimited: Boolean = false,
    onMultiview: (() -> Unit)? = null, onRecordThis: (() -> Unit)? = null, recordingThis: Boolean = false,
    /** Given to whichever timeline is drawn, so Left/Right with the controls hidden can land on it. */
    seekFocus: FocusRequester? = null,
    playFocus: FocusRequester,
    volumeFocus: FocusRequester,
    recentsFocus: FocusRequester,
    /** Live only: the Final Player's programme header from the guide, already laid out by the shell. */
    guideHeader: (@Composable () -> Unit)? = null,
    /** Live only: profile/source-eligible recently played channels, drawn as the panel's card grid. */
    recentChannels: List<ChannelEntity> = emptyList(),
    onSelectRecentChannel: ((ChannelEntity) -> Unit)? = null,
    onBack: () -> Unit,
) {
    // Changes only while rewound into the archive. The film position is read lower still, by
    // [VodTimeline], so the tool buttons do not redraw every second.
    val timeshiftOffsetSec = timeshiftOffset()
    val hasRecents = recentChannels.isNotEmpty() && onSelectRecentChannel != null
    // Only whether one runs: the countdown itself ticks every second, and this bar must not.
    val sleepLeft = org.koin.compose.koinInject<SleepTimer>().remainingMs.collectAsStateWithLifecycle()
    val sleepRunning by androidx.compose.runtime.remember { androidx.compose.runtime.derivedStateOf { sleepLeft.value != null } }
    // The Final Player's Now Playing panel: Liquid Glass rising from the bottom edge, with the
    // programme header, the instrument, the tools and the recent channels in one surface. The panel
    // glass reacts to Settings › Glass/Blur in composition; nothing here restarts playback.
    Column(
        modifier = modifier
            .fillMaxWidth()
            .playerGlass(18.mpx, PlayerGlassKind.PANEL, topOnly = true)
            .padding(start = 44.mpx, end = 44.mpx, top = 22.mpx, bottom = 24.mpx),
    ) {
        if (guideHeader != null) {
            // Only the programme header gets a small contrast wash. The panel material,
            // transport and video stay unchanged, even with Blur Strength set to zero.
            val wash = hudShade(NOW_PLAYING_HEADER_WASH_ALPHA)
            Box(Modifier.fillMaxWidth().drawBehind {
                val inset = 6.mpx.toPx()
                drawRoundRect(
                    color = wash,
                    topLeft = Offset(-inset, -inset),
                    size = Size(size.width + 2 * inset, size.height + 2 * inset),
                    cornerRadius = CornerRadius(inset),
                )
            }) { guideHeader() }
            Spacer(Modifier.height(16.mpx))
        }
        // Band A — the instrument. The times are the bar's own end caps now; the separate time row is
        // gone, and on live the right cap is the state badge instead of a clock.
        when {
            // Catch-up live channel → a scrubbable live timeline (last LIVE_WINDOW up to the live edge).
            onScrubLive != null -> {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.weight(1f)) {
                        // The live edge is now; the offset says how far behind it the picture is.
                        LiveTimelineBar(
                            offsetSec = timeshiftOffsetSec ?: 0,
                            programmes = liveProgrammes,
                            liveEdgeMs = System.currentTimeMillis(),
                            onScrub = onScrubLive,
                            focusRequester = seekFocus,
                            gaps = liveGaps,
                        )
                    }
                    if (timeshiftOffsetSec != null && timeshiftOffsetSec > 1) {
                        Spacer(Modifier.width(12.dp))
                        BehindLiveBadge(timeshiftOffsetSec)
                    }
                }
                Spacer(Modifier.height(10.dp))
            }
            !isLive && duration > 0 -> {
                VodTimeline(player, position, duration, seekFocus)
                Spacer(Modifier.height(10.dp))
            }
        }
        Box(Modifier.fillMaxWidth().height(1.mpx).background(hudInk.copy(alpha = 0.14f)))
        Spacer(Modifier.height(12.mpx))
        // Band B — the tools. Each cluster hugs its own screen edge and the gap between them is the
        // slack a focused button expands into, so growth is always toward the centre: the left cluster
        // pushes only the buttons to its right, the right cluster only those to its left. Walk either
        // cluster outward-in and nothing you have already passed ever moves.
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().focusGroup()) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                // The ORDER comes from core's canonical list, not from the order these lines
                // happen to be written in. Each control keeps its own composable and its own
                // condition; only the sequence is shared, which is what makes this bar and the
                // phone's read alike. The `when` is exhaustive, so a control added to the shared
                // list cannot be silently missing here.
                PlayerControl.clusterFor(tv = true, cluster = ControlCluster.MEDIA)
                    .filterNot { nativeControlsLimited && it in setOf(PlayerControl.AUDIO, PlayerControl.SUBTITLES) }
                    .forEach { control ->
                    when (control) {
                        // Go Live leads the media cluster, but only while there is actually a live
                        // edge to go back to: at the edge it is absent and the tools sit flush left,
                        // and falling behind inserts it and pushes them right. onGoToLive alone is
                        // non-null on every tuned live channel, so onScrubLive is what says the
                        // channel has an archive at all.
                        PlayerControl.GO_LIVE -> if (onGoToLive != null && onScrubLive != null) {
                            GoLivePill(enabled = (timeshiftOffsetSec ?: 0) > 1) { onGoToLive() }
                        }
                        PlayerControl.VOLUME ->
                            CtrlButton(
                                volumeIcon(volume),
                                label = stringResource(R.string.player_tool_volume),
                                modifier = Modifier.focusRequester(volumeFocus).focusProperties {
                                    up = playFocus
                                    if (hasRecents) down = recentsFocus
                                },
                            ) { onOpenDialog(HudDialog.VOLUME) }
                        PlayerControl.SPEED ->
                            SpeedButton(label = speedLabel, active = speedLabel != stringResource(R.string.player_speed_normal_short), toolLabel = stringResource(R.string.player_tool_speed)) { onOpenDialog(HudDialog.SPEED) }
                        PlayerControl.SUBTITLES ->
                            CtrlButton(OwnTVIcon.SUBTITLE, badge = subCount.takeIf { it > 0 }, label = stringResource(R.string.player_tool_subtitles)) { onOpenDialog(HudDialog.SUBS) }
                        PlayerControl.AUDIO ->
                            CtrlButton(OwnTVIcon.AUDIO, badge = audioCount.takeIf { it > 1 }, label = stringResource(R.string.player_tool_audio)) { onOpenDialog(HudDialog.AUDIO) }
                        // Favorite the current channel/movie/series without leaving the stream (coral
                        // heart = on, the same colour the marker has on posters and in browse rows).
                        PlayerControl.FAVOURITE -> if (onToggleFavorite != null) {
                            CtrlButton(OwnTVIcon.FAVORITE, active = favorite, activeTint = OwnTVTheme.colors.favorite, label = stringResource(R.string.player_tool_favorite)) { onToggleFavorite() }
                        }
                        // "Go back to…" — jump straight to a time in this channel's archive. Only on
                        // catch-up channels. CATCHUP (a TV with a replay loop): REWIND is already the
                        // transport button beside it, and a plain clock would not say which of the
                        // two time controls this is.
                        PlayerControl.CATCH_UP -> if (onOpenJumpBack != null) {
                            CtrlButton(OwnTVIcon.CATCHUP, label = stringResource(if (jumpBackIsArchive) R.string.content_channel_archive else R.string.player_tool_catchup)) { onOpenJumpBack() }
                        }
                        // Back to the channel watched before; present only once there is one.
                        PlayerControl.PREVIOUS_CHANNEL -> if (onPreviousChannel != null) {
                            CtrlButton(OwnTVIcon.HISTORY, label = stringResource(R.string.player_previous_channel)) { onPreviousChannel() }
                        }
                        // Sports Hub: only for a channel started from a match.
                        PlayerControl.OTHER_CHANNELS -> if (onOtherChannels != null) {
                            CtrlButton(OwnTVIcon.LIST, label = stringResource(R.string.sports_other_channels_count, otherChannelsCount)) { onOtherChannels() }
                        }
                        // Not shown on the TV: Back from the player already returns to the match page.
                        PlayerControl.MATCH -> Unit
                        // The same channel in another quality, category or playlist. Live only; the
                        // list is read when it opens.
                        PlayerControl.SOURCES -> if (hasSources) {
                            CtrlButton(OwnTVIcon.PLAYLIST, label = stringResource(R.string.player_tool_sources)) { onOpenDialog(HudDialog.SOURCES) }
                        }
                        // Belongs to the tools cluster; `clusterFor` never hands them to this loop.
                        PlayerControl.BRIGHTNESS, PlayerControl.CHANNEL_LIST, PlayerControl.ENGINE,
                        PlayerControl.ASPECT, PlayerControl.QUALITY, PlayerControl.MINI_PLAYER, PlayerControl.AUDIO_ONLY,
                        PlayerControl.MULTIVIEW, PlayerControl.RECORD, PlayerControl.SLEEP_TIMER,
                        PlayerControl.INFO, PlayerControl.REPORT,
                        -> Unit
                    }
                }
            }
            Spacer(Modifier.weight(1f))
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                // The ORDER is core's, exactly as in the media cluster above. Each control
                // keeps its own composable and condition; only the sequence is shared.
                PlayerControl.clusterFor(tv = true, cluster = ControlCluster.TOOLS)
                    .filterNot { nativeControlsLimited && it == PlayerControl.ASPECT }
                    .forEach { control ->
                    when (control) {
                        PlayerControl.ENGINE -> {
                            // Live "compatibility mode" (Live TV + channels opened from the Guide):
                            // pin this channel to mpv. The pill shows the active engine and flips on
                            // click (teal while pinned to mpv).
                            if (onToggleCompatMode != null) {
                                EngineToggle(label = stringResource(if (compatMode == true) R.string.player_engine_mpv else R.string.player_engine_exo), active = compatMode == true, toolLabel = stringResource(R.string.player_tool_engine)) { onToggleCompatMode() }
                            }
                            // VOD engine toggle (Movies/Series): flip THIS movie/episode between mpv
                            // and ExoPlayer. The pill shows the active engine (teal while ExoPlayer
                            // owns playback).
                            if (onToggleVodEngine != null) {
                                EngineToggle(label = stringResource(if (vodOnExo == true) R.string.player_engine_exo else R.string.player_engine_mpv), active = vodOnExo == true, toolLabel = stringResource(R.string.player_tool_engine)) { onToggleVodEngine() }
                            }
                        }
                        // Aspect/zoom works in every mode now — direct mode resizes the surface view
                        // itself (see MpvVideoSurface), GL mode scales internally.
                        // A press steps to the next mode (named beside the label, so each press shows
                        // where it landed); OK held opens the whole list.
                        PlayerControl.ASPECT ->
                            CtrlButton(
                                OwnTVIcon.ASPECT,
                                active = zoomMode != ZoomMode.FIT,
                                label = stringResource(R.string.player_tool_aspect),
                                value = stringResource(zoomMode.labelRes),
                                onLongClick = { onOpenDialog(HudDialog.ZOOM) },
                            ) { player.setZoomModeByUser(ZoomMode.entries[(zoomMode.ordinal + 1) % ZoomMode.entries.size]) }
                        // Only when this stream offers several; tinted while a pick overrides Auto.
                        PlayerControl.QUALITY -> {
                            val qualities by player.videoQualities.collectAsStateWithLifecycle()
                            val pick by player.videoQualityPick.collectAsStateWithLifecycle()
                            if (qualities.isNotEmpty()) {
                                CtrlButton(OwnTVIcon.VIDEO, active = pick != null, label = stringResource(R.string.player_tool_quality)) { onOpenDialog(HudDialog.QUALITY) }
                            }
                        }
                        PlayerControl.MINI_PLAYER -> if (onPip != null) {
                            CtrlButton(OwnTVIcon.PIP, label = stringResource(R.string.player_tool_mini)) { onPip() }
                        }
                        PlayerControl.AUDIO_ONLY -> if (onAudioMode != null) {
                            CtrlButton(OwnTVIcon.HEADPHONES, label = stringResource(R.string.player_tool_audio_only)) { onAudioMode() }
                        }
                        // Live only, and only once the user has switched Multiview on: four tiles
                        // from the channel already playing. Next to the mini-player button, which is
                        // its nearest relative.
                        PlayerControl.MULTIVIEW -> if (onMultiview != null) {
                            CtrlButton(OwnTVIcon.LIST_GRID, label = stringResource(R.string.multiview_button)) { onMultiview() }
                        }
                        // Record what is already on screen. Present only when the setting is on, so
                        // it never needs to explain itself here — the trade-off was accepted when it
                        // was enabled. Tinted while running, and the label flips, because
                        // "Record" on a button that is already recording is the kind of thing that
                        // loses an hour of somebody's evening.
                        PlayerControl.RECORD -> if (onRecordThis != null) {
                            CtrlButton(
                                OwnTVIcon.LIVE_TV,
                                active = recordingThis,
                                activeTint = androidx.compose.ui.graphics.Color(0xFFEF4444),
                                label = stringResource(
                                    if (recordingThis) R.string.recording_stop else R.string.recording_record,
                                ),
                            ) { onRecordThis() }
                        }
                        // Stop after a while; tinted while a countdown is running.
                        PlayerControl.SLEEP_TIMER ->
                            CtrlButton(OwnTVIcon.BEDTIME, active = sleepRunning, label = stringResource(R.string.player_sleep_timer)) { onOpenDialog(HudDialog.SLEEP_TIMER) }
                        // Stream technical info (codec/res/HDR/bitrate/decoder/audio/buffer) —
                        // toggles the overlay. Parked at the far right, where the redundant
                        // exit-fullscreen button used to sit (Back already leaves the player, so
                        // that button never did anything the remote couldn't).
                        PlayerControl.INFO -> if (onInfo != null) {
                            CtrlButton(OwnTVIcon.INFO, active = infoOn, label = stringResource(R.string.player_tool_info)) { onInfo() }
                        }
                        // "Report this stream": copies the readout the user is looking at into the
                        // playback log, so a "this channel judders" complaint carries the
                        // codec/decoder/bitrate that caused it. Only offered while the info overlay
                        // is open — there is nothing to report otherwise, and the bar stays as short
                        // as it was for everyone who never needs this. That is the rule on both
                        // apps.
                        PlayerControl.REPORT -> if (infoOn && onReport != null) {
                            CtrlButton(OwnTVIcon.SHARE, label = stringResource(R.string.player_tool_report)) { onReport() }
                        }
                        // Belongs to the media cluster; `clusterFor` never hands them to this loop.
                        PlayerControl.GO_LIVE, PlayerControl.VOLUME, PlayerControl.BRIGHTNESS,
                        PlayerControl.SPEED, PlayerControl.SUBTITLES, PlayerControl.AUDIO,
                        PlayerControl.FAVOURITE, PlayerControl.CATCH_UP, PlayerControl.PREVIOUS_CHANNEL,
                        PlayerControl.OTHER_CHANNELS, PlayerControl.MATCH, PlayerControl.SOURCES, PlayerControl.CHANNEL_LIST,
                        -> Unit
                    }
                }
            }
        }
        if (hasRecents && onSelectRecentChannel != null) {
            Spacer(Modifier.height(18.mpx))
            RecentLiveChannelStrip(
                channels = recentChannels,
                onSelect = onSelectRecentChannel,
                firstFocus = recentsFocus,
                returnFocus = volumeFocus,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

private fun volumeIcon(volume: Int): OwnTVIcon = when {
    volume == 0 -> OwnTVIcon.VOLUME_MUTE
    volume < 50 -> OwnTVIcon.VOLUME_LOW
    else -> OwnTVIcon.VOLUME_HIGH
}

/** A film's seek bar and its two time caps — the only part of the dock that needs the position, so the
 *  only part that recomposes as it ticks. */
@Composable
private fun VodTimeline(player: PlaybackEngine, position: () -> Long, duration: Long, seekFocus: FocusRequester?) {
    val seekStep by player.seekStepMs.collectAsStateWithLifecycle() // Settings -> Seek step
    val buffered by player.bufferedMs.collectAsStateWithLifecycle()
    val pos = position()
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        TimeCap(formatTime(pos), Alignment.Start)
        Spacer(Modifier.width(12.dp))
        Box(Modifier.weight(1f)) {
            SeekBar(positionMs = pos, durationMs = duration, bufferedMs = buffered, stepMs = seekStep, onSeek = { player.seekBy(it) }, focusRequester = seekFocus)
        }
        Spacer(Modifier.width(12.dp))
        TimeCap(stringResource(R.string.player_time_remaining, formatTime((duration - pos).coerceAtLeast(0))), Alignment.End)
    }
}

/** Next-episode countdown card: "Next episode in Ns" + title, with Play now / Cancel. Play now advances
 *  immediately; Cancel suppresses the automatic advance for the current item. [seconds] is read inside,
 *  so the countdown redraws this card rather than the whole HUD. */
@Composable
internal fun NextEpisodeCard(
    seconds: () -> Int,
    title: String,
    playFocus: FocusRequester,
    onPlayNow: () -> Unit,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .widthIn(max = 360.dp)
            .clip(RoundedCornerShape(16.dp))
            .background(hudShade(0.82f))
            .padding(horizontal = 18.dp, vertical = 14.dp),
    ) {
        Text(
            stringResource(R.string.player_next_episode, seconds()),
            style = tv.own.owntv.ui.theme.stageText(25, 600),
            color = hudAccent,
            fontWeight = FontWeight.Bold,
        )
        Spacer(Modifier.height(4.dp))
        Text(
            title,
            style = tv.own.owntv.ui.theme.stageText(25, 500),
            color = hudInk,
            maxLines = 1,
            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
        )
        Spacer(Modifier.height(12.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            tv.own.owntv.ui.stage.StageButton(
                stringResource(R.string.player_play_now),
                onClick = onPlayNow,
                modifier = Modifier.focusRequester(playFocus),
                icon = OwnTVIcon.PLAY,
                tinted = true,
            )
            tv.own.owntv.ui.stage.StageButton(
                stringResource(R.string.common_cancel),
                onClick = onCancel,
                icon = OwnTVIcon.CLOSE,
            )
        }
    }
}
