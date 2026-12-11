package tv.own.owntv.features.setup

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.res.stringResource
import tv.own.owntv.R
import tv.own.owntv.features.settings.SettingHelp
import tv.own.owntv.features.settings.SettingValue
import tv.own.owntv.features.settings.StageFullPage
import tv.own.owntv.features.settings.StageSettingRow
import tv.own.owntv.ui.components.OwnTVIcon

/**
 * Playlists › Add a source: **From your phone** (fill the form on another device over the LAN)
 * or **Type it here** (Xtream / M3U / Stalker with the remote), each explained in the panel.
 */
@Composable
fun AddSourceChooserScreen(
    onProviders: () -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    onManualPlaylist: () -> Unit = onProviders,
    onTypeFromPairedPhone: (() -> Unit)? = null,
) {
    val rowsFocus = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { rowsFocus.requestFocus() } }
    val playlists = stringResource(R.string.settings_playlists)
    val hints = listOf(
        stringResource(R.string.common_ok) to stringResource(R.string.settings_key_open),
        stringResource(R.string.common_back) to playlists,
    )
    StageFullPage(
        parents = listOf(playlists),
        title = stringResource(R.string.setup_add_source),
        count = "",
        onBack = onBack,
        modifier = modifier,
        rowsFocus = rowsFocus,
        settingsRoot = false,
    ) {
        // Native providers remain available; manual/local playlist setup is an explicit fallback.
        val providers = stringResource(R.string.ost_providers_title)
        StageSettingRow(
            icon = OwnTVIcon.LIVE_TV,
            title = providers,
            desc = stringResource(R.string.ost_providers_subtitle),
            value = SettingValue.Opens(null),
            onClick = onProviders,
            help = SettingHelp(providers, stringResource(R.string.ost_providers_subtitle), hints = hints),
        )
        val playlistsTitle = stringResource(R.string.ost_add_playlist_title)
        val playlistsHelp = stringResource(R.string.ost_add_playlist_local_import_note)
        StageSettingRow(
            icon = OwnTVIcon.PLAYLIST,
            title = playlistsTitle,
            desc = playlistsHelp,
            value = SettingValue.Opens(null),
            onClick = onManualPlaylist,
            help = SettingHelp(playlistsTitle, playlistsHelp, hints = hints),
        )
        if (onTypeFromPairedPhone != null) {
            val phoneTitle = stringResource(R.string.ost_type_from_paired_phone)
            val phoneHelp = stringResource(R.string.ost_type_from_paired_phone_note)
            StageSettingRow(
                icon = OwnTVIcon.PHONE,
                title = phoneTitle,
                desc = phoneHelp,
                value = SettingValue.Opens(null),
                onClick = onTypeFromPairedPhone,
                help = SettingHelp(phoneTitle, phoneHelp, hints = hints),
            )
        }
    }
}
