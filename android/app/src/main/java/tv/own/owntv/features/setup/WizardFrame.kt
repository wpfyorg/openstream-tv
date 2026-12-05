package tv.own.owntv.features.setup

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.tv.material3.Text
import tv.own.owntv.R
import tv.own.owntv.ui.components.BrandMark
import tv.own.owntv.ui.components.OwnTVIcon
import tv.own.owntv.ui.components.rememberAppliedIcon
import tv.own.owntv.ui.stage.StageFocus
import tv.own.owntv.ui.stage.StageKeyHints
import tv.own.owntv.ui.stage.StagePill
import tv.own.owntv.ui.stage.StageSurface
import tv.own.owntv.ui.stage.stageBackground
import tv.own.owntv.ui.stage.stageGlass
import tv.own.owntv.ui.theme.StageColors
import tv.own.owntv.ui.theme.mpx
import tv.own.owntv.ui.theme.stageAccent
import tv.own.owntv.ui.theme.stageText

/** One footer button of a wizard step: its label and what OK on it does. */
internal class WizardAction(val label: String, val onClick: () -> Unit, val focus: FocusRequester? = null, val enabled: Boolean = true)

/** The five steps the dots show: which one a page belongs to. */
internal enum class WizardStep { LANGUAGE, DISPLAY, PROFILE, PLAYLIST, READY }

/**
 * Every setup step's frame: the Stage background, the OwnTV lockup top left, the step
 * dots top right, one glass panel (1040 wide, centred, from y 170) with a 42 px title, 19 px text and the
 * step's rows or cards, then [back] bottom-left and [next] bottom-right, and the key hints at the bottom.
 * Back on the remote calls [back] (or [onBack] where the step has no Back button).
 */
