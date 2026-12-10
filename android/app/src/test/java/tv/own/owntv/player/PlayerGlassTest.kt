package tv.own.owntv.player

import java.io.File
import kotlin.math.pow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import tv.own.owntv.ui.theme.blurArgbPixels
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Offline behaviour coverage for the Final Player's Liquid Glass.
 *
 * The material is a pure resolver so the three states the owner asked about — Glass disabled, Blur
 * low and Blur high — are checked without a device. The source contract then pins the two things a
 * unit test cannot see: both Settings are read from composition (so a change while the player is
 * mounted recomposes instead of being remembered), and the player never asks the platform to blur
 * the video SurfaceView on any version.
 */
class PlayerGlassTest {

    private fun resolve(
        kind: PlayerGlassKind = PlayerGlassKind.PANEL,
        enabled: Boolean,
        blurPct: Int,
        alpha: Float = 0.56f,
        light: Boolean = false,
        api31: Boolean = true,
    ) = playerGlassSpec(
        kind = kind,
        glassEnabled = enabled,
        glassAlpha = alpha,
        blurPct = blurPct,
        isLight = light,
        platformSupportsBackdropBlur = api31,
    )

    @Test
    fun `oversized blur dimensions are rejected before temporary allocation`() {
        val empty = intArrayOf()
        assertTrue(blurArgbPixels(empty, 65_536, 65_536, 3) === empty)
        assertTrue(blurArgbPixels(empty, Int.MAX_VALUE, 2, 3) === empty)
    }

    @Test
    fun `glass disabled is a flat readable surface`() {
        val spec = resolve(enabled = false, blurPct = 60)
        assertFalse(spec.enabled)
        assertEquals(0f, spec.diffusion, 0.0001f)
        // The panel carries body copy: it must stay nearly solid even with Glass off.
        assertTrue(spec.fill.alpha >= 0.94f)
        assertFalse(spec.usesVideoBlur)
    }

    @Test
    fun `blur changes the material but the backdrop stays more transparent than opaque`() {
        val low = resolve(enabled = true, blurPct = 0)
        val high = resolve(enabled = true, blurPct = 100)
        assertTrue(low.enabled && high.enabled)
        assertEquals(0.20f, low.diffusion, 0.0001f)
        assertEquals(1.00f, high.diffusion, 0.0001f)
        // More Blur Strength adds diffusion and a little density, never transparency.
        assertTrue(high.fill.alpha > low.fill.alpha)
        assertTrue(high.sheen.alpha > low.sheen.alpha)
        assertTrue(low.fill.alpha in 0.38f..0.44f)
        assertTrue(high.fill.alpha < 0.48f)
        assertFalse(low.usesVideoBlur || high.usesVideoBlur)
    }

    @Test
    fun `full strength player glass uses half the original tint and still follows opacity`() {
        val max = resolve(enabled = true, blurPct = 100, alpha = 1f)
        val min = resolve(enabled = true, blurPct = 100, alpha = 0f)
        assertEquals(0.95f / 2, max.fill.alpha, 0.004f)
        assertTrue(min.fill.alpha < max.fill.alpha)
    }

    @Test
    fun `settings change in both directions while the player stays mounted`() {
        // This is the sequence a composition sees when Settings is changed from a phone/remote while
        // the HUD is open: off -> on -> low -> high -> off. The resolver is called with each new
        // value; nothing here restarts playback.
        var spec = resolve(enabled = false, blurPct = 60)
        assertFalse(spec.enabled)
        spec = resolve(enabled = true, blurPct = 60)
        assertTrue(spec.enabled)
        spec = resolve(enabled = true, blurPct = 0)
        val low = spec.diffusion
        spec = resolve(enabled = true, blurPct = 100)
        assertTrue(spec.diffusion > low)
        spec = resolve(enabled = false, blurPct = 100)
        assertFalse(spec.enabled)
        assertEquals(0f, spec.diffusion, 0.0001f)
        assertFalse(spec.usesVideoBlur)
    }

    @Test
    fun `unsupported backdrop blur falls back without changing the video path`() {
        val android11 = resolve(enabled = true, blurPct = 55, api31 = false)
        val modern = resolve(enabled = true, blurPct = 55, api31 = true)
        // Android 11 / ARM32 skips the shadow layer; the rim carries the edge.
        assertFalse(android11.drawsShadow)
        assertTrue(modern.drawsShadow)
        assertTrue(android11.rim.alpha > modern.rim.alpha)
        // The sheet itself is unchanged: the fallback is not "less glass", it is the same readable
        // glass without an extra shadow layer.
        assertEquals(modern.fill.alpha, android11.fill.alpha, 0.0001f)
        assertFalse(android11.usesVideoBlur)
        assertFalse(modern.usesVideoBlur)
    }

