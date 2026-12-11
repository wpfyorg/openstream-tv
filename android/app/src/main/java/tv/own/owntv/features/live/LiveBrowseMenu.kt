package tv.own.owntv.features.live

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import tv.own.owntv.R
import tv.own.owntv.ui.components.OwnTVIcon
import tv.own.owntv.ui.components.OwnTVPopup
import tv.own.owntv.ui.stage.StageMenu
import tv.own.owntv.ui.stage.StageMenuHeader
import tv.own.owntv.ui.stage.StageMenuItem
import tv.own.owntv.ui.stage.StageTool
import tv.own.owntv.ui.theme.StageColors
import tv.own.owntv.ui.theme.mpx

/**
 * The browse surface's one compact control. Search, list order, Guide view and source switching
 * used to be a row of six buttons above the channel list; they now live behind this single button,
 * so the top of the list is the group strip (or, on a pinned More list, this button alone).
 */
@Composable
internal fun LiveBrowseMenuButton(onClick: () -> Unit, modifier: Modifier = Modifier) {
    val label = stringResource(R.string.ost_live_browse_menu)
    StageTool(
        text = null,
        icon = OwnTVIcon.MORE,
        onClick = onClick,
        modifier = modifier.semantics { contentDescription = label },
    )
}

/**
 * The compact browse menu keeps search, order, view and sources discoverable. Its optional
 * Add-ons link opens Settings, which owns installation, processing and persisted filters.
 */
@Composable
internal fun LiveBrowseMenu(
    open: Boolean,
    sortLabel: String,
    sortEnabled: Boolean,
    availabilityLabel: String?,
    onAvailability: () -> Unit,
    onSearch: () -> Unit,
    onSort: () -> Unit,
    onGuide: () -> Unit,
    onSources: (() -> Unit)?,
    onCategories: (() -> Unit)?,
    onAddEpg: (() -> Unit)?,
    onOpenAddonSettings: (() -> Unit)?,
    onDismiss: () -> Unit,
) {
    if (!open) return
    OwnTVPopup(onDismissRequest = onDismiss, stageLayout = true) {
        val first = remember { FocusRequester() }
        LaunchedEffect(first) {
            withFrameNanos { }
            runCatching { first.requestFocus() }
        }
        Box(Modifier.fillMaxSize().background(StageColors.Scrim)) {
            StageMenu(Modifier.align(Alignment.Center).width(470.mpx).padding(vertical = 40.mpx)) {
                StageMenuHeader(title = stringResource(R.string.ost_live_browse_menu), subtitle = null)
                StageMenuItem(
                    text = stringResource(R.string.common_search),
                    icon = OwnTVIcon.SEARCH,
                    onClick = onSearch,
                    modifier = Modifier.focusRequester(first),
                )
                StageMenuItem(
                    text = stringResource(R.string.ost_live_sort),
                    icon = OwnTVIcon.SORT,
                    value = sortLabel,
                    enabled = sortEnabled,
                    onClick = onSort,
                )
                StageMenuItem(
                    text = stringResource(R.string.content_live_guide_view),
                    icon = OwnTVIcon.GRID,
                    onClick = onGuide,
                )
                if (availabilityLabel != null) StageMenuItem(text = stringResource(R.string.ost_jio_channel_view), value = availabilityLabel, icon = OwnTVIcon.LIST, onClick = onAvailability)
                if (onSources != null) StageMenuItem(
                    text = stringResource(R.string.ost_live_tv_sources_picker),
                    icon = OwnTVIcon.LAYERS,
                    onClick = onSources,
                )
                if (onCategories != null) StageMenuItem(
                    text = stringResource(R.string.ost_live_all_categories),
                    icon = OwnTVIcon.LIST,
                    onClick = onCategories,
                )
                if (onAddEpg != null) StageMenuItem(
                    text = stringResource(R.string.content_epg_add),
                    icon = OwnTVIcon.EPG,
                    onClick = onAddEpg,
                )
                if (onOpenAddonSettings != null) StageMenuItem(
                    text = stringResource(R.string.ost_addons_title),
                    icon = OwnTVIcon.PLAYLIST,
                    onClick = onOpenAddonSettings,
                )
            }
        }
    }
}
