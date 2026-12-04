package tv.own.owntv.features.providers

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.tv.material3.Text
import tv.own.owntv.R
import tv.own.owntv.features.settings.StageFieldRow
import tv.own.owntv.providers.ProviderAccount
import tv.own.owntv.providers.ProviderId
import tv.own.owntv.ui.components.OwnTVIcon
import tv.own.owntv.ui.components.restoreAfterDialogClose
import tv.own.owntv.ui.stage.StageButton
import tv.own.owntv.ui.stage.StageFocus
import tv.own.owntv.ui.stage.StageKeyHints
import tv.own.owntv.ui.stage.StagePopup
import tv.own.owntv.ui.stage.StagePopupIcon
import tv.own.owntv.ui.stage.StagePopupOption
import tv.own.owntv.ui.stage.StageSurface
import tv.own.owntv.ui.stage.stageGlass
import tv.own.owntv.ui.theme.LocalStagePalette
import tv.own.owntv.ui.theme.StageColors
import tv.own.owntv.ui.theme.StageRadii
import tv.own.owntv.ui.theme.mpx
import tv.own.owntv.ui.theme.stageAccent
import tv.own.owntv.ui.theme.stageText

/**
 * The television Provider Manager: a heading, provider rows on the left, and the selected provider's
 * status and actions in the OwnTV panel on the right. Up/Down walk the provider rows, Right enters
 * the panel's actions, Left returns to the same row, OK signs a signed-out provider in immediately,
 * and Back leaves the actions first, then the screen.
 */
