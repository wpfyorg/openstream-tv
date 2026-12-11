package tv.own.owntv.features.providers

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Text
import tv.own.owntv.R
import tv.own.owntv.providers.ProviderId
import tv.own.owntv.providers.ProviderLoginMethod
import tv.own.owntv.ui.components.OwnTVSpinner
import tv.own.owntv.ui.theme.LocalMainFontFamily
import tv.own.owntv.ui.theme.LocalStagePalette
import tv.own.owntv.ui.theme.StageColors
import tv.own.owntv.ui.theme.stageAccent

/** Phone text: real sp, so the user's font-size setting scales it; no TV design pixels here. */
@Composable
private fun phoneText(size: Number, weight: Int): TextStyle = TextStyle(
    fontFamily = LocalMainFontFamily.current,
    fontSize = size.toFloat().sp,
    fontWeight = FontWeight(weight),
)

/**
 * The phone Provider Manager: a compact vertical list with touch actions, then a full-page form for
 * the provider sign-in. No keycaps, no D-pad focus requests, and every control is at least 48 dp tall.
 */
@Composable
internal fun ProviderManagerPhone(
    state: ProviderManagerUiState,
    vm: ProviderManagerViewModel,
    onExit: () -> Unit,
    modifier: Modifier = Modifier,
) {
    BackHandler(enabled = state.login == null) { onExit() }
    Box(modifier.fillMaxSize().background(LocalStagePalette.current.page)) {
        val login = state.login
        if (login == null) {
            PhoneProviderList(state = state, vm = vm)
        } else {
            key(login) { PhoneLoginHost(login = login, vm = vm) }
        }
    }
}

@Composable
private fun PhoneProviderList(state: ProviderManagerUiState, vm: ProviderManagerViewModel) {
    Column(
        Modifier
            .fillMaxSize()
            .safeDrawingPadding()
            .verticalScroll(rememberScrollState()),
    ) {
        Column(Modifier.padding(start = 24.dp, end = 24.dp, top = 28.dp, bottom = 6.dp)) {
            Text(
                stringResource(R.string.ost_providers_title),
                style = phoneText(34, 800),
                color = StageColors.Text,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                stringResource(R.string.ost_providers_subtitle_phone),
                style = phoneText(15, 400),
                color = StageColors.Muted,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 6.dp),
            )
            state.restoreFailure?.let {
                Text(
                    stringResource(R.string.ost_providers_restore_failed),
                    style = phoneText(14, 400),
                    color = StageColors.Muted,
                    maxLines = 4,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 10.dp),
                )
            }
        }
        state.rows.forEach { row ->
            PhoneProviderRow(
                row = row,
                notice = state.mutationNotice?.takeIf { it.provider == row.provider },
                vm = vm,
            )
            Box(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 24.dp)
                    .height(1.dp)
                    .background(StageColors.Ink.copy(alpha = 0.08f)),
            )
        }
    }
}

@Composable
private fun PhoneProviderRow(
    row: ProviderRow,
    notice: ProviderMutationNotice?,
    vm: ProviderManagerViewModel,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 72.dp)
            .padding(horizontal = 24.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (row.active) {
            Box(
                Modifier
                    .width(3.dp)
                    .height(44.dp)
                    .background(stageAccent.accent, RoundedCornerShape(2.dp)),
            )
            Spacer(Modifier.width(9.dp))
        }
        ProviderLogo(row.provider, 40.dp)
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f).padding(end = 12.dp)) {
            Text(
                providerName(row.provider),
                style = phoneText(20, 700),
                color = StageColors.Text,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                statusLine(row),
                style = phoneText(14, 500),
                color = if (row.active) stageAccent.accent else StageColors.Muted,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 3.dp),
            )
            if (notice != null) {
                Text(
                    mutationFailureText(notice),
                    style = phoneText(13, 600),
                    color = StageColors.Danger,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier
                        .padding(top = 4.dp)
                        .semantics { liveRegion = LiveRegionMode.Polite },
                )
            }
        }
        PhoneRowActions(row = row, vm = vm)
    }
}

