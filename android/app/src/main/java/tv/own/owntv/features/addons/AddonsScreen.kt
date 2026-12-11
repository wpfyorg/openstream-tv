@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package tv.own.owntv.features.addons

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.tv.material3.Text
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.compose.AsyncImage
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import org.koin.androidx.compose.koinViewModel
import org.koin.compose.koinInject
import org.koin.core.qualifier.named
import tv.own.owntv.R
import tv.own.owntv.features.settings.PickerDialog
import tv.own.owntv.features.settings.SettingHelp
import tv.own.owntv.features.settings.SettingValue
import tv.own.owntv.features.settings.StageFieldRow
import tv.own.owntv.features.settings.StageFullPage
import tv.own.owntv.features.settings.StageSettingRow
import tv.own.owntv.features.settings.ConfirmDialog
import tv.own.owntv.features.settings.StageSettingsNote
import tv.own.owntv.ui.components.OwnTVIcon
import tv.own.owntv.ui.components.OwnTVPopup
import tv.own.owntv.ui.components.OwnTVSpinner
import tv.own.owntv.ui.stage.StageSurface
import tv.own.owntv.ui.stage.StageTool
import tv.own.owntv.ui.stage.stageGlass
import tv.own.owntv.ui.theme.StageColors
import tv.own.owntv.ui.theme.mpx
import tv.own.owntv.ui.theme.stageAccent
import tv.own.owntv.ui.theme.stageText

/**
 * Settings › Add-ons: install, edit, remove and browse Stremio-compatible HTTP add-ons. The
 * library, catalogs, item details and stream choices all live in this one route; the only outside
 * surface it opens is the app's own Media3 player window. Nothing here reads a provider session,
 * contacts a server other than an add-on the user added, or writes outside the encrypted add-on
 * library.
 */
private val LocalAddonImageLoader = staticCompositionLocalOf<ImageLoader?> { null }

private fun AddonBrowseSection.titleRes(): Int = when (this) {
    AddonBrowseSection.TV -> R.string.ost_addons_tv_channels
    AddonBrowseSection.ENTERTAINMENT -> R.string.ost_addons_entertainment
}

@Composable
internal fun SectionAddonsScreen(
    section: AddonBrowseSection,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val qualifier = when (section) {
        AddonBrowseSection.TV -> ADDON_TV_BROWSER
        AddonBrowseSection.ENTERTAINMENT -> ADDON_ENTERTAINMENT_BROWSER
    }
    AddonsScreen(
        onBack = onBack,
        modifier = modifier,
        browseSection = section,
        vm = koinViewModel(qualifier = named(qualifier)),
    )
}

@Composable
internal fun AddonsScreen(
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    libraryParentLabel: Int = R.string.settings_group_content_metadata,
    browseSection: AddonBrowseSection? = null,
    vm: AddonsViewModel = koinViewModel(),
) {
    val state by vm.state.collectAsStateWithLifecycle()
    var playing by remember { mutableStateOf<PlaybackChoice?>(null) }
    val imageLoader = koinInject<ImageLoader>(named(ADDON_IMAGE_LOADER))

    // The ViewModel is Activity-scoped and survives leaving Settings; a cancelled initial load must
    // not leave an empty library for the rest of the process. Re-reading the small encrypted file on
    // each entry also picks up a successful install that finished after the screen closed.
    LaunchedEffect(vm) { vm.reloadLibrary() }
    DisposableEffect(vm) { onDispose(vm::closeBrowser) }
    LaunchedEffect(state.route, state.detailLoading, state.streamsLoading, state.autoPlayPending) {
        val route = state.route as? AddonRoute.Detail ?: return@LaunchedEffect
        val stream = vm.consumeAutoPlay() ?: return@LaunchedEffect
        val url = stream.url ?: return@LaunchedEffect
        playing = PlaybackChoice(url, state.detail?.name ?: route.preview.name, stream.mediaHeaders)
    }
    // The combined channel tune: one-shot, consumed exactly once so back never relaunches Auto.
    LaunchedEffect(state.route, state.combinedResolveLoading, state.combinedPlay) {
        val route = state.route as? AddonRoute.CombinedChannel ?: return@LaunchedEffect
        val stream = vm.consumeCombinedPlay() ?: return@LaunchedEffect
        val url = stream.url ?: return@LaunchedEffect
        playing = PlaybackChoice(url, state.combinedChannel?.name ?: route.title, stream.mediaHeaders)
    }

    BackHandler(enabled = playing == null) {
        if (state.route == AddonRoute.Library) {
            vm.cancelWork()
            onBack()
        } else {
            vm.back()
        }
    }

    CompositionLocalProvider(LocalAddonImageLoader provides imageLoader) {
    when (val route = state.route) {
        AddonRoute.Library -> if (browseSection != null) {
            SectionAddonSourcesPage(
                section = browseSection,
                state = state,
                onBrowse = vm::openAddon,
                onOpenCombined = if (browseSection == AddonBrowseSection.TV) {
                    { vm.openCombined() }
                } else {
                    null
                },
                onProcess = if (browseSection == AddonBrowseSection.TV) ({ vm.openCombined(processAll = true) }) else null,
                onBack = onBack,
                modifier = modifier,
            )
        } else {
            AddonsLibraryPage(
                state = state,
                vm = vm,
                onBack = { vm.cancelWork(); onBack() },
                onBrowse = vm::openAddon,
                parentLabel = libraryParentLabel,
                modifier = modifier,
            )
        }

        is AddonRoute.CombinedChannels -> AddonsCombinedPage(
            state = state,
            vm = vm,
            onBack = vm::back,
            modifier = modifier,
        )

        is AddonRoute.CombinedChannel -> AddonsCombinedChannelPage(
            state = state,
            route = route,
            vm = vm,
            onBack = vm::back,
            modifier = modifier,
        )

        is AddonRoute.Catalogs -> AddonsCatalogsPage(
            state = state,
            addonId = route.addonId,
            vm = vm,
            browseSection = browseSection,
            onBack = vm::back,
            modifier = modifier,
        )

        is AddonRoute.Items -> AddonsItemsPage(
            state = state,
            route = route,
            vm = vm,
            onBack = vm::back,
            onPlay = { playing = it },
            modifier = modifier,
        )

        is AddonRoute.Detail -> AddonsDetailPage(
            state = state,
            route = route,
            vm = vm,
            onBack = vm::back,
            onPlay = { playing = it },
            modifier = modifier,
        )
    }

    playing?.let { choice ->
        OwnTVPopup(
            onDismissRequest = { playing = null },
            dismissOnBackPress = true,
            dismissOnClickOutside = false,
            stageLayout = true,
            stageScaled = false,
        ) {
            AddonPlayerScreen(
                url = choice.url,
                title = choice.title,
                mediaHeaders = choice.mediaHeaders,
                onClose = { playing = null },
                modifier = Modifier.fillMaxSize(),
            )
        }
    }
    }
}