@Composable
internal fun ProviderManagerTv(
    state: ProviderManagerUiState,
    vm: ProviderManagerViewModel,
    onExit: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val rowFocus = remember { ProviderId.entries.associateWith { FocusRequester() } }
    val listScroll = rememberScrollState()
    var contextProvider by remember { mutableStateOf<ProviderId?>(null) }
    var focusedActionIndex by remember { mutableStateOf(-1) }
    var initialFocusDone by remember { mutableStateOf(false) }
    var loginWasOpen by remember { mutableStateOf(false) }

    val supported = remember(state.rows) { state.rows.filter { it.supported } }
    val contextRow = state.rows.firstOrNull { it.provider == contextProvider && it.supported }
        ?: supported.firstOrNull()
    val actions = contextRow?.let { providerActions(it, vm) }.orEmpty()
    val actionFocuses = remember(contextRow?.provider, actions.size) {
        List(actions.size) { FocusRequester() }
    }
    val firstActionFocus = actionFocuses.firstOrNull()
    val actionsFocused = focusedActionIndex in actions.indices

    // Signing out or switching can shorten the action list under the remote. Do not leave focus on a
    // control that no longer exists: put it back on the provider row the panel belongs to.
    LaunchedEffect(contextRow?.provider, actions.size) {
        if (focusedActionIndex >= actions.size) {
            focusedActionIndex = -1
            contextRow?.let { runCatching { rowFocus.getValue(it.provider).requestFocus() } }
        }
    }

    LaunchedEffect(supported) {
        if (initialFocusDone || supported.isEmpty()) return@LaunchedEffect
        val target = supported.first().provider
        repeat(10) {
            kotlinx.coroutines.delay(60)
            if (runCatching { rowFocus.getValue(target).requestFocus() }.getOrDefault(false)) {
                initialFocusDone = true
                contextProvider = target
                return@LaunchedEffect
            }
        }
    }

    // A dialog's own window keeps focus until it tears down. Restoring over several frames puts the
    // same row back under the remote and holds the list's scroll offset while it lands.
    LaunchedEffect(state.login) {
        if (state.login != null) {
            loginWasOpen = true
            focusedActionIndex = -1
            return@LaunchedEffect
        }
        if (!loginWasOpen) return@LaunchedEffect
        loginWasOpen = false
        val opener = contextProvider?.let { rowFocus[it] }
        restoreAfterDialogClose(opener, listScroll, listScroll.value)
    }

    BackHandler(enabled = state.login == null) {
        val row = contextRow
        if (actionsFocused && row != null) {
            focusedActionIndex = -1
            runCatching { rowFocus.getValue(row.provider).requestFocus() }
        } else {
            onExit()
        }
    }

    Box(modifier.fillMaxSize().background(LocalStagePalette.current.page)) {
        Column(Modifier.fillMaxSize().safeDrawingPadding()) {
            Column(Modifier.padding(start = 96.mpx, end = 64.mpx, top = 96.mpx)) {
                Text(
                    stringResource(R.string.ost_providers_title),
                    style = stageText(48, 800),
                    color = StageColors.Text,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    stringResource(R.string.ost_providers_subtitle),
                    style = stageText(18, 400),
                    color = StageColors.Muted,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 8.mpx),
                )
                state.restoreFailure?.let {
                    Text(
                        stringResource(R.string.ost_providers_restore_failed),
                        style = stageText(15, 500),
                        color = StageColors.Muted,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(top = 10.mpx),
                    )
                }
            }

            Row(
                Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .padding(start = 96.mpx, end = 64.mpx, top = 40.mpx),
            ) {
                Column(
                    Modifier
                        .weight(1f)
                        .verticalScroll(listScroll)
                        .padding(end = 32.mpx, bottom = 20.mpx),
                    verticalArrangement = Arrangement.spacedBy(6.mpx),
                ) {
                    state.rows.forEach { row ->
                        val supportedIndex = supported.indexOfFirst { it.provider == row.provider }
                        val up = if (supportedIndex >= 0) {
                            rowFocus.getValue(supported[(supportedIndex - 1).coerceAtLeast(0)].provider)
                        } else {
                            null
                        }
                        val down = if (supportedIndex >= 0) {
                            rowFocus.getValue(supported[(supportedIndex + 1).coerceAtMost(supported.lastIndex)].provider)
                        } else {
                            null
                        }
                        ProviderListRow(
                            row = row,
                            marked = actionsFocused && contextRow?.provider == row.provider,
                            focusRequester = rowFocus.getValue(row.provider),
                            rightFocus = if (contextRow?.provider == row.provider) firstActionFocus else null,
                            upFocus = up,
                            downFocus = down,
                            onClick = {
                                if (!row.signedIn) {
                                    vm.startLogin(row.provider)
                                } else {
                                    firstActionFocus?.let { runCatching { it.requestFocus() } }
                                }
                            },
                            onFocused = {
                                contextProvider = row.provider
                                focusedActionIndex = -1
                            },
                        )
                    }
                }
                if (contextRow != null) {
                    ProviderPanel(
                        row = contextRow,
                        notice = state.mutationNotice,
                        actions = actions,
                        actionFocuses = actionFocuses,
                        backFocus = rowFocus.getValue(contextRow.provider),
                        actionsFocused = actionsFocused,
                        onActionFocus = { index, focused ->
                            if (focused) {
                                focusedActionIndex = index
                            } else if (focusedActionIndex == index) {
                                focusedActionIndex = -1
                            }
                        },
                        onActionDone = {
                            focusedActionIndex = -1
                            runCatching { rowFocus.getValue(contextRow.provider).requestFocus() }
                        },
                        modifier = Modifier.padding(top = 4.mpx),
                    )
                }
            }

            StageKeyHints(
                if (actionsFocused) {
                    listOf(
                        stringResource(R.string.common_ok) to stringResource(R.string.content_key_select),
                        stringResource(R.string.common_back) to stringResource(R.string.ost_providers_title),
                    )
                } else {
                    listOf(
                        stringResource(R.string.common_ok) to stringResource(R.string.content_key_select),
                        stringResource(R.string.common_back) to stringResource(R.string.ost_providers_exit),
                    )
                },
                Modifier.padding(start = 96.mpx, bottom = 88.mpx),
                textSize = 15,
            )
        }
    }

    key(state.login) {
        when (val login = state.login) {
            null -> Unit
            is LoginState.Credentials -> TvCredentialsPopup(login, vm)
            is LoginState.Otp -> TvOtpPopup(
                provider = login.provider,
                onVerify = vm::submitOtp,
                onResend = vm::resendOtp,
                onDismiss = vm::cancelLogin,
            )
            is LoginState.AccountChoice -> TvAccountChoicePopup(
                state = login,
                onChoose = vm::chooseAccount,
                onDismiss = vm::cancelLogin,
            )
            is LoginState.Working -> TvWorkingPopup(login.provider, vm::cancelLogin)
            is LoginState.Failed -> TvFailedPopup(
                state = login,
                onRetry = vm::retry,
                onDismiss = vm::cancelLogin,
            )
        }
    }
}

