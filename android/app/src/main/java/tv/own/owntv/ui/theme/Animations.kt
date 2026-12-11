package tv.own.owntv.ui.theme

import androidx.annotation.StringRes
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Easing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.TweenSpec
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.graphics.graphicsLayer
import tv.own.owntv.R
import tv.own.owntv.core.theme.AnimationLevel

/** The user-facing label for each animation level. */
val AnimationLevel.labelRes: Int
    @StringRes get() = when (this) {
        AnimationLevel.FULL -> R.string.common_on
        AnimationLevel.OFF -> R.string.common_off
    }

/** Current animation level, provided at the theme root from the user's setting. */
val LocalAnimationLevel = staticCompositionLocalOf { AnimationLevel.FULL }

/** Cached device budget, shared with live preview. Some 2 GiB TVs do not set Android's low-RAM flag. */
internal val LocalLowSpecDevice = staticCompositionLocalOf { false }

/** One opaque foreground surface enters; the scrim, focus tree, input and dismissal never wait.
 * Only use on transient, non-editor UI; do not add a layer to every row or the video surface.
 */
@Composable
internal fun Modifier.stageEntry(): Modifier {
    val enabled = animationsOn && !LocalLowSpecDevice.current
    val motionScale = rememberCoroutineScope().coroutineContext[MotionDurationScale]
    val canEnter = enabled && (motionScale?.scaleFactor ?: 1f) > 0f
    val enterOnMount = remember { canEnter }
    if (!canEnter || !enterOnMount) return this
    val offset = remember { Animatable(6f) }
    val spec = ownTvTween<Float>(150)
    LaunchedEffect(Unit) { offset.animateTo(0f, spec) }
    return graphicsLayer { translationY = offset.value.mpx.toPx() }
}

/** True unless the user has turned animations fully Off — for spots that gate a transition entirely. */
val animationsOn: Boolean
    @Composable @ReadOnlyComposable get() = LocalAnimationLevel.current != AnimationLevel.OFF

/**
 * A tween whose duration follows the user's Animations setting (Off → an instant 0 ms snap).
 *
 * **Never pass this to `infiniteRepeatable`.** Compose divides the play time by the iteration
 * duration to work out which repeat it is in, so a 0 ms iteration is a divide-by-zero on the main
 * thread one frame after the animation starts. Gate the whole transition on [animationsOn] instead
 * and hand `infiniteRepeatable` a plain fixed-duration `tween`.
 */
@Composable
@ReadOnlyComposable
fun <T> ownTvTween(durationMs: Int = 200, easing: Easing = FastOutSlowInEasing): TweenSpec<T> =
    tween(LocalAnimationLevel.current.scale(durationMs), easing = easing)
