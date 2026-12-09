package tv.own.owntv.player

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sqrt
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.ui.theme.blurArgbPixels

/**
 * Runtime coverage for the player glass's one genuinely blurred layer.
 *
 * These are pixel tests, not source scans: they render the glass's diffusion plate through the same
 * functions the HUD calls and measure the result. The plate is an offline synthetic fixture the app
 * draws itself (broad band, specular disc, hairline catch, corner glow — hard edges and hard luma
 * steps on purpose), so every assertion below is about the bytes that reach the screen.
 *
 * What this pins, in the owner's words:
 *  - Blur Strength really blurs. Raising it softens the plate's own edges a measurable amount at
 *    every step; the sequence low → high → low lands back on exactly the low pixels.
 *  - It is not opacity. Two plates whose mean brightness has been equalised still differ by several
 *    times in edge energy, so an implementation that only changed alpha or tint would fail here.
 *  - Glass off draws no plate, and neither does Blur 0%.
 *  - Neither the plate nor its blur is the video: nothing in this pipeline takes pixels from a
 *    SurfaceView, so the values below are the app's own light, and the material says so.
 */
class PlayerGlassDiffusionTest {

    private companion object {
        const val W = PLAYER_GLASS_PLATE_WIDTH
        const val H = PLAYER_GLASS_PLATE_HEIGHT
    }

    // ---------------------------------------------------------------- fixture and metrics

    private fun plate(kind: PlayerGlassKind, light: Boolean, blurPct: Int): IntArray =
        playerGlassPlateArgb(kind = kind, isLight = light, blurPx = playerGlassPlateBlurPx(blurPct))

    private fun red(px: Int) = (px shr 16) and 0xFF
    private fun green(px: Int) = (px shr 8) and 0xFF
    private fun blue(px: Int) = px and 0xFF
    private fun alpha(px: Int) = (px ushr 24) and 0xFF

    /** Rec. 709 luma: what the eye integrates, and the axis every assertion below works on. */
    private fun luma(px: Int) = 0.2126f * red(px) + 0.7152f * green(px) + 0.0722f * blue(px)

    /** Mean absolute luma step between neighbours: high for hard edges, low once they melt. */
    private fun edgeEnergy(pixels: IntArray): Float {
        var total = 0f
        var samples = 0
        for (y in 0 until H) {
            for (x in 0 until W) {
                val here = luma(pixels[y * W + x])
                if (x + 1 < W) { total += abs(luma(pixels[y * W + x + 1]) - here); samples++ }
                if (y + 1 < H) { total += abs(luma(pixels[(y + 1) * W + x]) - here); samples++ }
            }
        }
        return total / max(1, samples)
    }

    /** Standard deviation of luma: how much contrast the layer carries at all. */
    private fun lumaSpread(pixels: IntArray): Float {
        val mean = meanLuma(pixels)
        var sum = 0f
        pixels.forEach { val d = luma(it) - mean; sum += d * d }
        return sqrt(sum / pixels.size)
    }

    private fun meanLuma(pixels: IntArray) = pixels.sumOf { luma(it).toDouble() }.toFloat() / pixels.size

    private fun peakLuma(pixels: IntArray) = pixels.maxOf { luma(it) }

    private fun troughLuma(pixels: IntArray) = pixels.minOf { luma(it) }

    /** Mean absolute RGB difference, alpha excluded — the axis an opacity-only change cannot move. */
    private fun colourDistance(a: IntArray, b: IntArray): Float {
        var total = 0f
        for (i in a.indices) {
            total += (abs(red(a[i]) - red(b[i])) + abs(green(a[i]) - green(b[i])) + abs(blue(a[i]) - blue(b[i]))) / 3f
        }
        return total / a.size
    }

    /** Every pixel shifted by the same luma offset: the fairest way to rule out "it just got brighter". */
    private fun brightenToMatch(pixels: IntArray, targetMeanLuma: Float): IntArray {
        val shift = (targetMeanLuma - meanLuma(pixels)).toInt()
        return IntArray(pixels.size) { i ->
            val px = pixels[i]
            (alpha(px) shl 24) or
                ((red(px) + shift).coerceIn(0, 255) shl 16) or
                ((green(px) + shift).coerceIn(0, 255) shl 8) or
                (blue(px) + shift).coerceIn(0, 255)
        }
    }