/** One provider row: its name and truthful status, outlined in blue when the remote is on it. */
@Composable
private fun ProviderListRow(
    row: ProviderRow,
    marked: Boolean,
    focusRequester: FocusRequester,
    rightFocus: FocusRequester?,
    upFocus: FocusRequester?,
    downFocus: FocusRequester?,
    onClick: () -> Unit,
    onFocused: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val shape = RoundedCornerShape(StageRadii.Row)
    val base = Modifier
        .fillMaxWidth()
        .height(84.mpx)
        .background(if (focused || marked) providerFocusFill() else Color.Transparent, shape)
        .clip(shape)
        .focusRequester(focusRequester)
        .focusProperties {
            if (rightFocus != null) right = rightFocus
            if (upFocus != null) up = upFocus
            if (downFocus != null) down = downFocus
        }
        .onFocusChanged { if (it.isFocused) onFocused() }
        .then(
            if (focused) Modifier.border(2.mpx, stageAccent.focus, shape) else Modifier,
        )
    Box(
        base.clickable(interaction, null, enabled = row.supported, onClick = onClick),
        contentAlignment = Alignment.CenterStart,
    ) {
        Column(Modifier.padding(horizontal = 22.mpx)) {
            Text(
                providerName(row.provider),
                style = stageText(24, 700),
                color = StageColors.Text,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                statusLine(row),
                style = stageText(15.5f, 500),
                color = if (row.active) stageAccent.accent else StageColors.Muted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 3.mpx),
            )
        }
    }
}

/** The selected provider in the right panel: its status, its actions and the keys that reach them. */
@Composable
private fun ProviderPanel(
    row: ProviderRow,
    notice: ProviderMutationNotice?,
    actions: List<ProviderAction>,
    actionFocuses: List<FocusRequester>,
    backFocus: FocusRequester,
    actionsFocused: Boolean,
    onActionFocus: (index: Int, focused: Boolean) -> Unit,
    onActionDone: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier
            .width(696.mpx)
            .stageGlass(30.mpx)
            .padding(30.mpx),
    ) {
        Text(
            providerName(row.provider),
            style = stageText(38, 800),
            color = StageColors.Text,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            statusLine(row),
            style = stageText(19, 500),
            color = if (row.active) stageAccent.accent else StageColors.Muted,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(top = 6.mpx),
        )
        if (notice != null && notice.provider == row.provider) {
            Text(
                mutationFailureText(notice),
                style = stageText(15, 600),
                color = StageColors.Danger,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .padding(top = 8.mpx)
                    .semantics { liveRegion = LiveRegionMode.Polite },
            )
        }
        if (!row.supported) {
            Text(
                stringResource(R.string.ost_providers_not_available),
                style = stageText(17, 500),
                color = StageColors.Muted,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 18.mpx),
            )
        }
        if (actions.isNotEmpty()) {
            Column(
                Modifier.padding(top = 24.mpx).focusGroup(),
                verticalArrangement = Arrangement.spacedBy(8.mpx),
            ) {
                actions.forEachIndexed { index, action ->
                    ProviderPanelAction(
                        action = action,
                        focusRequester = actionFocuses[index],
                        upFocus = actionFocuses[(index - 1).coerceAtLeast(0)],
                        downFocus = actionFocuses[(index + 1).coerceAtMost(actions.lastIndex)],
                        backFocus = backFocus,
                        onFocusChanged = { focused -> onActionFocus(index, focused) },
                        onDone = onActionDone,
                    )
                }
            }
        }
        StageKeyHints(
            panelHints(row, actionsFocused),
            Modifier.padding(top = 28.mpx),
            textSize = 15,
        )
    }
}

/** One action in the panel: a quiet pill, filled with the accent while focused. */
@Composable
private fun ProviderPanelAction(
    action: ProviderAction,
    focusRequester: FocusRequester,
    upFocus: FocusRequester,
    downFocus: FocusRequester,
    backFocus: FocusRequester,
    onFocusChanged: (Boolean) -> Unit,
    onDone: () -> Unit,
) {
    val accent = stageAccent
    StageSurface(
        onClick = {
            action.onClick()
            onDone()
        },
        radius = StageRadii.Pill,
        focusStyle = StageFocus.FILLED,
        idle = Modifier.background(StageColors.ControlFill, RoundedCornerShape(StageRadii.Pill)),
        modifier = Modifier
            .fillMaxWidth()
            .height(50.mpx)
            .focusRequester(focusRequester)
            .focusProperties {
                left = backFocus
                up = upFocus
                down = downFocus
            }
            .onFocusChanged { onFocusChanged(it.isFocused) },
    ) { focused ->
        Text(
            action.label,
            style = stageText(18, 700),
            color = when {
                focused -> accent.onAccent
                action.tone == ProviderActionTone.DANGER -> StageColors.Danger
                else -> accent.accent
            },
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 18.mpx),
        )
    }
}

