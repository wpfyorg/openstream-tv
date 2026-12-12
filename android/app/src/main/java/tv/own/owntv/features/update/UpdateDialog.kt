package tv.own.owntv.features.update

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.tv.material3.Text
import org.koin.compose.koinInject
import tv.own.owntv.R
import androidx.compose.ui.unit.em
import tv.own.owntv.ui.stage.StageButton
import tv.own.owntv.ui.theme.StageColors
import tv.own.owntv.ui.theme.mpx
import tv.own.owntv.ui.theme.mpxSp
import tv.own.owntv.ui.theme.stageText
import tv.own.owntv.ui.components.OwnTVIcon
import tv.own.owntv.ui.components.OwnTVSpinner
import androidx.compose.foundation.background
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.getValue
import androidx.compose.ui.draw.clip
import kotlinx.coroutines.launch

/**
 * The in-app update dialog (used both from Settings → Check for updates and the automatic prompt).
 * Binds to [AppUpdateManager]'s state machine: checking → up-to-date / available → downloading.
 * [checkOnOpen] makes opening the dialog trigger a fresh check (the Settings path).
 */
@Composable
fun UpdateDialog(onDismiss: () -> Unit, checkOnOpen: Boolean = false) {
    val manager: AppUpdateManager = koinInject()
    val state by manager.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val focus = remember { FocusRequester() }
    val notesScroll = rememberScrollState()
    val scope = rememberCoroutineScope()
    // Closing while Android still waits for the install grant must not pin the permission text to
    // the update card: put the request aside so the release stays available and asking again checks
    // the grant first. No-op in every other state.
    val dismiss: () -> Unit = {
        manager.deferInstallPermission()
        onDismiss()
    }

    LaunchedEffect(Unit) {
        if (checkOnOpen) manager.check()
    }
    LaunchedEffect(state) {
        if (state is AppUpdateManager.State.Available || state is AppUpdateManager.State.UpToDate ||
            state is AppUpdateManager.State.NoNativeRelease || state is AppUpdateManager.State.Failed ||
            state is AppUpdateManager.State.Installing || state is AppUpdateManager.State.NeedsInstallPermission ||
            state is AppUpdateManager.State.InstallerOpened
        ) {
            runCatching { focus.requestFocus() }
        }
    }
    val busy = state is AppUpdateManager.State.Idle || state is AppUpdateManager.State.Checking ||
        state is AppUpdateManager.State.Downloading
    val installing = state is AppUpdateManager.State.Installing
    tv.own.owntv.ui.stage.StagePopup(
        // While installing, Back/outside must not hide the only Cancel escape. The button remains
        // the explicit way out; a terminal callback closes the dialog through its state.
        onDismiss = { if (!installing) dismiss() },
        dismissOnBackPress = !installing,
        title = stringResource(R.string.update_title),
        width = 900.mpx,
        scroll = false,
        // Focus stays on the buttons, so Up and Down scroll the notes.
        modifier = Modifier.onPreviewKeyEvent { e ->
            if (e.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
            val step = when (e.key) {
                Key.DirectionDown -> if (notesScroll.canScrollForward) 200f else return@onPreviewKeyEvent false
                Key.DirectionUp -> if (notesScroll.canScrollBackward) -200f else return@onPreviewKeyEvent false
                else -> return@onPreviewKeyEvent false
            }
            scope.launch { notesScroll.animateScrollBy(step) }
            true
        },
        buttons = if (busy) null else ({
            when (val s = state) {
                AppUpdateManager.State.UpToDate ->
                    StageButton(stringResource(R.string.settings_close), onClick = dismiss, height = 56.mpx, textSize = 19, tinted = true, modifier = Modifier.focusRequester(focus))
                AppUpdateManager.State.NoNativeRelease ->
                    StageButton(stringResource(R.string.settings_close), onClick = dismiss, height = 56.mpx, textSize = 19, tinted = true, modifier = Modifier.focusRequester(focus))
                is AppUpdateManager.State.Available -> {
                    StageButton(stringResource(R.string.update_later), onClick = dismiss, height = 56.mpx, textSize = 19)
                    StageButton(stringResource(R.string.update_now), onClick = { manager.downloadAndInstall() }, icon = OwnTVIcon.DOWNLOADS, height = 56.mpx, textSize = 19, tinted = true, modifier = Modifier.focusRequester(focus))
                }
                is AppUpdateManager.State.Failed -> {
                    StageButton(stringResource(R.string.settings_close), onClick = dismiss, height = 56.mpx, textSize = 19)
                    // Offered only when the APK is still staged: the session failed, the download did not.
                    if (manager.hasStagedUpdate()) {
                        StageButton(stringResource(R.string.ost_update_use_device_installer), onClick = { manager.useDeviceInstaller() }, icon = OwnTVIcon.EXTERNAL, height = 56.mpx, textSize = 19)
                    }
                    StageButton(stringResource(R.string.update_try_again), onClick = { manager.retry() }, height = 56.mpx, textSize = 19, tinted = true, modifier = Modifier.focusRequester(focus))
                }
                is AppUpdateManager.State.NeedsInstallPermission -> {
                    StageButton(stringResource(R.string.update_later), onClick = dismiss, height = 56.mpx, textSize = 19)
                    StageButton(stringResource(R.string.ost_update_allow_installs), onClick = { UpdateInstaller.openPermissionSettings(context) }, icon = OwnTVIcon.SETTINGS, height = 56.mpx, textSize = 19, tinted = true, modifier = Modifier.focusRequester(focus))
                }
                is AppUpdateManager.State.InstallerOpened ->
                    StageButton(stringResource(R.string.settings_close), onClick = dismiss, height = 56.mpx, textSize = 19, tinted = true, modifier = Modifier.focusRequester(focus))
                is AppUpdateManager.State.Installing ->
                    StageButton(stringResource(R.string.ost_update_cancel_install), onClick = { manager.cancelInstall() }, height = 56.mpx, textSize = 19, modifier = Modifier.focusRequester(focus))
                else -> Unit
            }
        }),
    ) {
        val body = stageText(18, 400).copy(lineHeight = (18 * 1.45f).mpxSp)
        when (val s = state) {
            AppUpdateManager.State.Idle, AppUpdateManager.State.Checking -> Row(verticalAlignment = Alignment.CenterVertically) {
                OwnTVSpinner(sizeDp = 28)
                Spacer(Modifier.width(16.mpx))
                Text(stringResource(R.string.update_checking), style = body, color = StageColors.Muted)
            }
            AppUpdateManager.State.UpToDate -> Text(stringResource(R.string.update_latest, manager.currentVersion), style = body, color = StageColors.Muted)
            AppUpdateManager.State.NoNativeRelease -> Text(stringResource(R.string.ost_update_no_native_release), style = body, color = StageColors.Muted)
            is AppUpdateManager.State.Available -> {
                Text(stringResource(R.string.update_available_version, s.info.version, manager.currentVersion), style = stageText(19, 600), color = StageColors.Text)
                if (s.info.notes.isNotBlank()) {
                    Text(
                        stringResource(R.string.update_whats_new).uppercase(),
                        style = stageText(14, 800, 0.12.em), color = StageColors.Dim,
                        modifier = Modifier.padding(top = 22.mpx, bottom = 10.mpx),
                    )
                    Text(
                        renderReleaseNotes(s.info.notes, headingColor = StageColors.Text),
                        style = stageText(17, 400).copy(lineHeight = (17 * 1.5f).mpxSp),
                        color = StageColors.Muted,
                        // The notes scroll; the buttons under them stay on screen.
                        modifier = Modifier.weight(1f, fill = false).verticalScroll(notesScroll),
                    )
                }
            }
            is AppUpdateManager.State.Downloading -> {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    OwnTVSpinner(sizeDp = 28)
                    Spacer(Modifier.width(16.mpx))
                    Text(stringResource(R.string.update_downloading, s.percent), style = body, color = StageColors.Text)
                }
                Text(stringResource(R.string.update_installer), style = body, color = StageColors.Muted, modifier = Modifier.padding(top = 10.mpx))
            }
            is AppUpdateManager.State.Installing -> {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    OwnTVSpinner(sizeDp = 28)
                    Spacer(Modifier.width(16.mpx))
                    Text(stringResource(R.string.ost_update_installing), style = body, color = StageColors.Text)
                }
                Text(stringResource(R.string.update_installer), style = body, color = StageColors.Muted, modifier = Modifier.padding(top = 10.mpx))
            }
            is AppUpdateManager.State.NeedsInstallPermission -> Text(
                stringResource(R.string.ost_update_permission_body), style = body, color = StageColors.Muted,
            )
            is AppUpdateManager.State.InstallerOpened -> Text(
                stringResource(
                    R.string.ost_update_installer_opened,
                    s.installerLabel ?: stringResource(R.string.ost_update_installer_fallback_name),
                ),
                style = body, color = StageColors.Muted,
            )
            is AppUpdateManager.State.Failed -> Text(updateFailureText(s.failure), style = body, color = StageColors.Muted)
        }
    }
}