    private fun spec(
        kind: PlayerGlassKind,
        enabled: Boolean,
        blurPct: Int,
        light: Boolean = false,
        alpha: Float = 0.56f,
    ) = playerGlassSpec(
        kind = kind,
        glassEnabled = enabled,
        glassAlpha = alpha,
        blurPct = blurPct,
        isLight = light,
        platformSupportsBackdropBlur = true,
    )

    // ---------------------------------------------------------------- the shared blur primitive

    @Test
    fun `the shared blur primitive blurs a hard-edged fixture instead of copying it`() {
        // Synthetic fixture with distinct edges and luma steps: 16 px blocks, black against white.
        // Wide enough that a light radius softens the steps without erasing them, and a deep radius
        // swallows them entirely — so the fixture separates the three radii instead of flattening
        // them all at once.
        val fixture = IntArray(W * H) { i ->
            val x = i % W
            val y = i / W
            if (((x / 16) + (y / 16)) % 2 == 0) 0xFF101010.toInt() else 0xFFE8E8E8.toInt()
        }
        val crisp = fixture.copyOf()

        val once = blurArgbPixels(fixture.copyOf(), W, H, 3)
        val deep = blurArgbPixels(fixture.copyOf(), W, H, 20)

        assertTrue(edgeEnergy(crisp) > edgeEnergy(once) * 1.2f)
        assertTrue(edgeEnergy(once) > edgeEnergy(deep) * 5f)
        // Blur conserves light: it may not be used as a hidden brightness or opacity control. (A few
        // luma of drift come from integer division and edge clamping; that is the blur, not a tint.)
        assertEquals(meanLuma(crisp), meanLuma(deep), 4f)
        assertEquals(meanLuma(crisp), meanLuma(once), 4f)
        // Radius 0 is a real no-op, which is what "Blur Strength 0%" relies on.
        assertArrayEquals(crisp, blurArgbPixels(fixture.copyOf(), W, H, 0))
    }

    // ---------------------------------------------------------------- blur is not opacity

    @Test
    fun `raising blur strength softens the plate's own edges at every step`() {
        for (kind in PlayerGlassKind.entries) {
            for (light in listOf(false, true)) {
                val crisp = plate(kind, light, 0)
                val low = plate(kind, light, 20)
                val mid = plate(kind, light, 55)
                val high = plate(kind, light, 100)

                assertTrue("$kind crisp > low", edgeEnergy(crisp) > edgeEnergy(low) * 1.6f)
                assertTrue("$kind low > mid", edgeEnergy(low) > edgeEnergy(mid) * 1.4f)
                assertTrue("$kind mid > high", edgeEnergy(mid) > edgeEnergy(high) * 2f)
                // Contrast collapses with the edges, exactly as a real blur does.
                assertTrue("$kind spread", lumaSpread(crisp) > lumaSpread(high) * 2f)
                // And it is still light, not a blank plate: something must survive.
                assertTrue("$kind survives", lumaSpread(high) > 1f)
            }
        }
    }

    @Test
    fun `blur is a real blur, not an opacity or tint change`() {
        for (kind in PlayerGlassKind.entries) {
            for (light in listOf(false, true)) {
                val low = plate(kind, light, 20)
                val high = plate(kind, light, 100)

                // The pixels themselves differ, alpha excluded: an opacity-only implementation would
                // leave this at zero.
                assertTrue("$kind colour", colourDistance(low, high) > 2f)

                // Even with their brightness equalised, the deep plate is far softer. An
                // implementation that only scaled alpha, tint or a gradient would score identically.
                val matched = brightenToMatch(low, meanLuma(high))
                assertTrue("$kind matched means", abs(meanLuma(matched) - meanLuma(high)) < 1f)
                assertTrue("$kind matched edges", edgeEnergy(matched) > edgeEnergy(high) * 2.5f)
            }
        }
    }

    // ---------------------------------------------------------------- settings, both directions

