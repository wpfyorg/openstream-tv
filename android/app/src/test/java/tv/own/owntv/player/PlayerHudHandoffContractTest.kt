package tv.own.owntv.player

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/** Offline source-contract regressions for keeping the fullscreen HUD alive during add-on handoff. */
class PlayerHudHandoffContractTest {
    private val moduleDir: File = listOf(File(""), File("app"), File("android/app"))
        .map { it.absoluteFile }
        .firstOrNull { File(it, "src/main/AndroidManifest.xml").isFile }
        ?: error("cannot locate the :app module from ${File("").absolutePath}")

    private fun read(relative: String): String = File(moduleDir, relative).readText()

    @Test
    fun `handoff suppresses chrome without resetting controls visibility state`() {
        val shell = read("src/main/java/tv/own/owntv/features/shell/OwnTVShell.kt")
        val hud = read("src/main/java/tv/own/owntv/player/PlayerHud.kt")

        assertTrue(shell.contains("if (isFull && !inPip) {"))
        assertTrue(shell.contains("chromeSuppressed = addonHandoff != null"))
        assertTrue(shell.contains("if (addonHandoff == null && showChannelList && isLiveChannel)"))
        val shellFullscreen = shell.substringAfter("if (isFull && !inPip) {").substringBefore("} else if (!inPip && addonHandoff == null)")
        assertTrue(shellFullscreen.contains("PlayerHud("))
        assertTrue(hud.contains("return@Box\n        }\n        if (!controlsVisible && !showNextCard)"))
        assertTrue(hud.contains("if (chromeSuppressed) return\n    when (dialog)"))
        assertTrue(hud.contains("if (forceShow && !chromeSuppressed) controlsVisible = true"))
        assertTrue(hud.contains("if (onTuneToNumber != null && !inert && !chromeSuppressed && dialog == HudDialog.NONE)"))
        assertTrue(hud.contains("BackHandler(enabled = controlsVisible && !forceShow && !chromeSuppressed)"))
        assertTrue(hud.contains("if (controlsVisible && !forceShow && !inert && !chromeSuppressed)"))
        assertTrue(hud.contains("if (dialog != HudDialog.NONE || inert || chromeSuppressed) return@LaunchedEffect"))
        assertTrue(hud.contains("Modifier.fillMaxSize().focusRequester(handoffFocus)"))
        assertTrue(hud.contains(".clearAndSetSemantics { hideFromAccessibility() }"))
    }

    @Test
    fun `dedicated channel keys remain owned by the mounted hud through handoff`() {
        val hud = read("src/main/java/tv/own/owntv/player/PlayerHud.kt")
        val shell = read("src/main/java/tv/own/owntv/features/shell/OwnTVShell.kt")
        val channelRouting = hud.substringAfter("if (canZap && (e.key == Key.ChannelUp || e.key == Key.ChannelDown))")
            .substringBefore("if (chromeSuppressed)")

        assertTrue(channelRouting.contains("zap(zapDirection(up = e.key == Key.ChannelUp, remoteOptions))"))
        assertTrue(channelRouting.contains("return@onPreviewKeyEvent true"))
        assertTrue(shell.contains("onChannelUp = zap?.let { z -> { z(-1) } }"))
        assertTrue(shell.contains("onChannelDown = zap?.let { z -> { z(1) } }"))
        assertTrue(shell.contains("chromeSuppressed = addonHandoff != null"))
    }
}
