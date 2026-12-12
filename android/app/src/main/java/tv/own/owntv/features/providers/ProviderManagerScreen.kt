package tv.own.owntv.features.providers

import android.content.pm.PackageManager
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import org.koin.androidx.compose.koinViewModel
import tv.own.owntv.R
import tv.own.owntv.core.theme.AccentColor
import tv.own.owntv.providers.ProviderAccount
import tv.own.owntv.providers.ProviderId
import tv.own.owntv.providers.ProviderLoginFailure
import tv.own.owntv.providers.ProviderLoginMethod
import tv.own.owntv.ui.theme.LocalOwnTVColors
import tv.own.owntv.ui.theme.LocalStagePalette
import tv.own.owntv.ui.theme.ownTvColors
import tv.own.owntv.ui.theme.stageAccent

/**
 * The native Provider Manager: the providers this build can actually sign in to (support is derived
 * from the adapters bound in Koin, never assumed), which one is active, and a platform-appropriate
 * sign-in flow that owns its manager flow id and adapter continuations.
 *
 * A television gets the OwnTV two-pane layout — provider rows on the left, the selected provider's
 * status and actions in the right panel — driven by the D-pad. A phone gets the compact touch list
 * and full-page forms, with no keycaps and no D-pad focus hand-off. Both share the session state and
 * every provider call; only the presentation differs.
 */
@Composable
fun ProviderManagerScreen(onExit: () -> Unit, modifier: Modifier = Modifier) {
    val vm: ProviderManagerViewModel = koinViewModel()
    val state by vm.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val isTelevision = remember(context) {
        context.packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK)
    }

    if (isTelevision) {
        ProviderManagerTv(state = state, vm = vm, onExit = onExit, modifier = modifier)
    } else {
        ProviderManagerPhone(state = state, vm = vm, onExit = onExit, modifier = modifier)
    }
}

/**
 * The stock OwnTV Blue preset, scoped to this feature. The app's own accent is the user's choice,
 * so the Provider Manager does not change the global default: it asks OwnTV for the Blue roles in
 * the current theme and copies only the primary/focus roles into the Stage colours its controls
 * read. Neutrals and every other preference stay exactly as the app resolved them.
 */
@Composable
internal fun ProviderBlueThemeScope(content: @Composable () -> Unit) {
    val base = LocalOwnTVColors.current
    val blue = remember(base.isDark) { ownTvColors(isDark = base.isDark, accent = AccentColor.BLUE) }
    val colors = remember(base, blue) {
        base.copy(
            primary = blue.primary,
            onPrimary = blue.onPrimary,
            primaryContainer = blue.primaryContainer,
            onPrimaryContainer = blue.onPrimaryContainer,
            focusBorder = blue.focusBorder,
            focusGlow = blue.focusGlow,
        )
    }
    CompositionLocalProvider(LocalOwnTVColors provides colors) { content() }
}

/** The navy wash of a focused provider row in the Pen; the light theme uses a faint accent wash. */
@Composable
internal fun providerFocusFill(): Color =
    if (LocalStagePalette.current.isLight) stageAccent.accent.copy(alpha = 0.12f) else Color(0xFF14283D)

/** One action the selected provider can take in its current session state. */
internal data class ProviderAction(
    val label: String,
    val onClick: () -> Unit,
    val tone: ProviderActionTone,
)

internal enum class ProviderActionTone { PRIMARY, DANGER }

/**
 * The truthful action list for [row]: Sign in when signed out, Make active when signed in but not
 * active, and Sign out whenever a session exists. An unsupported provider has no actions.
 */