    @Test
    fun `invalid blur values clamp to the same tint as valid endpoints`() {
        val below = resolve(enabled = true, blurPct = -40)
        val above = resolve(enabled = true, blurPct = 400)
        assertEquals(0.20f, below.diffusion, 0.0001f)
        assertEquals(1.00f, above.diffusion, 0.0001f)
        assertEquals(resolve(enabled = true, blurPct = 0).fill, below.fill)
        assertEquals(resolve(enabled = true, blurPct = 100).fill, above.fill)
    }

    @Test
    fun `light theme uses paper and keeps the dark ink readable`() {
        val light = resolve(enabled = true, blurPct = 60, light = true)
        // Red component first; paper is bright in every channel.
        assertTrue(light.fill.red > 0.75f && light.fill.green > 0.75f && light.fill.blue > 0.75f)
        assertTrue(light.fill.alpha < 0.48f)
        assertTrue(light.rim.alpha > 0f)
    }

    @Test
    fun `every player glass turns the fullscreen video surface off limits`() {
        PlayerGlassKind.entries.forEach { kind ->
            listOf(false, true).forEach { on ->
                listOf(0, 55, 100).forEach { blur ->
                    assertFalse(resolve(kind = kind, enabled = on, blurPct = blur).usesVideoBlur)
                }
            }
        }
    }

    @Test
    fun `the player glass reads both settings from composition and never blurs the video`() {
        val source = moduleFile("src/main/java/tv/own/owntv/player/PlayerGlass.kt").readText()
        // Both Settings values come from the composition locals MainActivity updates from DataStore.
        assertTrue(source.contains("LocalGlass.current"))
        assertTrue(source.contains("LocalBackground.current"))
        assertTrue(source.contains("glass.enabled"))
        assertTrue(source.contains("background.blurPct"))
        // Never remember the settings: a change made while the player is mounted must recompose.
        assertFalse(source.contains("remember {"))
        // No RenderEffect/BlurEffect and no backdrop bitmap: the SurfaceView picture is untouched.
        assertFalse(source.contains("android.graphics.RenderEffect"))
        assertFalse(source.contains("androidx.compose.ui.graphics.BlurEffect"))
        assertFalse(source.contains("LocalBlurredBackdrop"))
        assertTrue(source.contains("usesVideoBlur = false"))
    }

    @Test
    fun `the player blur draws a really blurred layer, and never captures the picture`() {
        val glass = moduleFile("src/main/java/tv/own/owntv/player/PlayerGlass.kt").readText()
        val plate = moduleFile("src/main/java/tv/own/owntv/player/PlayerGlassDiffusion.kt").readText()
        // The blurred layer is the glass's own light, drawn inside the surface's clip and behind its
        // content, at the alpha the resolver chose for this kind and theme.
        assertTrue(glass.contains("drawGlassPlate(plate, spec.plateAlpha)"))
        assertTrue(glass.contains("clipPath(path) {"))
        // ... and it really goes through the app's existing CPU blur, at the radius Blur Strength means.
        assertTrue(plate.contains("blurArgbPixels("))
        assertTrue(glass.contains("playerGlassPlateBlurPx(blurPct)"))
        // Nothing here can read the picture, the window or the screen: no capture API on the path.
        listOf("PixelCopy", "drawToBitmap", "getDrawingCache", "captureScreen", "UiAutomation").forEach {
            assertFalse("$it must stay out of the player glass", glass.contains(it))
            assertFalse("$it must stay out of the diffusion plate", plate.contains(it))
        }
    }

    @Test
    fun `the final player surfaces use the one glass material`() {
        val chrome = moduleFile("src/main/java/tv/own/owntv/player/PlayerHudChrome.kt").readText()
        val clock = moduleFile("src/main/java/tv/own/owntv/player/PlayerClock.kt").readText()
        val controls = moduleFile("src/main/java/tv/own/owntv/player/PlayerHudControls.kt").readText()
        // Back/transport circles, the Now Playing panel and the recent cards all resolve the same
        // Settings-backed material rather than hard-coded black fills.
        assertTrue(controls.contains("Modifier.playerGlass(size / 2, PlayerGlassKind.CONTROL)"))
        assertTrue(clock.contains(".playerGlass(22.mpx)"))
        assertTrue(chrome.contains(".playerGlass(88.mpx, PlayerGlassKind.CONTROL)"))
        assertTrue(chrome.contains(".playerGlass(18.mpx, PlayerGlassKind.PANEL, topOnly = true)"))
        assertTrue(Regex("""\.playerGlass\(\d+\.mpx, PlayerGlassKind\.RECENT\)""").containsMatchIn(chrome))
    }

    @Test
    fun `archive badge foreground contrasts on amber while live and quality stay white`() {
        val archive = playerHudBadgeForeground(archive = true)
        val live = playerHudBadgeForeground(archive = false)
        val amber = androidx.compose.ui.graphics.Color(0xFFE8A33D)
        val contrast = contrastRatio(archive, amber)
        assertTrue("archive contrast was $contrast:1", contrast >= 4.5f)
        assertEquals(androidx.compose.ui.graphics.Color.White, live)
    }

