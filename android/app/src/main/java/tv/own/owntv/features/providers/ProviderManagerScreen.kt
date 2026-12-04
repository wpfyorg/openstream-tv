package tv.own.owntv.features.providers

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.tv.material3.Text
import org.koin.androidx.compose.koinViewModel
import tv.own.owntv.R
import tv.own.owntv.features.settings.StageFieldRow
import tv.own.owntv.providers.ProviderAccount
import tv.own.owntv.providers.ProviderId
import tv.own.owntv.providers.ProviderLoginFailure
import tv.own.owntv.providers.ProviderLoginMethod
import tv.own.owntv.ui.components.OwnTVIcon
import tv.own.owntv.ui.stage.StageButton
import tv.own.owntv.ui.stage.StageKeyHints
import tv.own.owntv.ui.stage.StagePopup
import tv.own.owntv.ui.stage.StagePopupIcon
import tv.own.owntv.ui.stage.StagePopupOption
import tv.own.owntv.ui.stage.stageBackground
import tv.own.owntv.ui.stage.stageGlass
import tv.own.owntv.ui.theme.StageColors
import tv.own.owntv.ui.theme.mpx
import tv.own.owntv.ui.theme.stageAccent
import tv.own.owntv.ui.theme.stageText

/**
 * The native OpenStream TV Provider Manager: the providers this build can actually sign in to
 * (support is derived from the adapters bound in Koin, never assumed), which one is active, and a
 * login flow that owns its manager flow id and adapter continuations.
 *
 * TV-first: the first actionable control takes focus, every control is a Stage surface (so D-pad and
 * touch both work), and Back exits. The card caps to the viewport and scrolls, and the whole screen
 * respects safe drawing insets, so a portrait phone or a high UI zoom never clips a control.
 */
@Composable
fun ProviderManagerScreen(onExit: () -> Unit, modifier: Modifier = Modifier) {
    val vm: ProviderManagerViewModel = koinViewModel()
    val state by vm.state.collectAsStateWithLifecycle()
    BackHandler { onExit() }

    val firstFocus = remember { FocusRequester() }
    val firstActionable = remember(state.rows) {
        state.rows.firstOrNull { it.supported }?.provider
    }
    LaunchedEffect(firstActionable) {
        kotlinx.coroutines.delay(60)
        runCatching { firstFocus.requestFocus() }
    }

    val a = stageAccent
    Box(modifier = modifier.fillMaxSize().stageBackground(a.accent)) {
        Column(Modifier.fillMaxSize().safeDrawingPadding()) {
            BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
                Column(
                    Modifier
                        .align(Alignment.Center)
                        .width(880.mpx.coerceAtMost(maxWidth - 32.dp).coerceAtLeast(0.dp))
                        .heightIn(max = maxHeight)
                        .stageGlass(32.mpx)
                        .focusGroup()
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 48.mpx, vertical = 44.mpx),
                ) {
                    Text(
                        stringResource(R.string.ost_providers_title),
                        style = stageText(36, 800),
                        color = StageColors.Text,
                    )
                    Text(
                        stringResource(R.string.ost_providers_subtitle),
                        style = stageText(16, 500),
                        color = StageColors.Muted,
                        modifier = Modifier.padding(top = 8.mpx),
                    )
                    val restoreFailure = state.restoreFailure
                    if (restoreFailure != null) {
                        Text(
                            stringResource(R.string.ost_providers_restore_failed),
                            style = stageText(15, 500),
                            color = StageColors.Muted,
                            modifier = Modifier.padding(top = 12.mpx),
                        )
                    }
                    state.rows.forEach { row ->
                        ProviderCard(
                            row = row,
                            vm = vm,
                            notice = state.mutationNotice?.takeIf { it.provider == row.provider },
                            focusRequester = firstFocus.takeIf { row.provider == firstActionable },
                        )
                    }
                }
            }
            Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                StageKeyHints(
                    listOf(
                        stringResource(R.string.common_ok) to stringResource(R.string.content_key_select),
                        stringResource(R.string.common_back) to stringResource(R.string.ost_providers_exit),
                    ),
                    Modifier.padding(bottom = 44.mpx),
                    textSize = 15,
                )
            }
        }
    }

    key(state.login) {
        when (val login = state.login) {
            null -> Unit
            is LoginState.Credentials -> CredentialsPopup(login, vm)
            is LoginState.Otp -> OtpPopup(
                provider = login.provider,
                onVerify = vm::submitOtp,
                onResend = vm::resendOtp,
                onDismiss = vm::cancelLogin,
            )
            is LoginState.AccountChoice -> AccountChoicePopup(
                state = login,
                onChoose = vm::chooseAccount,
                onDismiss = vm::cancelLogin,
            )
            is LoginState.Working -> WorkingPopup(login.provider, vm::cancelLogin)
            is LoginState.Failed -> FailedPopup(
                state = login,
                onRetry = vm::retry,
                onDismiss = vm::cancelLogin,
            )
        }
    }
}