internal data class PlaybackChoice(val url: HttpUrl, val title: String, val mediaHeaders: AddonMediaHeaders) {
    override fun toString(): String = "PlaybackChoice(<redacted>)"
}

@Composable
private fun AddonsLibraryPage(
    state: AddonsUiState,
    vm: AddonsViewModel,
    onBack: () -> Unit,
    onBrowse: (String) -> Unit,
    parentLabel: Int,
    modifier: Modifier,
) {
    // The manifest URL can carry a private configuration token. Keep it in memory only: a
    // `rememberSaveable` draft would be written to Android's saved instance state, outside the
    // encrypted add-on library.
    var draft by remember { mutableStateOf("") }
    var editing by remember { mutableStateOf<String?>(null) }
    var submitted by remember { mutableStateOf(false) }
    var submittedUrl by remember { mutableStateOf<String?>(null) }
    var removedLocally by remember { mutableStateOf(false) }
    var removingId by remember { mutableStateOf<String?>(null) }
    var focusReset by remember { mutableIntStateOf(0) }
    var confirmRemove by remember { mutableStateOf<AddonEntry?>(null) }
    var confirmReset by remember { mutableStateOf(false) }
    val rowsFocus = remember { FocusRequester() }
    LaunchedEffect(Unit) { kotlinx.coroutines.delay(60); runCatching { rowsFocus.requestFocus() } }

    LaunchedEffect(state.busy, state.addons, state.failure, removingId) {
        val id = removingId ?: return@LaunchedEffect
        if (state.busy) return@LaunchedEffect
        if (state.addons.none { it.manifest.id == id }) {
            // The write succeeded: only now is the edited draft no longer meaningful.
            if (editing == id) {
                editing = null
                draft = ""
            }
            removingId = null
        } else if (state.failure != null) {
            // The remove failed and the add-on is still installed: preserve the edit draft.
            removingId = null
        }
    }

    LaunchedEffect(submitted, state.busy, state.failure) {
        if (!submitted || state.busy) return@LaunchedEffect
        if (state.failure == null && submittedUrl != null && draft == submittedUrl) {
            draft = ""
            editing = null
        }
        submittedUrl = null
        kotlinx.coroutines.delay(60)
        runCatching { rowsFocus.requestFocus() }
        submitted = false
    }
    LaunchedEffect(editing) {
        kotlinx.coroutines.delay(60)
        runCatching { rowsFocus.requestFocus() }
    }
    LaunchedEffect(focusReset) {
        if (focusReset == 0) return@LaunchedEffect
        kotlinx.coroutines.delay(60)
        runCatching { rowsFocus.requestFocus() }
    }
    LaunchedEffect(state.addons.size) {
        if (!removedLocally) return@LaunchedEffect
        kotlinx.coroutines.delay(80)
        removedLocally = false
        runCatching { rowsFocus.requestFocus() }
    }

    StageFullPage(
        parents = listOf(stringResource(parentLabel)),
        title = stringResource(R.string.ost_addons_title),
        count = state.addons.size.takeIf { it > 0 }?.toString().orEmpty(),
        onBack = onBack,
        modifier = modifier,
        rowsFocus = rowsFocus,
        toolbar = {
            if (state.busy) OwnTVSpinner(Modifier.size(28.mpx))
        },
    ) {
        Text(
            stringResource(R.string.ost_addons_summary),
            style = stageText(17, 500),
            color = StageColors.Muted,
            modifier = Modifier.padding(horizontal = 22.mpx, vertical = 8.mpx),
        )
        val value = draft
        StageFieldRow(
            icon = OwnTVIcon.PENCIL,
            label = stringResource(R.string.ost_addons_manifest_url),
            value = value,
            onValueChange = { draft = it },
            placeholder = stringResource(R.string.ost_addons_manifest_url_hint),
            keyboardType = KeyboardType.Uri,
            backLabel = stringResource(R.string.common_nav_settings),
        )
        FlowRow(
            Modifier.padding(horizontal = 22.mpx, vertical = 10.mpx),
            horizontalArrangement = Arrangement.spacedBy(12.mpx),
        ) {
            StageTool(
                stringResource(if (editing == null) R.string.ost_addons_add else R.string.ost_addons_save),
                onClick = {
                    if (draft.isNotBlank() && !state.busy) {
                        submitted = true
                        submittedUrl = draft
                        vm.install(draft, editing)
                    }
                },
                icon = OwnTVIcon.ADD,
                boxed = true,
                enabled = draft.isNotBlank() && !state.busy && !state.libraryUnreadable,
            )
            if (editing == null && draft.isBlank() && state.addons.any { entry -> entry.manifest.catalogs.any { AddonBrowseSection.TV.accepts(it.type) } }) {
                StageTool(
                    stringResource(R.string.ost_addons_process_channels),
                    onClick = { vm.openCombined(processAll = true) },
                    icon = OwnTVIcon.REFRESH,
                    boxed = true,
                    enabled = !state.busy,
                )
            }
            if (editing == null && draft.isBlank()) AddonLiveFilterTool()
            if (editing != null || draft.isNotBlank()) {
                StageTool(
                    stringResource(R.string.ost_addons_cancel),
                    onClick = {
                        draft = ""
                        editing = null
                        vm.clearFailure()
                        focusReset++
                    },
                    icon = OwnTVIcon.CLOSE,
                    enabled = !state.busy,
                )
            }
        }
        state.failure?.let { failure ->
            Text(
                failureText(failure),
                style = stageText(17, 600),
                color = StageColors.Danger,
                modifier = Modifier.padding(horizontal = 22.mpx, vertical = 8.mpx),
            )
        }
        if (state.loading) {
            Box(Modifier.fillMaxWidth().padding(vertical = 24.mpx), contentAlignment = Alignment.Center) { OwnTVSpinner() }
        } else if (state.libraryUnreadable) {
            StageSettingsNote(stringResource(R.string.ost_addons_library_unreadable), null)
            FlowRow(Modifier.padding(horizontal = 22.mpx), horizontalArrangement = Arrangement.spacedBy(12.mpx)) {
                StageTool(stringResource(R.string.common_retry), onClick = vm::reloadLibrary, icon = OwnTVIcon.REFRESH, enabled = !state.busy)
                StageTool(
                    stringResource(R.string.ost_addons_library_reset), onClick = { confirmReset = true },
                    icon = OwnTVIcon.WARNING, danger = true, enabled = !state.busy,
                )
            }
        } else if (state.addons.isEmpty()) {
            StageSettingsNote(
                stringResource(R.string.ost_addons_library_empty_title),
                stringResource(R.string.ost_addons_library_empty_body),
            )
        } else {
            Text(
                stringResource(R.string.ost_addons_library_title),
                style = stageText(18, 800),
                color = StageColors.Text,
                modifier = Modifier.padding(start = 22.mpx, top = 16.mpx, bottom = 6.mpx),
            )
            state.addons.forEach { entry ->
                key(entry.manifest.id) {
                Column(Modifier.fillMaxWidth().padding(horizontal = 12.mpx)) {
                    StageSettingRow(
                        icon = OwnTVIcon.PLAYLIST,
                        title = entry.manifest.name,
                        desc = addonSubtitle(entry),
                        value = null,
                        onClick = { onBrowse(entry.manifest.id) },
                        enabled = !state.busy,
                        modifier = Modifier.fillMaxWidth(),
                        help = SettingHelp(
                            title = entry.manifest.name,
                            text = entry.manifest.description ?: addonSubtitle(entry),
                        ),
                    )
                    FlowRow(
                        Modifier.padding(start = 22.mpx, bottom = 8.mpx),
                        horizontalArrangement = Arrangement.spacedBy(8.mpx),
                    ) {
                        StageTool(
                            stringResource(R.string.ost_addons_edit),
                            onClick = {
                                editing = entry.manifest.id
                                draft = entry.url
                                vm.clearFailure()
                                // Re-editing the same add-on does not change `editing`, so nudge the
                                // focus effect explicitly; otherwise focus stays on Edit.
                                focusReset++
                            },
                            icon = OwnTVIcon.PENCIL,
                            boxed = true,
                            enabled = !state.busy,
                        )
                        StageTool(
                            stringResource(R.string.ost_addons_remove),
                            onClick = { confirmRemove = entry },
                            icon = OwnTVIcon.TRASH,
                            danger = true,
                            enabled = !state.busy,
                        )
                    }
                }
                }
            }
        }
    }

    if (confirmReset && state.libraryUnreadable) {
        ConfirmDialog(
            title = stringResource(R.string.ost_addons_library_reset_title),
            message = stringResource(R.string.ost_addons_library_reset_message),
            onConfirm = { confirmReset = false; vm.resetUnreadableLibrary(); focusReset++ },
            onDismiss = { confirmReset = false; focusReset++ },
            confirmLabel = R.string.ost_addons_library_reset,
        )
    }

    confirmRemove?.let { entry ->
        RemoveAddonDialog(
            name = entry.manifest.name,
            onConfirm = {
                removedLocally = true
                removingId = entry.manifest.id
                vm.remove(entry.manifest.id)
                confirmRemove = null
            },
            onDismiss = { confirmRemove = null },
        )
    }
}

