package tv.own.owntv.features.catalog

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Text
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import tv.own.owntv.R
import tv.own.owntv.features.providers.providerName
import tv.own.owntv.providers.ProviderId
import tv.own.owntv.providers.catalog.ProviderChannel
import tv.own.owntv.providers.catalog.ProviderProgramme
import tv.own.owntv.ui.components.OwnTVIcon
import tv.own.owntv.ui.components.OwnTVSpinner
import tv.own.owntv.ui.stage.StageFocus
import tv.own.owntv.ui.stage.StageSurface
import tv.own.owntv.ui.theme.LocalMainFontFamily
import tv.own.owntv.ui.theme.StageColors
import tv.own.owntv.ui.theme.stageAccent

private const val MAX_VISIBLE_PHONE_GUIDE_ROWS = 16

/** Phone text: real sp, so the user's font-size setting scales it. */
@Composable
private fun phoneText(size: Number, weight: Int): TextStyle = TextStyle(
    fontFamily = LocalMainFontFamily.current,
    fontSize = size.toFloat().sp,
    fontWeight = FontWeight(weight),
)

/**
 * The phone catalogue: one scrolling Channels list, a day/channel-selectable Guide, and the
 * Channels / Guide / Providers controls pinned to the bottom. The provider chooser is the same real
 * Provider Manager the television opens.
 */
@Composable
internal fun ProviderCatalogPhone(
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
    // The phone Channels list requests its visible rows; the Guide asks for its one selected channel.
    LaunchedEffect(selectedChannelId, state.day, state.revision, state.channelsLoad, tab) {
        if (tab == CatalogTab.GUIDE && state.channelsLoad == CatalogLoad.READY) {
            selectedChannelId?.let { vm.loadGuide(listOf(it)) }
        }
    }

    // Channels renders today's schedule: returning from a Tomorrow guide view (or a day rollover
    // while Channels is open) restores the current day so "On now" subtitles are requested again.
    // Guide keeps its own day selection, so Tomorrow stays browsable there.
    LaunchedEffect(tab, today, state.revision, state.day) {
        if (tab == CatalogTab.CHANNELS && state.day != today) vm.selectDay(today)
    }

    BackHandler {
        if (tab == CatalogTab.GUIDE) tab = CatalogTab.CHANNELS else onExit()
    }

    val headerTitle = stringResource(
        if (tab == CatalogTab.GUIDE) R.string.catalog_tab_guide else R.string.catalog_tab_channels,
    )
    Column(modifier.fillMaxSize().background(tv.own.owntv.ui.theme.LocalStagePalette.current.page).safeDrawingPadding()) {
        when {
            state.channelsLoad == CatalogLoad.LOADING || state.channelsLoad == CatalogLoad.IDLE -> {
                PhoneHeader(headerTitle, state.activeProvider, onOpenProviders)
                PhoneStatus(
                    loading = true,
                    title = stringResource(R.string.catalog_channels_loading),
                    modifier = Modifier.weight(1f),
                )
            }

            state.channelsLoad == CatalogLoad.UNAVAILABLE -> {
                PhoneHeader(headerTitle, state.activeProvider, onOpenProviders)
                PhoneStatus(
                    title = stringResource(R.string.catalog_channels_unavailable_title),
                    body = stringResource(R.string.catalog_channels_unavailable_body),
                    modifier = Modifier.weight(1f),
                )
            }

            state.channelsLoad == CatalogLoad.FAILED -> {
                PhoneHeader(headerTitle, state.activeProvider, onOpenProviders)
                PhoneStatus(
                    title = stringResource(R.string.catalog_channels_failed_title),
                    body = stringResource(R.string.catalog_channels_failed_body),
                    action = stringResource(R.string.catalog_retry_channels),
                    onAction = vm::retryCatalog,
                    modifier = Modifier.weight(1f),
                )
            }

            state.channels.isEmpty() -> {
                PhoneHeader(headerTitle, state.activeProvider, onOpenProviders)
                PhoneStatus(
                    title = stringResource(R.string.catalog_channels_empty_title),
                    body = stringResource(R.string.catalog_channels_empty_body),
                    modifier = Modifier.weight(1f),
                )
            }

            tab == CatalogTab.GUIDE -> {
                PhoneGuide(
                    state = state,
                    vm = vm,
                    categories = categories,
                    category = category,
                    onSelectCategory = { category = it },
                    selectedChannelId = selectedChannelId,
                    onSelectChannel = { selectedChannelId = it },
                    now = now,
                    today = today,
                    zone = zone,
                    onOpenProviders = onOpenProviders,
                    modifier = Modifier.weight(1f),
                )
            }

            else -> {
                PhoneChannels(
                    state = state,
                    vm = vm,
                    categories = categories,
                    category = category,
                    onSelectCategory = { category = it },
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
                    onOpenProviders = onOpenProviders,
                    modifier = Modifier.weight(1f),
                )
            }
        }

        PhoneBottomBar(
            tab = tab,
            onTab = { tab = it },
            onProviders = onOpenProviders,
        )
    }
}

