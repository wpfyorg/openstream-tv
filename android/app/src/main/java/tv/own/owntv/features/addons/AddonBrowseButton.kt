package tv.own.owntv.features.addons

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import org.koin.compose.koinInject
import tv.own.owntv.R
import tv.own.owntv.core.database.dao.ProfileDao
import tv.own.owntv.core.settings.SettingsRepository
import tv.own.owntv.ui.components.OwnTVIcon
import tv.own.owntv.ui.components.OwnTVPopup
import tv.own.owntv.ui.stage.StageMenuItem
import tv.own.owntv.ui.stage.StageTool
import tv.own.owntv.ui.theme.LocalStagePalette

@Composable
internal fun addonAdultProfileId(): Long? {
    val settings = koinInject<SettingsRepository>()
    val profileDao = koinInject<ProfileDao>()
    val selectedId by settings.activeProfileId.collectAsStateWithLifecycle(initialValue = -1L)
    if (selectedId < 0) return null
    val profileFlow = remember(profileDao, selectedId) { profileDao.observeById(selectedId) }
    val profile by profileFlow.collectAsStateWithLifecycle(initialValue = null)
    // Third-party items have no dependable ratings. Do not expose the shortcut to kids or
    // let a previous profile's browser survive a profile switch.
    val active = profile ?: return null
    return selectedId.takeIf { active.id == it && !active.isKids }
}

/** Browse without switching the current provider, loading a playlist, or changing the guide. */
@Composable
internal fun AddonBrowseButton(section: AddonBrowseSection, onOpen: () -> Unit = {}) {
    val selectedId = addonAdultProfileId() ?: return
    key(selectedId, section) {
        val focus = remember { FocusRequester() }
        var open by remember { mutableStateOf(false) }
        var restoreFocus by remember { mutableStateOf(false) }
        val close = {
            open = false
            restoreFocus = true
        }
        LaunchedEffect(open, restoreFocus) {
            if (restoreFocus && !open) {
                withFrameNanos { }
                runCatching { focus.requestFocus() }
                restoreFocus = false
            }
        }
        StageTool(
            text = stringResource(R.string.ost_addons_title),
            icon = OwnTVIcon.PLAYLIST,
            onClick = { onOpen(); open = true },
            modifier = Modifier.focusRequester(focus),
        )
        if (open) {
            OwnTVPopup(
                onDismissRequest = close,
                dismissOnBackPress = false,
                dismissOnClickOutside = false,
                stageLayout = true,
                stageScaled = false,
            ) {
                Box(Modifier.fillMaxSize().background(LocalStagePalette.current.page)) {
                    SectionAddonsScreen(section, onBack = close, modifier = Modifier.fillMaxSize())
                }
            }
        }
    }
}

/** A virtual source in the native Live TV picker, never a Room or persisted playlist ID. */
@Composable
internal fun AddonLivePlaylistMenuItem(selected: Boolean, onOpen: () -> Unit, onClosePicker: () -> Unit) {
    if (addonAdultProfileId() == null) return
    StageMenuItem(
        text = stringResource(R.string.ost_addons_playlist_title),
        icon = OwnTVIcon.PLAYLIST,
        checked = selected,
        onClick = { onOpen(); onClosePicker() },
    )
}
