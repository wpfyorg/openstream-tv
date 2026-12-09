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
 * Playlists › Add a source: native providers, Stremio-compatible add-ons, or manual playlists.
 */
@Composable
fun AddSourceChooserScreen(
    onProviders: () -> Unit,
    onAddons: () -> Unit,
    onManualPlaylist: () -> Unit,
    onTypeFromPairedPhone: (() -> Unit)? = onManualPlaylist,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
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
        val providers = stringResource(R.string.ost_providers_title)
        StageSettingRow(
            icon = OwnTVIcon.LIVE_TV,
            title = providers,
            desc = stringResource(R.string.ost_providers_subtitle),
            value = SettingValue.Opens(null),
            onClick = onProviders,
            help = SettingHelp(providers, stringResource(R.string.ost_providers_subtitle), hints = hints),
        )
        val addons = stringResource(R.string.ost_addons_title)
        val addonsHelp = stringResource(R.string.ost_addons_summary)
        StageSettingRow(
            icon = OwnTVIcon.LIST_GRID,
            title = addons,
            desc = addonsHelp,
            value = SettingValue.Opens(null),
            onClick = onAddons,
            help = SettingHelp(addons, addonsHelp, hints = hints),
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
            StageSettingRow(
                icon = OwnTVIcon.PHONE,
                title = phoneTitle,
                desc = stringResource(R.string.ost_type_from_paired_phone_note),
                value = SettingValue.Opens(null),
                onClick = onTypeFromPairedPhone,
                help = SettingHelp(phoneTitle, stringResource(R.string.ost_type_from_paired_phone_note), hints = hints),
            )
        }
    }
}