@Composable
private fun PhoneHeader(
    title: String,
    provider: ProviderId?,
    onOpenProviders: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().padding(start = 24.dp, end = 24.dp, top = 28.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            title,
            style = phoneText(34, 800),
            color = StageColors.Text,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        if (provider != null) {
            PhoneProviderButton(provider, onOpenProviders)
        }
    }
}

@Composable
private fun PhoneProviderButton(provider: ProviderId, onClick: () -> Unit) {
    val a = stageAccent
    Row(
        Modifier
            .heightIn(min = 48.dp)
            .clip(RoundedCornerShape(24.dp))
            .background(StageColors.ControlFill)
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            providerName(provider),
            style = phoneText(15, 700),
            color = StageColors.Text,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        OwnTVIcon(OwnTVIcon.CHEVRON_DOWN, a.accent, Modifier.size(18.dp))
    }
}

@Composable
private fun PhoneChannels(
    state: CatalogUiState,
    vm: ProviderCatalogViewModel,
    categories: List<String>,
    category: String?,
    onSelectCategory: (String?) -> Unit,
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
    onOpenProviders: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val channels = remember(state.channels, category) { channelsInCategory(state.channels, category) }
    val listState = rememberLazyListState()
    val watchFocus = remember(channels) { mutableMapOf<String, FocusRequester>() }

    // Returning from the player restores the launch row's Watch live action. The catalogue stayed
    // composed underneath, so the row is usually still visible exactly where it was: only scroll
    // when it is not, matching the row by its stable key rather than its index. Scrolling an
    // already visible row would pull a channel the viewer launched mid-viewport to the top.
    LaunchedEffect(restoreFocusChannelId, channels, canWatchLive) {
        val targetId = restoreFocusChannelId ?: return@LaunchedEffect
        val targetIndex = channels.indexOfFirst { it.id == targetId }
        if (targetIndex < 0) {
            onFocusRestored()
            return@LaunchedEffect
        }
        if (listState.layoutInfo.visibleItemsInfo.none { it.key == targetId }) {
            runCatching { listState.scrollToItem(targetIndex) }
        }
        repeat(6) {
            delay(40)
            val requester = watchFocus.getOrPut(targetId) { FocusRequester() }
            if (runCatching { requester.requestFocus() }.getOrDefault(false)) {
                onFocusRestored()
                return@LaunchedEffect
            }
        }
        onFocusRestored()
    }
    val dayProgrammes = remember(state.programmes, state.day, state.revision, zone) {
        programmesByChannelForDay(state.programmes, state.day, zone)
    }
    // The window this screen attempted is remembered per revision/day (capped in the planner).
    // Whether an attempted id actually landed is authoritative state from the ViewModel: coverage
    // is published with the guarded outcome for the exact window it answered, so a failed
    // replacement or a racing scroll cannot make an evicted channel look loaded.
    var requestedIds by remember(state.revision, state.day) { mutableStateOf<List<String>>(emptyList()) }
    // A failed window gets one automatic retry; only a later window change (or the Guide's explicit
    // retry) asks again, so a provider that keeps failing can never loop requests.
    var autoRetried by remember(state.revision, state.day) { mutableStateOf(false) }
    // The collector below is not restarted by a coverage-only update, so read the latest published
    // coverage instead of the value captured when it launched.
    val coveredIds by rememberUpdatedState(state.guideCoveredIds)

    // The published outcome decides when a failed window is retried once while it is still on
    // screen; a landed window or an unsupported provider arms the next failure again.
    LaunchedEffect(state.guideLoad, state.revision, state.day, today) {
        if (state.day != today) return@LaunchedEffect
        when (state.guideLoad) {
            CatalogLoad.READY, CatalogLoad.UNAVAILABLE -> autoRetried = false

            CatalogLoad.FAILED -> {
                if (requestedIds.isNotEmpty() && !autoRetried) {
                    autoRetried = true
                    vm.loadGuide(requestedIds)
                }
            }

            CatalogLoad.IDLE, CatalogLoad.LOADING -> Unit
        }
    }

    LaunchedEffect(listState, state.revision, state.day, channels) {
        if (state.day != today) return@LaunchedEffect
        snapshotFlow {
            listState.layoutInfo.visibleItemsInfo
                .mapNotNull { channels.getOrNull(it.index)?.id }
                .distinct()
        }
            .distinctUntilChanged()
            .collect { ids ->
                // Keep the visible window at the front so newly visible channels are not dropped
                // once the remembered union reaches the cap, and leave already-covered windows
                // alone. A window that was attempted but never covered is requested again.
                val plan = phoneGuideWindow(
                    visibleIds = ids,
                    attemptedIds = requestedIds,
                    coveredIds = coveredIds,
                    maxIds = MAX_VISIBLE_PHONE_GUIDE_ROWS,
                )
                if (!plan.needsRequest) return@collect
                requestedIds = plan.requestIds
                autoRetried = false
                vm.loadGuide(plan.requestIds)
            }
    }

    Column(modifier.fillMaxSize()) {
        PhoneHeader(stringResource(R.string.catalog_tab_channels), state.activeProvider, onOpenProviders)
        PhoneCategoryRow(categories, category, onSelectCategory)
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(start = 24.dp, end = 24.dp, top = 8.dp, bottom = 16.dp),
        ) {
            items(channels, key = { it.id }) { channel ->
                // Show whatever current-day data the ViewModel already published for this channel;
                // a global LOADING flag must not drop already-loaded subtitles back to the category.
                val onNow = if (state.day == today) {
                    programmeAt(dayProgrammes[channel.id].orEmpty(), now)
                } else {
                    null
                }
                PhoneChannelRow(
                    channel = channel,
                    subtitle = onNow?.title ?: catalogCategoryLabel(channel.category),
                    selected = channel.id == selectedChannelId,
                    canWatchLive = canWatchLive,
                    watchFocus = watchFocus.getOrPut(channel.id) { FocusRequester() },
                    onWatchLive = { onWatchLive(channel, channels) },
                    onGuide = {
                        onSelectChannel(channel.id)
                        onOpenGuide(channel.id)
                    },
                )
            }
        }
    }
}