/** One provider: its name, truthful status line and only the actions reachable in this state. */
@Composable
private fun ProviderCard(
    row: ProviderRow,
    vm: ProviderManagerViewModel,
    notice: ProviderMutationNotice?,
    focusRequester: FocusRequester?,
) {
    Column(Modifier.fillMaxWidth().padding(top = 26.mpx)) {
        Text(providerName(row.provider), style = stageText(23, 700), color = StageColors.Text)
        Text(
            statusLine(row),
            style = stageText(16, 500),
            color = StageColors.Muted,
            modifier = Modifier.padding(top = 4.mpx),
        )
        if (notice != null) {
            // Live region: a screen reader announces the refusal where it happened, and the row still
            // shows the real session/active state the boundary kept.
            Text(
                mutationFailureText(notice),
                style = stageText(15, 600),
                color = StageColors.Danger,
                modifier = Modifier
                    .padding(top = 6.mpx)
                    .semantics { liveRegion = LiveRegionMode.Polite },
            )
        }
        if (row.supported) {
            val focused = remember(focusRequester) {
                if (focusRequester != null) Modifier.focusRequester(focusRequester) else Modifier
            }
            Row(
                Modifier.padding(top = 12.mpx),
                horizontalArrangement = Arrangement.spacedBy(12.mpx),
            ) {
                if (!row.signedIn) {
                    StageButton(
                        stringResource(R.string.ost_providers_sign_in),
                        onClick = { vm.startLogin(row.provider) },
                        modifier = focused,
                        height = 56.mpx,
                        textSize = 19,
                        tinted = true,
                    )
                } else {
                    if (!row.active) {
                        StageButton(
                            stringResource(R.string.ost_providers_make_active),
                            onClick = { vm.setActive(row.provider) },
                            modifier = focused,
                            height = 56.mpx,
                            textSize = 19,
                        )
                    }
                    StageButton(
                        stringResource(R.string.ost_providers_sign_out),
                        onClick = { vm.logout(row.provider) },
                        modifier = if (row.active) focused else Modifier,
                        height = 56.mpx,
                        textSize = 19,
                    )
                }
            }
        }
    }
}

@Composable
private fun CredentialsPopup(state: LoginState.Credentials, vm: ProviderManagerViewModel) {
    // Transient on purpose: plain remember, never rememberSaveable, never copied into the view
    // model or a log. A configuration change deliberately drops what was typed.
    var identity by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    val fieldFocus = remember { FocusRequester() }
    LaunchedEffect(Unit) {
        kotlinx.coroutines.delay(60)
        runCatching { fieldFocus.requestFocus() }
    }
    val passwordMethod = state.method == ProviderLoginMethod.PASSWORD
    StagePopup(
        onDismiss = vm::cancelLogin,
        title = stringResource(R.string.ost_providers_sign_in_title, providerName(state.provider)),
        buttons = {
            StageButton(
                stringResource(R.string.common_cancel),
                onClick = vm::cancelLogin,
                height = 56.mpx,
                textSize = 19,
            )
            StageButton(
                stringResource(R.string.ost_providers_sign_in),
                onClick = {
                    if (identity.isNotBlank()) {
                        vm.submitCredentials(identity, password)
                        password = ""
                    }
                },
                height = 56.mpx,
                textSize = 19,
                tinted = true,
            )
        },
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(12.mpx)) {
            StageFieldRow(
                icon = OwnTVIcon.PERSON,
                label = stringResource(R.string.ost_providers_identity_label),
                value = identity,
                onValueChange = { identity = it },
                modifier = Modifier.fillMaxWidth().focusRequester(fieldFocus),
            )
            if (passwordMethod) {
                StageFieldRow(
                    icon = OwnTVIcon.PENCIL,
                    label = stringResource(R.string.ost_providers_password_label),
                    value = password,
                    onValueChange = { password = it },
                    password = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}

@Composable
private fun OtpPopup(
    provider: ProviderId,
    onVerify: (String) -> Unit,
    onResend: () -> Unit,
    onDismiss: () -> Unit,
) {
    // Same transient contract as the password: the code lives in this popup only.
    var otp by remember { mutableStateOf("") }
    val fieldFocus = remember { FocusRequester() }
    LaunchedEffect(Unit) {
        kotlinx.coroutines.delay(60)
        runCatching { fieldFocus.requestFocus() }
    }
    StagePopup(
        onDismiss = onDismiss,
        title = stringResource(R.string.ost_providers_otp_title),
        body = stringResource(R.string.ost_providers_otp_body),
        buttons = {
            StageButton(
                stringResource(R.string.common_cancel),
                onClick = onDismiss,
                height = 56.mpx,
                textSize = 19,
            )
            StageButton(
                stringResource(R.string.ost_providers_resend),
                onClick = onResend,
                height = 56.mpx,
                textSize = 19,
            )
            StageButton(
                stringResource(R.string.ost_providers_verify),
                onClick = {
                    if (otp.isNotBlank()) {
                        onVerify(otp)
                        otp = ""
                    }
                },
                height = 56.mpx,
                textSize = 19,
                tinted = true,
            )
        },
    ) {
        StageFieldRow(
            icon = OwnTVIcon.PENCIL,
            label = stringResource(R.string.ost_providers_otp_label),
            value = otp,
            onValueChange = { otp = it },
            keyboardType = KeyboardType.Number,
            modifier = Modifier.fillMaxWidth().focusRequester(fieldFocus),
        )
        Text(
            providerName(provider),
            style = stageText(15, 500),
            color = StageColors.Muted,
            modifier = Modifier.padding(top = 10.mpx),
        )
    }
}

@Composable
private fun AccountChoicePopup(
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
        body = stringResource(R.string.ost_providers_choose_account_body),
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
                onClick = { onChoose(account) },
                modifier = if (index == 0) Modifier.focusRequester(firstFocus) else Modifier,
                leading = { StagePopupIcon(OwnTVIcon.PERSON) },
            )
        }
    }
}