    @Test
    fun `blur strength drives the plate radius, and glass off or blur 0 draw no plate`() {
        PlayerGlassKind.entries.forEach { kind ->
            val off = spec(kind, enabled = false, blurPct = 100)
            assertEquals(0, off.plateBlurPx)
            assertEquals(0f, off.plateAlpha, 0f)

            val zero = spec(kind, enabled = true, blurPct = 0)
            assertEquals(0, zero.plateBlurPx)
            assertEquals(0f, zero.plateAlpha, 0f)

            // Same values the plate itself is built from: the resolver and the renderer cannot drift.
            (1..100 step 5).forEach { pct ->
                val on = spec(kind, enabled = true, blurPct = pct)
                assertEquals(playerGlassPlateBlurPx(pct), on.plateBlurPx)
                assertTrue("$kind $pct%", on.plateBlurPx in 1..PLAYER_GLASS_PLATE_MAX_BLUR)
                assertTrue("$kind $pct% alpha", on.plateAlpha > 0f)
                assertTrue("$kind $pct% stays a whisper", on.plateAlpha <= 0.42f)
            }
        }
    }

    @Test
    fun `blur radius rises with the setting and is clamped, never inverted`() {
        assertEquals(0, playerGlassPlateBlurPx(0))
        assertEquals(0, playerGlassPlateBlurPx(-40))
        assertEquals(PLAYER_GLASS_PLATE_MAX_BLUR, playerGlassPlateBlurPx(100))
        assertEquals(PLAYER_GLASS_PLATE_MAX_BLUR, playerGlassPlateBlurPx(400))
        var previous = 0
        for (pct in 0..100) {
            val radius = playerGlassPlateBlurPx(pct)
            assertTrue("$pct% must not soften less than ${pct - 1}%", radius >= previous)
            previous = radius
        }
    }

    @Test
    fun `a full settings sweep ends on exactly the glass it started from`() {
        // The sequence a mounted HUD sees: Glass off → on at 60% → low → high → back to low → off.
        val kind = PlayerGlassKind.PANEL
        val offSpec = spec(kind, enabled = false, blurPct = 60)
        assertEquals(0, offSpec.plateBlurPx)
        assertEquals(0f, offSpec.plateAlpha, 0f)

        val midSpec = spec(kind, enabled = true, blurPct = 60)
        assertEquals(playerGlassPlateBlurPx(60), midSpec.plateBlurPx)

        val lowSpec = spec(kind, enabled = true, blurPct = 20)
        val highSpec = spec(kind, enabled = true, blurPct = 100)
        assertTrue(highSpec.plateBlurPx > lowSpec.plateBlurPx)
        assertTrue(highSpec.plateAlpha > lowSpec.plateAlpha)

        // The pixels follow the spec: high is measurably softer than low, and going back to low is
        // pixel-identical to the low plate this sweep started with.
        val low = plate(kind, false, 20)
        val high = plate(kind, false, 100)
        assertTrue(edgeEnergy(low) > edgeEnergy(high) * 2f)
        assertEquals(lowSpec.plateBlurPx, playerGlassPlateBlurPx(20))
        assertEquals(highSpec.plateBlurPx, playerGlassPlateBlurPx(100))
        val backToLow = plate(kind, false, 20)
        assertArrayEquals(low, backToLow)

        val offAgain = spec(kind, enabled = false, blurPct = 20)
        assertEquals(0, offAgain.plateBlurPx)
        assertEquals(0f, offAgain.plateAlpha, 0f)
    }

    @Test
    fun `the plate never stops being a whisper over the sheet, so HUD ink keeps its contrast`() {
        // Every surface, every Blur Strength, and every Glass opacity the Settings slider can produce
        // (20% … 100%). The fiction is the worst case for both themes: a pure white frame behind.
        PlayerGlassKind.entries.forEach { kind ->
            listOf(1, 10, 25, 50, 75, 100).forEach { pct ->
                listOf(0.20f, 0.56f, 1f).forEach { opacity ->
                    assertReadable(kind, pct, opacity, light = false)
                    assertReadable(kind, pct, opacity, light = true)
                }
            }
        }
        // The plate itself: a highlight, never a blown patch on dark glass ...
        PlayerGlassKind.entries.forEach { kind ->
            listOf(1, 25, 55, 100).forEach { pct ->
                assertTrue("$kind $pct% peak", peakLuma(plate(kind, light = false, blurPct = pct)) <= 150f)
                // ... and never a dark patch on paper glass.
                assertTrue("$kind $pct% trough", troughLuma(plate(kind, light = true, blurPct = pct)) >= 150f)
            }
        }
        // It also cannot shift the glass's overall brightness with the setting.
        PlayerGlassKind.entries.forEach { kind ->
            val light = meanLuma(plate(kind, light = false, blurPct = 10))
            val heavy = meanLuma(plate(kind, light = false, blurPct = 100))
            assertTrue("$kind mean drift", abs(light - heavy) <= 10f)
        }
    }

