package tv.own.owntv.player

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt
import tv.own.owntv.ui.theme.blurArgbPixels

/**
 * The one layer in the full-screen player that is allowed to be genuinely blurred: the glass's own
 * light.
 *
 * The HUD floats over a video SurfaceView, so a real backdrop blur would mean copying the decoded
 * picture (or the window) and blurring it — exactly what the player must not do, and impossible
 * below API 31 as well. What the app *does* own behind the glass is nothing at all, so this file
 * renders a small, opaque field of app-drawn reflection light (a broad band, a specular disc, a
 * hairline catch and a corner glow — the Final Player's Liquid Glass, at plate resolution) and puts
 * **that** through the same CPU blur the rest of the app frosts its wallpaper with.
 *
 * Because the field has real edges and real luma steps, the blur is real and visible: at 0% the
 * catch and the disc keep their edges, and step by step they melt into an even glow. That is the
 * material frosting, which is the honest meaning of Blur Strength on a surface that cannot see
 * through to the picture. It is *not* a blur of the video, and this file never claims otherwise:
 * [PlayerGlassSpec.usesVideoBlur] stays false and nothing here reads a frame, a view or the screen.
 *
 * Everything below is pure Kotlin over `IntArray`s (no `android.graphics`), so the plate can be
 * rendered and measured by an offline JVM test — see `PlayerGlassDiffusionTest`.
 */

/** Plate resolution. Stretched over the panel, so blur is a fixed fraction of the panel, not of the screen. */
internal const val PLAYER_GLASS_PLATE_WIDTH = 128
internal const val PLAYER_GLASS_PLATE_HEIGHT = 72

/** Deepest plate blur, in plate pixels, at Blur Strength 100% (≈19% of the plate's width). */
internal const val PLAYER_GLASS_PLATE_MAX_BLUR = 24

/**
 * Blur Strength (0..100, the value in Settings › Glass & background) as a plate blur radius.
 *
 * 0% is a deliberate 0: no plate is drawn at all, so a player with Blur off looks exactly as it did
 * before this layer existed. Every other step is a real, increasing blur radius — never a repaint of
 * the same pixels at a different opacity.
 */
internal fun playerGlassPlateBlurPx(blurPct: Int): Int {
    val pct = blurPct.coerceIn(0, 100)
    if (pct == 0) return 0
    return 1 + (PLAYER_GLASS_PLATE_MAX_BLUR - 1) * pct / 100
}

/**
 * The plate's pixels for this composition: the app-drawn light for [kind] and theme, blurred by
 * exactly [blurPx]. Opaque ARGB, ready for a `Bitmap`/`ImageBitmap`; the glass draws it at
 * [PlayerGlassSpec.plateAlpha] so it stays a whisper over the sheet and HUD text keeps its contrast.
 *
 * Deterministic: the same arguments always give the same pixels, which is what makes "back to low
 * after high" a real return to the low-blur glass rather than the tail of an animation.
 */
internal fun playerGlassPlateArgb(
    kind: PlayerGlassKind,
    isLight: Boolean,
    blurPx: Int,
    width: Int = PLAYER_GLASS_PLATE_WIDTH,
    height: Int = PLAYER_GLASS_PLATE_HEIGHT,
): IntArray {
    val w = width.coerceAtLeast(8)
    val h = height.coerceAtLeast(8)
    return blurArgbPixels(playerGlassPlateCrispArgb(kind, isLight, w, h), w, h, blurPx)
}

/** Where the plate's light sits, per surface. Fractions of the plate (u across, v down). */
private class PlateGeometry(
    val slope: Float,
    val halfBand: Float,
    val centre: Float,
    val specularU: Float,
    val specularV: Float,
    val specularR: Float,
    val lineU: Float,
    val lineV: Float,
    val glowU: Float,
    val glowV: Float,
    val glowR: Float,
)