@Composable
private fun WorkingPopup(provider: ProviderId, onCancel: () -> Unit) {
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
private fun FailedPopup(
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
            StageButton(
                stringResource(R.string.common_retry),
                onClick = onRetry,
                modifier = Modifier.focusRequester(retryFocus),
                height = 56.mpx,
                textSize = 19,
                tinted = true,
            )
        },
    ) {}
}

@Composable
private fun statusLine(row: ProviderRow): String = when {
    !row.supported -> stringResource(R.string.ost_providers_not_available)
    row.active -> row.accountHint?.let { stringResource(R.string.ost_providers_active_with, it) }
        ?: stringResource(R.string.ost_providers_active)
    row.signedIn -> row.accountHint?.let { stringResource(R.string.ost_providers_signed_in_with, it) }
        ?: stringResource(R.string.ost_providers_connected)
    else -> row.method?.let { methodLine(it) }.orEmpty()
}

@Composable
private fun methodLine(method: ProviderLoginMethod): String = when (method) {
    ProviderLoginMethod.OTP -> stringResource(R.string.ost_providers_method_otp)
    ProviderLoginMethod.PASSWORD -> stringResource(R.string.ost_providers_method_password)
    ProviderLoginMethod.GUEST -> stringResource(R.string.ost_providers_method_guest)
}

@Composable
private fun failureMessage(failure: LoginFailure): String = when (failure) {
    is LoginFailure.Provider -> when (failure.reason) {
        ProviderLoginFailure.INVALID_CREDENTIALS -> stringResource(R.string.ost_providers_error_credentials)
        ProviderLoginFailure.OTP_REJECTED -> stringResource(R.string.ost_providers_error_otp)
        ProviderLoginFailure.OTP_EXPIRED -> stringResource(R.string.ost_providers_error_otp_expired)
        ProviderLoginFailure.ACCOUNT_NOT_FOUND -> stringResource(R.string.ost_providers_error_account)
        ProviderLoginFailure.SESSION_REJECTED -> stringResource(R.string.ost_providers_error_session)
        ProviderLoginFailure.NETWORK -> stringResource(R.string.ost_providers_error_network)
        ProviderLoginFailure.PROVIDER_UNAVAILABLE -> stringResource(R.string.ost_providers_error_provider)
        ProviderLoginFailure.UNSUPPORTED_LOGIN -> stringResource(R.string.ost_providers_error_unsupported)
    }
    is LoginFailure.Persistence -> stringResource(R.string.ost_providers_error_persist)
    LoginFailure.AccountMismatch -> stringResource(R.string.ost_providers_error_account_mismatch)
    LoginFailure.Expired -> stringResource(R.string.ost_providers_error_expired)
}

/** The inline text under a provider row whose sign-out or switch the boundary refused. */
@Composable
private fun mutationFailureText(notice: ProviderMutationNotice): String = when (notice.failure) {
    is ProviderMutationFailure.Write -> when (notice.action) {
        ProviderMutationAction.SIGN_OUT -> stringResource(R.string.ost_providers_error_sign_out_failed)
        ProviderMutationAction.ACTIVATE -> stringResource(R.string.ost_providers_error_switch_failed)
    }
    ProviderMutationFailure.NoSession -> stringResource(R.string.ost_providers_error_switch_no_session)
}

/** A subscriber choice shows the provider-supplied label, falling back to a masked account id. */
internal fun accountChoiceLabel(account: ProviderAccount): String =
    account.label?.trim()?.takeIf { it.isNotEmpty() } ?: maskAccountHint(account.id).orEmpty()

@Composable
private fun providerName(provider: ProviderId): String = stringResource(
    when (provider) {
        ProviderId.JIOTV -> R.string.ost_provider_jio_tv
        ProviderId.JIOTV_PLUS -> R.string.ost_provider_jio_tv_plus
        ProviderId.FASTWAY -> R.string.ost_provider_fastway
        ProviderId.AIRTEL_XSTREAM -> R.string.ost_provider_airtel_xstream
        ProviderId.TATA_PLAY -> R.string.ost_provider_tata_play
        ProviderId.PLAYBOX_TV -> R.string.ost_provider_playbox_tv
        ProviderId.VZY -> R.string.ost_provider_vzy
    },
)
