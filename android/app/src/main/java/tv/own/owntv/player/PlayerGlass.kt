package tv.own.owntv.player

import android.graphics.Bitmap
import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import kotlin.math.max
import kotlin.math.roundToInt
import tv.own.owntv.ui.stage.drawBoxShadow
import tv.own.owntv.ui.stage.drawInnerRing
import tv.own.owntv.ui.theme.LocalBackground
import tv.own.owntv.ui.theme.LocalGlass
import tv.own.owntv.ui.theme.LocalStagePalette
import tv.own.owntv.ui.theme.mpx

/**
 * The player's Liquid Glass material.
 *
 * The full-screen player sits over a SurfaceView (mpv or Media3), so a live backdrop blur would
 * require copying and blurring the video frame: exactly what the player must not do, no matter the
 * API level. So this material renders a dark (or light-theme paper) translucent sheet with a top
 * sheen, a hairline rim and an optional shadow, and over the sheet it draws a real, blurred layer of
 * the glass's own app-rendered light — the diffusion plate in `PlayerGlassDiffusion.kt`, put through
 * the app's existing CPU blur at a radius taken straight from Blur Strength.
 *
 * What is blurred, precisely: that plate, which the app draws itself. What is never blurred, and
 * never even read: the video picture behind the glass, the window, or the screen. The plate is the
 * material frosting, so on a full-screen video the glass is honestly a *diffusion* blur of its own
 * reflection — not the design's `background_blur` of the picture, which no SurfaceView can give
 * without a frame copy. `usesVideoBlur` therefore stays false everywhere.
 *
 * Both Settings values are read in composition, not remembered: MainActivity provides them as
 * composition locals backed by DataStore flows, so enabling/disabling Glass or changing Blur
 * Strength updates every panel on the next frame without touching the playback engine.
 *
 * - Glass enabled: translucent Liquid Glass.
 * - Glass disabled: the same panel becomes a nearly solid shade (the pre-Glass player surface) and
 *   draws no plate at all.
 * - Blur Strength: 0% draws no plate (the glass is plain sheet + sheen); each further step blurs the
 *   plate's reflection further, and — as before — lifts the sheen and a little sheet density. Back
 *   to a lower value returns the crisper glass; there is no animation state to unwind.
 */
/** Player backdrops use half-strength glass; content and focus keep their normal opacity. */
internal const val PLAYER_GLASS_OPACITY_SCALE = 0.5f
internal const val PLAYER_HUD_SCRIM_ALPHA = 0.58f
internal const val NOW_PLAYING_HEADER_WASH_ALPHA = 0.14f
internal const val NOW_PLAYING_DETAIL_ALPHA = 0.86f

internal enum class PlayerGlassKind {
    /** Small floating chrome: back, transport, clock, speed pill. */
    CONTROL,

    /** The Now Playing panel: large, must stay readable over bright sport. */
    PANEL,

    /** A recent-channel card. */
    RECENT,
}

internal data class PlayerGlassSpec(
    val enabled: Boolean,
    val fill: Color,
    val sheen: Color,
    val rim: Color,
    val shadow: Color,
    /** 0 (crisp, Glass Blur 0%) … 1 (softest). Drives the sheen height and rim strength. */
    val diffusion: Float,
    val shadowBlurPx: Float,
    val shadowOffsetYpx: Float,
    /** API < 31 skips the shadow layer; the stronger rim keeps the edge on Android 11 / ARM32. */
    val drawsShadow: Boolean,
    /**
     * Blur radius for the glass's own diffusion plate, in plate pixels: 0 = no plate drawn (Glass
     * off, or Blur Strength 0%). This is the one value here that produces a real blurred layer.
     */
    val plateBlurPx: Int,
    /** Opacity the blurred plate is drawn at over the sheet; 0 when it is not drawn. */
    val plateAlpha: Float,
    /** Paper (light theme) or ink (dark) plate. Fixes the plate's colour and busy-ness. */
    val light: Boolean,
    /** Always false: the player never blurs the video SurfaceView. */
    val usesVideoBlur: Boolean,
)

/**
 * Resolve the material from the app's existing Glass switches.
 *
 * [glassEnabled] is `GlassConfig.enabled`; [glassAlpha] is its surface opacity; [blurPct] is
 * `BackgroundConfig.blurPct`, the same Blur Strength shown in Settings › Appearance ›
 * Glass & background. [platformSupportsBackdropBlur] is true from API 31, but it only changes the
 * shadow cost here: the player takes the no-video-blur path on every version.
 */
