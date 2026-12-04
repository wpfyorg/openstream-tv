package tv.own.owntv.features.catalog

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.tv.material3.Text
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.dropWhile
import tv.own.owntv.R
import tv.own.owntv.providers.catalog.ProviderChannel
import tv.own.owntv.providers.catalog.ProviderProgramme
import tv.own.owntv.ui.components.OwnTVIcon
import tv.own.owntv.ui.components.OwnTVSpinner
import tv.own.owntv.ui.format.rememberSystemTimeFormatter
import tv.own.owntv.ui.stage.StageButton
import tv.own.owntv.ui.stage.StageFocus
import tv.own.owntv.ui.theme.StageRadii
import tv.own.owntv.ui.stage.StageSurface
import tv.own.owntv.ui.stage.StageTool
import tv.own.owntv.ui.theme.StageColors
import tv.own.owntv.ui.theme.mpx
import tv.own.owntv.ui.theme.stageAccent
import tv.own.owntv.ui.theme.stageText

private const val MAX_VISIBLE_GUIDE_ROWS = 24
private val GuideLabelWidth = 320.mpx
private val GuideRowHeight = 64.mpx

/**
 * Scrolls the row the grid is about to focus into view unless it is already visible. Visibility is
 * matched by the row's stable item key, not its index: a lazy list that kept a late viewport (or a
 * frame from the previous category) can occupy the target index with a different channel, and
 * treating that as "already visible" would leave focus and the first guide read waiting for a row
 * that never arrives. [targetIndex] is still what [LazyListState.scrollToItem] needs. Callers pass
 * an index bounded by their non-empty list, and cancellation is left to propagate so an effect that
 * is torn down mid-scroll does not publish a positioned row it never reached.
 */
private suspend fun scrollToVisibleRow(listState: LazyListState, targetIndex: Int, targetKey: Any) {
    if (listState.layoutInfo.visibleItemsInfo.none { it.key == targetKey }) {
        listState.scrollToItem(targetIndex)
    }
}

/**
 * The row the screen opens or focuses: the channel the viewer came from when it is still shown,
 * otherwise the first row. Callers only pass non-empty lists.
 */
private fun List<ProviderChannel>.resolvedRowIndex(selectedChannelId: String?): Int =
    indexOfFirst { it.id == selectedChannelId }.takeIf { it >= 0 } ?: 0

/**
 * The television catalogue: header navigation, a category strip, then either the two-pane Channels
 * board or the aligned, time-based Guide. Back leaves the Guide for Channels first, then exits.
 */