@Composable
private fun PhoneRowActions(row: ProviderRow, vm: ProviderManagerViewModel) {
    when {
        !row.supported || (row.beta && !row.signedIn) -> Unit
        !row.signedIn -> PhoneOutlinedButton(
            label = stringResource(R.string.ost_providers_sign_in),
            onClick = { vm.startLogin(row.provider) },
        )
        row.active -> PhoneOutlinedButton(
            label = stringResource(R.string.ost_providers_sign_out),
            onClick = { vm.logout(row.provider) },
        )
        else -> Column(
            horizontalAlignment = Alignment.End,
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            PhoneTextButton(
                label = stringResource(R.string.ost_providers_sign_out),
                onClick = { vm.logout(row.provider) },
                danger = true,
            )
            PhonePrimaryButton(
                label = stringResource(R.string.ost_providers_make_active),
                onClick = { vm.setActive(row.provider) },
            )
        }
    }
}

@Composable
private fun PhoneOutlinedButton(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier
            .heightIn(min = 48.dp)
            .background(StageColors.ControlFill, RoundedCornerShape(12.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 10.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            label,
            style = phoneText(15, 600),
            color = StageColors.Text,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center,
        )
    }
}

@Composable
private fun PhonePrimaryButton(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val accent = stageAccent
    Box(
        modifier
            .heightIn(min = 48.dp)
            .background(accent.accent, RoundedCornerShape(12.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 10.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            label,
            style = phoneText(15, 600),
            color = accent.onAccent,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center,
        )
    }
}

@Composable
private fun PhoneTextButton(label: String, onClick: () -> Unit, danger: Boolean = false) {
    Box(
        Modifier
            .heightIn(min = 48.dp)
            .clickable(onClick = onClick)
            .padding(horizontal = 6.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            label,
            style = phoneText(15, 600),
            color = if (danger) StageColors.Danger else StageColors.Muted,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center,
        )
    }
}

@Composable
private fun PhoneBackButton(onBack: () -> Unit, modifier: Modifier = Modifier) {
    Box(
        modifier
            .heightIn(min = 48.dp)
            .background(StageColors.ControlFill, RoundedCornerShape(12.dp))
            .clickable(onClick = onBack)
            .padding(horizontal = 18.dp, vertical = 10.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            stringResource(R.string.common_back),
            style = phoneText(15, 600),
            color = StageColors.Text,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun PhoneLoginHost(login: LoginState, vm: ProviderManagerViewModel) {
    BackHandler { vm.cancelLogin() }
    when (login) {
        is LoginState.Credentials -> PhoneCredentialsScreen(login, vm)
        is LoginState.Otp -> PhoneOtpScreen(login, vm)
        is LoginState.AccountChoice -> PhoneAccountChoiceScreen(login, vm)
        is LoginState.Working -> PhoneWorkingScreen(login, vm)
        is LoginState.Failed -> PhoneFailedScreen(login, vm)
    }
}

@Composable
private fun PhoneCredentialsScreen(state: LoginState.Credentials, vm: ProviderManagerViewModel) {
    var identity by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    val passwordMethod = state.method == ProviderLoginMethod.PASSWORD
    PhoneFormFrame(
        title = stringResource(R.string.ost_providers_sign_in_title, providerName(state.provider)),
        body = if (passwordMethod) {
            stringResource(R.string.ost_providers_password_body, providerName(state.provider))
        } else {
            stringResource(R.string.ost_providers_identity_body)
        },
        onBack = vm::cancelLogin,
        footer = {
            PhonePrimaryButton(
                label = stringResource(
                    if (passwordMethod) R.string.ost_providers_sign_in else R.string.ost_providers_send_code,
                ),
                onClick = {
                    if (identity.isNotBlank() && (!passwordMethod || password.isNotEmpty())) {
                        vm.submitCredentials(identity, password)
                        password = ""
                    }
                },
                modifier = Modifier.fillMaxWidth(),
            )
        },
    ) {
        PhoneField(
            label = stringResource(R.string.ost_providers_identity_label),
            value = identity,
            onValueChange = { identity = it },
            placeholder = stringResource(R.string.ost_providers_identity_placeholder),
            modifier = Modifier.padding(top = 24.dp),
            imeAction = if (passwordMethod) ImeAction.Next else ImeAction.Done,
        )
        if (passwordMethod) {
            PhoneField(
                label = stringResource(R.string.ost_providers_password_label),
                value = password,
                onValueChange = { password = it },
                placeholder = stringResource(R.string.ost_providers_password_placeholder),
                password = true,
                modifier = Modifier.padding(top = 16.dp),
                imeAction = ImeAction.Done,
            )
        }
    }
}

@Composable
private fun PhoneOtpScreen(state: LoginState.Otp, vm: ProviderManagerViewModel) {
    var otp by remember { mutableStateOf("") }
    PhoneFormFrame(
        title = stringResource(R.string.ost_providers_otp_title),
        body = stringResource(R.string.ost_providers_otp_body, providerName(state.provider)),
        onBack = vm::cancelLogin,
        footer = {
            PhonePrimaryButton(
                label = stringResource(R.string.ost_providers_verify),
                onClick = {
                    if (otp.isNotBlank()) {
                        vm.submitOtp(otp)
                        otp = ""
                    }
                },
                modifier = Modifier.fillMaxWidth(),
            )
        },
    ) {
        PhoneField(
            label = stringResource(R.string.ost_providers_otp_label),
            value = otp,
            onValueChange = { otp = it },
            placeholder = stringResource(R.string.ost_providers_otp_placeholder),
            keyboardType = KeyboardType.Number,
            modifier = Modifier.padding(top = 24.dp),
            imeAction = ImeAction.Done,
        )
        Box(Modifier.padding(top = 12.dp)) {
            PhoneOutlinedButton(
                label = stringResource(R.string.ost_providers_resend),
                onClick = vm::resendOtp,
            )
        }
    }
}

@Composable
private fun PhoneAccountChoiceScreen(state: LoginState.AccountChoice, vm: ProviderManagerViewModel) {
    PhoneFormFrame(
        title = stringResource(R.string.ost_providers_choose_account_title),
        body = stringResource(R.string.ost_providers_choose_account_body, providerName(state.provider)),
        onBack = vm::cancelLogin,
    ) {
        state.accounts.forEach { account ->
            PhoneAccountCard(
                title = accountChoiceLabel(account),
                subtitle = accountChoiceSubtitle(account),
                onClick = { vm.chooseAccount(account) },
                modifier = Modifier.padding(top = 12.dp),
            )
        }
    }
}

@Composable
private fun PhoneAccountCard(
    title: String,
    subtitle: String?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val shape = RoundedCornerShape(14.dp)
    Column(
        modifier
            .fillMaxWidth()
            .heightIn(min = 64.dp)
            .background(StageColors.ControlFill, shape)
            .border(1.dp, StageColors.Ink.copy(alpha = 0.10f), shape)
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 14.dp),
    ) {
        Text(
            title,
            style = phoneText(17, 700),
            color = StageColors.Text,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        if (subtitle != null) {
            Text(
                subtitle,
                style = phoneText(14, 500),
                color = StageColors.Muted,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 3.dp),
            )
        }
    }
}

@Composable
private fun PhoneWorkingScreen(state: LoginState.Working, vm: ProviderManagerViewModel) {
    PhoneFormFrame(
        title = stringResource(R.string.ost_providers_working),
        body = providerName(state.provider),
        onBack = vm::cancelLogin,
        footer = {
            PhoneOutlinedButton(
                label = stringResource(R.string.common_cancel),
                onClick = vm::cancelLogin,
                modifier = Modifier.fillMaxWidth(),
            )
        },
    ) {
        Row(
            Modifier.padding(top = 24.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            OwnTVSpinner(sizeDp = 28)
            Text(
                stringResource(R.string.ost_providers_working),
                style = phoneText(15, 500),
                color = StageColors.Muted,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun PhoneFailedScreen(state: LoginState.Failed, vm: ProviderManagerViewModel) {
    PhoneFormFrame(
        title = providerName(state.provider),
        body = failureMessage(state.failure),
        onBack = vm::cancelLogin,
        footer = {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                PhoneOutlinedButton(
                    label = stringResource(R.string.common_cancel),
                    onClick = vm::cancelLogin,
                    modifier = Modifier.weight(1f),
                )
                PhonePrimaryButton(
                    label = stringResource(R.string.common_retry),
                    onClick = vm::retry,
                    modifier = Modifier.weight(1f),
                )
            }
        },
    ) {}
}

@Composable
private fun PhoneFormFrame(
    title: String,
    body: String?,
    onBack: () -> Unit,
    footer: (@Composable () -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(Modifier.fillMaxSize().safeDrawingPadding()) {
        Box(Modifier.padding(start = 24.dp, top = 16.dp)) {
            PhoneBackButton(onBack = onBack)
        }
        Column(
            Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp),
        ) {
            Text(
                title,
                style = phoneText(32, 800),
                color = StageColors.Text,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 20.dp),
            )
            if (body != null) {
                Text(
                    body,
                    style = phoneText(15, 400),
                    color = StageColors.Muted,
                    maxLines = 4,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 8.dp),
                )
            }
            content()
            Spacer(Modifier.height(24.dp))
        }
        if (footer != null) {
            Box(Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 16.dp)) { footer() }
        }
    }
}

@Composable
private fun PhoneField(
    label: String,
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    modifier: Modifier = Modifier,
    password: Boolean = false,
    keyboardType: KeyboardType = KeyboardType.Text,
    imeAction: ImeAction = ImeAction.Done,
) {
    var focused by remember { mutableStateOf(false) }
    val focusManager = LocalFocusManager.current
    val shape = RoundedCornerShape(12.dp)
    Column(modifier) {
        Text(
            label,
            style = phoneText(13, 700),
            color = StageColors.Muted,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        BasicTextField(
            value = value,
            onValueChange = onValueChange,
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 6.dp)
                .height(52.dp)
                .background(StageColors.ControlFill, shape)
                .border(
                    width = if (focused) 2.dp else 1.dp,
                    color = if (focused) stageAccent.focus else StageColors.Ink.copy(alpha = 0.16f),
                    shape = shape,
                )
                .onFocusChanged { focused = it.isFocused },
            textStyle = phoneText(16, 500).copy(color = StageColors.Text),
            singleLine = true,
            cursorBrush = SolidColor(stageAccent.accent),
            keyboardOptions = KeyboardOptions(
                // A password field tells the IME it is a password even though the field also masks
                // its text: KeyboardType.Text let autocorrect/suggestions run on the secret.
                keyboardType = if (password) KeyboardType.Password else keyboardType,
                imeAction = imeAction,
                autoCorrectEnabled = if (password) false else null,
            ),
            keyboardActions = KeyboardActions(onDone = { focusManager.clearFocus() }),
            visualTransformation = if (password) {
                PasswordVisualTransformation()
            } else {
                VisualTransformation.None
            },
            decorationBox = { innerTextField ->
                Box(
                    Modifier.fillMaxSize().padding(horizontal = 14.dp),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    if (value.isEmpty()) {
                        Text(
                            placeholder,
                            style = phoneText(16, 500),
                            color = StageColors.Dim,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    innerTextField()
                }
            },
        )
    }
}
