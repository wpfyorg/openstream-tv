package tv.own.owntv.ui.components

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import tv.own.owntv.R
import tv.own.owntv.core.brand.AppIcon
import tv.own.owntv.core.brand.AppIconSwitcher
import tv.own.owntv.ui.theme.LocalStagePalette

/**
 * [AppIconSwitcher.applied] as this build draws it. Core keeps [AppIcon.EGGSHELL] on the legacy
 * `MainActivity` entry, which now ships the Pixel icon, banner and launch theme, so the retired cream
 * tile can never reach a home screen.
 */
fun effectiveAppIcon(applied: AppIcon): AppIcon = if (applied == AppIcon.EGGSHELL) AppIcon.PIXEL else applied

/**
 * The colours a pick can actually change. [AppIcon.EGGSHELL] is left out because its launcher entry
 * is the Pixel one (see [effectiveAppIcon]): offering it would only ever restart into Pixel.
 */
val launcherIcons: List<AppIcon> = AppIcon.entries.filter { it != AppIcon.EGGSHELL }

/**
 * The icon colour the launcher shows right now. The in-app logo follows it, not the saved choice, so
 * logo and home-screen icon change together after the restart.
 */
@Composable
fun rememberAppliedIcon(): AppIcon {
    val context = LocalContext.current
    return remember(context) { effectiveAppIcon(AppIconSwitcher.applied(context)) }
}

/**
 * The OpenStream TV ring from `design/logo/openstream-mark.svg` (or its inverse), drawn as supplied:
 * ink ring with the on-air red dot, never tinted. [onIconBackground] shows the mark on the icon's
 * existing colour-variant launcher ground, which is how the icon pickers preview a launcher icon.
 */
@Composable
fun BrandMark(icon: AppIcon, size: Dp, modifier: Modifier = Modifier, onIconBackground: Boolean = false) {
    val name = stringResource(R.string.ost_app_name)
    if (onIconBackground) {
        Box(
            modifier
                .size(size)
                .clip(RoundedCornerShape(size * 0.22f))
                .background(colorResource(icon.ground())),
            contentAlignment = Alignment.Center,
        ) {
            Image(
                painterResource(icon.markOnGround()),
                contentDescription = name,
                modifier = Modifier.fillMaxSize(0.62f),
            )
        }
    } else {
        Image(
            painterResource(if (onDarkGround()) R.drawable.openstream_mark_vector_inverse else R.drawable.openstream_mark_vector_ink),
            contentDescription = name,
            modifier = modifier.size(size),
        )
    }
}

/**
 * The supplied horizontal lockup — ring and `openstream TV` in one drawing — at [markSize]'s
 * footprint. The ring is the `o` of the word, so the mark and wordmark are never drawn apart.
 */
@Composable
fun BrandLockup(
    modifier: Modifier = Modifier,
    markSize: Int = 36,
) {
    val painter = painterResource(if (onDarkGround()) R.drawable.openstream_lockup_inverse else R.drawable.openstream_lockup_ink)
    val width = (markSize * LockupWidthFactor).dp
    Image(
        painter,
        contentDescription = stringResource(R.string.ost_app_name),
        modifier = modifier
            .width(width)
            .height(width * painter.intrinsicSize.height / painter.intrinsicSize.width),
    )
}

/** Width of the lockup against the old mark + wordmark row it replaces, so call sites keep their footprint. */
private const val LockupWidthFactor = 3.98f

@Composable
private fun onDarkGround(): Boolean = !LocalStagePalette.current.isLight

private fun AppIcon.markOnGround(): Int = when (this) {
    AppIcon.PETROL, AppIcon.COBALT, AppIcon.BOARD, AppIcon.PIXEL, AppIcon.TOMATO -> R.drawable.openstream_mark_vector_inverse
    AppIcon.SUNFLOWER, AppIcon.EGGSHELL, AppIcon.OLIVE, AppIcon.OLIVE_CREAM -> R.drawable.openstream_mark_vector_ink
}

/** The launcher backgrounds OwnTV already uses for this colour variant, unchanged. */
private fun AppIcon.ground(): Int = when (this) {
    AppIcon.PETROL -> R.color.owntv_icon_bg_petrol
    AppIcon.SUNFLOWER -> R.color.owntv_icon_bg_sunflower
    AppIcon.COBALT -> R.color.owntv_icon_bg_cobalt
    AppIcon.TOMATO -> R.color.openstream_icon_ground_tomato
    AppIcon.BOARD -> R.color.owntv_icon_bg_board
    AppIcon.EGGSHELL -> R.color.owntv_icon_bg_eggshell
    AppIcon.OLIVE -> R.color.owntv_icon_bg_olive
    AppIcon.OLIVE_CREAM -> R.color.owntv_icon_bg_olive_cream
    AppIcon.PIXEL -> R.color.owntv_icon_bg_pixel
}