@Composable
internal fun ProviderCatalogTv(
    state: CatalogUiState,
    vm: ProviderCatalogViewModel,
    onOpenProviders: () -> Unit,
    onExit: () -> Unit,
    canWatchLive: Boolean,
    onWatchLive: (ProviderChannel, List<ProviderChannel>) -> Unit,
    restoreFocusChannelId: String?,
    onFocusRestored: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val zone = remember { ZoneId.systemDefault() }
    val now = rememberCatalogNow()
    val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
    val categories = remember(state.channels) { categoriesFor(state.channels) }
    var tab by remember(state.revision) { mutableStateOf(CatalogTab.CHANNELS) }
    var category by remember(state.revision) { mutableStateOf<String?>(null) }
    var selectedChannelId by remember(state.revision) { mutableStateOf<String?>(null) }

    LaunchedEffect(state.channels, category) {
        selectedChannelId = resolveSelectedChannelId(state.channels, category, selectedChannelId)
    }
    // Channels renders today's schedule: returning from a Tomorrow guide view (or a day rollover
    // while Channels is open) restores the current day so the detail pane and row subtitles move
    // back to "On now". Guide keeps its own day selection, so Tomorrow stays browsable there.
    LaunchedEffect(tab, today, state.revision, state.day) {
        if (tab == CatalogTab.CHANNELS && state.day != today) vm.selectDay(today)
    }
    // Each tab owns its bounded guide window: Channels asks for its visible channel rows (which
    // includes the selected detail), the Guide for its visible guide rows. Neither overwrites the
    // other while hidden, and both are idempotent for the same revision/day/ids in the ViewModel.

    BackHandler {
        if (tab == CatalogTab.GUIDE) tab = CatalogTab.CHANNELS else onExit()
    }

    Column(modifier.fillMaxSize().background(tv.own.owntv.ui.theme.LocalStagePalette.current.page).safeDrawingPadding()) {
        Row(
            Modifier
                .fillMaxWidth()
                .padding(start = 96.mpx, end = 64.mpx, top = 72.mpx)
                .height(64.mpx),
            horizontalArrangement = Arrangement.spacedBy(8.mpx),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                stringResource(R.string.ost_app_name),
                style = stageText(42, 800),
                color = StageColors.Text,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.width(24.mpx))
            CatalogNavTab(
                label = stringResource(R.string.catalog_tab_channels),
                selected = tab == CatalogTab.CHANNELS,
                onClick = { tab = CatalogTab.CHANNELS },
            )
            CatalogNavTab(
                label = stringResource(R.string.catalog_tab_guide),
                selected = tab == CatalogTab.GUIDE,
                onClick = { tab = CatalogTab.GUIDE },
            )
            Spacer(Modifier.weight(1f))
            CatalogProviderPill(state.activeProvider, onOpenProviders)
        }

        CatalogCategoryRow(
            categories = categories,
            selected = category,
            onSelect = { category = it },
            modifier = Modifier.padding(top = 30.mpx),
        )

        when {
            state.channelsLoad == CatalogLoad.LOADING || state.channelsLoad == CatalogLoad.IDLE -> {
                CatalogLoadBox()
            }

            state.channelsLoad == CatalogLoad.UNAVAILABLE -> {
                CatalogMessageBox(
                    title = stringResource(R.string.catalog_channels_unavailable_title),
                    body = stringResource(R.string.catalog_channels_unavailable_body),
                )
            }

            state.channelsLoad == CatalogLoad.FAILED -> {
                CatalogMessageBox(
                    title = stringResource(R.string.catalog_channels_failed_title),
                    body = stringResource(R.string.catalog_channels_failed_body),
                    action = {
                        StageButton(
                            text = stringResource(R.string.catalog_retry_channels),
                            onClick = vm::retryCatalog,
                            height = 56.mpx,
                            textSize = 19,
                        )
                    },
                )
            }

            state.channels.isEmpty() -> {
                CatalogMessageBox(
                    title = stringResource(R.string.catalog_channels_empty_title),
                    body = stringResource(R.string.catalog_channels_empty_body),
                )
            }

            tab == CatalogTab.CHANNELS -> {
                TvChannels(
                    state = state,
                    vm = vm,
                    category = category,
                    selectedChannelId = selectedChannelId,
                    onSelectChannel = { selectedChannelId = it },
                    onOpenGuide = { id ->
                        selectedChannelId = id
                        tab = CatalogTab.GUIDE
                    },
                    canWatchLive = canWatchLive,
                    onWatchLive = onWatchLive,
                    restoreFocusChannelId = restoreFocusChannelId,
                    onFocusRestored = onFocusRestored,
                    now = now,
                    today = today,
                    zone = zone,
                    modifier = Modifier.weight(1f),
                )
            }

            else -> {
                TvGuide(
                    state = state,
                    vm = vm,
                    category = category,
                    selectedChannelId = selectedChannelId,
                    onSelectChannel = { selectedChannelId = it },
                    now = now,
                    today = today,
                    zone = zone,
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}

@Composable
private fun TvChannels(
    state: CatalogUiState,
    vm: ProviderCatalogViewModel,
    category: String?,
    selectedChannelId: String?,
    onSelectChannel: (String) -> Unit,
    onOpenGuide: (String) -> Unit,
    canWatchLive: Boolean,
    onWatchLive: (ProviderChannel, List<ProviderChannel>) -> Unit,
    restoreFocusChannelId: String?,
    onFocusRestored: () -> Unit,
    now: Long,
    today: LocalDate,
    zone: ZoneId,
    modifier: Modifier = Modifier,
) {
    val channels = remember(state.channels, category) { channelsInCategory(state.channels, category) }
    val listState = rememberLazyListState()
    val rowFocus = remember { mutableMapOf<String, FocusRequester>() }
    var focusRequested by remember(state.revision, state.day, category) { mutableStateOf(false) }
    // One day-filtered index for every row and the detail pane; the provider list is not re-filtered
    // and re-sorted per item or per recomposition.
    val dayProgrammes = remember(state.programmes, state.day, state.revision, zone) {
        programmesByChannelForDay(state.programmes, state.day, zone)
    }

    // Only the visible channel rows are asked for guide data; opening Channels never triggers a
    // provider-wide guide download. The selected detail is one of these rows.
    LaunchedEffect(listState, state.revision, state.day, channels) {
        snapshotFlow {
            listState.layoutInfo.visibleItemsInfo
                .mapNotNull { channels.getOrNull(it.index)?.id }
                .distinct()
        }
            .distinctUntilChanged()
            .collect { ids -> if (ids.isNotEmpty()) vm.loadGuide(ids.take(MAX_VISIBLE_GUIDE_ROWS)) }
    }

    // Returning from the player names the channel it launched, not whichever row this revision
    // reopened on: a resolver-owned credential refresh can re-key the catalogue while the tune
    // plays, so the fresh detail pane starts on the first channel. Select the requested channel
    // before the detail offers its action. When the catalogue no longer shows it, clear the request
    // and keep the ordinary fallback selection instead of leaving focus pending for a row the
    // viewer would only reach by navigating there later.
    LaunchedEffect(restoreFocusChannelId, channels) {
        val targetId = restoreFocusChannelId ?: return@LaunchedEffect
        // A catalogue reload can emit an empty list before the same channels return. Keep the
        // request pending for that transient case instead of clearing it, so the launch row
        // still regains focus once the reloaded channels compose.
        if (channels.isEmpty()) return@LaunchedEffect
        val targetIndex = channels.indexOfFirst { it.id == targetId }
        if (targetIndex < 0) {
            onFocusRestored()
            return@LaunchedEffect
        }
        // A re-keyed list starts at the top, so bring the launch row back into view; an untouched
        // list already shows it and is left where the viewer had it.
        scrollToVisibleRow(listState, targetIndex, targetId)
        // The detail action is the restore target; keep the row-focus latch closed so the initial
        // row landing below cannot pull focus back off it.
        focusRequested = true
        onSelectChannel(targetId)
    }

    LaunchedEffect(channels.isNotEmpty(), category, restoreFocusChannelId) {
        if (focusRequested || restoreFocusChannelId != null || channels.isEmpty()) return@LaunchedEffect
        val targetIndex = channels.indexOfFirst { it.id == selectedChannelId }.takeIf { it >= 0 } ?: 0
        val target = channels[targetIndex]
        scrollToVisibleRow(listState, targetIndex, target.id)
        repeat(10) {
            delay(60)
            if (runCatching { rowFocus.getOrPut(target.id) { FocusRequester() }.requestFocus() }.getOrDefault(false)) {
                focusRequested = true
                onSelectChannel(target.id)
                return@LaunchedEffect
            }
        }
    }

    Row(
        modifier
            .fillMaxWidth()
            .padding(start = 96.mpx, end = 64.mpx, top = 24.mpx, bottom = 40.mpx),
        horizontalArrangement = Arrangement.spacedBy(32.mpx),
    ) {
        LazyColumn(
            state = listState,
            modifier = Modifier.weight(1.12f).fillMaxHeight().focusGroup(),
            verticalArrangement = Arrangement.spacedBy(8.mpx),
            contentPadding = PaddingValues(bottom = 16.mpx),
        ) {
            itemsIndexed(channels, key = { _, channel -> channel.id }) { _, channel ->
                val guide = dayProgrammes[channel.id].orEmpty()
                val onNow = if (state.day == today) programmeAt(guide, now) else null
                val subtitle = onNow?.title ?: catalogCategoryLabel(channel.category)
                TvChannelRow(
                    channel = channel,
                    subtitle = subtitle,
                    selected = channel.id == selectedChannelId,
                    focusRequester = rowFocus.getOrPut(channel.id) { FocusRequester() },
                    onClick = { onOpenGuide(channel.id) },
                    onFocused = { onSelectChannel(channel.id) },
                )
            }
        }

        val selected = channels.firstOrNull { it.id == selectedChannelId }
        TvChannelDetail(
            state = state,
            vm = vm,
            channel = selected,
            channelProgrammes = selected?.let { dayProgrammes[it.id].orEmpty() }.orEmpty(),
            now = now,
            today = today,
            onOpenGuide = { selected?.let { onOpenGuide(it.id) } },
            canWatchLive = canWatchLive,
            onWatchLive = { selected?.let { onWatchLive(it, channels) } },
            restoreFocusChannelId = restoreFocusChannelId,
            onFocusRestored = onFocusRestored,
            modifier = Modifier.weight(1f).fillMaxHeight(),
        )
    }
}

@Composable
private fun TvChannelRow(
    channel: ProviderChannel,
    subtitle: String,
    selected: Boolean,
    focusRequester: FocusRequester,
    onClick: () -> Unit,
    onFocused: () -> Unit,
) {
    val shape = RoundedCornerShape(StageRadii.Row)

    StageSurface(
        onClick = onClick,
        radius = StageRadii.Row,
        modifier = Modifier
            .fillMaxWidth()
            .height(84.mpx)
            .focusRequester(focusRequester)
            .onFocusChanged { if (it.isFocused) onFocused() },
        focusStyle = StageFocus.FX,
        idle = Modifier.background(StageColors.Ink.copy(alpha = if (selected) 0.085f else 0.05f), shape),
    ) { isFocused ->
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 20.mpx),
            horizontalArrangement = Arrangement.spacedBy(16.mpx),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            CatalogLogo(channel, Modifier.size(56.mpx))
            Column(Modifier.weight(1f)) {
                Text(
                    channel.name,
                    style = stageText(22, 700),
                    color = if (isFocused) StageColors.FxText else StageColors.Text,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (subtitle.isNotBlank()) {
                    Text(
                        subtitle,
                        style = stageText(16, 500),
                        color = if (isFocused) StageColors.FxLine else StageColors.Muted,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(top = 3.mpx),
                    )
                }
            }
            OwnTVIcon(
                OwnTVIcon.CHEVRON,
                tint = if (isFocused) StageColors.FxText else StageColors.Dim,
                modifier = Modifier.size(22.mpx),
            )
        }
    }
}

@Composable
private fun TvChannelDetail(
    state: CatalogUiState,
    vm: ProviderCatalogViewModel,
    channel: ProviderChannel?,
    channelProgrammes: List<ProviderProgramme>,
    now: Long,
    today: LocalDate,
    onOpenGuide: () -> Unit,
    canWatchLive: Boolean,
    onWatchLive: () -> Unit,
    restoreFocusChannelId: String?,
    onFocusRestored: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val a = stageAccent
    val watchFocus = remember { FocusRequester() }
    val guideFocus = remember { FocusRequester() }
    LaunchedEffect(restoreFocusChannelId, channel?.id, canWatchLive) {
        if (channel != null && restoreFocusChannelId == channel.id) {
            runCatching {
                if (canWatchLive) watchFocus.requestFocus() else guideFocus.requestFocus()
            }
            onFocusRestored()
        }
    }
    Column(
        modifier
            .background(StageColors.Ink.copy(alpha = 0.055f), RoundedCornerShape(StageRadii.Sheet))
            .padding(horizontal = 32.mpx, vertical = 30.mpx),
    ) {
        if (channel == null) {
            CatalogMessage(
                title = stringResource(R.string.catalog_select_channel),
                modifier = Modifier.fillMaxSize(),
            )
            return@Column
        }

        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(18.mpx),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            CatalogLogo(channel, Modifier.size(64.mpx), textStyle = stageText(24, 800))
            Column(Modifier.weight(1f)) {
                Text(
                    channel.name,
                    style = stageText(44, 800),
                    color = StageColors.Text,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                channel.category?.takeIf { it.isNotBlank() }?.let {
                    Text(
                        catalogCategoryLabel(it),
                        style = stageText(17, 600),
                        color = StageColors.Muted,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(top = 4.mpx),
                    )
                }
            }
        }

        Box(
            Modifier
                .fillMaxWidth()
                .padding(top = 24.mpx, bottom = 18.mpx)
                .height(1.mpx)
                .background(StageColors.Ink.copy(alpha = 0.1f)),
        )

        when (state.guideLoad) {
            CatalogLoad.LOADING, CatalogLoad.IDLE -> {
                Row(
                    Modifier.fillMaxWidth().padding(top = 24.mpx),
                    horizontalArrangement = Arrangement.spacedBy(12.mpx),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    OwnTVSpinner(sizeDp = 22)
                    Text(
                        stringResource(R.string.catalog_guide_loading),
                        style = stageText(19, 600),
                        color = StageColors.Muted,
                    )
                }
            }

            CatalogLoad.UNAVAILABLE -> {
                Text(
                    stringResource(R.string.catalog_guide_unavailable),
                    style = stageText(19, 400),
                    color = StageColors.Muted,
                    modifier = Modifier.padding(top = 12.mpx),
                )
            }

            CatalogLoad.FAILED -> {
                Text(
                    stringResource(R.string.catalog_guide_failed_body),
                    style = stageText(19, 400),
                    color = StageColors.Muted,
                )
                StageButton(
                    text = stringResource(R.string.catalog_retry_guide),
                    onClick = vm::retryGuide,
                    modifier = Modifier.padding(top = 16.mpx),
                    height = 56.mpx,
                    textSize = 19,
                )
            }

            CatalogLoad.READY -> {
                val programmes = channelProgrammes
                val isToday = state.day == today
                val onNow = if (isToday) programmeAt(programmes, now) else null
                val next = if (isToday) {
                    nextProgramme(programmes, onNow?.endMillis ?: now)
                } else {
                    programmes.getOrNull(1)
                }
                val first = if (isToday) null else programmes.getOrNull(0)

                if (programmes.isEmpty()) {
                    Text(
                        stringResource(R.string.catalog_guide_empty),
                        style = stageText(19, 400),
                        color = StageColors.Muted,
                        modifier = Modifier.padding(top = 12.mpx),
                    )
                } else {
                    if (isToday) {
                        TvProgrammeBlock(
                            label = stringResource(R.string.catalog_on_now),
                            programme = onNow,
                            empty = stringResource(R.string.catalog_nothing_now),
                            accent = a.accent,
                        )
                        TvProgrammeBlock(
                            label = stringResource(R.string.catalog_up_next),
                            programme = next,
                            empty = null,
                            accent = a.accent,
                        )
                    } else {
                        TvProgrammeBlock(
                            label = stringResource(R.string.catalog_on_day, catalogDayLabel(state.day, today)),
                            programme = first,
                            empty = null,
                            accent = a.accent,
                        )
                        TvProgrammeBlock(
                            label = stringResource(R.string.catalog_next),
                            programme = next,
                            empty = null,
                            accent = a.accent,
                        )
                    }
                }
            }
        }

        Spacer(Modifier.weight(1f))
        Row(
            Modifier.padding(top = 20.mpx),
            horizontalArrangement = Arrangement.spacedBy(12.mpx),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (canWatchLive) {
                CatalogWatchLiveButton(
                    text = stringResource(R.string.native_playback_watch_live),
                    onClick = onWatchLive,
                    modifier = Modifier
                        .height(56.mpx)
                        .focusRequester(watchFocus),
                )
            }
            StageButton(
                text = stringResource(R.string.catalog_open_guide),
                onClick = onOpenGuide,
                modifier = Modifier
                    .height(56.mpx)
                    .focusRequester(guideFocus),
                trailingIcon = OwnTVIcon.CHEVRON,
                height = 56.mpx,
                textSize = 19,
            )
        }
    }
}

@Composable
private fun TvProgrammeBlock(
    label: String,
    programme: ProviderProgramme?,
    empty: String?,
    accent: Color,
) {
    if (programme == null && empty == null) return
    Column(Modifier.padding(top = 14.mpx)) {
        Text(
            label,
            style = stageText(17, 700),
            color = accent,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (programme != null) {
            Text(
                programme.title,
                style = stageText(34, 800),
                color = StageColors.Text,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 6.mpx),
            )
            Text(
                catalogTimeRange(programme.startMillis, programme.endMillis),
                style = stageText(18, 500),
                color = StageColors.Muted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 4.mpx),
            )
            programme.description?.takeIf { it.isNotBlank() }?.let {
                Text(
                    it,
                    style = stageText(17, 400),
                    color = StageColors.Muted,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 8.mpx),
                )
            }
        } else if (empty != null) {
            Text(
                empty,
                style = stageText(19, 400),
                color = StageColors.Muted,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 6.mpx),
            )
        }
    }
}