@Composable
private fun panelHints(row: ProviderRow, actionsFocused: Boolean): List<Pair<String, String>> {
    val providers = stringResource(R.string.ost_providers_title)
    return when {
        actionsFocused -> listOf(
            "◀" to providers,
            stringResource(R.string.common_back) to providers,
        )
        !row.supported -> listOf(
            stringResource(R.string.common_back) to stringResource(R.string.ost_providers_exit),
        )
        !row.signedIn -> listOf(
            stringResource(R.string.common_ok) to stringResource(R.string.ost_providers_sign_in),
            stringResource(R.string.common_back) to stringResource(R.string.ost_providers_exit),
        )
        else -> listOf(
            "▶" to stringResource(R.string.settings_key_actions),
            stringResource(R.string.common_back) to stringResource(R.string.ost_providers_exit),
        )
    }
}

/** A solid blue dialog action, as the Pen draws Send code / Verify / Sign in. */
@Composable
private fun ProviderSolidButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val accent = stageAccent
    StageSurface(
        onClick = onClick,
        radius = StageRadii.Button,
        focusStyle = StageFocus.PRIMARY,
        idle = Modifier.background(accent.accent, RoundedCornerShape(StageRadii.Button)),
        modifier = modifier.height(56.mpx),
        contentAlignment = Alignment.Center,
    ) { _ ->
        Text(
            text,
            style = stageText(19, 700),
            color = accent.onAccent,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 30.mpx),
        )
    }
}

