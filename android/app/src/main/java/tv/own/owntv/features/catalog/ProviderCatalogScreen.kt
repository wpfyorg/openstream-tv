package tv.own.owntv.features.catalog

import android.content.pm.PackageManager
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.tv.material3.Text
import kotlinx.coroutines.delay
import tv.own.owntv.R
import tv.own.owntv.features.playback.NativeLiveChannel
import tv.own.owntv.features.playback.NativeLivePlayerScreen
import tv.own.owntv.features.providers.ProviderBlueThemeScope
import tv.own.owntv.features.providers.providerName
import tv.own.owntv.providers.ProviderId
import tv.own.owntv.providers.catalog.ProviderChannel
import tv.own.owntv.ui.components.ChannelLogoTile
import tv.own.owntv.ui.components.OwnTVIcon
import tv.own.owntv.ui.components.OwnTVPopup
import tv.own.owntv.ui.format.rememberBestDateFormatter
import tv.own.owntv.ui.format.rememberSystemTimeFormatter
import tv.own.owntv.ui.stage.StageFocus
import tv.own.owntv.ui.stage.StagePill
import tv.own.owntv.ui.theme.StageRadii
import tv.own.owntv.ui.stage.StageSurface
import tv.own.owntv.ui.stage.stageGlass
import tv.own.owntv.ui.theme.StageColors
import tv.own.owntv.ui.theme.mpx
import tv.own.owntv.ui.theme.stageAccent
import tv.own.owntv.ui.theme.stageText
import java.time.LocalDate

/** The two catalogue destinations. Providers is an action, not a tab: it opens the Provider Manager. */
internal enum class CatalogTab { CHANNELS, GUIDE }

/**
 * The active provider's native catalogue. It owns presentation only: the Provider Manager still
 * signs in, switches and signs out, and the catalogue ViewModel keeps every session and raw error
 * off this screen.
 *
 * The revision key covers the catalogue's own navigation state only. The "Watch live" selection and
 * the player overlay sit above it, so a resolver-owned refresh that advances the revision while a
 * tune is resolving or playing re-keys the list underneath without disposing the engine. The player
 * keeps the provider captured at launch and its controller owns reacting to a session change.
 */
