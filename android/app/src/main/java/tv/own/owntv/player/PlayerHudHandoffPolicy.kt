package tv.own.owntv.player

import androidx.compose.ui.input.key.Key
import tv.own.owntv.core.settings.PlayerRemoteOptions

/** Handoff temporarily removes chrome without changing the viewer's saved visibility. */
internal enum class PlayerHudHandoffPolicy(val showsChrome: Boolean) {
    NORMAL(true),
    SUPPRESSED(false);

    fun showsControls(visible: Boolean): Boolean = showsChrome && visible

    fun forceShow(visible: Boolean, forced: Boolean): Boolean = visible || (showsChrome && forced)

    fun canAutoHide(visible: Boolean, forced: Boolean, inert: Boolean): Boolean =
        showsControls(visible) && !forced && !inert

    enum class PreviewKeyRoute { CONSUMED, PASS_THROUGH, CONTINUE }

    /** Dedicated channel keys remain owned even while ordinary HUD actions are suppressed. */
    fun routePreviewKey(
        key: Key,
        pressed: Boolean,
        canZap: Boolean,
        options: PlayerRemoteOptions,
        zap: (Int) -> Unit,
    ): PreviewKeyRoute {
        if (canZap && (key == Key.ChannelUp || key == Key.ChannelDown)) {
            if (pressed) zap(zapDirection(up = key == Key.ChannelUp, options))
            return PreviewKeyRoute.CONSUMED
        }
        return if (showsChrome) PreviewKeyRoute.CONTINUE else PreviewKeyRoute.PASS_THROUGH
    }
}