    /**
     * Composite the plate over the sheet over a white frame, exactly as the HUD stacks them, and
     * bound how far the blur may move that pixel from the sheet alone.
     */
    private fun assertReadable(kind: PlayerGlassKind, pct: Int, opacity: Float, light: Boolean) {
        val glassSpec = spec(kind, enabled = true, blurPct = pct, light = light, alpha = opacity)
        val platePixels = plate(kind, light, pct)
        val sheet = luma(compositeOver(0xFFFFFFFF.toInt(), glassSpec.fill.toArgb(), glassSpec.fill.alpha))
        val composite = luma(
            compositeOver(
                compositeOver(0xFFFFFFFF.toInt(), glassSpec.fill.toArgb(), glassSpec.fill.alpha),
                if (light) darkest(platePixels) else brightest(platePixels),
                glassSpec.plateAlpha,
            ),
        )
        if (light) {
            // Paper glass may be shaded by its own reflection, but never far: dark ink keeps reading.
            assertTrue("$kind $pct% @$opacity light", composite >= sheet - 26f)
            if (opacity == 0.56f) assertTrue("$kind $pct% light floor", composite >= 200f)
        } else {
            assertTrue("$kind $pct% @$opacity dark", composite <= sheet + 26f)
            if (opacity == 0.56f) assertTrue("$kind $pct% dark ceiling", composite <= 120f)
        }
        // Dark glass: the plate's floor is the sheet's own ink, so it cannot darken it either.
        if (!light) {
            assertTrue(
                "$kind $pct% ink floor",
                troughLuma(platePixels) >= luma(glassSpec.fill.toArgb()) - 4f,
            )
        }
    }

    private fun brightest(pixels: IntArray) = pixels.maxByOrNull { luma(it) }!!
    private fun darkest(pixels: IntArray) = pixels.minByOrNull { luma(it) }!!

    /** Standard source-over composite of [top] at [alpha] onto [bottom]; both opaque ARGB. */
    private fun compositeOver(bottom: Int, top: Int, alpha: Float): Int {
        val a = alpha.coerceIn(0f, 1f)
        fun mix(b: Int, t: Int) = (t * a + b * (1f - a)).toInt().coerceIn(0, 255)
        return (0xFF shl 24) or
            (mix(red(bottom), red(top)) shl 16) or
            (mix(green(bottom), green(top)) shl 8) or
            mix(blue(bottom), blue(top))
    }

    private fun androidx.compose.ui.graphics.Color.toArgb(): Int =
        (0xFF shl 24) or
            ((red * 255f).toInt().coerceIn(0, 255) shl 16) or
            ((green * 255f).toInt().coerceIn(0, 255) shl 8) or
            (blue * 255f).toInt().coerceIn(0, 255)

    @Test
    fun `returning to a lower blur gives back the same crisp plate, not a residual`() {
        val kind = PlayerGlassKind.RECENT
        val low = plate(kind, false, 20)
        val high = plate(kind, false, 100)

        // Draw at high, then go back to low: the low pixels must be identical to a fresh low, and
        // nowhere near the high ones. No animation state, no accumulation.
        val afterHigh = plate(kind, false, 20)
        assertArrayEquals(low, afterHigh)
        assertEquals(edgeEnergy(low), edgeEnergy(afterHigh), 0f)
        assertTrue(edgeEnergy(afterHigh) > edgeEnergy(high) * 2f)

        // And off again really is off.
        assertEquals(0, spec(kind, enabled = false, blurPct = 100).plateBlurPx)
        assertEquals(0f, spec(kind, enabled = false, blurPct = 100).plateAlpha, 0f)
    }
}