@Composable
internal fun WizardFrame(
    step: WizardStep,
    title: String,
    sub: String?,
    back: WizardAction?,
    next: WizardAction?,
    onBack: (() -> Unit)? = back?.onClick,
    width: Dp = 1040.mpx,
    /** More buttons beside Back (the display step's Reset). */
    extraLeft: List<WizardAction> = emptyList(),
    body: @Composable ColumnScope.() -> Unit = {},
) {
    if (onBack != null) BackHandler { onBack() }
    val a = stageAccent
    BoxWithConstraints(Modifier.fillMaxSize().stageBackground(a.accent)) {
        val compact = maxWidth < 720.dp || maxHeight < 560.dp
        if (compact) {
            // Touch/narrow layouts: one page scrolls, so the header never sits over the panel and
            // the next action stays reachable instead of being clipped by Television's fixed frame.
            Column(
                Modifier
                    .fillMaxSize()
                    // Keep the compact brand/progress header below the phone status bar and above
                    // the navigation bar; TV has no window insets here and keeps its fixed frame.
                    .safeDrawingPadding()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 18.dp, vertical = 16.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Row(
                        Modifier.weight(1f),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        BrandMark(rememberAppliedIcon(), 36.mpx, onIconBackground = true)
                        Text(
                            stringResource(R.string.ost_app_name),
                            style = stageText(26, 800),
                            color = StageColors.Text,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    StepDots(step, Modifier.padding(start = 10.dp), compact = true)
                }
                WizardPanel(
                    title = title,
                    sub = sub,
                    back = back,
                    next = next,
                    extraLeft = extraLeft,
                    compact = true,
                    modifier = Modifier.fillMaxWidth(),
                    body = body,
                )
            }
        } else {
            // The OwnTV lockup: the play mark on its cream tile, the name beside it.
            Row(
                Modifier.padding(start = 64.mpx, top = 56.mpx),
                horizontalArrangement = Arrangement.spacedBy(14.mpx),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                BrandMark(rememberAppliedIcon(), 44.mpx, onIconBackground = true)
                Text(stringResource(R.string.ost_app_name), style = stageText(24, 800), color = StageColors.Text, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            StepDots(step, Modifier.align(Alignment.TopEnd).padding(end = 64.mpx, top = 66.mpx))

            WizardPanel(
                title = title,
                sub = sub,
                back = back,
                next = next,
                extraLeft = extraLeft,
                compact = false,
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(top = 170.mpx, bottom = 120.mpx)
                    .width(width.coerceAtMost(maxWidth - 128.mpx))
                    .heightIn(max = maxHeight - 290.mpx),
                scrollState = rememberScrollState(),
                body = body,
            )
            StageKeyHints(
                listOf(
                    stringResource(R.string.common_ok) to stringResource(R.string.content_key_select),
                    stringResource(R.string.common_back) to stringResource(R.string.setup_key_previous_step),
                ),
                Modifier.align(Alignment.BottomCenter).padding(bottom = 44.mpx),
                textSize = 15,
            )
        }
    }
}

/** The shared glass panel: title, subtitle, the step's body, then its footer actions. */
@Composable
private fun WizardPanel(
    title: String,
    sub: String?,
    back: WizardAction?,
    next: WizardAction?,
    extraLeft: List<WizardAction>,
    compact: Boolean,
    modifier: Modifier,
    scrollState: androidx.compose.foundation.ScrollState? = null,
    body: @Composable ColumnScope.() -> Unit,
) {
    Column(
        modifier
            .stageGlass(if (compact) 24.mpx else 32.mpx)
            .focusGroup()
            .then(if (scrollState != null) Modifier.verticalScroll(scrollState) else Modifier)
            .padding(
                horizontal = if (compact) 28.mpx else 48.mpx,
                vertical = if (compact) 26.mpx else 44.mpx,
            ),
    ) {
        Text(
            title,
            style = stageText(if (compact) 32 else 42, 800, (-1f / 46f).em),
            color = StageColors.Text,
        )
        if (!sub.isNullOrBlank()) {
            Text(
                sub,
                style = stageText(if (compact) 17 else 19, 500).copy(
                    lineHeight = (if (compact) 26f else 29.5f).mpxLine(),
                ),
                color = StageColors.Muted,
                modifier = Modifier.padding(top = if (compact) 8.mpx else 10.mpx),
            )
        }
        Column(
            Modifier.padding(top = if (compact) 20.mpx else 28.mpx),
            verticalArrangement = Arrangement.spacedBy(6.mpx),
            content = body,
        )
        if (back != null || next != null || extraLeft.isNotEmpty()) {
            Row(
                Modifier.fillMaxWidth().padding(top = if (compact) 22.mpx else 30.mpx),
                horizontalArrangement = Arrangement.spacedBy(12.mpx),
            ) {
                (listOfNotNull(back) + extraLeft).forEach { b ->
                    StagePill(b.label, onClick = b.onClick, enabled = b.enabled, modifier = b.focus?.let { Modifier.focusRequester(it) } ?: Modifier)
                }
                Spacer(Modifier.weight(1f))
                if (next != null) {
                    StagePill(
                        next.label, onClick = next.onClick, trailingIcon = OwnTVIcon.CHEVRON, enabled = next.enabled,
                        modifier = next.focus?.let { Modifier.focusRequester(it) } ?: Modifier,
                    )
                }
            }
        }
    }
}

/** The dots: past steps accent, the current one a 26 px accent bar with its name, later ones white 18%. */
@Composable
private fun StepDots(current: WizardStep, modifier: Modifier, compact: Boolean = false) {
    val a = stageAccent
    Row(modifier, horizontalArrangement = Arrangement.spacedBy(if (compact) 10.dp else 14.mpx), verticalAlignment = Alignment.CenterVertically) {
        WizardStep.entries.forEach { s ->
            val on = s == current
            val reached = s.ordinal <= current.ordinal
            Row(horizontalArrangement = Arrangement.spacedBy(8.mpx), verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier
                        .size(width = if (on) (if (compact) 22.mpx else 26.mpx) else 10.mpx, height = 10.mpx)
                        .background(if (reached) a.accent else StageColors.Ink.copy(alpha = 0.18f), RoundedCornerShape(5.mpx)),
                )
                if (on && !compact) Text(stringResource(s.labelRes), style = stageText(15, 700), color = StageColors.Text, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

private val WizardStep.labelRes: Int get() = when (this) {
    WizardStep.LANGUAGE -> R.string.settings_language
    WizardStep.DISPLAY -> R.string.setup_step_display
    WizardStep.PROFILE -> R.string.settings_group_profile
    WizardStep.PLAYLIST -> R.string.setup_step_playlist
    WizardStep.READY -> R.string.setup_step_ready
}

/** One choice card of a step (`.tile2`): icon, 23 px title, 16 px line; focused = FX. */
internal class WizardCard(val icon: OwnTVIcon, val title: String, val line: String, val onClick: () -> Unit)

/**
 * The cards side by side, equal widths and heights, 16 apart; the first takes [firstFocus]. Each card is
 * as tall as the tallest and starts its icon at the top, so a one-line card lines up with a two-line one.
 */
@Composable
internal fun WizardCards(cards: List<WizardCard>, firstFocus: FocusRequester? = null) {
    Row(Modifier.height(IntrinsicSize.Max), horizontalArrangement = Arrangement.spacedBy(16.mpx)) {
        cards.forEachIndexed { i, card ->
            StageSurface(
                onClick = card.onClick,
                radius = 22.mpx,
                focusStyle = StageFocus.FX,
                idle = Modifier.background(StageColors.Ink.copy(alpha = 0.05f), RoundedCornerShape(22.mpx)),
                contentAlignment = Alignment.TopStart,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .heightIn(min = 170.mpx)
                    .then(if (i == 0 && firstFocus != null) Modifier.focusRequester(firstFocus) else Modifier),
            ) { focused ->
                Column(Modifier.fillMaxWidth().padding(24.mpx)) {
                    OwnTVIcon(card.icon, if (focused) StageColors.Text else StageColors.Muted, Modifier.size(30.mpx))
                    Text(card.title, style = stageText(23, 800), color = StageColors.Text, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 18.mpx))
                    Text(card.line, style = stageText(16, 500).copy(lineHeight = 23.mpxLine()), color = StageColors.Muted, modifier = Modifier.padding(top = 6.mpx))
                }
            }
        }
    }
}

@Composable
private fun Float.mpxLine() = with(androidx.compose.ui.platform.LocalDensity.current) { this@mpxLine.mpx.toSp() }

@Composable
private fun Int.mpxLine() = toFloat().mpxLine()