@Composable
private fun TvGuide(
    state: CatalogUiState,
    vm: ProviderCatalogViewModel,
    category: String?,
    selectedChannelId: String?,
    onSelectChannel: (String) -> Unit,
    now: Long,
    today: LocalDate,
    zone: ZoneId,
    modifier: Modifier = Modifier,
) {
    val guideChannels = remember(state.channels, category) { channelsInCategory(state.channels, category) }
    val listState = rememberLazyListState()
    val rowFocus = remember { mutableMapOf<String, FocusRequester>() }
    val overlayFocus = remember { FocusRequester() }
    val retryFocus = remember { FocusRequester() }
    val measurer = rememberTextMeasurer(cacheSize = 128)
    var windowStart by remember(state.revision, state.day) {
        mutableLongStateOf(guideWindowStart(state.day, System.currentTimeMillis(), zone))
    }
    var cursorTime by remember(state.revision, state.day) {
        mutableLongStateOf(initialGuideCursor(state.day, now, zone))
    }
    var focusedIndex by remember(state.revision) { mutableIntStateOf(-1) }
    var gridHasFocus by remember(state.revision) { mutableStateOf(false) }
    var inCellMode by remember(state.revision, state.day) { mutableStateOf(false) }
    var focusRequested by remember(state.revision) { mutableStateOf(false) }
    // The row the initial viewport resolved to for this revision/day/category, and whether that row
    // has been read. The overlay can block focus, but not programmatic scrolling, so positioning is
    // not gated by it. The read latch outlives later effect restarts so a guide-data refresh cannot
    // re-arm the guard once the viewer has scrolled the D-pad away from the initial row.
    var positionedRowId by remember(state.revision, state.day, category) { mutableStateOf<String?>(null) }
    var initialRowRead by remember(state.revision, state.day, category) { mutableStateOf(false) }

    // One day-filtered index for every row, the empty check and the footer. The provider list is
    // never re-filtered per row, per D-pad move or per 30-second clock tick.
    val dayProgrammes = remember(state.programmes, state.day, state.revision, zone) {
        programmesByChannelForDay(state.programmes, state.day, zone)
    }
    val windowEnd = guideWindowEnd(windowStart, state.day, zone)
    // Stepping works across the selected day, so the cursor can leave the fixed window and the
    // LaunchedEffect below scrolls to it. Drawing and the footer still clip to the window.
    val dayStart = dayStartMillis(state.day, zone)
    val dayEnd = dayEndMillis(state.day, zone)
    // A pending read keeps the grid interactive: rows the ViewModel still holds keep drawing, and
    // rows with no data yet show a loading hint instead of a premature "No programme".
    val guideReadPending = state.guideLoad == CatalogLoad.LOADING || state.guideLoad == CatalogLoad.IDLE
    val overlayActive = when (state.guideLoad) {
        CatalogLoad.READY -> guideChannels.isEmpty()
        CatalogLoad.LOADING -> !focusRequested
        else -> true
    }

    fun channelProgrammes(channel: ProviderChannel?): List<ProviderProgramme> =
        channel?.let { dayProgrammes[it.id] }.orEmpty()

    // Position the selected channel before the first visible-window read. A loading/error overlay
    // can keep focus off the grid, but the list is still composed, so this makes the initial request
    // (and Retry, which repeats the requested ids) cover the channel the viewer opened instead of
    // the top rows. Once placed it is a no-op, so D-pad focus moves never scroll the grid.
    LaunchedEffect(state.revision, state.day, category, guideChannels, selectedChannelId) {
        if (positionedRowId != null || guideChannels.isEmpty()) return@LaunchedEffect
        val targetIndex = guideChannels.resolvedRowIndex(selectedChannelId)
        val targetId = guideChannels[targetIndex].id
        // Always apply the resolved index rather than trusting key visibility: a previous
        // category's viewport can hold the same channel key at a different position, and skipping
        // the scroll would publish a row the viewport was never moved to.
        listState.scrollToItem(targetIndex)
        // Publish the resolved row only after positioning completes. If this effect is cancelled
        // during the scroll, the next run still sees an unpositioned viewport and retries instead
        // of leaving the first-read guard waiting forever.
        positionedRowId = targetId
    }

    // Visible rows are the only guide window requested from the provider. The list is capped so a
    // fling cannot turn into a catalogue-wide request. It stays composed under the overlay, so a
    // loading/error/empty overlay still infers the visible window for the next read. Waiting for
    // [positionedRowId] keeps the first read on the positioned viewport rather than stale top rows.
    LaunchedEffect(listState, state.revision, state.day, guideChannels, positionedRowId) {
        val initialRowId = positionedRowId ?: return@LaunchedEffect
        // Identify visible rows by their stable lazy key instead of their index: a frame captured
        // before a category change can still hold the old item count, and an index would alias to a
        // different channel in the new, shorter list.
        val guideChannelIds = guideChannels.map { it.id }.toSet()
        // If the catalogue replaced the positioned channel before the first read, there is no row
        // left to wait for; read the current viewport instead of stalling forever.
        val guardId = initialRowId.takeIf(guideChannelIds::contains)
        snapshotFlow {
            listState.layoutInfo.visibleItemsInfo
                .mapNotNull { (it.key as? String)?.takeIf(guideChannelIds::contains) }
                .distinct()
        }
            .dropWhile { ids -> !initialRowRead && guardId != null && guardId !in ids }
            .distinctUntilChanged()
            .collect { ids ->
                if (ids.isEmpty()) return@collect
                initialRowRead = true
                vm.loadGuide(ids.take(MAX_VISIBLE_GUIDE_ROWS))
            }
    }

    // A provider revision/day change (or an overlay that was hiding the grid) invalidates the
    // initial-focus latch, so the grid is focused again when it is actually visible.
    LaunchedEffect(overlayActive) {
        if (overlayActive) focusRequested = false
    }

    LaunchedEffect(guideChannels.isNotEmpty(), category, state.day, overlayActive) {
        if (overlayActive || focusRequested || guideChannels.isEmpty()) return@LaunchedEffect
        // Open on the channel the user came from (Channels, or the provider's guide action), not
        // always the first row. A category switch naturally falls back to the first row.
        val targetIndex = guideChannels.resolvedRowIndex(selectedChannelId)
        val target = guideChannels[targetIndex]
        scrollToVisibleRow(listState, targetIndex, target.id)
        repeat(10) {
            delay(60)
            if (runCatching { rowFocus.getOrPut(target.id) { FocusRequester() }.requestFocus() }.getOrDefault(false)) {
                focusRequested = true
                onSelectChannel(target.id)
                focusedIndex = targetIndex
                return@LaunchedEffect
            }
        }
    }

    // Focus the overlay's own action, never a hidden row behind it. FAILED focuses Retry; the
    // informational overlays take focus on their panel so D-pad does not fall through the grid.
    LaunchedEffect(overlayActive, state.guideLoad) {
        if (!overlayActive) return@LaunchedEffect
        delay(40)
        val target = if (state.guideLoad == CatalogLoad.FAILED) retryFocus else overlayFocus
        runCatching { target.requestFocus() }
    }

    // Focus actually left the grid: clear the cell cursor so Back is not trapped in the toolbar.
    LaunchedEffect(gridHasFocus) {
        if (!gridHasFocus) inCellMode = false
    }

    // Moving the programme cursor keeps it in view by shifting the fixed 4-hour window. The window
    // only follows a cursor that the viewer moved; Earlier/Later/Now themselves anchor the cursor
    // inside their new window, so they are not undone here.
    LaunchedEffect(cursorTime, inCellMode) {
        if (!inCellMode) return@LaunchedEffect
        val end = guideWindowEnd(windowStart, state.day, zone)
        if (cursorTime < windowStart || cursorTime >= end) {
            windowStart = clampWindowStart(cursorTime - 30L * 60_000L, state.day, zone)
        }
    }

    BackHandler(enabled = inCellMode) { inCellMode = false }

    Column(modifier.fillMaxWidth()) {
        Row(
            Modifier
                .fillMaxWidth()
                .padding(start = 96.mpx, end = 64.mpx, top = 24.mpx),
            horizontalArrangement = Arrangement.spacedBy(8.mpx),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            CatalogDayChip(
                label = stringResource(R.string.catalog_today),
                selected = state.day == today,
                onClick = { vm.selectDay(today) },
            )
            CatalogDayChip(
                label = stringResource(R.string.catalog_tomorrow),
                selected = state.day == today.plusDays(1),
                onClick = { vm.selectDay(today.plusDays(1)) },
            )
            Spacer(Modifier.width(12.mpx))
            StageTool(
                text = stringResource(R.string.catalog_earlier),
                icon = OwnTVIcon.CHEVRON_LEFT,
                onClick = {
                    // Anchor the cursor to the shifted window; leaving it at the old instant made the
                    // next Center/Right see an out-of-window time and snap the window back.
                    windowStart = shiftGuideWindow(windowStart, -GUIDE_WINDOW_SHIFT_MINUTES, state.day, zone)
                    cursorTime = windowStart
                },
            )
            StageTool(
                text = stringResource(R.string.catalog_later),
                icon = OwnTVIcon.CHEVRON,
                onClick = {
                    windowStart = shiftGuideWindow(windowStart, GUIDE_WINDOW_SHIFT_MINUTES, state.day, zone)
                    cursorTime = windowStart
                },
            )
            StageTool(
                text = stringResource(R.string.catalog_now),
                icon = OwnTVIcon.NOW,
                onClick = {
                    if (state.day != today) {
                        vm.selectDay(today)
                    } else {
                        windowStart = guideWindowStart(today, now, zone)
                        cursorTime = now
                    }
                },
            )
            Spacer(Modifier.weight(1f))
            Text(
                catalogDayLabel(state.day, today),
                style = stageText(18, 700),
                color = StageColors.Muted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }

        Box(
            Modifier
                .fillMaxWidth()
                .weight(1f)
                .padding(start = 96.mpx, end = 64.mpx, top = 12.mpx),
        ) {
            Column(Modifier.fillMaxSize()) {
                Row(Modifier.fillMaxWidth().height(38.mpx), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        stringResource(R.string.catalog_channel_column),
                        style = stageText(15, 700),
                        color = StageColors.Muted,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.width(GuideLabelWidth).padding(start = 8.mpx),
                    )
                    CatalogGuideRuler(
                        windowStart = windowStart,
                        windowEnd = windowEnd,
                        zone = zone,
                        measurer = measurer,
                        modifier = Modifier.weight(1f).fillMaxHeight(),
                    )
                }

                LazyColumn(
                    state = listState,
                    modifier = Modifier
                        .fillMaxSize()
                        .focusGroup()
                        .onFocusChanged { gridHasFocus = it.hasFocus },
                    verticalArrangement = Arrangement.spacedBy(6.mpx),
                    contentPadding = PaddingValues(bottom = 12.mpx),
                ) {
                    itemsIndexed(guideChannels, key = { _, channel -> channel.id }) { index, channel ->
                        val programmes = channelProgrammes(channel)
                        val lanePending = guideReadPending && programmes.isEmpty()
                        val isFocusedRow = !overlayActive && gridHasFocus && focusedIndex == index
                        TvGuideRow(
                            channel = channel,
                            programmes = programmes,
                            windowStart = windowStart,
                            windowEnd = windowEnd,
                            now = now,
                            highlightTime = if (isFocusedRow) cursorTime else null,
                            focused = isFocusedRow,
                            interactive = !overlayActive,
                            pending = lanePending,
                            focusRequester = rowFocus.getOrPut(channel.id) { FocusRequester() },
                            measurer = measurer,
                            inCellMode = inCellMode,
                            onFocused = {
                                // Vertical row moves must not drag the cursor/window backwards: keep
                                // the anchor and let the row highlight only a programme that covers it.
                                focusedIndex = index
                                onSelectChannel(channel.id)
                            },
                            onEnterCell = {
                                inCellMode = true
                                if (cursorTime < windowStart || cursorTime >= windowEnd) {
                                    cursorTime = windowStart
                                }
                            },
                            onStep = { delta ->
                                val next = stepProgrammeStart(
                                    programmes,
                                    cursorTime,
                                    delta,
                                    dayStart,
                                    dayEnd,
                                )
                                if (next != null && (
                                    (delta < 0 && next < cursorTime) || (delta > 0 && next > cursorTime)
                                )) {
                                    cursorTime = next
                                }
                            },
                            onSelect = { inCellMode = false },
                            onExitCell = { inCellMode = false },
                        )
                    }
                }
            }

            when {
                overlayActive && (state.guideLoad == CatalogLoad.LOADING || state.guideLoad == CatalogLoad.IDLE) -> GuideOverlay(
                    modifier = Modifier.focusRequester(overlayFocus).focusable(),
                ) {
                    OwnTVSpinner(sizeDp = 32)
                    Text(
                        stringResource(R.string.catalog_guide_loading),
                        style = stageText(20, 600),
                        color = StageColors.Muted,
                    )
                }

                state.guideLoad == CatalogLoad.UNAVAILABLE -> GuideOverlay(
                    modifier = Modifier.focusRequester(overlayFocus).focusable(),
                ) {
                    CatalogMessage(
                        title = stringResource(R.string.catalog_guide_unavailable),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }

                state.guideLoad == CatalogLoad.FAILED -> GuideOverlay {
                    CatalogMessage(
                        title = stringResource(R.string.catalog_guide_failed_title),
                        body = stringResource(R.string.catalog_guide_failed_body),
                        modifier = Modifier.fillMaxWidth(),
                        action = {
                            StageButton(
                                text = stringResource(R.string.catalog_retry_guide),
                                onClick = vm::retryGuide,
                                modifier = Modifier.focusRequester(retryFocus),
                                height = 56.mpx,
                                textSize = 19,
                            )
                        },
                    )
                }

                state.guideLoad == CatalogLoad.READY && guideChannels.isEmpty() -> GuideOverlay(
                    modifier = Modifier.focusRequester(overlayFocus).focusable(),
                ) {
                    CatalogMessage(
                        title = stringResource(R.string.catalog_guide_empty),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }

        val selected = guideChannels.firstOrNull { it.id == selectedChannelId }
            ?: guideChannels.getOrNull(focusedIndex)
        val cursor = selected?.let {
            cursorProgramme(channelProgrammes(it), cursorTime, windowStart, windowEnd)
        }
        TvGuideFooter(selected, cursor, now)
    }
}

@Composable
private fun CatalogDayChip(label: String, selected: Boolean, onClick: () -> Unit) {
    CatalogCategoryChip(label = label, selected = selected, onClick = onClick)
}

@Composable
private fun GuideOverlay(
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    // Opaque enough that the "No programme" lanes behind the message cannot read through, and a
    // single focus target so the D-pad cannot reach the hidden grid.
    val page = tv.own.owntv.ui.theme.LocalStagePalette.current.page
    Box(
        modifier
            .fillMaxSize()
            .padding(top = 38.mpx)
            .background(page.copy(alpha = 0.96f), RoundedCornerShape(StageRadii.Row)),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.mpx),
            modifier = Modifier.padding(24.mpx),
        ) { content() }
    }
}

@Composable
private fun TvGuideRow(
    channel: ProviderChannel,
    programmes: List<ProviderProgramme>,
    windowStart: Long,
    windowEnd: Long,
    now: Long,
    highlightTime: Long?,
    focused: Boolean,
    interactive: Boolean,
    pending: Boolean,
    focusRequester: FocusRequester,
    measurer: TextMeasurer,
    inCellMode: Boolean,
    onFocused: () -> Unit,
    onEnterCell: () -> Unit,
    onStep: (Int) -> Unit,
    onSelect: () -> Unit,
    onExitCell: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().height(GuideRowHeight),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            Modifier
                .width(GuideLabelWidth)
                .fillMaxHeight()
                .padding(end = 16.mpx),
            horizontalArrangement = Arrangement.spacedBy(10.mpx),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (focused) {
                Box(
                    Modifier
                        .width(4.mpx)
                        .height(34.mpx)
                        .background(stageAccent.accent, RoundedCornerShape(2.mpx)),
                )
            }
            CatalogLogo(channel, Modifier.size(40.mpx), textStyle = stageText(15, 800))
            Text(
                channel.name,
                style = stageText(18, 700),
                color = if (focused) StageColors.Text else StageColors.ItemText,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
        }

        val laneModifier = Modifier
            .weight(1f)
            .fillMaxHeight()
            .then(
                if (interactive) {
                    Modifier
                        .focusRequester(focusRequester)
                        .onFocusChanged { if (it.isFocused) onFocused() }
                        .onPreviewKeyEvent { event ->
                            if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                            when (event.key) {
                                Key.DirectionCenter, Key.Enter, Key.NumPadEnter -> {
                                    if (inCellMode) onSelect() else onEnterCell()
                                    true
                                }
                                Key.DirectionRight -> {
                                    if (inCellMode) onStep(1) else onEnterCell()
                                    true
                                }
                                Key.DirectionLeft -> {
                                    if (inCellMode) {
                                        onStep(-1)
                                        true
                                    } else {
                                        false
                                    }
                                }
                                Key.Back -> if (inCellMode) {
                                    onExitCell()
                                    true
                                } else {
                                    false
                                }
                                else -> false
                            }
                        }
                        .focusable()
                } else {
                    Modifier
                },
            )
        Box(laneModifier) {
            GuideLaneCanvas(
                programmes = programmes,
                windowStart = windowStart,
                windowEnd = windowEnd,
                now = now,
                highlightTime = highlightTime,
                pending = pending,
                measurer = measurer,
                modifier = Modifier.fillMaxSize(),
            )
        }
    }
}

@Composable
private fun GuideLaneCanvas(
    programmes: List<ProviderProgramme>,
    windowStart: Long,
    windowEnd: Long,
    now: Long,
    highlightTime: Long?,
    pending: Boolean,
    measurer: TextMeasurer,
    modifier: Modifier = Modifier,
) {
    val formatTime = rememberSystemTimeFormatter()
    val rangeTemplate = stringResource(R.string.catalog_time_range)
    val titleStyle = stageText(18, 700)
    val timeStyle = stageText(14, 400).copy(fontFeatureSettings = "tnum")
    val emptyText = stringResource(R.string.catalog_guide_no_programme)
    val loadingText = stringResource(R.string.catalog_guide_loading)
    val intervals = remember(programmes, windowStart, windowEnd) {
        guideProgrammeIntervals(programmes, windowStart, windowEnd)
    }
    val labels = remember(intervals, formatTime, rangeTemplate) {
        intervals.map {
            String.format(
                java.util.Locale.getDefault(),
                rangeTemplate,
                formatTime(it.programme.startMillis),
                formatTime(it.programme.endMillis),
            )
        }
    }
    val a = stageAccent
    val ink = StageColors.Ink
    val dim = StageColors.Dim
    val text = StageColors.Text

    Canvas(modifier) {
        val px = 1.mpx.toPx()
        val total = (windowEnd - windowStart).coerceAtLeast(1L).toFloat()
        val corner = CornerRadius(12 * px)
        fun xAt(time: Long): Float = ((time - windowStart).toFloat() / total) * size.width

        var drawn = false
        intervals.forEachIndexed { index, interval ->
            val programme = interval.programme
            val start = interval.startMillis
            val end = interval.endMillis

            val x = xAt(start) + 3 * px
            val width = xAt(end) - x - 6 * px
            if (width <= 0f) return@forEachIndexed
            drawn = true

            // The cursor highlights the cell as drawn: an overlapping programme clipped to a later
            // start must not light up for a cursor inside the cell before it.
            val focused = highlightTime != null && highlightTime in start until end
            val isNow = now in programme.startMillis until programme.endMillis
            val alpha = if (isNow) 0.085f else 0.045f
            val box = androidx.compose.ui.geometry.Rect(x, 0f, x + width, size.height)
            if (focused) {
                drawRoundRect(a.accent, Offset(x, 0f), Size(width, size.height), corner)
                drawRoundRect(a.focus, Offset(x, 0f), Size(width, size.height), corner, style = Stroke(2 * px))
            } else {
                drawRoundRect(ink.copy(alpha = alpha), Offset(x, 0f), Size(width, size.height), corner)
            }

            val textLeft = maxOf(x, 0f) + 14 * px
            val textWidth = (x + width - textLeft - 10 * px).toInt()
            if (textWidth <= 8) return@forEachIndexed
            val titleColor = if (focused) a.onAccent else text
            val timeColor = if (focused) a.onAccent.copy(alpha = 0.72f) else dim
            val title = measurer.measure(
                programme.title,
                titleStyle.copy(color = titleColor),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                constraints = Constraints(maxWidth = textWidth),
            )
            drawText(title, topLeft = Offset(textLeft, 8 * px))
            val time = measurer.measure(
                labels.getOrElse(index) { "" },
                timeStyle.copy(color = timeColor),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                constraints = Constraints(maxWidth = textWidth),
            )
            drawText(time, topLeft = Offset(textLeft, 8 * px + title.size.height + 2 * px))
            if (focused && width > 28 * px) {
                // A quiet selected marker in the cell's trailing edge, echoing the Pen's blue cell.
                drawRoundRect(
                    a.onAccent.copy(alpha = 0.55f),
                    Offset(box.right - 10 * px, box.center.y - 8 * px),
                    Size(2 * px, 16 * px),
                    CornerRadius(1 * px),
                )
            }
        }

        if (!drawn) {
            drawRoundRect(ink.copy(alpha = 0.03f), Offset(3 * px, 0f), Size(size.width - 6 * px, size.height), corner)
            val label = measurer.measure(
                if (pending) loadingText else emptyText,
                timeStyle.copy(color = dim),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            drawText(label, topLeft = Offset(17 * px, (size.height - label.size.height) / 2f))
        }
    }
}

@Composable
private fun CatalogGuideRuler(
    windowStart: Long,
    windowEnd: Long,
    zone: ZoneId,
    measurer: TextMeasurer,
    modifier: Modifier = Modifier,
) {
    val formatTime = rememberSystemTimeFormatter()
    val style = stageText(15, 700).copy(fontFeatureSettings = "tnum")
    val ink = StageColors.Ink
    val muted = StageColors.Muted

    Canvas(modifier) {
        val px = 1.mpx.toPx()
        val total = (windowEnd - windowStart).coerceAtLeast(1L).toFloat()
        val step = 30L * 60_000L
        var label = firstHalfHourAtOrAfter(windowStart, zone)
        while (label < windowEnd) {
            val x = ((label - windowStart).toFloat() / total) * size.width
            drawLine(
                ink.copy(alpha = 0.12f),
                Offset(x, size.height * 0.55f),
                Offset(x, size.height),
                1 * px,
            )
            val text = measurer.measure(formatTime(label), style.copy(color = muted))
            if (x + text.size.width < size.width) {
                drawText(text, topLeft = Offset(x + 6 * px, 0f))
            }
            label += step
        }
    }
}

@Composable
private fun TvGuideFooter(
    channel: ProviderChannel?,
    programme: ProviderProgramme?,
    now: Long,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .padding(start = 96.mpx, end = 64.mpx, top = 12.mpx, bottom = 24.mpx),
        horizontalArrangement = Arrangement.spacedBy(16.mpx),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (channel == null || programme == null) {
            Text(
                stringResource(R.string.catalog_guide_select),
                style = stageText(18, 500),
                color = StageColors.Muted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        } else {
            Text(
                programme.title,
                style = stageText(26, 800),
                color = StageColors.Text,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Text(
                channel.name,
                style = stageText(17, 600),
                color = StageColors.Muted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                catalogTimeRange(programme.startMillis, programme.endMillis),
                style = stageText(17, 500),
                color = StageColors.Muted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (now in programme.startMillis until programme.endMillis) {
                Text(
                    stringResource(R.string.catalog_on_now),
                    style = stageText(15, 800),
                    color = stageAccent.accent,
                    maxLines = 1,
                )
            }
        }
    }
}

@Composable
private fun CatalogLoadBox() {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.mpx),
        ) {
            OwnTVSpinner(sizeDp = 40)
            Text(
                stringResource(R.string.catalog_channels_loading),
                style = stageText(20, 600),
                color = StageColors.Muted,
            )
        }
    }
}

@Composable
private fun CatalogMessageBox(
    title: String,
    body: String? = null,
    action: (@Composable () -> Unit)? = null,
) {
    Box(Modifier.fillMaxSize().padding(48.mpx), contentAlignment = Alignment.Center) {
        CatalogMessage(title = title, body = body, action = action)
    }
}
