package tv.own.owntv.player

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Offline source-contract coverage for the fullscreen-only live recents strip and logo fallback. */
class PlayerHudLiveStripContractTest {
    private val moduleDir: File = listOf(File(""), File("app"), File("android/app"))
        .map { it.absoluteFile }
        .firstOrNull { File(it, "src/main/AndroidManifest.xml").isFile }
        ?: error("cannot locate the :app module from ${File("").absolutePath}")

    private fun read(relative: String): String = File(moduleDir, relative).readText()

    @Test
    fun `channel artwork uses the shared logo loader and name fallback`() {
        val chrome = read("src/main/java/tv/own/owntv/player/PlayerHudChrome.kt")
        assertTrue(chrome.contains("ChannelLogoTile("))
        assertTrue(chrome.contains("logoUrl = channel.displayLogoUrl"))
        assertTrue(chrome.contains("(title ?: \"?\").take(3).uppercase()"))
        assertTrue(chrome.contains("channel.name.take(2).uppercase()"))
    }

    @Test
    fun `tall guide and recents panel leave the full transport and focus ring visible`() {
        val panelTop = 523
        val transportHeight = 176
        val gap = 16
        val top = playerHudTransportTop(1080, transportHeight, panelTop, gap)
        assertEquals(331, top)
        assertEquals(panelTop - gap, top + transportHeight)
    }

    @Test
    fun `short panel leaves the transport centered`() {
        assertEquals(452, playerHudTransportTop(1080, 176, 850, 16))
    }

    @Test
    fun `live dock has a D-pad route to recents without a decorative icon or a second live badge`() {
        val chrome = read("src/main/java/tv/own/owntv/player/PlayerHudChrome.kt")
        assertTrue(chrome.contains("down = volumeFocus"))
        assertTrue(chrome.contains("if (hasRecents) down = recentsFocus"))
        assertTrue(chrome.contains("Modifier.focusRequester(firstFocus)"))
        assertTrue(chrome.contains("focusProperties { up = returnFocus }"))
        assertFalse(chrome.substringAfter("fun RecentLiveChannelStrip").substringBefore("fun ChannelLogo").contains("OwnTVIcon.SPARKLE"))
        assertFalse(chrome.contains("LiveStateBadge("))
        assertTrue(chrome.contains("BehindLiveBadge(timeshiftOffsetSec)"))
    }

    @Test
    fun `recent channels are interactive only in the visible live HUD without dialogs`() {
        val hud = read("src/main/java/tv/own/owntv/player/PlayerHud.kt")
        val shell = read("src/main/java/tv/own/owntv/features/shell/OwnTVShell.kt")
        assertTrue(hud.contains("isLive && !inert && !showInfo && dialog == HudDialog.NONE"))
        assertTrue(hud.contains("recentChannels = if (isLive && !inert && !showInfo && dialog == HudDialog.NONE) recentLiveChannels else emptyList()"))
        assertTrue(hud.contains("guideHeader = liveEpgCard"))
        assertTrue(hud.contains("onSelectRecentLiveChannel"))
        assertTrue(shell.contains("playerMode != PlayerMode.FULLSCREEN || zapSource != MainSection.LIVE_TV"))
        assertTrue(shell.contains("liveVm.isVisibleToActiveProfile(it)"))
        assertTrue(shell.contains("if (liveVm.isVisibleToActiveProfile(channel))"))
        assertTrue(shell.contains("liveVm.ensurePlayingByIdAsync(channel.id)"))
        // The strip contract passes channel entities only; it does not expose stream URLs to UI.
        assertFalse(read("src/main/java/tv/own/owntv/player/PlayerHudChrome.kt").contains("channel.url"))
    }
}