@Composable
internal fun ProviderCatalogScreen(
    state: CatalogUiState,
    vm: ProviderCatalogViewModel,
    onOpenProviders: () -> Unit,
    onExit: () -> Unit,
    canWatchLive: Boolean,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val isTelevision = remember(context) {
        context.packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK)
    }
    var live by remember { mutableStateOf<CatalogLiveLaunch?>(null) }
    var restoreFocusChannelId by remember { mutableStateOf<String?>(null) }
    // Captured at the moment the viewer asks to watch, not re-read from later catalogue states: a
    // refresh must not hand the player a different generation mid-tune.
    val onWatchLive: (ProviderChannel, List<ProviderChannel>) -> Unit = { channel, channels ->
        val provider = state.activeProvider
        if (provider != null) {
            live = CatalogLiveLaunch(
                provider = provider,
                channelId = channel.id,
                channels = channels.map { NativeLiveChannel(it.id, it.name) },
            )
        }
    }
    val closePlayer: () -> Unit = {
        val launch = live
        live = null
        if (launch != null) restoreFocusChannelId = launch.channelId
    }

    ProviderBlueThemeScope {
        // A provider revision is a new catalogue identity: selection, rows, guide window and focus
        // all restart. Ordinary programme/guide updates keep the same revision and never reset
        // navigation.
        key(state.revision) {
            Box(modifier.fillMaxSize()) {
                if (isTelevision) {
                    ProviderCatalogTv(
                        state = state,
                        vm = vm,
                        onOpenProviders = onOpenProviders,
                        onExit = onExit,
                        canWatchLive = canWatchLive,
                        onWatchLive = onWatchLive,
                        restoreFocusChannelId = restoreFocusChannelId,
                        onFocusRestored = { restoreFocusChannelId = null },
                        modifier = Modifier.fillMaxSize(),
                    )
                } else {
                    ProviderCatalogPhone(
                        state = state,
                        vm = vm,
                        onOpenProviders = onOpenProviders,
                        onExit = onExit,
                        canWatchLive = canWatchLive,
                        onWatchLive = onWatchLive,
                        restoreFocusChannelId = restoreFocusChannelId,
                        onFocusRestored = { restoreFocusChannelId = null },
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            }
        }

        val launch = live
        if (launch != null) {
            // The player is the app's full-screen modal (the same window OwnTVPopup opens, without
            // the popup geometry): its own platform window keeps the remote's arrows, touch and
            // accessibility off every catalogue control behind the video, while the catalogue
            // underneath stays composed with the viewer's selection, scroll and focus for Back.
            // Back dismisses through the window, which closes the player route the same way its own
            // close action does.
            OwnTVPopup(
                onDismissRequest = closePlayer,
                // Back is the player's Back: it closes this window, never the catalogue beneath it.
                dismissOnBackPress = true,
                dismissOnClickOutside = false,
                stageLayout = true,
                stageScaled = false,
            ) {
                NativeLivePlayerScreen(
                    provider = launch.provider,
                    channels = launch.channels,
                    startChannelId = launch.channelId,
                    onClose = closePlayer,
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }
    }
}

/** One "Watch live" launch: the provider it was started against, the channel and the active list. */
private data class CatalogLiveLaunch(
    val provider: ProviderId,
    val channelId: String,
    val channels: List<NativeLiveChannel>,
)

/** A clock that advances every 30 seconds, so "On now" stays truthful without a per-frame timer. */
@Composable
internal fun rememberCatalogNow(tickMillis: Long = 30_000L): Long {
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(tickMillis)
            now = System.currentTimeMillis()
        }
    }
    return now
}

@Composable
internal fun catalogDayLabel(day: LocalDate, today: LocalDate): String {
    val tomorrow = today.plusDays(1)
    return when (day) {
        today -> stringResource(R.string.catalog_today)
        tomorrow -> stringResource(R.string.catalog_tomorrow)
        else -> {
            val format = rememberBestDateFormatter("MMMd")
            format(dayStartMillis(day, java.time.ZoneId.systemDefault()))
        }
    }
}

@Composable
internal fun catalogTimeRange(startMillis: Long, endMillis: Long): String {
    val formatTime = rememberSystemTimeFormatter()
    return stringResource(R.string.catalog_time_range, formatTime(startMillis), formatTime(endMillis))
}

/**
 * A channel tile whose fallback is the provider number or the channel's first letter. The provider
 * logo URL is handed to the shared image loader without headers or a new origin.
 */
@Composable
internal fun CatalogLogo(
    channel: ProviderChannel,
    modifier: Modifier = Modifier,
    textStyle: TextStyle = stageText(18, 800),
) {
    ChannelLogoTile(
        logoUrl = channel.logoUrl,
        modifier = modifier.clip(RoundedCornerShape(StageRadii.Plate)),
        fill = StageColors.ControlFill,
    ) {
        Text(
            channel.number?.toString() ?: channel.name.trim().take(1),
            style = textStyle,
            color = StageColors.Text,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** The top-right provider chooser; its label is the active provider, never an account hint. */
@Composable
internal fun CatalogProviderPill(
    provider: ProviderId?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    if (provider == null) return
    StagePill(
        text = providerName(provider),
        onClick = onClick,
        modifier = modifier,
        trailingIcon = OwnTVIcon.CHEVRON_DOWN,
    )
}

/** The Channels / Guide switch in the television header. */
@Composable
internal fun CatalogNavTab(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val a = stageAccent
    val shape = RoundedCornerShape(StageRadii.Button)
    StageSurface(
        onClick = onClick,
        radius = StageRadii.Button,
        modifier = modifier.height(56.mpx),
        focusStyle = StageFocus.FILLED,
        idle = if (selected) {
            Modifier
                .background(a.accent.copy(alpha = 0.16f), shape)
                .border(1.5.dp, a.focus, shape)
        } else {
            Modifier.stageGlass(StageRadii.Button)
        },
    ) { focused ->
        Text(
            label,
            style = stageText(20, 700),
            color = when {
                focused -> a.onAccent
                selected -> a.focus
                else -> StageColors.Text
            },
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 24.mpx),
        )
    }
}

/** A category chip: the selected one is the blue focus recipe at rest, as in the Pen. */
@Composable
internal fun CatalogCategoryChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val a = stageAccent
    val shape = RoundedCornerShape(StageRadii.Pill)
    StageSurface(
        onClick = onClick,
        radius = StageRadii.Pill,
        modifier = modifier.height(50.mpx),
        focusStyle = StageFocus.FILLED,
        idle = if (selected) {
            Modifier
                .background(a.accent.copy(alpha = 0.16f), shape)
                .border(1.5.dp, a.focus, shape)
        } else {
            Modifier.background(StageColors.ControlFill, shape)
        },
    ) { focused ->
        Text(
            label,
            style = stageText(18, 700),
            color = when {
                focused -> a.onAccent
                selected -> a.focus
                else -> StageColors.Text
            },
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 22.mpx),
        )
    }
}

/** A horizontal category strip shared by both catalogue tabs. */
@Composable
internal fun CatalogCategoryRow(
    categories: List<String>,
    selected: String?,
    onSelect: (String?) -> Unit,
    modifier: Modifier = Modifier,
    leadingPadding: androidx.compose.ui.unit.Dp = 96.mpx,
) {
    Row(
        modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .padding(start = leadingPadding, end = 64.mpx),
        horizontalArrangement = Arrangement.spacedBy(12.mpx),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        CatalogCategoryChip(
            label = stringResource(R.string.catalog_all_channels),
            selected = selected == null,
            onClick = { onSelect(null) },
        )
        categories.forEach { category ->
            CatalogCategoryChip(
                label = catalogCategoryLabel(category),
                selected = selected == category,
                onClick = { onSelect(category) },
            )
        }
    }
}

/**
 * The Pen's primary "Watch live" action of the selected channel: the accent fill at rest and
 * focused, its label in the on-accent colour. Shared by the television detail pane and the phone
 * channel card, which pass their own geometry and text style.
 */
@Composable
internal fun CatalogWatchLiveButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    radius: androidx.compose.ui.unit.Dp = StageRadii.Button,
    textStyle: TextStyle = stageText(19, 700),
    horizontalPadding: androidx.compose.ui.unit.Dp = 24.mpx,
) {
    val accent = stageAccent
    val shape = RoundedCornerShape(radius)
    StageSurface(
        onClick = onClick,
        radius = radius,
        modifier = modifier,
        focusStyle = StageFocus.PRIMARY,
        idle = Modifier.background(accent.accent, shape),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text,
            style = textStyle,
            color = accent.onAccent,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = horizontalPadding),
        )
    }
}

/** The empty/error/loading body both tabs use; the caller supplies the exact wording and action. */
@Composable
internal fun CatalogMessage(
    title: String,
    body: String? = null,
    modifier: Modifier = Modifier,
    action: (@Composable () -> Unit)? = null,
) {
    androidx.compose.foundation.layout.Column(
        modifier,
        verticalArrangement = Arrangement.spacedBy(10.mpx),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            title,
            style = stageText(24, 800),
            color = StageColors.Text,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        if (body != null) {
            Text(
                body,
                style = stageText(17, 400),
                color = StageColors.Muted,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
            )
        }
        action?.invoke()
    }
}