@Composable
private fun SectionAddonSourcesPage(
    section: AddonBrowseSection,
    state: AddonsUiState,
    onBrowse: (String) -> Unit,
    onOpenCombined: (() -> Unit)?,
    onProcess: (() -> Unit)?,
    onBack: () -> Unit,
    modifier: Modifier,
) {
    val rowsFocus = remember { FocusRequester() }
    val sources = state.addons.filter { entry -> entry.manifest.catalogs.any { section.accepts(it.type) } }
    LaunchedEffect(sources.isNotEmpty()) {
        if (sources.isNotEmpty()) {
            kotlinx.coroutines.delay(60)
            runCatching { rowsFocus.requestFocus() }
        }
    }
    StageFullPage(
        parents = listOf(stringResource(R.string.ost_addons_title)),
        title = stringResource(section.titleRes()),
        count = sources.size.takeIf { it > 0 }?.toString().orEmpty(),
        onBack = onBack,
        rowsFocus = rowsFocus,
        modifier = modifier,
    ) {
        when {
            state.loading -> OwnTVSpinner()
            state.failure != null -> StageSettingsNote(failureText(state.failure), null)
            sources.isEmpty() -> StageSettingsNote(
                stringResource(when (section) {
                    AddonBrowseSection.TV -> R.string.ost_addons_tv_no_sources
                    AddonBrowseSection.ENTERTAINMENT -> R.string.ost_addons_entertainment_no_sources
                }),
                null,
            )
            else -> {
                if (onProcess != null) StageSettingRow(
                    icon = OwnTVIcon.REFRESH,
                    title = stringResource(R.string.ost_addons_process_channels),
                    desc = stringResource(R.string.ost_addons_playlist_hint),
                    value = SettingValue.Opens(null),
                    onClick = onProcess,
                )
                // The optional combined list is offered once more than one source exposes a TV
                // catalogue; it never replaces browsing any single source's own catalogues.
                if (onOpenCombined != null && sources.size >= 2) {
                    StageSettingRow(
                        icon = OwnTVIcon.LIVE_TV,
                        title = stringResource(R.string.ost_addons_combined_title),
                        desc = stringResource(R.string.ost_addons_combined_summary),
                        value = SettingValue.Opens(null),
                        onClick = onOpenCombined,
                    )
                }
                sources.forEach { entry ->
                    key(entry.manifest.id) {
                        StageSettingRow(
                            icon = if (section == AddonBrowseSection.TV) OwnTVIcon.LIVE_TV else OwnTVIcon.MOVIES,
                            title = entry.manifest.name,
                            desc = entry.manifest.description,
                            value = SettingValue.Opens(null),
                            onClick = { onBrowse(entry.manifest.id) },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun combinedStatusText(status: AddonCombinedStatus): String {
    val separator = stringResource(R.string.content_epg_bits_separator)
    val parts = listOfNotNull(
        pluralStringResource(R.plurals.ost_addons_combined_partial_failed, status.failed, status.failed)
            .takeIf { status.failed > 0 },
        pluralStringResource(R.plurals.ost_addons_combined_partial_capped, status.capped, status.capped)
            .takeIf { status.capped > 0 },
        pluralStringResource(
            R.plurals.ost_addons_combined_partial_route_limited,
            status.routeLimited,
            status.routeLimited,
        ).takeIf { status.routeLimited > 0 },
        pluralStringResource(
            R.plurals.ost_addons_combined_partial_unpageable,
            status.unpageable,
            status.unpageable,
        ).takeIf { status.unpageable > 0 },
        pluralStringResource(
            R.plurals.ost_addons_combined_partial_search,
            status.searchOnly,
            status.searchOnly,
        ).takeIf { status.searchOnly > 0 },
        pluralStringResource(
            R.plurals.ost_addons_combined_partial_unsupported,
            status.unsupported,
            status.unsupported,
        ).takeIf { status.unsupported > 0 },
    )
    return stringResource(R.string.ost_addons_combined_partial, parts.joinToString(separator))
}

@Composable
private fun AddonsCombinedPage(
    state: AddonsUiState,
    vm: AddonsViewModel,
    onBack: () -> Unit,
    modifier: Modifier,
) {
    var searchText by rememberSaveable { mutableStateOf(state.combinedSearch) }
    val rowsFocus = remember { FocusRequester() }
    var searchFocusReset by remember { mutableIntStateOf(0) }
    var focusedOnce by remember { mutableStateOf(false) }
    LaunchedEffect(searchFocusReset) {
        if (searchFocusReset == 0) return@LaunchedEffect
        kotlinx.coroutines.delay(60)
        runCatching { rowsFocus.requestFocus() }
    }
    LaunchedEffect(state.combined.isNotEmpty(), state.combinedLoading) {
        if (focusedOnce || state.combinedLoading) return@LaunchedEffect
        if (state.combined.isNotEmpty()) {
            kotlinx.coroutines.delay(60)
            focusedOnce = runCatching { rowsFocus.requestFocus() }.getOrDefault(false)
        }
    }
    StageFullPage(
        parents = listOf(stringResource(R.string.ost_addons_tv_channels)),
        title = stringResource(R.string.ost_addons_combined_title),
        count = state.combinedTotal.takeIf { it > 0 }?.toString().orEmpty(),
        onBack = onBack,
        modifier = modifier,
        rowsFocus = rowsFocus,
        toolbar = {
            if (state.combinedLoading) OwnTVSpinner(Modifier.size(28.mpx))
        },
    ) {
        if (state.combinedRetainedPrevious) {
            StageSettingsNote(stringResource(R.string.ost_addons_playlist_retained), null)
        }
        state.combinedProgress?.let { progress ->
            Text(
                stringResource(R.string.ost_addons_process_progress, progress.cataloguesVisited, progress.cataloguesTotal),
                style = stageText(15, 500),
                color = StageColors.Muted,
                modifier = Modifier.padding(horizontal = 22.mpx, vertical = 6.mpx),
            )
        }
        if (!state.combinedLoading && state.combinedStatus == null && state.combinedFailure == null) {
            StageSettingsNote(stringResource(R.string.ost_addons_playlist_hint), null)
        }
        if (state.combinedStatus != null) StageFieldRow(
            icon = OwnTVIcon.SEARCH,
            label = stringResource(R.string.ost_addons_combined_search_hint),
            value = searchText,
            onValueChange = { searchText = it },
            onDone = { vm.searchCombined(searchText) },
            keyboardType = KeyboardType.Text,
            backLabel = stringResource(R.string.ost_addons_title),
        )
        if (state.combinedStatus != null) FlowRow(Modifier.padding(horizontal = 22.mpx, vertical = 8.mpx), horizontalArrangement = Arrangement.spacedBy(12.mpx)) {
            StageTool(
                stringResource(R.string.ost_addons_search),
                onClick = { vm.searchCombined(searchText) },
                icon = OwnTVIcon.SEARCH,
                boxed = true,
            )
            if (searchText.isNotBlank() || state.combinedSearch.isNotBlank()) {
                StageTool(
                    stringResource(R.string.ost_addons_clear_search),
                    onClick = {
                        searchText = ""
                        vm.searchCombined("")
                        searchFocusReset++
                    },
                    icon = OwnTVIcon.CLOSE,
                )
            }
        }
        state.combinedFailure?.let {
            Text(failureText(it), style = stageText(17, 600), color = StageColors.Danger, modifier = Modifier.padding(horizontal = 22.mpx, vertical = 6.mpx))
        }
        state.combinedStatus?.let { status ->
            Text(
                stringResource(R.string.ost_addons_combined_coverage, status.contributingInstalls, status.installedWithTv),
                style = stageText(15, 500),
                color = StageColors.Muted,
                modifier = Modifier.padding(horizontal = 22.mpx, vertical = 6.mpx),
            )
        }
        state.combinedStatus?.takeIf { !it.isComplete }?.let { status ->
            Text(
                combinedStatusText(status),
                style = stageText(15, 500),
                color = StageColors.Muted,
                modifier = Modifier.padding(horizontal = 22.mpx, vertical = 6.mpx),
            )
        }
        val window = state.combinedWindow?.takeIf { it.total > 0 }
        if (window != null) AddonWindowControls(window) { forward ->
            if (vm.moveCombinedWindow(forward)) searchFocusReset++
        }
        when {
            state.combinedLoading && state.combined.isEmpty() -> Box(
                Modifier.fillMaxWidth().padding(vertical = 30.mpx),
                contentAlignment = Alignment.Center,
            ) { OwnTVSpinner() }

            state.combined.isEmpty() && state.combinedFailure == null && state.combinedStatus != null -> StageSettingsNote(
                stringResource(
                    if (state.combinedSearch.isBlank()) R.string.ost_addons_combined_empty else R.string.ost_addons_no_results,
                ),
                null,
            )

            else -> state.combined.forEach { row ->
                key(row.key) {
                    StageSettingRow(
                        icon = OwnTVIcon.LIVE_TV,
                        title = row.name,
                        desc = row.sources.map { it.sourceName }.distinct()
                            .joinToString(stringResource(R.string.ost_addons_list_separator)),
                        value = SettingValue.Opens(null),
                        onClick = { vm.openCombinedChannel(row) },
                    )
                }
            }
        }
        if (window != null && window.total > AddonLimits.PAGE_SIZE) AddonWindowControls(window) { forward ->
            if (vm.moveCombinedWindow(forward)) searchFocusReset++
        }
    }
}

@Composable
private fun AddonsCombinedChannelPage(
    state: AddonsUiState,
    route: AddonRoute.CombinedChannel,
    vm: AddonsViewModel,
    onBack: () -> Unit,
    modifier: Modifier,
) {
    val row = state.combinedChannel
    val rowsFocus = remember { FocusRequester() }
    LaunchedEffect(route.key) {
        kotlinx.coroutines.delay(60)
        runCatching { rowsFocus.requestFocus() }
    }
    StageFullPage(
        parents = listOf(stringResource(R.string.ost_addons_combined_title)),
        title = route.title,
        count = row?.sources?.size?.takeIf { it > 1 }?.toString().orEmpty(),
        onBack = onBack,
        modifier = modifier,
        rowsFocus = rowsFocus,
        toolbar = {
            if (state.combinedResolveLoading) OwnTVSpinner(Modifier.size(28.mpx))
        },
    ) {
        if (row == null) {
            StageSettingsNote(stringResource(R.string.ost_addons_error_invalid_data), null)
            return@StageFullPage
        }
        Text(
            stringResource(R.string.ost_addons_combined_sources),
            style = stageText(18, 800),
            color = StageColors.Text,
            modifier = Modifier.padding(start = 22.mpx, top = 6.mpx, bottom = 4.mpx),
        )
        // Auto is the default tune: it resolves only on selection and falls back to the other
        // proven sources of this same channel, bounded, only without a supported choice.
        StageSettingRow(
            icon = OwnTVIcon.PLAY,
            title = stringResource(R.string.ost_addons_combined_auto),
            desc = stringResource(R.string.ost_addons_combined_auto_desc),
            value = SettingValue.Opens(stringResource(R.string.ost_addons_play)),
            onClick = { vm.tuneCombinedAuto() },
            modifier = Modifier.focusRequester(rowsFocus),
        )
        row.sources.forEach { choice ->
            key(choice.provenance.scopedRequestKey()) {
                StageSettingRow(
                    icon = OwnTVIcon.LIVE_TV,
                    title = choice.sourceName,
                    desc = if (choice.itemType == "other") {
                        stringResource(R.string.ost_addons_combined_other_route)
                    } else {
                        null
                    },
                    value = SettingValue.Opens(stringResource(R.string.ost_addons_play)),
                    // A manual choice stays reachable while Auto resolves or after it failed; it
                    // queries only its own original stream route.
                    onClick = { vm.chooseCombinedSource(choice) },
                )
            }
        }
        state.combinedResolveFailure?.let {
            Text(failureText(it), style = stageText(17, 600), color = StageColors.Danger, modifier = Modifier.padding(horizontal = 22.mpx, vertical = 6.mpx))
        }
        if (state.combinedNoStreams) {
            Text(
                stringResource(R.string.ost_addons_combined_no_streams),
                style = stageText(17, 600),
                color = StageColors.Danger,
                modifier = Modifier.padding(horizontal = 22.mpx, vertical = 6.mpx),
            )
        }
        Spacer(Modifier.height(18.mpx))
        Text(
            stringResource(R.string.ost_addons_privacy_note),
            style = stageText(15, 500),
            color = StageColors.Dim,
            modifier = Modifier.padding(horizontal = 22.mpx, vertical = 8.mpx),
        )
    }
}

@Composable
private fun AddonsCatalogsPage(
    state: AddonsUiState,
    addonId: String,
    vm: AddonsViewModel,
    browseSection: AddonBrowseSection?,
    onBack: () -> Unit,
    modifier: Modifier,
) {
    val entry = state.addons.firstOrNull { it.manifest.id == addonId }
    val rowsFocus = remember { FocusRequester() }
    val refreshFocus = remember { FocusRequester() }
    var refreshRequested by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { kotlinx.coroutines.delay(60); runCatching { rowsFocus.requestFocus() } }
    LaunchedEffect(state.busy) {
        if (refreshRequested && !state.busy) {
            kotlinx.coroutines.delay(60)
            runCatching { refreshFocus.requestFocus() }
            refreshRequested = false
        }
    }
    StageFullPage(
        parents = listOf(stringResource(browseSection?.titleRes() ?: R.string.ost_addons_title)),
        title = entry?.manifest?.name ?: stringResource(R.string.ost_addons_title),
        count = state.catalogs.size.takeIf { it > 0 }?.toString().orEmpty(),
        onBack = onBack,
        modifier = modifier,
        rowsFocus = rowsFocus,
        toolbar = {
            if (state.busy) OwnTVSpinner(Modifier.size(28.mpx))
            if (browseSection == null) StageTool(
                stringResource(R.string.ost_addons_refresh),
                onClick = {
                    refreshRequested = true
                    vm.refresh(addonId)
                },
                icon = OwnTVIcon.REFRESH,
                boxed = true,
                enabled = !state.busy,
                modifier = Modifier.focusRequester(refreshFocus),
            )
        },
    ) {
        if (entry == null) {
            StageSettingsNote(stringResource(R.string.ost_addons_error_invalid_data), null)
            return@StageFullPage
        }
        entry.manifest.description?.let {
            Text(it, style = stageText(17, 500), color = StageColors.Muted, modifier = Modifier.padding(horizontal = 22.mpx, vertical = 8.mpx))
        }
        state.failure?.let {
            Text(failureText(it), style = stageText(17, 600), color = StageColors.Danger, modifier = Modifier.padding(horizontal = 22.mpx, vertical = 6.mpx))
        }
        if (state.catalogs.isEmpty()) {
            StageSettingsNote(stringResource(R.string.ost_addons_no_catalogs), null)
        } else {
            state.catalogs.forEach { catalog ->
                val unsupported = catalog.unsupportedRequiredExtra
                StageSettingRow(
                    icon = catalogIcon(catalog.type),
                    title = catalog.name,
                    desc = if (unsupported == null) {
                        catalogSubtitle(catalog)
                    } else {
                        listOf(catalogSubtitle(catalog), stringResource(R.string.ost_addons_requires_filter))
                            .joinToString(stringResource(R.string.content_epg_bits_separator))
                    },
                    value = if (unsupported == null) SettingValue.Opens(null) else null,
                    onClick = { if (unsupported == null) vm.openCatalog(addonId, catalog) },
                    enabled = unsupported == null && !state.busy,
                )
            }
        }
        Spacer(Modifier.height(18.mpx))
        Text(
            stringResource(R.string.ost_addons_privacy_note),
            style = stageText(15, 500),
            color = StageColors.Dim,
            modifier = Modifier.padding(horizontal = 22.mpx, vertical = 8.mpx),
        )
    }
}

@Composable
private fun AddonsItemsPage(
    state: AddonsUiState,
    route: AddonRoute.Items,
    vm: AddonsViewModel,
    onBack: () -> Unit,
    onPlay: (PlaybackChoice) -> Unit,
    modifier: Modifier,
) {
    var searchText by rememberSaveable(route.addonId, route.catalogType, route.catalogId) { mutableStateOf(state.catalogSearch) }
    var showGenrePicker by remember { mutableStateOf(false) }
    val rowsFocus = remember { FocusRequester() }
    var searchFocusReset by remember { mutableIntStateOf(0) }
    var focusedOnce by remember(route.addonId, route.catalogType, route.catalogId) { mutableStateOf(false) }
    var loadMoreRequested by remember(route.addonId, route.catalogType, route.catalogId) { mutableStateOf(false) }
    val showLoadMore = state.catalogNextSkip != null
    LaunchedEffect(searchFocusReset) {
        if (searchFocusReset == 0) return@LaunchedEffect
        kotlinx.coroutines.delay(60)
        runCatching { rowsFocus.requestFocus() }
    }
    // `Load more` disappears at the page/loaded-item limit while it holds D-pad focus. Once that
    // read settles, put focus back on the catalog list so a remote is never left outside it.
    // `loadMoreRequested` is deliberately not a key: the click is followed by a state-flow update
    // that can arrive a frame later, and keying on the flag would let the effect clear it before
    // the load is visible.
    LaunchedEffect(state.catalogLoading, showLoadMore) {
        if (!loadMoreRequested) return@LaunchedEffect
        if (state.catalogLoading) return@LaunchedEffect
        if (!showLoadMore) {
            kotlinx.coroutines.delay(60)
            runCatching { rowsFocus.requestFocus() }
        }
        loadMoreRequested = false
    }
    LaunchedEffect(state.catalogCanSearch, state.catalogGenres, state.catalogItems.isNotEmpty(), state.catalogLoading) {
        if (focusedOnce) return@LaunchedEffect
        if (state.catalogCanSearch || state.catalogGenres.isNotEmpty() || (state.catalogItems.isNotEmpty() && !state.catalogLoading)) {
            kotlinx.coroutines.delay(60)
            focusedOnce = runCatching { rowsFocus.requestFocus() }.getOrDefault(false)
        }
    }
    StageFullPage(
        parents = listOf(stringResource(R.string.ost_addons_title)),
        title = route.title,
        count = state.catalogItems.size.takeIf { it > 0 }?.toString().orEmpty(),
        onBack = onBack,
        modifier = modifier,
        rowsFocus = rowsFocus,
        toolbar = {
            if (state.catalogLoading) OwnTVSpinner(Modifier.size(28.mpx))
        },
    ) {
        if (state.catalogGenres.isNotEmpty()) {
            val label = state.catalogGenre ?: stringResource(
                if (state.catalogRequiresGenre) R.string.ost_addons_catalog_choose_genre else R.string.ost_addons_catalog_all_genres,
            )
            StageSettingRow(
                icon = OwnTVIcon.LIST,
                title = stringResource(R.string.ost_addons_catalog_genre),
                desc = label,
                value = SettingValue.Opens(null),
                onClick = { showGenrePicker = true },
            )
        }
        if (state.catalogCanSearch) {
            StageFieldRow(
                icon = OwnTVIcon.SEARCH,
                label = stringResource(R.string.ost_addons_catalog_search_hint),
                value = searchText,
                onValueChange = { searchText = it },
                onDone = { vm.searchCatalog(searchText) },
                keyboardType = KeyboardType.Text,
                backLabel = stringResource(R.string.ost_addons_title),
            )
            FlowRow(Modifier.padding(horizontal = 22.mpx, vertical = 8.mpx), horizontalArrangement = Arrangement.spacedBy(12.mpx)) {
                StageTool(
                    stringResource(R.string.ost_addons_search),
                    onClick = { vm.searchCatalog(searchText) },
                    icon = OwnTVIcon.SEARCH,
                    boxed = true,
                )
                if (searchText.isNotBlank() || state.catalogSearch.isNotBlank()) {
                    StageTool(
                        stringResource(R.string.ost_addons_clear_search),
                        onClick = {
                            searchText = ""
                            vm.searchCatalog("")
                            searchFocusReset++
                        },
                        icon = OwnTVIcon.CLOSE,
                    )
                }
            }
        }
        state.catalogFailure?.let {
            Text(failureText(it), style = stageText(17, 600), color = StageColors.Danger, modifier = Modifier.padding(horizontal = 22.mpx, vertical = 6.mpx))
        }
        val window = state.catalogWindow?.takeIf { it.total > 0 }
        if (window != null) AddonWindowControls(window) { forward ->
            if (vm.moveCatalogWindow(forward)) searchFocusReset++
        }
        when {
            state.catalogLoading && state.catalogItems.isEmpty() -> Box(
                Modifier.fillMaxWidth().padding(vertical = 30.mpx),
                contentAlignment = Alignment.Center,
            ) { OwnTVSpinner() }

            state.catalogItems.isEmpty() && state.catalogFailure == null -> StageSettingsNote(
                stringResource(when {
                    state.catalogRequiresGenre && state.catalogGenre == null -> R.string.ost_addons_catalog_choose_genre
                    state.catalogRequiresSearch && state.catalogSearch.isBlank() -> R.string.ost_addons_catalog_required_search
                    state.catalogSearch.isBlank() -> R.string.ost_addons_no_items
                    else -> R.string.ost_addons_no_results
                }),
                null,
            )

            else -> state.catalogItems.forEach { item ->
                key(item.type, item.id) {
                    StageSettingRow(
                        icon = catalogIcon(item.type),
                        title = item.name,
                        desc = listOfNotNull(item.releaseInfo, item.description).joinToString(stringResource(R.string.content_epg_bits_separator)).take(300),
                        value = SettingValue.Opens(stringResource(R.string.ost_addons_details)),
                        onClick = { vm.openItem(item) },
                        leading = { AddonPoster(item.poster, item.name, 54.mpx, 80.mpx) },
                    )
                }
            }
        }
        if (window != null && window.total > AddonLimits.PAGE_SIZE) AddonWindowControls(window) { forward ->
            if (vm.moveCatalogWindow(forward)) searchFocusReset++
        }
        if (showLoadMore) {
            Row(Modifier.padding(horizontal = 22.mpx, vertical = 14.mpx)) {
                StageTool(
                    stringResource(R.string.ost_addons_load_more),
                    onClick = {
                        if (!state.catalogLoading && vm.loadMore()) {
                            // Only a load that actually started can remove the button and need
                            // focus recovery; a no-op must not leave the flag armed.
                            loadMoreRequested = true
                        }
                    },
                    icon = OwnTVIcon.CHEVRON_DOWN,
                    boxed = true,
                )
            }
        }
    }
    if (showGenrePicker) {
        val all = if (state.catalogRequiresGenre) emptyList() else listOf("" to stringResource(R.string.ost_addons_catalog_all_genres))
        PickerDialog(
            title = stringResource(R.string.ost_addons_catalog_genre),
            options = all + state.catalogGenres.map { it to it },
            selected = state.catalogGenre.orEmpty(),
            onSelect = {
                showGenrePicker = false
                vm.selectGenre(it.ifEmpty { null })
                searchFocusReset++
            },
            onDismiss = { showGenrePicker = false },
        )
    }
}

@Composable
private fun AddonWindowControls(window: AddonCatalogWindow, onMove: (Boolean) -> Unit) {
    FlowRow(
        modifier = Modifier.padding(horizontal = 22.mpx, vertical = 12.mpx),
        horizontalArrangement = Arrangement.spacedBy(12.mpx),
    ) {
        StageTool(
            stringResource(R.string.ost_addons_catalog_previous_page),
            icon = OwnTVIcon.CHEVRON_LEFT,
            onClick = { onMove(false) },
            enabled = window.start != 0,
        )
        Text(
            stringResource(R.string.ost_addons_catalog_page_range, window.start + 1, window.end, window.total),
            style = stageText(17, 500), color = StageColors.Muted,
            modifier = Modifier.padding(top = 10.mpx),
        )
        StageTool(
            stringResource(R.string.ost_addons_catalog_next_page),
            icon = OwnTVIcon.CHEVRON_DOWN,
            onClick = { onMove(true) },
            enabled = window.end < window.total,
        )
    }
}

@Composable
private fun AddonsDetailPage(
    state: AddonsUiState,
    route: AddonRoute.Detail,
    vm: AddonsViewModel,
    onBack: () -> Unit,
    onPlay: (PlaybackChoice) -> Unit,
    modifier: Modifier,
) {
    val preview = state.detailPreview ?: route.preview
    val meta = state.detail
    // Keep episode visibility on the same effective type that selected the stream-resolution path.
    val contentType = state.detailEffectiveType ?: route.type
    val title = meta?.name ?: preview.name
    val rowsFocus = remember { FocusRequester() }
    val streamsFocus = remember { FocusRequester() }
    val scroll = rememberScrollState()
    var focusedOnce by remember(route.id) { mutableStateOf(false) }
    LaunchedEffect(state.streams.isNotEmpty(), state.videos.isNotEmpty(), state.detailFailure, state.streamsFailure) {
        if (focusedOnce) return@LaunchedEffect
        val ready = state.streams.isNotEmpty() || state.videos.isNotEmpty() ||
            state.detailFailure != null || state.streamsFailure != null
        if (ready) {
            kotlinx.coroutines.delay(60)
            focusedOnce = runCatching { rowsFocus.requestFocus() }.getOrDefault(false)
        }
    }
    LaunchedEffect(state.selectedVideo?.id, state.streamsLoading, state.streams.size, state.streamsFailure) {
        if (state.selectedVideo == null || state.streamsLoading) return@LaunchedEffect
        kotlinx.coroutines.delay(80)
        runCatching { (if (state.streams.isNotEmpty()) streamsFocus else rowsFocus).requestFocus() }
        scroll.animateScrollTo(0)
    }
    StageFullPage(
        parents = listOf(route.catalogTitle),
        title = title,
        count = state.streams.size.takeIf { it > 0 }?.toString().orEmpty(),
        onBack = onBack,
        modifier = modifier,
        scroll = scroll,
        rowsFocus = rowsFocus,
        toolbar = {
            if (state.detailLoading || state.streamsLoading) OwnTVSpinner(Modifier.size(28.mpx))
        },
    ) {
        BoxWithConstraints(
            Modifier.fillMaxWidth().padding(horizontal = 22.mpx, vertical = 12.mpx),
        ) {
            val narrow = maxWidth < 420.dp
            val details: @Composable (Modifier) -> Unit = { columnModifier ->
                Column(columnModifier, verticalArrangement = Arrangement.spacedBy(8.mpx)) {
                    val info = listOfNotNull(
                        meta?.releaseInfo ?: preview.releaseInfo,
                        meta?.runtime,
                        (meta?.genres?.takeIf { it.isNotEmpty() } ?: preview.genres.takeIf { it.isNotEmpty() })
                            ?.joinToString(stringResource(R.string.ost_addons_list_separator)),
                    ).joinToString(stringResource(R.string.content_epg_bits_separator))
                    if (info.isNotBlank()) Text(info, style = stageText(17, 600), color = StageColors.Muted)
                    val description = meta?.description ?: preview.description
                    if (!description.isNullOrBlank()) {
                        Text(
                            description,
                            style = stageText(17, 500),
                            color = StageColors.Muted,
                            modifier = Modifier.widthIn(max = 900.mpx),
                        )
                    }
                }
            }
            if (narrow) {
                Column(verticalArrangement = Arrangement.spacedBy(12.mpx)) {
                    AddonPoster(meta?.poster ?: preview.poster, title, 110.mpx, 160.mpx)
                    details(Modifier.fillMaxWidth())
                }
            } else {
                Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(22.mpx)) {
                    AddonPoster(meta?.poster ?: preview.poster, title, 150.mpx, 220.mpx)
                    details(Modifier.weight(1f))
                }
            }
        }
        state.detailFailure?.let {
            Text(failureText(it), style = stageText(17, 600), color = StageColors.Danger, modifier = Modifier.padding(horizontal = 22.mpx, vertical = 6.mpx))
        }
        Text(
            stringResource(R.string.ost_addons_streams),
            style = stageText(18, 800),
            color = StageColors.Text,
            modifier = Modifier.padding(start = 22.mpx, top = 18.mpx, bottom = 4.mpx),
        )
        val streamsFailure = state.streamsFailure
        when {
            state.streamsLoading || (state.detailLoading && state.streams.isEmpty()) -> Box(
                Modifier.fillMaxWidth().padding(vertical = 20.mpx),
                contentAlignment = Alignment.Center,
            ) { OwnTVSpinner() }

            streamsFailure != null -> Text(
                failureText(streamsFailure),
                style = stageText(17, 600),
                color = StageColors.Danger,
                modifier = Modifier.padding(horizontal = 22.mpx, vertical = 6.mpx),
            )

            state.streams.isEmpty() && state.videos.isNotEmpty() && contentType != "tv" && contentType != "movie" && state.selectedVideo == null ->
                StageSettingsNote(stringResource(R.string.ost_addons_choose_video), null)

            state.streams.isEmpty() -> StageSettingsNote(stringResource(R.string.ost_addons_no_streams), null)

            else -> state.streams.forEachIndexed { index, stream ->
                val line = streamLine(stream)
                StageSettingRow(
                    icon = if (stream.playable) OwnTVIcon.PLAY else OwnTVIcon.WARNING,
                    title = streamTitle(stream) ?: stringResource(R.string.ost_addons_streams),
                    desc = line,
                    value = if (stream.playable) SettingValue.Opens(stringResource(R.string.ost_addons_play)) else null,
                    // Unsupported choices stay focusable so a remote can reach and read them; the
                    // press does nothing because there is no playable URL.
                    onClick = {
                        if (stream.playable) stream.url?.let { onPlay(PlaybackChoice(it, title, stream.mediaHeaders)) }
                    },
                    modifier = if (index == 0) Modifier.focusRequester(streamsFocus) else Modifier,
                )
            }
        }
        if (state.videos.isNotEmpty() && contentType != "tv" && contentType != "movie") {
            Text(
                stringResource(R.string.ost_addons_videos),
                style = stageText(18, 800),
                color = StageColors.Text,
                modifier = Modifier.padding(start = 22.mpx, top = 16.mpx, bottom = 4.mpx),
            )
            state.videos.forEach { video ->
                key(video.id) {
                    val label = videoLabel(video)
                    StageSettingRow(
                        icon = OwnTVIcon.PLAY_CIRCLE,
                        title = label,
                        desc = video.overview ?: video.released,
                        value = SettingValue.Opens(null),
                        onClick = { vm.selectVideo(video) },
                        marked = state.selectedVideo?.id == video.id,
                    )
                }
            }
        }
    }
}

@Composable
private fun AddonPoster(url: String?, name: String, width: androidx.compose.ui.unit.Dp, height: androidx.compose.ui.unit.Dp) {
    val valid = remember(url) { url?.let { AddonUrls.validateStream(it) } }
    val imageLoader = LocalAddonImageLoader.current ?: SingletonImageLoader.get(LocalContext.current)
    Box(
        Modifier
            .size(width, height)
            .clip(RoundedCornerShape(10.mpx))
            .background(StageColors.ControlFill),
        contentAlignment = Alignment.Center,
    ) {
        if (valid != null) {
            AsyncImage(
                model = valid.toString(),
                contentDescription = name,
                imageLoader = imageLoader,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        } else {
            Text(name.trim().take(1), style = stageText(24, 800), color = StageColors.Dim, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
private fun RemoveAddonDialog(name: String, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    tv.own.owntv.ui.stage.StageConfirm(
        title = stringResource(R.string.ost_addons_remove_title, name),
        body = stringResource(R.string.ost_addons_remove_body),
        confirm = stringResource(R.string.ost_addons_remove),
        onConfirm = onConfirm,
        onCancel = onDismiss,
        focusCancel = true,
    )
}

@Composable
private fun failureText(failure: AddonFailure): String = when (failure) {
    AddonFailure.INVALID_URL -> stringResource(R.string.ost_addons_error_invalid_url)
    AddonFailure.INVALID_MANIFEST -> stringResource(R.string.ost_addons_error_invalid_manifest)
    AddonFailure.INVALID_DATA -> stringResource(R.string.ost_addons_error_invalid_data)
    AddonFailure.NETWORK -> stringResource(R.string.ost_addons_error_network)
    AddonFailure.TOO_LARGE -> stringResource(R.string.ost_addons_error_too_large)
    AddonFailure.NOT_SUPPORTED -> stringResource(R.string.ost_addons_error_not_supported)
    AddonFailure.LIMIT -> pluralStringResource(
        R.plurals.ost_addons_error_limit,
        AddonLimits.MAX_ADDONS,
        AddonLimits.MAX_ADDONS,
    )
    AddonFailure.STORAGE -> stringResource(R.string.ost_addons_error_storage)
    AddonFailure.AUTHORIZATION -> stringResource(R.string.ost_addons_error_authorization)
}

@Composable
private fun addonSubtitle(entry: AddonEntry): String =
    listOfNotNull(
        entry.manifest.version,
        entry.manifest.types.takeIf { it.isNotEmpty() }?.joinToString(stringResource(R.string.ost_addons_list_separator)),
    ).joinToString(stringResource(R.string.content_epg_bits_separator))

@Composable
private fun catalogSubtitle(catalog: AddonCatalog): String =
    listOfNotNull(
        catalog.type,
        if (catalog.supportsSearch) stringResource(R.string.ost_addons_supports_search) else null,
        if (catalog.supportsSkip) stringResource(R.string.ost_addons_supports_skip) else null,
    ).joinToString(stringResource(R.string.content_epg_bits_separator))

private fun catalogIcon(type: String): OwnTVIcon = when (type) {
    "movie" -> OwnTVIcon.MOVIES
    "series" -> OwnTVIcon.SERIES
    "tv", "channel" -> OwnTVIcon.LIVE_TV
    else -> OwnTVIcon.LIST
}

@Composable
private fun videoLabel(video: AddonVideo): String = when {
    video.season != null && video.episode != null -> stringResource(
        R.string.ost_addons_episode,
        video.season,
        video.episode,
    ) + stringResource(R.string.content_epg_bits_separator) + video.title
    else -> video.title
}

@Composable
private fun streamTitle(stream: AddonStream): String? =
    stream.name?.takeIf { it.isNotBlank() }
        ?: stream.title?.takeIf { it.isNotBlank() }
        ?: stream.filename?.takeIf { it.isNotBlank() }

@Composable
private fun streamLine(stream: AddonStream): String? {
    if (!stream.playable) return unsupportedLabel(stream.unsupported)
    return listOfNotNull(stream.title, stream.description)
        .distinct()
        .joinToString(stringResource(R.string.content_epg_bits_separator))
        .takeIf { it.isNotBlank() }
}

@Composable
private fun unsupportedLabel(reason: AddonUnsupported?): String = stringResource(
    when (reason) {
        AddonUnsupported.TORRENT -> R.string.ost_addons_stream_unsupported_torrent
        AddonUnsupported.YOUTUBE -> R.string.ost_addons_stream_unsupported_youtube
        AddonUnsupported.EXTERNAL -> R.string.ost_addons_stream_unsupported_external
        AddonUnsupported.USENET -> R.string.ost_addons_stream_unsupported_usenet
        AddonUnsupported.HEADERS -> R.string.ost_addons_stream_unsupported_headers
        AddonUnsupported.INVALID_URL -> R.string.ost_addons_stream_unsupported_url
        AddonUnsupported.OTHER, null -> R.string.ost_addons_stream_unsupported_other
    },
)