/**
 * Renders the minimal release notes (from CHANGELOG_APP.md, via the GitHub release body) for the update
 * dialog. Lightweight Markdown only — enough for our bullet-only format: `### ` section headers become
 * bold heading lines, `- ` bullets become "• ", and inline `**bold**` spans render bold. Everything else
 * is shown as-is. Not a full Markdown parser.
 */
private fun renderReleaseNotes(notes: String, headingColor: Color): AnnotatedString = buildAnnotatedString {
    val lines = notes.replace("\r\n", "\n").trim().split("\n")
    lines.forEachIndexed { index, raw ->
        if (index > 0) append("\n")
        val line = raw.trimEnd()
        when {
            line.startsWith("### ") ->
                withStyle(SpanStyle(color = headingColor, fontWeight = FontWeight.Bold)) {
                    appendInline(line.removePrefix("### ").trim())
                }
            line.startsWith("## ") ->
                withStyle(SpanStyle(color = headingColor, fontWeight = FontWeight.Bold)) {
                    appendInline(line.removePrefix("## ").trim())
                }
            line.startsWith("- ") -> { append("•  "); appendInline(line.removePrefix("- ")) }
            line.startsWith("* ") -> { append("•  "); appendInline(line.removePrefix("* ")) }
            else -> appendInline(line)
        }
    }
}

/** Appends [text], turning `**bold**` spans into actual bold runs (leaves other characters untouched). */
private fun AnnotatedString.Builder.appendInline(text: String) {
    var i = 0
    while (i < text.length) {
        val start = text.indexOf("**", i)
        if (start < 0) { append(text.substring(i)); break }
        val end = text.indexOf("**", start + 2)
        if (end < 0) { append(text.substring(i)); break }
        append(text.substring(i, start))
        withStyle(SpanStyle(fontWeight = FontWeight.Bold)) { append(text.substring(start + 2, end)) }
        i = end + 2
    }
}