    @Test
    fun `top edge is clipped to the rounded panel path and subtitle cannot consume title width`() {
        val glass = moduleFile("src/main/java/tv/own/owntv/player/PlayerGlass.kt").readText()
        val chrome = moduleFile("src/main/java/tv/own/owntv/player/PlayerHudChrome.kt").readText()
        val topOnlyRim = glass.substringAfter("The design's Panel Top Edge").substringBefore("} else {")
        assertTrue(topOnlyRim.contains("clipPath(path)"))
        assertTrue(topOnlyRim.contains("drawRect(spec.rim"))
        val liveTitleRow = chrome.substringAfter("meta.subtitle?.takeIf { it.isNotBlank() }?.let {")
            .substringBefore("Spacer(Modifier.height(7.mpx))")
        assertTrue(liveTitleRow.contains("widthIn(max = 240.mpx)"))
        assertTrue(liveTitleRow.contains("modifier = Modifier.weight(1f)"))
    }

    @Test
    fun `now playing details stay readable against extreme frames across glass settings`() {
        for (light in listOf(false, true)) {
            val paper = Color(244, 247, 245)
            val tint = if (light) paper else Color.Black
            val worstVideo = if (light) Color.Black else Color.White
            val ink = if (light) Color(0xFF0F1A16) else Color.White
            val shadeScale = if (light) 1.15f else 1f
            val scrim = tint.copy(alpha = PLAYER_HUD_SCRIM_ALPHA * shadeScale).compositeOver(worstVideo)
            for (alpha in 0..100 step 5) for (blur in listOf(0, 1, 25, 50, 75, 100)) {
                val panel = playerGlassSpec(
                    kind = PlayerGlassKind.PANEL,
                    glassEnabled = true,
                    glassAlpha = alpha / 100f,
                    blurPct = blur,
                    isLight = light,
                    platformSupportsBackdropBlur = false,
                )
                val plateLimit = if (light) Color.Black else Color.White
                val background = tint.copy(alpha = NOW_PLAYING_HEADER_WASH_ALPHA * shadeScale).compositeOver(
                    panel.sheen.compositeOver(
                        plateLimit.copy(alpha = panel.plateAlpha).compositeOver(panel.fill.compositeOver(scrim))
                    )
                )
                val detail = ink.copy(alpha = NOW_PLAYING_DETAIL_ALPHA).compositeOver(background)
                assertTrue("light=$light opacity=$alpha blur=$blur", contrastRatio(detail, background) >= 4.5f)
            }
        }
    }

    @Test
    fun `back dialogs and remote focus handling survive the restyle`() {
        val hud = moduleFile("src/main/java/tv/own/owntv/player/PlayerHud.kt").readText()
        assertTrue(hud.contains("BackHandler(enabled = controlsVisible && !forceShow && !chromeSuppressed)"))
        assertTrue(hud.contains("BackHandler(enabled = digitsActive && !chromeSuppressed)"))
        assertTrue(hud.contains("when (dialog)"))
        assertTrue(hud.contains("PlayerOkOutcome.SHOW_CONTROLS"))
        assertTrue(hud.contains("PlayerOkOutcome.CHANNEL_LIST"))
        assertTrue(hud.contains("isPlayerOkKey(e.key)"))
        // The primary control still owns the same FocusRequester the focus hand-back uses.
        assertTrue(hud.contains("playFocus"))
        val chrome = moduleFile("src/main/java/tv/own/owntv/player/PlayerHudChrome.kt").readText()
        assertTrue(chrome.contains("focusRequester(playFocus)"))
        assertTrue(chrome.contains("focusGroup()"))
    }

    private fun contrastRatio(
        foreground: androidx.compose.ui.graphics.Color,
        background: androidx.compose.ui.graphics.Color,
    ): Float {
        fun linear(channel: Float): Float =
            if (channel <= 0.04045f) channel / 12.92f else ((channel + 0.055f) / 1.055f).toDouble().pow(2.4).toFloat()
        fun luminance(color: androidx.compose.ui.graphics.Color) =
            0.2126f * linear(color.red) + 0.7152f * linear(color.green) + 0.0722f * linear(color.blue)
        val a = luminance(foreground)
        val b = luminance(background)
        return (maxOf(a, b) + 0.05f) / (minOf(a, b) + 0.05f)
    }

    private fun moduleFile(relative: String): File =
        listOf(File(""), File("app"), File("android/app"))
            .map { it.absoluteFile }
            .firstOrNull { File(it, "src/main/AndroidManifest.xml").isFile }
            ?.let { File(it, relative) }
            ?: error("cannot locate the :app module from ${File("").absolutePath}")
}