@Composable
private fun PhoneChannelRow(
    channel: ProviderChannel,
    subtitle: String,
    selected: Boolean,
    canWatchLive: Boolean,
    watchFocus: FocusRequester,
    onWatchLive: () -> Unit,
    onGuide: () -> Unit,
) {
    val accent = stageAccent
    Column(
        Modifier
            .fillMaxWidth()
            .padding(vertical = 8.dp)
            .clip(RoundedCornerShape(20.dp))
            .background(StageColors.ControlFill)
            // Tapping the card keeps the catalogue's existing Guide action; Watch live is an
            // additional, explicit button inside the card.
            .clickable(onClick = onGuide)
            .padding(horizontal = 18.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(
            channel.name,
            style = phoneText(18, 800),
            color = if (selected) accent.accent else StageColors.Text,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        if (subtitle.isNotBlank()) {
            Text(
                subtitle,
                style = phoneText(14, 600),
                color = StageColors.Muted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Row(
            Modifier.padding(top = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (canWatchLive) {
                CatalogWatchLiveButton(
                    text = stringResource(R.string.native_playback_watch_live),
                    onClick = onWatchLive,
                    modifier = Modifier
                        .width(121.dp)
                        .height(45.dp)
                        .focusRequester(watchFocus),
                    radius = 14.dp,
                    textStyle = phoneText(15, 700),
                    horizontalPadding = 12.dp,
                )
            }
            PhoneCardButton(
                text = stringResource(R.string.catalog_tab_guide),
                onClick = onGuide,
                modifier = Modifier.width(83.dp).height(45.dp),
            )
        }
    }
}

@Composable
private fun PhoneCardButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val accent = stageAccent
    StageSurface(
        onClick = onClick,
        radius = 14.dp,
        modifier = modifier,
        focusStyle = StageFocus.FILLED,
        idle = Modifier.background(StageColors.ControlFill, RoundedCornerShape(14.dp)),
        contentAlignment = Alignment.Center,
    ) { focused ->
        Text(
            text,
            style = phoneText(15, 700),
            color = if (focused) accent.onAccent else StageColors.Text,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun PhoneGuide(
    state: CatalogUiState,
    vm: ProviderCatalogViewModel,
    categories: List<String>,
    category: String?,
    onSelectCategory: (String?) -> Unit,
    selectedChannelId: String?,
    onSelectChannel: (String) -> Unit,
    now: Long,
    today: LocalDate,
    zone: ZoneId,
    onOpenProviders: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val channels = remember(state.channels, category) { channelsInCategory(state.channels, category) }
    val selected = channels.firstOrNull { it.id == selectedChannelId } ?: channels.firstOrNull()
    val channelListState = rememberLazyListState()
    val dayProgrammes = remember(state.programmes, state.day, state.revision, zone) {
        programmesByChannelForDay(state.programmes, state.day, zone)
    }
    var openProgrammeIndex by remember(state.revision, state.day, selected?.id, state.programmes) {
        mutableStateOf<Int?>(null)
    }

    // Open the chip strip on the channel the user came from, not always the first one.
    LaunchedEffect(selected?.id, channels) {
        val index = channels.indexOfFirst { it.id == selected?.id }
        if (index >= 0) runCatching { channelListState.scrollToItem(index) }
    }

    Column(modifier.fillMaxSize()) {
        PhoneHeader(stringResource(R.string.catalog_tab_guide), state.activeProvider, onOpenProviders)
        PhoneCategoryRow(categories, category, onSelectCategory)

        Row(
            Modifier.fillMaxWidth().padding(start = 24.dp, end = 24.dp, top = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            PhoneChip(
                label = stringResource(R.string.catalog_today),
                selected = state.day == today,
                onClick = { vm.selectDay(today) },
            )
            PhoneChip(
                label = stringResource(R.string.catalog_tomorrow),
                selected = state.day == today.plusDays(1),
                onClick = { vm.selectDay(today.plusDays(1)) },
            )
            Spacer(Modifier.weight(1f))
            Text(
                catalogDayLabel(state.day, today),
                style = phoneText(14, 600),
                color = StageColors.Muted,
                maxLines = 1,
            )
        }

        if (channels.isNotEmpty()) {
            LazyRow(
                state = channelListState,
                modifier = Modifier.fillMaxWidth().padding(top = 10.dp),
                contentPadding = PaddingValues(horizontal = 24.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                items(channels, key = { it.id }) { channel ->
                    PhoneChip(
                        label = channel.name,
                        selected = channel.id == selected?.id,
                        onClick = { onSelectChannel(channel.id) },
                    )
                }
            }
        }

        selected?.let { channel ->
            Row(
                Modifier.fillMaxWidth().padding(start = 24.dp, end = 24.dp, top = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                CatalogLogo(channel, Modifier.size(32.dp), textStyle = phoneText(13, 800))
                Text(
                    channel.name,
                    style = phoneText(17, 700),
                    color = StageColors.Text,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }

        when {
            state.guideLoad == CatalogLoad.LOADING || state.guideLoad == CatalogLoad.IDLE -> {
                PhoneStatus(
                    loading = true,
                    title = stringResource(R.string.catalog_guide_loading),
                    modifier = Modifier.weight(1f),
                )
            }

            state.guideLoad == CatalogLoad.UNAVAILABLE -> {
                PhoneStatus(
                    title = stringResource(R.string.catalog_guide_unavailable),
                    modifier = Modifier.weight(1f),
                )
            }

            state.guideLoad == CatalogLoad.FAILED -> {
                PhoneStatus(
                    title = stringResource(R.string.catalog_guide_failed_title),
                    body = stringResource(R.string.catalog_guide_failed_body),
                    action = stringResource(R.string.catalog_retry_guide),
                    onAction = vm::retryGuide,
                    modifier = Modifier.weight(1f),
                )
            }

            selected == null -> {
                PhoneStatus(
                    title = stringResource(R.string.catalog_select_channel),
                    modifier = Modifier.weight(1f),
                )
            }

            else -> {
                val programmes = dayProgrammes[selected.id].orEmpty()
                if (programmes.isEmpty()) {
                    PhoneStatus(
                        title = stringResource(R.string.catalog_guide_empty),
                        modifier = Modifier.weight(1f),
                    )
                } else {
                    LazyColumn(
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(start = 24.dp, end = 24.dp, top = 12.dp, bottom = 16.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        // Index is the key: a provider schedule can legally carry two entries with the
                        // same start (and even the same interval), which a startMillis key would reject.
                        itemsIndexed(programmes, key = { index, _ -> index }) { index, programme ->
                            PhoneProgrammeRow(
                                programme = programme,
                                current = state.day == today && now in programme.startMillis until programme.endMillis,
                                expanded = openProgrammeIndex == index,
                                onClick = {
                                    openProgrammeIndex = if (openProgrammeIndex == index) null else index
                                },
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PhoneProgrammeRow(
    programme: ProviderProgramme,
    current: Boolean,
    expanded: Boolean,
    onClick: () -> Unit,
) {
    val a = stageAccent
    val shape = RoundedCornerShape(14.dp)
    val formatTime = tv.own.owntv.ui.format.rememberSystemTimeFormatter()
    Column(
        Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(if (current) a.accent.copy(alpha = 0.12f) else StageColors.ControlFill)
            .then(if (current || expanded) Modifier.border(1.5.dp, a.focus, shape) else Modifier)
            .clickable(onClick = onClick)
            .heightIn(min = 72.dp)
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.Top,
        ) {
            Text(
                formatTime(programme.startMillis),
                style = phoneText(14, 700),
                color = if (current) a.accent else StageColors.Muted,
                maxLines = 1,
                modifier = Modifier.width(64.dp),
            )
            Column(Modifier.weight(1f)) {
                Text(
                    programme.title,
                    style = phoneText(18, 700),
                    color = StageColors.Text,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    catalogTimeRange(programme.startMillis, programme.endMillis),
                    style = phoneText(13, 500),
                    color = StageColors.Muted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 2.dp),
                )
            }
        }
        if (expanded) {
            programme.description?.takeIf { it.isNotBlank() }?.let {
                Text(
                    it,
                    style = phoneText(14, 400),
                    color = StageColors.Body,
                    modifier = Modifier.padding(top = 4.dp),
                )
            }
        }
    }
}

@Composable
private fun PhoneCategoryRow(
    categories: List<String>,
    selected: String?,
    onSelect: (String?) -> Unit,
) {
    LazyRow(
        modifier = Modifier.fillMaxWidth().padding(top = 14.dp),
        contentPadding = PaddingValues(horizontal = 24.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        item {
            PhoneChip(
                label = stringResource(R.string.catalog_all),
                selected = selected == null,
                onClick = { onSelect(null) },
            )
        }
        items(categories) { category ->
            PhoneChip(
                label = catalogCategoryLabel(category),
                selected = selected == category,
                onClick = { onSelect(category) },
            )
        }
    }
}

@Composable
private fun PhoneChip(label: String, selected: Boolean, onClick: () -> Unit) {
    val a = stageAccent
    val shape = RoundedCornerShape(22.dp)
    Text(
        label,
        style = phoneText(15, 700),
        color = if (selected) a.accent else StageColors.Text,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier
            .heightIn(min = 48.dp)
            .clip(shape)
            .background(if (selected) a.accent.copy(alpha = 0.12f) else StageColors.ControlFill)
            .then(if (selected) Modifier.border(1.5.dp, a.focus, shape) else Modifier)
            // Selectable, not just clickable: the day/category/channel chips announce which one is
            // active, matching the paint above.
            .selectable(selected = selected, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 12.dp),
    )
}

@Composable
private fun PhoneBottomBar(
    tab: CatalogTab,
    onTab: (CatalogTab) -> Unit,
    onProviders: () -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 16.dp)
            .clip(RoundedCornerShape(28.dp))
            .background(StageColors.ControlFill)
            .padding(6.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        PhoneBottomButton(
            label = stringResource(R.string.catalog_tab_channels),
            selected = tab == CatalogTab.CHANNELS,
            onClick = { onTab(CatalogTab.CHANNELS) },
            isTab = true,
            modifier = Modifier.weight(1f),
        )
        PhoneBottomButton(
            label = stringResource(R.string.catalog_tab_guide),
            selected = tab == CatalogTab.GUIDE,
            onClick = { onTab(CatalogTab.GUIDE) },
            isTab = true,
            modifier = Modifier.weight(1f),
        )
        PhoneBottomButton(
            label = stringResource(R.string.catalog_tab_providers),
            selected = false,
            onClick = onProviders,
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
private fun PhoneBottomButton(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    /** Channels/Guide are real tabs (role + selection); Providers stays an ordinary action. */
    isTab: Boolean = false,
) {
    val a = stageAccent
    val shape = RoundedCornerShape(22.dp)
    val action = if (isTab) {
        Modifier.selectable(selected = selected, role = Role.Tab, onClick = onClick)
    } else {
        Modifier.clickable(onClick = onClick)
    }
    Box(
        modifier
            .heightIn(min = 52.dp)
            .clip(shape)
            .background(if (selected) a.accent.copy(alpha = 0.12f) else Color.Transparent)
            .then(if (selected) Modifier.border(1.5.dp, a.focus, shape) else Modifier)
            .then(action)
            .padding(horizontal = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            label,
            style = phoneText(15, 700),
            color = if (selected) a.accent else StageColors.Text,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun PhoneStatus(
    title: String,
    body: String? = null,
    loading: Boolean = false,
    action: String? = null,
    onAction: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier.fillMaxSize().padding(horizontal = 32.dp, vertical = 40.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        if (loading) {
            OwnTVSpinner(sizeDp = 32)
            Spacer(Modifier.height(14.dp))
        }
        Text(
            title,
            style = phoneText(19, 700),
            color = StageColors.Text,
            maxLines = 3,
            overflow = TextOverflow.Ellipsis,
        )
        if (body != null) {
            Text(
                body,
                style = phoneText(15, 400),
                color = StageColors.Muted,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 8.dp),
            )
        }
        if (action != null && onAction != null) {
            Spacer(Modifier.height(16.dp))
            Text(
                action,
                style = phoneText(15, 700),
                color = stageAccent.accent,
                maxLines = 1,
                modifier = Modifier
                    .heightIn(min = 48.dp)
                    .clip(RoundedCornerShape(24.dp))
                    .border(1.5.dp, stageAccent.focus, RoundedCornerShape(24.dp))
                    .clickable(onClick = onAction)
                    .padding(horizontal = 20.dp, vertical = 12.dp),
            )
        }
    }
}
