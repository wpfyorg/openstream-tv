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
import tv.own.owntv.core.database.entity.SourceEntity
import tv.own.owntv.features.addons.AddonLivePlaylistMenuItem
import tv.own.owntv.features.providers.ProviderRow
import tv.own.owntv.features.providers.providerName
import tv.own.owntv.features.sources.SourceInventoryItem
import tv.own.owntv.features.sources.SourceInventoryKind
import tv.own.owntv.features.sources.SourceSelectionRef
import tv.own.owntv.providers.ProviderId
import tv.own.owntv.ui.components.trapAllFocusExit

/**
 * The one source switcher. It replaces the old mutually exclusive provider-only and Room-only
 * menus with the same inventory Settings › Playlists shows: signed-in native providers, the cached
 * add-on channels, each ordinary playlist by its own id, and All playlists.
 */
@Composable
fun StageSourceInventoryMenu(
    items: List<SourceInventoryItem>,
    pillLabel: String,
    pillBounds: androidx.compose.ui.geometry.Rect?,
    onSelect: (SourceSelectionRef) -> Unit,
    onResync: () -> Unit,
    onDismiss: () -> Unit,
) {
    val channelDao = org.koin.compose.koinInject<tv.own.owntv.core.database.dao.ChannelDao>()
    val playlists = remember(items) { items.mapNotNull { it.source } }
    val counts by androidx.compose.runtime.produceState(emptyMap<Long, Int>(), playlists) {
        value = playlists.associate { it.id to runCatching { channelDao.countForSourceOnce(it.id) }.getOrDefault(0) }
    }
    val locale = androidx.compose.ui.platform.LocalConfiguration.current.locales[0]
    val numbers = remember(locale) { java.text.NumberFormat.getIntegerInstance(locale) }
    val selectedFocus = remember { FocusRequester() }
    val focusTarget = items.firstOrNull { it.active } ?: items.firstOrNull()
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
                title = stringResource(R.string.ost_live_tv_sources_picker),
                subtitle = stringResource(R.string.ost_provider_picker_subtitle),
            )
            Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState())) {
                items.forEach { item ->
                    val focus = if (item === focusTarget) Modifier.focusRequester(selectedFocus) else Modifier
                    when (item.kind) {
                        SourceInventoryKind.ALL -> tv.own.owntv.ui.stage.StageMenuItem(
                            text = stringResource(R.string.content_all_playlists),
                            icon = tv.own.owntv.ui.components.OwnTVIcon.LAYERS,
                            checked = item.active,
                            onClick = { onSelect(item.ref); onDismiss() },
                            modifier = focus,
                        )
                        SourceInventoryKind.PROVIDER -> tv.own.owntv.ui.stage.StageMenuItem(
                            text = item.provider?.let { providerName(it) } ?: item.provider?.name.orEmpty(),
                            checked = item.active,
                            onClick = { onSelect(item.ref); onDismiss() },
                            modifier = focus,
                            leading = {
                                item.provider?.let { tv.own.owntv.features.providers.ProviderLogo(it, 24.mpx) }
                            },
                        )
                        SourceInventoryKind.ADDON -> tv.own.owntv.ui.stage.StageMenuItem(
                            text = stringResource(R.string.ost_addons_tv_channels),
                            icon = tv.own.owntv.ui.components.OwnTVIcon.PLAYLIST,
                            checked = item.active,
                            onClick = { onSelect(item.ref); onDismiss() },
                            modifier = focus,
                        )
                        SourceInventoryKind.PLAYLIST -> {
                            val index = playlists.indexOfFirst { it.id == item.sourceId }
                            tv.own.owntv.ui.stage.StageMenuItem(
                                text = item.name.orEmpty(),
                                leading = { tv.own.owntv.ui.stage.StagePlaylistMark(tv.own.owntv.ui.stage.PlaylistMark.of(item.name.orEmpty(), index.coerceAtLeast(0))) },
                                value = if (item.active) null else item.sourceId?.let { counts[it] }?.let(numbers::format),
                                checked = item.active,
                                onClick = { onSelect(item.ref); onDismiss() },
                                modifier = focus,
                            )
                        }
                    }
                }
            }
            tv.own.owntv.ui.stage.StageMenuItem(
                text = stringResource(R.string.settings_sources_resync_now_full),
                icon = tv.own.owntv.ui.components.OwnTVIcon.REFRESH,
                value = items.firstOrNull { it.active && it.kind == SourceInventoryKind.PLAYLIST }?.name
                    ?: stringResource(R.string.content_all_playlists),
                onClick = { onResync(); onDismiss() },
            )
        }
    }
}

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
    /** Room playlists this build still owns; shown when the profile also has ordinary playlists. */
    onOpenRoomPlaylists: (() -> Unit)? = null,
    onOpenAddonPlaylist: (() -> Unit)? = null,
    addonPlaylistSelected: Boolean = false,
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
                    val current = !addonPlaylistSelected && row.provider == activeProvider
                    tv.own.owntv.ui.stage.StageMenuItem(
                        text = tv.own.owntv.features.providers.providerName(row.provider),
                        checked = current,
                        onClick = { onSelect(row.provider); onDismiss() },
                        modifier = if (row.provider == focusTarget?.provider) Modifier.focusRequester(selectedFocus) else Modifier,
                        leading = { tv.own.owntv.features.providers.ProviderLogo(row.provider, 24.mpx) },
                    )
                }
            }
            if (onOpenAddonPlaylist != null) AddonLivePlaylistMenuItem(addonPlaylistSelected, onOpenAddonPlaylist, onDismiss)
            if (onOpenRoomPlaylists != null) {
                tv.own.owntv.ui.stage.StageMenuItem(
                    text = stringResource(R.string.content_playlist_picker_title),
                    icon = tv.own.owntv.ui.components.OwnTVIcon.LAYERS,
                    onClick = onOpenRoomPlaylists,
                )
            }
        }
    }
}

