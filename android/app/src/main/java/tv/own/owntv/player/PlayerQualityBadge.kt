package tv.own.owntv.player

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.tv.material3.Text
import tv.own.owntv.R
import tv.own.owntv.ui.stage.drawInnerRing
import tv.own.owntv.ui.theme.LocalGlass
import tv.own.owntv.ui.theme.LocalStagePalette
import tv.own.owntv.ui.theme.hudInk
import tv.own.owntv.ui.theme.mpx
import tv.own.owntv.ui.theme.mpxSp
import tv.own.owntv.ui.theme.stageText

/**
 * The Final Player's quality badge: the stream's tier, next to the LIVE badge in the top bar's status
 * row (design node `R0fNp`, `Quality Badge` — a 24 px glass pill, 12 px semibold wide-tracked type).
 *
 * It is not a setting and not a control: it names what the engine is actually decoding right now.
 * [videoRes] is `PlaybackEngine.videoRes`, the label the engines already publish through
 * `classifyResolution` (e.g. "4K", "1440p", "1080p", "720p", "480p"), so the badge follows a channel
 * change, a quality pick or an adaptive switch with no extra polling and nothing to refresh by hand.
 */
internal enum class PlayerQualityTier(@StringRes val labelRes: Int) {
    /** Under 720 lines: SD, including the 576/480/360-line broadcasts some channels still send. */
    SD(R.string.ost_player_quality_sd),

    /** 720 lines. */
    HD(R.string.ost_player_quality_hd),

    /** Full HD and above but below 4K (1080p, and 1440p where a stream carries it). */
    FHD(R.string.ost_player_quality_fhd),

    /** 4K (2160 lines and up). */
    UHD(R.string.ost_player_quality_uhd),
}

/**
 * The tier for an engine resolution label, or null when the engine has not reported one.
 *
 * The ladder is the one the owner asked for — SD · HD · FHD · 4K — mapped onto the labels
 * `classifyResolution` produces, so the badge changes by itself as the picture does and never shows
 * a tier the stream is not at. Anything unparseable (including an as-yet unknown video size) returns null and the badge simply does not draw.
 */
internal fun playerQualityTier(videoRes: String?): PlayerQualityTier? {
    val raw = videoRes?.trim().orEmpty()
    if (raw.isEmpty()) return null
    val height = resolutionHeight(raw) ?: return null
    if (height <= 0) return null
    return when {
        height >= 2160 -> PlayerQualityTier.UHD
        height >= 1080 -> PlayerQualityTier.FHD
        height >= 720 -> PlayerQualityTier.HD
        else -> PlayerQualityTier.SD
    }
}

/**
 * The vertical size behind an engine label: "4K", or a "1080p"-style label, or — defensively — a full
 * "1920x1080" size. A bare number is deliberately not a resolution ("1080" is a channel number far
 * more often than it is a frame), and anything else is unknown, so no badge is drawn.
 */
private fun resolutionHeight(label: String): Int? {
    if (label.equals("4K", ignoreCase = true)) return 2160
    if (label.endsWith("p", ignoreCase = true)) return label.dropLast(1).trim().toIntOrNull()
    val separator = label.indexOfFirst { it == 'x' || it == 'X' || it == '×' }
    if (separator > 0) {
        val width = label.substring(0, separator).trim().toIntOrNull() ?: return null
        val height = label.substring(separator + 1).trim().toIntOrNull() ?: return null
        // A size is named by its short side, whatever order the engine printed it in.
        return minOf(width, height)
    }
    return null
}

/**
 * The badge itself. Nothing to draw until the engine reports a resolution, so a stream that is still
 * opening shows the LIVE badge alone rather than a placeholder tier.
 */
@Composable
internal fun PlayerQualityBadge(videoRes: String?, modifier: Modifier = Modifier) {
    val tier = playerQualityTier(videoRes) ?: return
    val palette = LocalStagePalette.current
    val glass = LocalGlass.current
    val spec = currentPlayerGlass(PlayerGlassKind.CONTROL)
    val plate = rememberGlassPlate(PlayerGlassKind.CONTROL, spec)
    // `--glass-surface` (white 8% at the default Glass opacity) with a sheen and a hairline edge, so
    // the rest of the HUD's Glass settings carry through: a more transparent Glass thins the pill, a
    // fully opaque one thickens it, and Glass off falls back to the near-solid shade the player's
    // panels use (and drops the sheen) exactly like every other HUD surface.
    val glassAlpha = glass.alpha.coerceIn(0f, 1f)
    val fill = if (palette.isLight) {
        palette.ink.copy(alpha = if (glass.enabled) 0.03f + 0.04f * glassAlpha else 0.13f)
    } else {
        Color.White.copy(alpha = if (glass.enabled) 0.05f + 0.06f * glassAlpha else 0.16f)
    }
    val sheen = Color.White.copy(alpha = if (palette.isLight) 0.35f else 0.12f)
    val edge = if (palette.isLight) palette.ink.copy(alpha = 0.14f) else Color.White.copy(alpha = 0.34f)
    val ink = hudInk
    Row(
        modifier
            .height(PLAYER_HUD_BADGE_HEIGHT.mpx)
            .drawWithCache {
                val radius = size.height / 2f
                val path = Path().apply {
                    addRoundRect(RoundRect(Rect(Offset.Zero, size), CornerRadius(radius)))
                }
                onDrawBehind {
                    drawPath(path, fill)
                    if (glass.enabled) {
                        // `.glass` top sheen, gone by 60% of the pill.
                        clipPath(path) {
                            if (plate != null) drawGlassPlate(plate, spec.plateAlpha)
                            drawRect(
                                brush = Brush.verticalGradient(
                                    0f to sheen,
                                    0.6f to Color.Transparent,
                                    endY = size.height.coerceAtLeast(1f),
                                ),
                            )
                        }
                    }
                    drawInnerRing(edge, 1.mpx.toPx(), radius)
                }
            }
            .padding(horizontal = 12.mpx),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            stringResource(tier.labelRes),
            style = stageText(14, 700, 1.2.mpxSp),
            color = ink,
            fontWeight = FontWeight.Bold,
            maxLines = 1,
            overflow = TextOverflow.Clip,
        )
    }
}