internal fun playerGlassSpec(
    kind: PlayerGlassKind,
    glassEnabled: Boolean,
    glassAlpha: Float,
    blurPct: Int,
    isLight: Boolean,
    platformSupportsBackdropBlur: Boolean,
): PlayerGlassSpec {
    val alpha = glassAlpha.coerceIn(0f, 1f)
    val blur = (blurPct.coerceIn(0, 100)) / 100f
    val diffusion = if (glassEnabled) 0.20f + 0.80f * blur else 0f

    // Reduce only the material, not the text or controls. Glass off is the opaque fallback.
    val materialScale = if (glassEnabled) PLAYER_GLASS_OPACITY_SCALE else 1f
    val fillAlpha = when (kind) {
        PlayerGlassKind.CONTROL ->
            if (glassEnabled) (0.54f + 0.18f * blur + 0.10f * alpha).coerceAtMost(0.86f) else 0.86f
        PlayerGlassKind.PANEL ->
            if (glassEnabled) 0.76f + 0.10f * alpha + 0.09f * blur else 0.95f
        PlayerGlassKind.RECENT ->
            if (glassEnabled) (0.72f + 0.12f * blur + 0.06f * alpha).coerceAtMost(0.90f) else 0.90f
    }

    // Dark theme uses a near-black ink base. Light theme keeps the app's paper white so the dark
    // ink (hudInk) remains legible over bright video.
    val base = if (isLight) Color(244, 247, 245) else Color(8, 10, 13)
    val sheen = if (!glassEnabled) {
        Color.White.copy(alpha = if (isLight) 0.50f else 0.035f)
    } else {
        Color.White.copy(alpha = if (isLight) 0.55f + 0.25f * diffusion else 0.10f + 0.12f * diffusion)
    }
    val legacy = !platformSupportsBackdropBlur
    val rim = if (isLight) {
        Color.Black.copy(alpha = if (glassEnabled) 0.09f + 0.04f * diffusion else 0.11f)
    } else {
        Color.White.copy(alpha = if (glassEnabled) 0.11f + 0.09f * diffusion + if (legacy) 0.04f else 0f else 0.10f)
    }
    val shadow = Color.Black.copy(alpha = (if (isLight) 0.16f else 0.48f) * materialScale)
    // The only real blur in the player: the glass's own light, at the radius this Blur Strength means.
    // Nothing is drawn at 0%, so "Blur off" keeps the pre-plate glass exactly.
    val plateBlurPx = if (glassEnabled) playerGlassPlateBlurPx(blurPct) else 0
    // Kept low: the plate is a whisper over a sheet that carries body copy. The panel is the widest
    // and reads the most text, so it gets the quietest plate; small chrome can carry more light.
    // Glass opacity still rules it, in the physical direction: a thinner sheet of glass shows a
    // little more of its own diffusion, and a fully opaque one shows least.
    val opacityWeight = 1.15f - 0.30f * alpha
    val plateAlpha = if (!glassEnabled || plateBlurPx == 0) {
        0f
    } else {
        when (kind) {
            PlayerGlassKind.CONTROL -> (0.18f + 0.18f * diffusion) * opacityWeight
            PlayerGlassKind.PANEL -> (0.15f + 0.12f * diffusion) * opacityWeight
            PlayerGlassKind.RECENT -> (0.17f + 0.16f * diffusion) * opacityWeight
        }
    }
    return PlayerGlassSpec(
        enabled = glassEnabled,
        fill = base.copy(alpha = fillAlpha * materialScale),
        sheen = sheen.copy(alpha = sheen.alpha * materialScale),
        rim = rim,
        shadow = shadow,
        diffusion = diffusion,
        shadowBlurPx = if (kind == PlayerGlassKind.PANEL) 54f else 30f,
        shadowOffsetYpx = if (kind == PlayerGlassKind.PANEL) 10f else 6f,
        // Cross-fading a shadow layer is wasted work on the Android 11 / ARM32 floor; the rim
        // alone carries the edge there. The plate, by contrast, is drawn on every version: it is a
        // 128 × 72 texture either way, so Android 11 / ARM32 gets the same glass as Android 12+.
        drawsShadow = !legacy,
        plateBlurPx = plateBlurPx,
        plateAlpha = plateAlpha * materialScale,
        light = isLight,
        usesVideoBlur = false,
    )
}

/** The resolved spec for this composition, from the live Settings values. */
@Composable
@ReadOnlyComposable
internal fun currentPlayerGlass(kind: PlayerGlassKind): PlayerGlassSpec {
    val glass = LocalGlass.current
    val background = LocalBackground.current
    val palette = LocalStagePalette.current
    return playerGlassSpec(
        kind = kind,
        glassEnabled = glass.enabled,
        glassAlpha = glass.alpha,
        blurPct = background.blurPct,
        isLight = palette.isLight,
        // Android 11 and 32-bit ABIs are the readability floor: they skip the shadow layer.
        platformSupportsBackdropBlur = android.os.Build.VERSION.SDK_INT >= 31 &&
            android.os.Build.SUPPORTED_64_BIT_ABIS.isNotEmpty(),
    )
}

/**
 * The blurred diffusion plate for one (surface, theme, radius).
 *
 * Shared on purpose: every recent-channel card, transport circle and clock uses the same kind, so the
 * whole HUD needs at most three 128 × 72 textures (≈108 KB) instead of one per surface, and a change
 * of Blur Strength rebuilds them once. Built on the main thread in a `remember` when the value
 * changes, then drawn as a texture: never per frame, and never on the playback thread.
 */
private val playerGlassPlates = object : LinkedHashMap<Long, ImageBitmap>(8, 0.75f, true) {
    override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, ImageBitmap>?): Boolean = size > 6
}

