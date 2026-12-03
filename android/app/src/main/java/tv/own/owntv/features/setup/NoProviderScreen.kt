package tv.own.owntv.features.setup

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.tv.material3.Text
import tv.own.owntv.R
import tv.own.owntv.ui.stage.StageKeyHints
import tv.own.owntv.ui.stage.StagePill
import tv.own.owntv.ui.stage.stageBackground
import tv.own.owntv.ui.stage.stageGlass
import tv.own.owntv.ui.theme.StageColors
import tv.own.owntv.ui.theme.mpx
import tv.own.owntv.ui.theme.stageAccent
import tv.own.owntv.ui.theme.stageText

/**
 * PR 1's launch destination. Every state that would otherwise open [Onboarding] (first run, a
 * profile added from the gate, a stale active profile id) composes this screen instead, so the
 * upstream source-onboarding wizard — M3U/Xtream/Stalker forms, the LAN remote listener, backup
 * import — is compiled but unreachable from the UI. That is the scaffold's truthful state: the
 * native OpenStream TV app is running, no provider exists, and nothing pretends otherwise. PR 2
 * replaces this screen with the real OpenStream provider sign-in flow.
 *
 * TV-first: the single Exit pill takes focus on entry, Back on the remote exits, and the stage
 * background/theming match the rest of the app so later screens reuse the same vocabulary. The
 * card is capped to the viewport (and scrolls) because the manifest allows non-TV installs, so a
 * narrow portrait phone or a high UI zoom must not clip the message.
 */
@Composable
fun NoProviderScreen(onExit: () -> Unit, modifier: Modifier = Modifier) {
    BackHandler { onExit() }
    val exitFocus = remember { FocusRequester() }
    // The same hand-off the wizard's screens use: the pill is subcomposed by the weighted
    // BoxWithConstraints below, so the requester can only be attached after that layout pass.
    LaunchedEffect(Unit) { kotlinx.coroutines.delay(60); runCatching { exitFocus.requestFocus() } }
    val a = stageAccent
    Box(modifier = modifier.fillMaxSize().stageBackground(a.accent)) {
        // The card's area is everything above the key hints (a weighted Box), so the two can never
        // overlap however tall the card grows; the card itself caps to the viewport and scrolls.
        // safeDrawingPadding keeps both inside the status bar / cutout / navigation bar that
        // targetSdk 36 forces edge-to-edge on phones; the stage background stays full-bleed.
        Column(Modifier.fillMaxSize().safeDrawingPadding()) {
            BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
                Column(
                    Modifier
                        .align(Alignment.Center)
                        .width(720.mpx.coerceAtMost(maxWidth - 32.dp).coerceAtLeast(0.dp))
                        .heightIn(max = maxHeight)
                        .stageGlass(32.mpx)
                        .focusGroup()
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 48.mpx, vertical = 44.mpx),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text(
                        stringResource(R.string.ost_app_name),
                        style = stageText(42, 800),
                        color = StageColors.Text,
                        textAlign = TextAlign.Center,
                    )
                    Text(
                        stringResource(R.string.ost_no_provider_title),
                        style = stageText(23, 700),
                        color = StageColors.Muted,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.padding(top = 18.mpx),
                    )
                    Text(
                        stringResource(R.string.ost_no_provider_body),
                        style = stageText(17, 500),
                        color = StageColors.Muted,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.padding(top = 10.mpx),
                    )
                    StagePill(
                        stringResource(R.string.ost_no_provider_exit),
                        onClick = onExit,
                        modifier = Modifier
                            .padding(top = 30.mpx)
                            .focusRequester(exitFocus),
                    )
                }
            }
            Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                StageKeyHints(
                    listOf(stringResource(R.string.common_ok) to stringResource(R.string.content_key_select)),
                    Modifier.padding(bottom = 44.mpx),
                    textSize = 15,
                )
            }
        }
    }
}
