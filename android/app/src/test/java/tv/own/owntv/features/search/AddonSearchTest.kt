package tv.own.owntv.features.search

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.core.database.entity.ChannelEntity

class AddonSearchTest {
    private fun row(id: Long, name: String) = ChannelEntity(
        id = id, sourceId = 0, categoryId = null, name = name, streamUrl = "", remoteId = null,
    )

    @Test fun `matches cached names case insensitively and ignores blanks`() {
        val rows = listOf(row(-1, "Star One"), row(-2, "News"), row(-3, "Star Sports"))
        assertEquals(listOf(-1L, -3L), addonSearchMatches(rows, "star").map { it.id })
        assertTrue(addonSearchMatches(rows, "  ").isEmpty())
    }

    @Test fun `curated channels use only selected addon projection`() {
        val room = row(12, "Room channel")
        val addon = row(-42, "Add-on channel")

        assertEquals(listOf(addon), addonCuratedChannels(addonSelected = true, channelsIntent = true, channels = listOf(addon)))
        assertTrue(addonCuratedChannels(addonSelected = false, channelsIntent = true, channels = listOf(room)).isEmpty())
        assertTrue(addonCuratedChannels(addonSelected = true, channelsIntent = false, channels = listOf(addon)).isEmpty())
    }

    @Test fun `search result does not replace ephemeral ids with room identities`() {
        val row = row(-42, "Star")
        assertEquals(row, addonSearchMatches(listOf(row), "star").single())
        assertTrue(addonSearchMatches(listOf(row), "unmatched").isEmpty())
    }
}