@Composable
private fun TvCredentialsPopup(state: LoginState.Credentials, vm: ProviderManagerViewModel) {
    // Transient on purpose: plain remember, never rememberSaveable, never copied into the view model
    // or a log. A configuration change deliberately drops what was typed.
    var identity by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    val fieldFocus = remember { FocusRequester() }
    // OTP: ending number entry (IME Done or the keyboard going away) and D-pad Down from the row
    // both land on Send code, so the remote is never stranded on the row. The password form keeps
    // its row-to-row flow; ending the edit never submits by itself.
    val actionFocus = remember { FocusRequester() }
    LaunchedEffect(Unit) {
        kotlinx.coroutines.delay(60)
        runCatching { fieldFocus.requestFocus() }
    }
    val passwordMethod = state.method == tv.own.owntv.providers.ProviderLoginMethod.PASSWORD
    StagePopup(
        onDismiss = vm::cancelLogin,
        title = stringResource(R.string.ost_providers_sign_in_title, providerName(state.provider)),
        body = if (passwordMethod) {
            stringResource(R.string.ost_providers_password_body, providerName(state.provider))
        } else {
            stringResource(R.string.ost_providers_identity_body)
        },
        buttons = {
            StageButton(
                stringResource(R.string.common_cancel),
                onClick = vm::cancelLogin,
                height = 56.mpx,
                textSize = 19,
            )
            ProviderSolidButton(
                text = stringResource(
                    if (passwordMethod) R.string.ost_providers_sign_in else R.string.ost_providers_send_code,
                ),
                onClick = {
                    if (identity.isNotBlank() && (!passwordMethod || password.isNotEmpty())) {
                        vm.submitCredentials(identity, password)
                        password = ""
                    }
                },
                modifier = Modifier.focusRequester(actionFocus),
            )
        },
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(12.mpx)) {
            StageFieldRow(
                icon = OwnTVIcon.PERSON,
                label = stringResource(R.string.ost_providers_identity_label),
                value = identity,
                onValueChange = { identity = it },
                placeholder = stringResource(R.string.ost_providers_identity_placeholder),
                actionFocus = if (passwordMethod) null else actionFocus,
                modifier = Modifier.fillMaxWidth().focusRequester(fieldFocus),
            )
            if (passwordMethod) {
                StageFieldRow(
                    icon = OwnTVIcon.PENCIL,
                    label = stringResource(R.string.ost_providers_password_label),
                    value = password,
                    onValueChange = { password = it },
                    placeholder = stringResource(R.string.ost_providers_password_placeholder),
                    password = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}

@Composable
private fun TvOtpPopup(
    provider: ProviderId,
    onVerify: (String) -> Unit,
    onResend: () -> Unit,
    onDismiss: () -> Unit,
) {
    // Same transient contract as the password: the code lives in this popup only.
    var otp by remember { mutableStateOf("") }
    val fieldFocus = remember { FocusRequester() }
    // Verifying is the only exit that submits; ending the edit just lands on it.
    val actionFocus = remember { FocusRequester() }
    LaunchedEffect(Unit) {
        kotlinx.coroutines.delay(60)
        runCatching { fieldFocus.requestFocus() }
    }
    StagePopup(
        onDismiss = onDismiss,
        title = stringResource(R.string.ost_providers_otp_title),
        body = stringResource(R.string.ost_providers_otp_body, providerName(provider)),
        buttons = {
            StageButton(
                stringResource(R.string.ost_providers_resend),
                onClick = onResend,
                height = 56.mpx,
                textSize = 19,
            )
            Spacer(Modifier.weight(1f))
            StageButton(
                stringResource(R.string.common_cancel),
                onClick = onDismiss,
                height = 56.mpx,
                textSize = 19,
            )
            ProviderSolidButton(
                text = stringResource(R.string.ost_providers_verify),
                onClick = {
                    if (otp.isNotBlank()) {
                        onVerify(otp)
                        otp = ""
                    }
                },
                modifier = Modifier.focusRequester(actionFocus),
            )
        },
    ) {
        StageFieldRow(
            icon = OwnTVIcon.PENCIL,
            label = stringResource(R.string.ost_providers_otp_label),
            value = otp,
            onValueChange = { otp = it },
            placeholder = stringResource(R.string.ost_providers_otp_placeholder),
            keyboardType = KeyboardType.Number,
            actionFocus = actionFocus,
            modifier = Modifier.fillMaxWidth().focusRequester(fieldFocus),
        )
    }
}

@Composable
private fun TvAccountChoicePopup(
    state: LoginState.AccountChoice,
    onChoose: (ProviderAccount) -> Unit,
    onDismiss: () -> Unit,
) {
    val firstFocus = remember { FocusRequester() }
    LaunchedEffect(Unit) {
        kotlinx.coroutines.delay(60)
        runCatching { firstFocus.requestFocus() }
    }
    StagePopup(
        onDismiss = onDismiss,
        title = stringResource(R.string.ost_providers_choose_account_title),
        body = stringResource(R.string.ost_providers_choose_account_body, providerName(state.provider)),
        buttons = {
            StageButton(
                stringResource(R.string.common_cancel),
                onClick = onDismiss,
                height = 56.mpx,
                textSize = 19,
            )
        },
    ) {
        state.accounts.forEachIndexed { index, account ->
            StagePopupOption(
                title = accountChoiceLabel(account),
                subtitle = accountChoiceSubtitle(account),
                onClick = { onChoose(account) },
                modifier = if (index == 0) Modifier.focusRequester(firstFocus) else Modifier,
                leading = { StagePopupIcon(OwnTVIcon.PERSON) },
            )
        }
    }
}

@Composable
private fun TvWorkingPopup(provider: ProviderId, onCancel: () -> Unit) {
    StagePopup(
        onDismiss = onCancel,
        title = stringResource(R.string.ost_providers_working),
        body = providerName(provider),
        buttons = {
            StageButton(
                stringResource(R.string.common_cancel),
                onClick = onCancel,
                height = 56.mpx,
                textSize = 19,
            )
        },
    ) {}
}

@Composable
private fun TvFailedPopup(
    state: LoginState.Failed,
    onRetry: () -> Unit,
    onDismiss: () -> Unit,
) {
    val retryFocus = remember { FocusRequester() }
    LaunchedEffect(Unit) {
        kotlinx.coroutines.delay(60)
        runCatching { retryFocus.requestFocus() }
    }
    StagePopup(
        onDismiss = onDismiss,
        title = providerName(state.provider),
        body = failureMessage(state.failure),
        buttons = {
            StageButton(
                stringResource(R.string.common_cancel),
                onClick = onDismiss,
                height = 56.mpx,
                textSize = 19,
            )
            ProviderSolidButton(
                text = stringResource(R.string.common_retry),
                onClick = onRetry,
                modifier = Modifier.focusRequester(retryFocus),
            )
        },
    ) {}
}
