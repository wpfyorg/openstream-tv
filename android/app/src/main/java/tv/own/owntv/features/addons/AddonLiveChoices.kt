package tv.own.owntv.features.addons

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.res.stringResource
import tv.own.owntv.R
import tv.own.owntv.ui.components.OwnTVIcon
import tv.own.owntv.ui.components.OwnTVPopup
import tv.own.owntv.ui.stage.StageMenu
import tv.own.owntv.ui.stage.StageMenuHeader
import tv.own.owntv.ui.stage.StageMenuItem
import tv.own.owntv.ui.theme.StageColors
import tv.own.owntv.ui.theme.mpx

@Composable
internal fun AddonLiveChoices(
    name: String,
    sources: List<AddonCombinedSourceChoice>,
    onAuto: () -> Unit,
    onSelect: (AddonCombinedSourceChoice) -> Unit,
    onDismiss: () -> Unit,
) {
    // Profile changes can race an already-open chooser; close access at the UI boundary too.
    if (addonAdultProfileId() == null) return
    OwnTVPopup(onDismissRequest = onDismiss, stageLayout = true) {
        val focus = remember { FocusRequester() }
        LaunchedEffect(focus) { withFrameNanos { }; runCatching { focus.requestFocus() } }
        Box(Modifier.fillMaxSize().background(StageColors.Scrim)) {
            StageMenu(Modifier.align(Alignment.Center).width(530.mpx).heightIn(max = 720.mpx).padding(vertical = 52.mpx)) {
                StageMenuHeader(title = name, subtitle = stringResource(R.string.ost_addons_combined_sources))
                LazyColumn(Modifier.fillMaxSize().heightIn(max = 560.mpx)) {
                    item(key = "auto") {
                        StageMenuItem(
                            text = stringResource(R.string.ost_addons_combined_auto),
                            icon = OwnTVIcon.PLAY,
                            onClick = onAuto,
                            modifier = Modifier.focusRequester(focus),
                        )
                    }
                    items(sources, key = { it.provenance.scopedRequestKey() }) { source ->
                        StageMenuItem(text = source.sourceName, icon = OwnTVIcon.LIVE_TV, onClick = { onSelect(source) })
                    }
                }
            }
        }
    }
}