private fun playerGlassPlateImage(kind: PlayerGlassKind, isLight: Boolean, blurPx: Int): ImageBitmap {
    val key = (kind.ordinal.toLong() shl 40) or ((if (isLight) 1L else 0L) shl 32) or blurPx.toLong()
    synchronized(playerGlassPlates) {
        playerGlassPlates[key]?.let { return it }
        val argb = playerGlassPlateArgb(kind = kind, isLight = isLight, blurPx = blurPx)
        val bitmap = Bitmap.createBitmap(
            argb,
            PLAYER_GLASS_PLATE_WIDTH,
            PLAYER_GLASS_PLATE_HEIGHT,
            Bitmap.Config.ARGB_8888,
        )
        val image = bitmap.asImageBitmap()
        playerGlassPlates[key] = image
        return image
    }
}

@Composable
internal fun rememberGlassPlate(kind: PlayerGlassKind, spec: PlayerGlassSpec): ImageBitmap? =
    if (spec.plateBlurPx > 0 && spec.plateAlpha > 0f) {
        remember(kind, spec.light, spec.plateBlurPx) {
            playerGlassPlateImage(kind, spec.light, spec.plateBlurPx)
        }
    } else null

/**
 * Draw the Liquid Glass material. [topOnly] rounds only the top corners, for the Now Playing panel
 * that rises from the bottom edge.
 *
 * The material is intentional about order: shadow, sheet, clipped sheen + blurred plate, inner
 * hairline. No clip is put on the caller, so focus rings and glows can still reach past the panel's
 * bounds. The plate is drawn with the surface's own clip, under the content, so it can never touch
 * the player's text, artwork or the picture itself.
 */
@Composable
internal fun Modifier.playerGlass(
    radius: Dp,
    kind: PlayerGlassKind = PlayerGlassKind.CONTROL,
    topOnly: Boolean = false,
): Modifier {
    val spec = currentPlayerGlass(kind)
    // Keyed on the two values that change its pixels, with the settings read fresh each composition:
    // a change in Settings recomposes and rebuilds, a recomposition with the same settings does not.
    val plate = rememberGlassPlate(kind, spec)
    return drawWithCache {
        val r = radius.toPx()
        val one = 1.mpx.toPx()
        val rect = Rect(0f, 0f, size.width, size.height)
        val corner = CornerRadius(r)
        val zero = CornerRadius.Zero
        val round = if (topOnly) {
            RoundRect(rect, topLeft = corner, topRight = corner, bottomRight = zero, bottomLeft = zero)
        } else {
            RoundRect(rect, topLeft = corner, topRight = corner, bottomRight = corner, bottomLeft = corner)
        }
        val path = Path().apply { addRoundRect(round) }
        onDrawBehind {
            if (spec.drawsShadow && !topOnly) {
                drawBoxShadow(
                    color = spec.shadow,
                    blur = spec.shadowBlurPx.mpx.toPx(),
                    radius = r,
                    dy = spec.shadowOffsetYpx.mpx.toPx(),
                )
            }
            drawPath(path, spec.fill)
            if (spec.enabled) {
                clipPath(path) {
                    // The glass's own light, genuinely blurred by Blur Strength, then the top sheen
                    // over it. Both stay inside the surface, and neither sees the video.
                    if (plate != null) drawGlassPlate(plate, spec.plateAlpha)
                    drawRect(
                        brush = Brush.verticalGradient(
                            0f to spec.sheen,
                            (0.34f + 0.16f * spec.diffusion) to Color.Transparent,
                            endY = size.height.coerceAtLeast(1f),
                        ),
                    )
                }
            }
            if (topOnly) {
                // The design's Panel Top Edge: one lit hairline across the top. Clip it to the same
                // rounded silhouette as the fill so neither end paints over the video.
                clipPath(path) {
                    drawRect(spec.rim, topLeft = Offset.Zero, size = Size(size.width, one))
                }
            } else {
                drawInnerRing(spec.rim, one, r)
            }
        }
    }
}

/**
 * Draw the plate covering this surface, centred and cropped rather than stretched: the plate keeps
 * its shape, so a blur radius is the same fraction of every panel it appears on — a 68 dp circle and
 * the full-width Now Playing panel soften by the same *proportion*, which is what makes one Blur
 * Strength read consistently across the HUD.
 */
internal fun DrawScope.drawGlassPlate(plate: ImageBitmap, alpha: Float) {
    if (plate.width <= 0 || plate.height <= 0 || size.width <= 0f || size.height <= 0f) return
    val cover = max(size.width / plate.width, size.height / plate.height)
    val width = (plate.width * cover).roundToInt().coerceAtLeast(1)
    val height = (plate.height * cover).roundToInt().coerceAtLeast(1)
    drawImage(
        image = plate,
        dstOffset = IntOffset(
            ((size.width - width) / 2f).roundToInt(),
            ((size.height - height) / 2f).roundToInt(),
        ),
        dstSize = IntSize(width, height),
        alpha = alpha,
    )
}