/**
 * The Room-playlist switcher: "All playlists" plus each ordinary playlist for the active profile.
 * It is the generic counterpart to [StagePlaylistMenu]; provider sessions switch through that menu,
 * while retained library/local playlists keep their own filter here until the combined route lands.
 */
@Composable
fun StageRoomPlaylistMenu(
    playlists: List<SourceEntity>,
    activeId: Long,
    pillLabel: String,
    pillBounds: androidx.compose.ui.geometry.Rect?,
    onSelect: (Long) -> Unit,
    onResync: () -> Unit,
    onOpenAddonPlaylist: (() -> Unit)? = null,
    addonPlaylistSelected: Boolean = false,
    onDismiss: () -> Unit,
) {
    val channelDao = org.koin.compose.koinInject<tv.own.owntv.core.database.dao.ChannelDao>()
    val counts by androidx.compose.runtime.produceState(emptyMap<Long, Int>(), playlists) {
        value = playlists.associate { it.id to runCatching { channelDao.countForSourceOnce(it.id) }.getOrDefault(0) }
    }
    val locale = androidx.compose.ui.platform.LocalConfiguration.current.locales[0]
    val numbers = remember(locale) { java.text.NumberFormat.getIntegerInstance(locale) }
    val selectedFocus = remember { FocusRequester() }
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
                title = stringResource(R.string.content_playlist_picker_title),
                subtitle = stringResource(R.string.content_playlist_picker_subtitle),
            )
            // The list scrolls under a fixed heading: without it the menu ran off the bottom of the screen
            // at about 17 playlists, and the rest could not be reached.
            Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState())) {
                tv.own.owntv.ui.stage.StageMenuItem(
                    text = stringResource(R.string.content_all_playlists),
                    icon = tv.own.owntv.ui.components.OwnTVIcon.LAYERS,
                    checked = !addonPlaylistSelected && activeId <= 0,
                    onClick = { onSelect(-1L); onDismiss() },
                    modifier = if (activeId <= 0) Modifier.focusRequester(selectedFocus) else Modifier,
                )
                playlists.forEachIndexed { index, source ->
                    val current = !addonPlaylistSelected && source.id == activeId
                    tv.own.owntv.ui.stage.StageMenuItem(
                        text = source.name,
                        leading = { tv.own.owntv.ui.stage.StagePlaylistMark(tv.own.owntv.ui.stage.PlaylistMark.of(source.name, index)) },
                        value = if (current) null else counts[source.id]?.let(numbers::format),
                        checked = current,
                        onClick = { onSelect(source.id); onDismiss() },
                        modifier = if (current) Modifier.focusRequester(selectedFocus) else Modifier,
                    )
                }
            }
            if (onOpenAddonPlaylist != null) AddonLivePlaylistMenuItem(addonPlaylistSelected, onOpenAddonPlaylist, onDismiss)
            tv.own.owntv.ui.stage.StageMenuItem(
                text = stringResource(R.string.settings_sources_resync_now_full),
                icon = tv.own.owntv.ui.components.OwnTVIcon.REFRESH,
                value = playlists.firstOrNull { it.id == activeId }?.name ?: stringResource(R.string.content_all_playlists),
                onClick = { onResync(); onDismiss() },
            )
        }
    }
}
