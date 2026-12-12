package tv.own.owntv.features.providers

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.tv.material3.Text
import kotlinx.coroutines.launch
import tv.own.owntv.R
import tv.own.owntv.features.settings.SettingValue
import tv.own.owntv.features.settings.StageSettingRow
import tv.own.owntv.features.settings.StageFieldRow
import tv.own.owntv.providers.ProviderAccount
import tv.own.owntv.providers.ProviderId
import tv.own.owntv.ui.components.OwnTVIcon
import tv.own.owntv.ui.components.restoreAfterDialogClose
import tv.own.owntv.ui.stage.StageButton
import tv.own.owntv.ui.stage.StagePopup
import tv.own.owntv.ui.stage.StageFocus
import tv.own.owntv.ui.stage.StageSurface
import tv.own.owntv.ui.theme.StageRadii
import tv.own.owntv.ui.theme.StageColors
import tv.own.owntv.ui.theme.mpx
import tv.own.owntv.ui.theme.stageAccent
import tv.own.owntv.ui.theme.stageText

/** OwnTV Stage settings rows for the providers this build can sign in to. */
@Composable
internal fun ProviderManagerTv(
    state: ProviderManagerUiState,
    vm: ProviderManagerViewModel,
    onExit: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val rowFocus = remember { ProviderId.entries.associateWith { FocusRequester() } }
    val listScroll = rememberScrollState()
    val scope = rememberCoroutineScope()
    var actionProvider by remember { mutableStateOf<ProviderId?>(null) }
    var loginProvider by remember { mutableStateOf<ProviderId?>(null) }
    var loginWasOpen by remember { mutableStateOf(false) }
    // The row holding the highlight, so a row that disables itself after the fact can be replaced.
    var focusedRow by remember { mutableStateOf<ProviderId?>(null) }
    val selected = state.rows.firstOrNull { it.provider == actionProvider && it.supported }
    val actions = selected?.let { providerActions(it, vm) }.orEmpty()
    val firstSupported = state.rows.firstOrNull { it.supported }
    val focusableRows = state.rows.filter { it.supported && (!it.beta || it.signedIn) }

    // Closing the signed-in provider popup hands focus back to its row only after the dialog window
    // has actually torn down: a synchronous request inside onDismiss is silently dropped while the
    // popup still owns focus, which left the D-pad with nothing highlighted.
    val dismissActionPopup: (ProviderId) -> Unit = { provider ->
        val offset = listScroll.value
        actionProvider = null
        // Signing out of a beta provider disables its own row (a new sign-in stays off, so the row no
        // longer takes clicks), and a disabled row takes no focus either: the restore then lands on
        // the first row that still can instead of leaving the remote with no highlight.
        val fallback = focusableRows.firstOrNull { it.provider != provider }?.provider?.let { rowFocus.getValue(it) }
        scope.launch { restoreAfterDialogClose(rowFocus[provider], listScroll, offset, fallback = fallback) }
    }

    LaunchedEffect(firstSupported?.provider) {
        val target = firstSupported?.provider ?: return@LaunchedEffect
        kotlinx.coroutines.delay(60)
        runCatching { rowFocus.getValue(target).requestFocus() }
    }
    LaunchedEffect(state.login) {
        if (state.login != null) {
            loginWasOpen = true
            loginProvider = state.login.provider
            return@LaunchedEffect
        }
        if (!loginWasOpen) return@LaunchedEffect
        loginWasOpen = false
        restoreAfterDialogClose(loginProvider?.let { rowFocus[it] }, listScroll, listScroll.value)
    }
    // Sign-out is asynchronous: the popup's restore can land on the beta row before the row disables
    // itself a moment later, and a disabled row takes no focus. The restore has finished by then, so
    // watch the focusable set instead of the one-shot restore and move the highlight when the row
    // holding it drops out.
    val focusableProviders = focusableRows.map { it.provider }
    LaunchedEffect(focusableProviders, focusedRow) {
        val held = focusedRow ?: return@LaunchedEffect
        if (held in focusableProviders) return@LaunchedEffect
        val target = focusableProviders.firstOrNull() ?: return@LaunchedEffect
        kotlinx.coroutines.delay(60)
        runCatching { rowFocus.getValue(target).requestFocus() }
    }
    BackHandler(enabled = state.login == null) {
        val provider = actionProvider
        if (provider != null) dismissActionPopup(provider) else onExit()
    }

    Column(modifier.fillMaxSize().verticalScroll(listScroll).padding(horizontal = 96.mpx, vertical = 72.mpx), verticalArrangement = Arrangement.spacedBy(6.mpx)) {
        Text(stringResource(R.string.ost_providers_title), style = stageText(48, 800), color = StageColors.Text)
        Text(stringResource(R.string.ost_providers_subtitle), style = stageText(18, 400), color = StageColors.Muted, modifier = Modifier.padding(bottom = 28.mpx))
        state.restoreFailure?.let { Text(stringResource(R.string.ost_providers_restore_failed), style = stageText(15, 500), color = StageColors.Muted) }
        state.rows.forEach { row ->
            StageSettingRow(
                icon = OwnTVIcon.PERSON,
                title = providerName(row.provider),
                value = SettingValue.Action(statusLine(row)),
                enabled = row.supported && (!row.beta || row.signedIn),
                desc = listOfNotNull(row.accountHint, state.mutationNotice?.takeIf { it.provider == row.provider }?.let { mutationFailureText(it) }).joinToString(" · ").ifBlank { null },
                onClick = {
                    if (!row.signedIn) {
                        loginProvider = row.provider
                        vm.startLogin(row.provider)
                    } else actionProvider = row.provider
                },
                modifier = Modifier.focusRequester(rowFocus.getValue(row.provider))
                    .onFocusChanged { if (it.hasFocus) focusedRow = row.provider },
                leading = { ProviderLogo(row.provider, 32.mpx) },
            )
        }
    }

    val actionFocus = remember(selected?.provider, actions.size) { FocusRequester() }
    LaunchedEffect(selected?.provider, actions.size) {
        if (selected == null) return@LaunchedEffect
        kotlinx.coroutines.delay(60)
        runCatching { actionFocus.requestFocus() }
    }
    selected?.let { row ->
        StagePopup(
            onDismiss = { dismissActionPopup(row.provider) },
            title = providerName(row.provider),
            body = listOfNotNull(statusLine(row), state.mutationNotice?.takeIf { it.provider == row.provider }?.let { mutationFailureText(it) }).joinToString("\n"),
            buttons = {
                actions.forEachIndexed { index, action ->
                    StageButton(action.label, onClick = {
                        action.onClick()
                        dismissActionPopup(row.provider)
                    }, modifier = if (index == 0) Modifier.focusRequester(actionFocus) else Modifier, height = 56.mpx, textSize = 19, tinted = action.tone == ProviderActionTone.PRIMARY)
                }
                StageButton(stringResource(R.string.common_cancel), onClick = {
                    dismissActionPopup(row.provider)
                }, height = 56.mpx, textSize = 19)
            },
        )
    }

    key(state.login) {
        when (val login = state.login) {
            null -> Unit
            is LoginState.Credentials -> TvCredentialsPopup(login, vm)
            is LoginState.Otp -> TvOtpPopup(login.provider, vm::submitOtp, vm::resendOtp, vm::cancelLogin)
            is LoginState.AccountChoice -> TvAccountChoicePopup(login, vm::chooseAccount, vm::cancelLogin)
            is LoginState.Working -> TvWorkingPopup(login.provider, vm::cancelLogin)
            is LoginState.Failed -> TvFailedPopup(login, vm::retry, vm::cancelLogin)
        }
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
            tv.own.owntv.ui.stage.StagePopupOption(
                title = accountChoiceLabel(account),
                subtitle = accountChoiceSubtitle(account),
                onClick = { onChoose(account) },
                modifier = if (index == 0) Modifier.focusRequester(firstFocus) else Modifier,
                leading = { ProviderLogo(state.provider, 24.mpx) },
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
