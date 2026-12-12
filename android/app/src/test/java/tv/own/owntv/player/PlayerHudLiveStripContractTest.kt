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
    fun `zap card follows the compact channel info design and retains guide progress`() {
        val chrome = read("src/main/java/tv/own/owntv/player/PlayerHudChrome.kt")
        val guide = read("src/main/java/tv/own/owntv/features/shell/components/LiveEpgCard.kt")
        val card = chrome.substringAfter("internal fun ChannelOsdCard(").substringBefore("internal fun ChannelCard(")
        assertTrue(card.contains("width(300.mpx)"))
        assertTrue(card.contains("LiveBadge(archive = false)"))
        assertTrue(card.contains("guide?.invoke()"))
        val zap = guide.substringAfter("fun ZapGuideLines(").substringBefore("private fun SlotLabel(")
        assertTrue(zap.contains("timeLeftText("))
        assertTrue(zap.contains("fillMaxWidth(progress)"))
        assertTrue(zap.contains("stringResource(R.string.ost_player_zap_next)"))
    }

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
        assertTrue(chrome.contains("if (it == 0) firstFocus else FocusRequester()"))
        assertTrue(chrome.contains(".focusRequester(cardFocus[index])"))
        assertTrue(chrome.contains("up = if (rowIndex == 0) returnFocus else cardFocus[index - RECENT_LIVE_COLUMNS]"))
        assertTrue(chrome.contains("lowerRecentSlot(columnIndex, visibleRows.getOrNull(1)?.size ?: 0)"))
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
        assertTrue(shell.contains("playerMode == PlayerMode.FULLSCREEN && zapSource == MainSection.LIVE_TV"))
        assertTrue(shell.contains("liveVm.observeHistoryChannels().collectLatest"))
        assertTrue(shell.contains("liveVm.isVisibleToActiveProfile(it.channel)"))
        assertTrue(shell.contains("liveVm.isVisibleToActiveProfile(channel) && channel.id != liveVm.playingChannel?.id"))
        assertTrue(shell.contains("liveVm.playingChannelId.collectAsStateWithLifecycle"))
        assertTrue(shell.contains("previousLiveHistory(eligibleHistory, playingLiveId)"))
        assertTrue(shell.contains("if (isTunedLive && historyChannels.isNotEmpty())"))
        val recentPick = shell.substringAfter("val selectRecentHudChannel:").substringBefore("val historyNowPlaying")
        assertTrue(recentPick.contains("liveVm.ensurePlayingByIdAsync("))
        assertTrue(recentPick.contains("onExternalPlayback ="))
        // RecentLiveChannelsTest verifies actual MRU order, exclusion, backfill and grid sizes.
        // Guard the HUD wiring and the single current focus treatment here.
        val chrome = read("src/main/java/tv/own/owntv/player/PlayerHudChrome.kt")
        assertTrue(chrome.contains("recentLiveRows(channels, expanded)"))
        assertTrue(chrome.contains("visibleRows.count { it.isNotEmpty() } > 1"))
        assertTrue(chrome.contains("else 37.mpx"))
        assertFalse(chrome.contains("currentLiveChannelId"))
        assertTrue(chrome.contains("accent = hudFocus(ring = hudAccent)"))
        assertFalse(chrome.contains("channel.url"))
        val liveVm = read("src/main/java/tv/own/owntv/features/live/LiveViewModel.kt")
        assertTrue(liveVm.contains("fun observeHistoryChannels(limit: Int"))
        assertTrue(liveVm.contains("recentlyWatchedWithTimestampFiltered("))
        assertTrue(liveVm.contains("historyDao.record(WatchHistoryEntity(profileId = pid, mediaType = MediaType.LIVE"))
    }
}
