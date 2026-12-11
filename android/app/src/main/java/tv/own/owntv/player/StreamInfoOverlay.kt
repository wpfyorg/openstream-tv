package tv.own.owntv.player

import tv.own.owntv.ui.theme.hudShade
import tv.own.owntv.ui.theme.hudInk
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.key.key
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.tv.material3.Text
import tv.own.owntv.R

/**
 * Non-interactive technical readout for the current stream (codec, resolution, HDR, bitrate, decoder, audio,
 * buffer, source). Reads [PlaybackEngine.streamInfo] live — re-polled once a second so bitrate/buffer update
 * — and works on whichever engine is playing (mpv or ExoPlayer). Toggled from the player's info button.
 */
/**
 * The info button's "stats for nerds" sheet: the same live readout as [StreamInfoOverlay], but in a
 * modal window so it is drawn above the video surface on every device, and dismissible with Back.
 */
@Composable
fun StreamInfoDialog(player: PlaybackEngine, onDismiss: () -> Unit, onReport: (() -> Unit)? = null) {
    var engineRows by remember { mutableStateOf(emptyList<StreamInfoRow>()) }
    LaunchedEffect(player) {
        PlayerHeartbeat.beat.collect { engineRows = player.streamInfo() }
    }
    val res = LocalResources.current
    // ExoPlayer does not implement streamInfo(), so the dialog reads the engine's public state itself
    // instead of showing an empty panel.
    val engineChip by player.engineChip.collectAsStateWithLifecycle()
    val streamChips by player.streamChips.collectAsStateWithLifecycle()
    val videoRes by player.videoRes.collectAsStateWithLifecycle()
    val buffering by player.buffering.collectAsStateWithLifecycle()
    val playing by player.isPlaying.collectAsStateWithLifecycle()
    val meta by player.currentMeta.collectAsStateWithLifecycle()
    val errorInfo by player.errorInfo.collectAsStateWithLifecycle()
    val audioCount by player.audioCount.collectAsStateWithLifecycle()
    val subCount by player.subCount.collectAsStateWithLifecycle()
    val volume by player.volume.collectAsStateWithLifecycle()
    val stalledSince by player.stalledSinceMs.collectAsStateWithLifecycle()
    val providerBackOff by player.providerBackOff.collectAsStateWithLifecycle()
    val fallback = buildList {
        add(stringResource(R.string.player_stats_engine) to engineChip)
        add(
            stringResource(R.string.player_stats_state) to when {
                !playing && buffering -> stringResource(R.string.player_stats_buffering)
                playing -> stringResource(R.string.player_stats_playing)
                else -> stringResource(R.string.player_stats_paused)
            },
        )
        videoRes?.takeIf { it.isNotBlank() }?.let { add(stringResource(R.string.player_stats_resolution) to it) }
        streamChips.takeIf { it.isNotEmpty() }?.let {
            add(
                stringResource(R.string.player_stats_stream) to
                    it.joinToString(stringResource(R.string.player_stats_separator)),
            )
        }
        streamChips.firstOrNull { it.contains("fps", ignoreCase = true) }?.let {
            add(stringResource(R.string.player_stats_fps) to it)
        }
        streamChips.firstOrNull {
            it.contains("hdr", ignoreCase = true) || it.contains("dolby", ignoreCase = true)
        }?.let { add(stringResource(R.string.player_stats_dynamic_range) to it) }
        streamChips.firstOrNull { it.contains("mbps", ignoreCase = true) }?.let {
            add(stringResource(R.string.player_stats_bitrate) to it)
        }
        add(
            stringResource(R.string.player_stats_health) to when {
                errorInfo != null -> stringResource(R.string.player_stats_health_error)
                !playing && buffering -> stringResource(R.string.player_stats_health_buffering)
                providerBackOff != null -> stringResource(R.string.player_stats_health_reconnecting)
                (stalledSince ?: 0L) > 0L -> stringResource(R.string.player_stats_health_stalled)
                else -> stringResource(R.string.player_stats_health_healthy)
            },
        )
        meta.title?.takeIf { it.isNotBlank() }?.let { add(stringResource(R.string.player_stats_title) to it) }
        add(stringResource(R.string.player_stats_audio_tracks) to audioCount.toString())
        add(stringResource(R.string.player_stats_subtitle_tracks) to subCount.toString())
        add(stringResource(R.string.player_stats_volume) to stringResource(R.string.player_stats_volume_value, volume))
        errorInfo?.let { info ->
            (info.raw ?: info.reason?.toString())?.takeIf { it.isNotBlank() }?.let { add(stringResource(R.string.player_stats_error) to it) }
        }
        add(
            stringResource(R.string.player_stats_device) to stringResource(
                R.string.player_stats_device_value,
                android.os.Build.MANUFACTURER,
                android.os.Build.MODEL,
            ),
        )
        add(
            stringResource(R.string.player_stats_android) to stringResource(
                R.string.player_stats_android_value,
                android.os.Build.VERSION.RELEASE,
                android.os.Build.SUPPORTED_ABIS.firstOrNull().orEmpty(),
            ),
        )
        add(
            stringResource(R.string.player_stats_app) to stringResource(
                R.string.player_stats_app_value,
                tv.own.owntv.BuildConfig.VERSION_NAME,
                tv.own.owntv.BuildConfig.VERSION_CODE,
            ),
        )
    }
    tv.own.owntv.ui.components.OwnTVPopup(onDismissRequest = onDismiss) {
        Box(Modifier.fillMaxSize(), contentAlignment = androidx.compose.ui.Alignment.Center) {
            Column(
                Modifier
                    .widthIn(min = 380.dp, max = 720.dp)
                    .clip(RoundedCornerShape(18.dp))
                    .background(hudShade(0.96f))
                    .border(1.dp, hudInk.copy(alpha = 0.16f), RoundedCornerShape(18.dp))
                    .padding(horizontal = 28.dp, vertical = 24.dp),
            ) {
                Text(
                    stringResource(R.string.player_stream_info),
                    style = tv.own.owntv.ui.theme.stageText(30, 700),
                    color = tv.own.owntv.ui.theme.stageAccent.accent,
                    fontWeight = FontWeight.Bold,
                )
                Spacer(Modifier.width(2.dp))
                val rowsFocus = remember { androidx.compose.ui.focus.FocusRequester() }
                LaunchedEffect(Unit) { runCatching { rowsFocus.requestFocus() } }
                val rowsScroll = rememberScrollState()
                Column(
                    Modifier
                        .heightIn(max = 520.dp)
                        .verticalScroll(rowsScroll)
                        .focusRequester(rowsFocus)
                        .focusable()
                        .onPreviewKeyEvent { key ->
                            if (key.type != androidx.compose.ui.input.key.KeyEventType.KeyDown) {
                                false
                            } else when (key.key) {
                                androidx.compose.ui.input.key.Key.DirectionUp ->
                                    if (rowsScroll.canScrollBackward) {
                                        rowsScroll.dispatchRawDelta(-96f); true
                                    } else false
                                androidx.compose.ui.input.key.Key.DirectionDown ->
                                    if (rowsScroll.canScrollForward) {
                                        rowsScroll.dispatchRawDelta(96f); true
                                    } else false
                                else -> false
                            }
                        },
                ) {
                if (engineRows.isEmpty()) {
                    fallback.filter { it.second.orEmpty().isNotBlank() }.forEach { (label, value) ->
                        Row(modifier = Modifier.fillMaxWidth().padding(top = 7.dp)) {
                            Text(
                                label,
                                style = tv.own.owntv.ui.theme.stageText(22, 400),
                                color = tv.own.owntv.ui.theme.StageColors.Muted,
                                modifier = Modifier.weight(0.38f),
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                value.orEmpty(),
                                style = tv.own.owntv.ui.theme.stageText(22, 400),
                                color = hudInk,
                                fontFamily = FontFamily.Monospace,
                                modifier = Modifier.weight(0.62f),
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
                engineRows.forEach { row ->
                    Row(modifier = Modifier.fillMaxWidth().padding(top = 7.dp)) {
                        Text(
                            stringResource(row.label.titleRes),
                            style = tv.own.owntv.ui.theme.stageText(22, 400),
                            color = tv.own.owntv.ui.theme.StageColors.Muted,
                            modifier = Modifier.weight(0.38f),
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            row.value.displayText(res),
                            style = tv.own.owntv.ui.theme.stageText(22, 400),
                            color = hudInk,
                            fontFamily = FontFamily.Monospace,
                            modifier = Modifier.weight(0.62f),
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                }
                onReport?.let { report ->
                    tv.own.owntv.ui.stage.StageButton(
                        text = stringResource(R.string.player_tool_report),
                        onClick = report,
                        modifier = Modifier.padding(top = 16.dp),
                    )
                }
                Text(
                    stringResource(R.string.player_stream_info_dismiss),
                    style = tv.own.owntv.ui.theme.stageText(18, 500),
                    color = tv.own.owntv.ui.theme.StageColors.Muted,
                    modifier = Modifier.padding(top = 18.dp),
                )
            }
        }
    }
}

@Composable
fun StreamInfoOverlay(player: PlaybackEngine, modifier: Modifier = Modifier) {
    // Starts empty and is filled by the effect below: the mpv read now happens on the player's own
    // executor, so there is nothing to read synchronously during composition.
    var rows by remember { mutableStateOf(emptyList<StreamInfoRow>()) }
    // Re-read on the player's shared cosmetic beat rather than a timer of its own, so having the overlay
    // up alongside the position readout costs one wake-up rather than two (see [PlayerHeartbeat]).
    LaunchedEffect(player) {
        PlayerHeartbeat.beat.collect { rows = player.streamInfo() }
    }
    if (rows.isEmpty()) return
    val res = LocalResources.current

    Column(
        modifier = modifier
            .widthIn(min = 300.dp, max = 460.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(hudShade(0.78f))
            .padding(horizontal = 16.dp, vertical = 12.dp),
    ) {
        Text(
            stringResource(R.string.player_stream_info),
            style = tv.own.owntv.ui.theme.stageText(22, 700),
            color = tv.own.owntv.ui.theme.stageAccent.accent,
            fontWeight = FontWeight.Bold,
        )
        Spacer(Modifier.width(2.dp))
        rows.forEach { row ->
            Row(modifier = Modifier.fillMaxWidth().padding(top = 5.dp)) {
                Text(
                    stringResource(row.label.titleRes),
                    style = tv.own.owntv.ui.theme.stageText(22, 400),
                    color = tv.own.owntv.ui.theme.StageColors.Muted,
                    modifier = Modifier.weight(0.38f),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    row.value.displayText(res),
                    style = tv.own.owntv.ui.theme.stageText(22, 400),
                    color = hudInk,
                    fontFamily = FontFamily.Monospace,
                    modifier = Modifier.weight(0.62f),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}
