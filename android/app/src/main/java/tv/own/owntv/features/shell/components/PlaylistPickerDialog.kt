package tv.own.owntv.features.shell.components

import tv.own.owntv.ui.theme.StageColors
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import tv.own.owntv.ui.theme.mpx
import androidx.compose.foundation.layout.offset
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import tv.own.owntv.R
import tv.own.owntv.features.providers.ProviderRow
import tv.own.owntv.providers.ProviderId
import tv.own.owntv.ui.components.trapAllFocusExit

/**
 * The Stage playlist switcher: the options-menu style, 520 wide under the playlist pill, over
 * the Stage scrim with the pill itself redrawn above it, lit, at [pillBounds]. Rows: "All playlists"
 * with the layers icon, then each playlist with its mark and channel count; a ✓ marks the current one.
 * Under the list, outside its scroll, "Resync now" for the current choice (one playlist, or all).
 */
@Composable
fun StagePlaylistMenu(
    providers: List<ProviderRow>,
    activeProvider: ProviderId?,
    pillLabel: String,
    pillBounds: androidx.compose.ui.geometry.Rect?,
    onSelect: (ProviderId) -> Unit,
    onDismiss: () -> Unit,
) {
    val selectedFocus = remember { FocusRequester() }
    // The active provider takes focus; with none marked active (2+ signed in, no switch yet) the
    // first available row must, or the menu opens with nothing focused on TV.
    val focusTarget = providers.firstOrNull { it.provider == activeProvider } ?: providers.firstOrNull()
    LaunchedEffect(Unit) { runCatching { selectedFocus.requestFocus() } }
    BackHandler { onDismiss() }

    Box(Modifier.fillMaxSize().background(StageColors.Scrim)) {
        if (pillBounds != null) {
            val density = androidx.compose.ui.platform.LocalDensity.current
            with(density) {
                tv.own.owntv.ui.stage.StagePill(
                    text = pillLabel,
                    icon = tv.own.owntv.ui.components.OwnTVIcon.LAYERS,
                    trailingIcon = tv.own.owntv.ui.components.OwnTVIcon.CHEVRON_DOWN,
                    onClick = {},
                    enabled = false,
                    highlighted = true,
                    modifier = Modifier
                        .offset { androidx.compose.ui.unit.IntOffset(pillBounds.left.toInt(), pillBounds.top.toInt()) }
                        .width(pillBounds.width.toDp()),
                )
            }
        }
        tv.own.owntv.ui.stage.StageMenu(
            Modifier
                .align(Alignment.TopEnd)
                .padding(top = 104.mpx, end = 100.mpx, bottom = 24.mpx)
                .width(520.mpx)
                .trapAllFocusExit()
                .focusGroup(),
        ) {
            tv.own.owntv.ui.stage.StageMenuHeader(
                title = stringResource(R.string.ost_providers_title),
                subtitle = stringResource(R.string.ost_provider_picker_subtitle),
            )
            // The list scrolls under a fixed heading: without it the menu ran off the bottom of the screen
            // at about 17 playlists, and the rest could not be reached (#6).
            Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState())) {
                providers.forEach { row ->
                    val current = row.provider == activeProvider
                    tv.own.owntv.ui.stage.StageMenuItem(
                        text = tv.own.owntv.features.providers.providerName(row.provider),
                        checked = current,
                        onClick = { onSelect(row.provider); onDismiss() },
                        modifier = if (row.provider == focusTarget?.provider) Modifier.focusRequester(selectedFocus) else Modifier,
                        leading = { tv.own.owntv.features.providers.ProviderLogo(row.provider, 24.mpx) },
                    )
                }
            }
        }
    }
}
