package tv.own.owntv.features.shell

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.features.shell.components.replayProgrammeCoversInstant

class RecentHandoffAndReplayHeaderTest {
    @Test
    fun `external recent handoff leaves fullscreen without resetting other player modes`() {
        assertEquals(PlayerMode.NONE, playerModeAfterExternalRecentHandoff(PlayerMode.FULLSCREEN))
        assertEquals(PlayerMode.MINI, playerModeAfterExternalRecentHandoff(PlayerMode.MINI))
        assertEquals(PlayerMode.AUDIO, playerModeAfterExternalRecentHandoff(PlayerMode.AUDIO))
        assertEquals(PlayerMode.NONE, playerModeAfterExternalRecentHandoff(PlayerMode.NONE))
    }

    @Test
    fun `recent selection uses only the VM-confirmed external handoff callback`() {
        val moduleDir = listOf(File(""), File("app"), File("android/app"))
            .map { it.absoluteFile }
            .firstOrNull { File(it, "src/main/AndroidManifest.xml").isFile }
            ?: error("cannot locate the :app module from ${File("").absolutePath}")
        val shell = File(moduleDir, "src/main/java/tv/own/owntv/features/shell/OwnTVShell.kt").readText()
        val selection = shell.substringAfter("val selectRecentHudChannel:").substringBefore("val historyNowPlaying")
        assertTrue(selection.contains("onExternalPlayback ="))
        assertTrue(selection.contains("if (playerMode == PlayerMode.FULLSCREEN)"))
        assertTrue(selection.contains("restoreFocus = true"))
        assertTrue(selection.contains("focusRail()"))
        assertFalse(selection.contains("exitPlayer()"))
        val live = File(moduleDir, "src/main/java/tv/own/owntv/features/live/LiveViewModel.kt").readText()
        val handoff = live.substringAfter("private suspend fun launchExternalChannel").substringBefore("fun ensurePlaying(")
        assertTrue(handoff.contains("val launched = externalPlayerLauncher.launch("))
        assertTrue(handoff.contains("if (launched) recordLiveHistory"))
        assertTrue(handoff.contains("return launched"))
        val pick = live.substringAfter("if (externalPlayerOn.value && channel.drmConfig == null)").substringBefore("tuned(channel)")
        assertTrue(pick.contains("if (launchExternalChannel(channel)) {\n                stopNativeTune()\n                onExternalPlayback?.invoke()"))
    }

    @Test
    fun `replay header uses only a programme covering the replay instant`() {
        val moduleDir = listOf(File(""), File("app"), File("android/app"))
            .map { it.absoluteFile }
            .firstOrNull { File(it, "src/main/AndroidManifest.xml").isFile }
            ?: error("cannot locate the :app module from ${File("").absolutePath}")
        val card = File(moduleDir, "src/main/java/tv/own/owntv/features/shell/components/LiveEpgCard.kt").readText()
        val header = card.substringAfter("fun LiveNowPlayingHeader(")
        assertTrue(header.contains("archive?.now?.takeIf"))
        assertTrue(header.contains("replayProgrammeCoversInstant(entry.startMs, entry.stopMs, replayAt)"))
        assertTrue(header.contains("?: channelName"))
        assertTrue(header.contains("primary?.takeIf { showProgress }"))
    }

    @Test
    fun `replay programme interval includes start and excludes stop`() {
        assertTrue(replayProgrammeCoversInstant(10_000L, 20_000L, 10_000L))
        assertTrue(replayProgrammeCoversInstant(10_000L, 20_000L, 19_999L))
        assertFalse(replayProgrammeCoversInstant(10_000L, 20_000L, 20_000L))
        assertFalse(replayProgrammeCoversInstant(10_000L, 20_000L, 9_999L))
        assertFalse(replayProgrammeCoversInstant(20_000L, 10_000L, 15_000L))
    }
}