private fun geometryOf(kind: PlayerGlassKind): PlateGeometry = when (kind) {
    // Small chrome: a compact, steeply angled catch, so a 68 dp circle still reads as glass.
    PlayerGlassKind.CONTROL -> PlateGeometry(
        slope = 0.55f, halfBand = 0.17f, centre = 0.52f,
        specularU = 0.34f, specularV = 0.36f, specularR = 0.085f,
        lineU = 0.40f, lineV = 0.30f,
        glowU = 0.90f, glowV = 0.15f, glowR = 0.45f,
    )
    // The Now Playing panel: a long, shallow reflection, like a light along a wide pane.
    PlayerGlassKind.PANEL -> PlateGeometry(
        slope = 0.18f, halfBand = 0.22f, centre = 0.58f,
        specularU = 0.72f, specularV = 0.34f, specularR = 0.10f,
        lineU = 0.16f, lineV = 0.74f,
        glowU = 0.12f, glowV = 0.90f, glowR = 0.55f,
    )
    // A recent-channel card: one short catch, angled the other way.
    PlayerGlassKind.RECENT -> PlateGeometry(
        slope = -0.40f, halfBand = 0.14f, centre = 0.46f,
        specularU = 0.68f, specularV = 0.30f, specularR = 0.075f,
        lineU = 0.28f, lineV = 0.42f,
        glowU = 0.86f, glowV = 0.86f, glowR = 0.40f,
    )
}

/**
 * The plate before any blur: hard edges, hard luma steps. Kept separate from
 * [playerGlassPlateArgb] so a test can prove the difference between two Blur Strengths is the blur
 * and not a brightness or opacity trick.
 */
internal fun playerGlassPlateCrispArgb(
    kind: PlayerGlassKind,
    isLight: Boolean,
    width: Int,
    height: Int,
): IntArray {
    val w = width.coerceAtLeast(8)
    val h = height.coerceAtLeast(8)
    val geometry = geometryOf(kind)
    // Dark glass reflects light onto a near-black ink base; paper glass has no headroom for white, so
    // its reflection is the shade the light casts instead (subtract). Both keep the sheet's colour.
    val baseR = if (isLight) 240 else 9
    val baseG = if (isLight) 243 else 11
    val baseB = if (isLight) 241 else 14
    val amplitude = if (isLight) -56f else 74f
    // v is a fraction of the height: this converts a v-distance to the same scale as u, so the
    // specular disc and the corner glow stay round instead of stretching with the plate's aspect.
    val vToU = h.toFloat() / w.toFloat()
    val pixels = IntArray(w * h)
    for (y in 0 until h) {
        val v = (y + 0.5f) / h
        for (x in 0 until w) {
            val u = (x + 0.5f) / w
            var level = 0f
            // The broad reflection lying across the glass.
            if (abs((v - geometry.centre) - geometry.slope * (u - 0.5f)) < geometry.halfBand) level += 0.55f
            // The specular disc: the one hard-edged highlight a real pane throws back.
            if (hypot(u - geometry.specularU, (v - geometry.specularV) * vToU) < geometry.specularR) level += 1f
            // The hairline: a second, much thinner catch crossing the first, the crispest thing here.
            if (abs((v - geometry.lineV) + 0.42f * (u - geometry.lineU)) < 0.012f) level += 0.85f
            // A smooth corner glow, chosen to survive every blur level so the plate never goes blank.
            val glowDistance = hypot(u - geometry.glowU, (v - geometry.glowV) * vToU)
            if (glowDistance < geometry.glowR) level += 0.45f * (1f - glowDistance / geometry.glowR)
            // Reflections stack in reality too, but they do not stack to white: cap the total so a
            // specular disc inside the band inside the glow stays a highlight, not a blown patch
            // that would fight the HUD's white ink.
            val delta = amplitude * level.coerceAtMost(1.6f)
            val r = (baseR + delta * 0.97f).roundToInt().coerceIn(0, 255)
            val g = (baseG + delta).roundToInt().coerceIn(0, 255)
            val b = (baseB + delta * 1.05f).roundToInt().coerceIn(0, 255)
            pixels[y * w + x] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }
    }
    return pixels
}
