package tv.own.owntv.player

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.R

/**
 * Offline coverage for the Final Player's quality badge (design node `R0fNp`).
 *
 * The badge has no setting of its own: it names the tier of the resolution the engine is decoding
 * right now. Two things therefore have to be true, and both are checked here without a device —
 * the mapping covers every label the engines publish (through player-core's own `classifyResolution`,
 * the same function that produces `PlaybackEngine.videoRes`), and the badge is wired to that live
 * value in both the live status row and the film/episode metadata row.
 */
class PlayerQualityBadgeTest {

    @Test
    fun `engine labels map onto the four tiers the owner asked for`() {
        assertEquals(PlayerQualityTier.UHD, playerQualityTier("4K"))
        assertEquals(PlayerQualityTier.FHD, playerQualityTier("1440p"))
        assertEquals(PlayerQualityTier.FHD, playerQualityTier("1080p"))
        assertEquals(PlayerQualityTier.HD, playerQualityTier("720p"))
        assertEquals(PlayerQualityTier.SD, playerQualityTier("480p"))
        assertEquals(PlayerQualityTier.SD, playerQualityTier("360p"))
        // The labels are app strings (never hardcoded copy), one per tier.
        assertEquals(4, PlayerQualityTier.entries.map { it.labelRes }.distinct().size)
        assertEquals(R.string.ost_player_quality_sd, PlayerQualityTier.SD.labelRes)
        assertEquals(R.string.ost_player_quality_hd, PlayerQualityTier.HD.labelRes)
        assertEquals(R.string.ost_player_quality_fhd, PlayerQualityTier.FHD.labelRes)
        assertEquals(R.string.ost_player_quality_uhd, PlayerQualityTier.UHD.labelRes)
    }

    @Test
    fun `the tier covers every label the engines can publish`() {
        // This is the label set player-core's `classifyResolution` hands to `PlaybackEngine.videoRes`
        // (it is internal to that module, so the set is pinned here): 4K, then the 1440/1080/720/480
        // rungs, then "<height>p" for anything shorter.
        listOf("4K", "2160p").forEach { assertEquals(PlayerQualityTier.UHD, playerQualityTier(it)) }
        listOf("1440p", "1080p").forEach { assertEquals(PlayerQualityTier.FHD, playerQualityTier(it)) }
        assertEquals(PlayerQualityTier.HD, playerQualityTier("720p"))
        listOf("576p", "480p", "360p", "240p").forEach { assertEquals(PlayerQualityTier.SD, playerQualityTier(it)) }

        // ... and the badge agrees with the library's own idea of which labels are 4K, so the two
        // cannot drift: `isUltraHd` is player-core's public predicate on the same label.
        // ("2160p" is this badge's own tolerance; core prints "4K", so it is not part of the check.)
        listOf("4K", "1440p", "1080p", "720p", "480p", "360p").forEach { label ->
            assertEquals(
                "$label tier must match core's isUltraHd",
                isUltraHd(label),
                playerQualityTier(label) == PlayerQualityTier.UHD,
            )
        }
    }

    @Test
    fun `the ladder only ever steps up with the picture`() {
        val ladder = PlayerQualityTier.entries
        var previous = -1
        listOf(240, 360, 480, 576, 720, 900, 1080, 1440, 1600, 2160, 4320).forEach { height ->
            val tier = playerQualityTier("${height}p")!!
            val index = ladder.indexOf(tier)
            assertTrue("${height}p must not rank below the shorter frame", index >= previous)
            previous = index
        }
    }

    @Test
    fun `unknown or blank resolutions draw no badge rather than guessing`() {
        listOf(null, "", "   ", "auto", "—", "unknown", "p", "1080").forEach {
            assertNull("[$it] must not produce a tier", playerQualityTier(it))
        }
        // Forms the engines can legitimately print.
        assertEquals(PlayerQualityTier.FHD, playerQualityTier(" 1080P "))
        assertEquals(PlayerQualityTier.UHD, playerQualityTier("2160p"))
        assertEquals(PlayerQualityTier.FHD, playerQualityTier("1920x1080"))
        assertEquals(PlayerQualityTier.UHD, playerQualityTier("3840 × 2160"))
    }

    @Test
    fun `the badge is wired to the engine's live resolution on both player screens`() {
        val chrome = moduleFile("src/main/java/tv/own/owntv/player/PlayerHudChrome.kt").readText()
        val badge = moduleFile("src/main/java/tv/own/owntv/player/PlayerQualityBadge.kt").readText()
        // The one source of truth: the engine's own flow, collected in the top bar.
        assertTrue(chrome.contains("val res by player.videoRes.collectAsStateWithLifecycle()"))
        // Live: the design's Status Row, beside the live state.
        assertTrue(chrome.contains("val channelHeader = isLive || watchingMs != null"))
        assertTrue(chrome.contains("if (channelHeader) {\n                    chipRow()"))
        assertTrue(chrome.contains("LiveBadge(archive = watchingMs != null)"))
        assertTrue(chrome.contains("PlayerQualityBadge(videoRes = res)"))
        // Films and episodes: the metadata row, where the old gold 4K pill used to sit.
        assertTrue(chrome.contains("if (!channelHeader) PlayerQualityBadge(videoRes = res)"))
        assertTrue("the raw resolution chip is replaced by the badge", chrome.contains("chips.filterNot { it == res }"))
        assertTrue("the old gold pill is gone", !chrome.contains("UltraHdBadge"))
        // The badge itself resolves a tier from that value and never hard-codes one.
        assertTrue(badge.contains("playerQualityTier(videoRes)"))
        assertTrue(badge.contains("stringResource(tier.labelRes)"))
        // Its four labels are app strings, not inline copy, so translators can reach them.
        val strings = moduleFile("src/main/res/values/strings.xml").readText()
        listOf("ost_player_quality_sd", "ost_player_quality_hd", "ost_player_quality_fhd", "ost_player_quality_uhd")
            .forEach { assertTrue("$it must exist", strings.contains("name=\"$it\"")) }
    }

    private fun moduleFile(relative: String): File =
        listOf(File(""), File("app"), File("android/app"))
            .map { it.absoluteFile }
            .firstOrNull { File(it, "src/main/AndroidManifest.xml").isFile }
            ?.let { File(it, relative) }
            ?: error("cannot locate the :app module from ${File("").absolutePath}")
}