@Composable
internal fun providerActions(row: ProviderRow, vm: ProviderManagerViewModel): List<ProviderAction> {
    if (!row.supported) return emptyList()
    val signOutAction = ProviderAction(
        label = stringResource(R.string.ost_providers_sign_out),
        onClick = { vm.logout(row.provider) },
        tone = ProviderActionTone.DANGER,
    )
    // A beta provider cannot be signed in to, but an existing session must still be signable-out.
    if (row.beta) return if (row.signedIn) listOf(signOutAction) else emptyList()
    if (!row.signedIn) {
        return listOf(
            ProviderAction(
                label = stringResource(R.string.ost_providers_sign_in),
                onClick = { vm.startLogin(row.provider) },
                tone = ProviderActionTone.PRIMARY,
            ),
        )
    }
    val makeActive = stringResource(R.string.ost_providers_make_active)
    return buildList {
        if (!row.active) {
            add(
                ProviderAction(
                    label = makeActive,
                    onClick = { vm.setActive(row.provider) },
                    tone = ProviderActionTone.PRIMARY,
                ),
            )
        }
        add(signOutAction)
    }
}

@Composable
internal fun providerName(provider: ProviderId): String = stringResource(
    when (provider) {
        ProviderId.JIOTV -> R.string.ost_provider_jio_tv
        ProviderId.JIOTV_PLUS -> R.string.ost_provider_jio_tv_plus
        ProviderId.FASTWAY -> R.string.ost_provider_fastway
        ProviderId.AIRTEL_XSTREAM -> R.string.ost_provider_airtel_xstream
        ProviderId.TATA_PLAY -> R.string.ost_provider_tata_play
        ProviderId.PLAYBOX_TV -> R.string.ost_provider_playbox_tv
        ProviderId.VZY -> R.string.ost_provider_vzy
        ProviderId.IPTV_ORG -> R.string.ost_provider_iptv_org
    },
)

@Composable
internal fun statusLine(row: ProviderRow): String = when {
    row.active && row.beta -> stringResource(R.string.ost_providers_active_beta)
    row.beta -> stringResource(R.string.ost_providers_beta_soon)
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
internal fun failureMessage(failure: LoginFailure): String = when (failure) {
    is LoginFailure.Provider -> when (failure.reason) {
        ProviderLoginFailure.INVALID_CREDENTIALS -> stringResource(R.string.ost_providers_error_credentials)
        ProviderLoginFailure.OTP_REJECTED -> stringResource(R.string.ost_providers_error_otp)
        ProviderLoginFailure.OTP_EXPIRED -> stringResource(R.string.ost_providers_error_otp_expired)
        ProviderLoginFailure.ACCOUNT_NOT_FOUND -> stringResource(R.string.ost_providers_error_account)
        ProviderLoginFailure.VERIFIED_SIGN_IN_UNAVAILABLE -> stringResource(R.string.ost_providers_error_verified_unavailable)
        ProviderLoginFailure.VERIFIED_SIGN_IN_INCOMPLETE -> stringResource(R.string.ost_providers_error_verified_incomplete)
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
internal fun mutationFailureText(notice: ProviderMutationNotice): String = when (notice.failure) {
    is ProviderMutationFailure.Write -> when (notice.action) {
        ProviderMutationAction.SIGN_OUT -> stringResource(R.string.ost_providers_error_sign_out_failed)
        ProviderMutationAction.ACTIVATE -> stringResource(R.string.ost_providers_error_switch_failed)
    }
    ProviderMutationFailure.NoSession -> stringResource(R.string.ost_providers_error_switch_no_session)
}

/** A subscriber choice shows the provider-supplied label, falling back to a masked account id. */
internal fun accountChoiceLabel(account: ProviderAccount): String =
    account.label?.trim()?.takeIf { it.isNotEmpty() } ?: maskAccountHint(account.id).orEmpty()

/** The second line of a subscriber choice: the masked id, shown only when a label names it above. */
@Composable
internal fun accountChoiceSubtitle(account: ProviderAccount): String? {
    if (account.label?.trim().isNullOrEmpty()) return null
    val hint = maskAccountHint(account.id) ?: return null
    return stringResource(R.string.ost_providers_subscriber_ending, hint)
}
