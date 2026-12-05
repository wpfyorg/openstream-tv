package tv.own.owntv.ui.theme

import androidx.annotation.StringRes
import androidx.compose.ui.graphics.Color
import tv.own.owntv.R
import tv.own.owntv.core.theme.AccentColor
import tv.own.owntv.core.theme.roles

/**
 * The display label each [AccentColor] carries, and its tonal palette as Compose colours.
 *
 * The tonal values live in core (`AccentColor.roles(isDark)`) so the mobile app seeds its scheme
 * from the same table; only the label — a resource, and therefore per-app — is here. Neutrals
 * (background, surface containers, text, outline) are theme-only and live in [OwnTVColors].
 */
val AccentColor.labelRes: Int
    @StringRes get() = when (this) {
        // The pinned core enum has no red. Keep its persisted TEAL slot for compatibility,
        // but present and resolve it as the OpenStream brand seed in this app.
        AccentColor.TEAL -> R.string.ost_accent_openstream_red
        AccentColor.BLUE -> R.string.settings_accent_blue
        AccentColor.VIOLET -> R.string.settings_accent_violet
        AccentColor.GREEN -> R.string.settings_accent_green
        AccentColor.AMBER -> R.string.settings_accent_amber
    }

private fun AccentColor.appRoles(isDark: Boolean) =
    if (this == AccentColor.TEAL) {
        tv.own.owntv.core.theme.accentRolesFromSeed(0xFFFF4438L, isDark)
    } else {
        roles(isDark)
    }

fun AccentColor.primary(isDark: Boolean) = Color(appRoles(isDark).primary)
fun AccentColor.onPrimary(isDark: Boolean) = Color(appRoles(isDark).onPrimary)
fun AccentColor.primaryContainer(isDark: Boolean) = Color(appRoles(isDark).primaryContainer)
fun AccentColor.onPrimaryContainer(isDark: Boolean) = Color(appRoles(isDark).onPrimaryContainer)
