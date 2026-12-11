package tv.own.owntv.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.core.database.dao.ChannelWithWatchedAt
import tv.own.owntv.core.database.entity.ChannelEntity

class RecentLiveChannelsTest {
    private fun watched(id: Long, at: Long, name: String = "Channel", source: Long = 1) =
        ChannelWithWatchedAt(ChannelEntity(id = id, sourceId = source, name = name, streamUrl = "", remoteId = id.toString()), at)

    @Test fun `playing Z excludes every Z and puts the latest X before Y even on a revisit`() {
        val y = watched(3, 13)
        val x = watched(2, 15, name = "same name", source = 2)
        val history = listOf(watched(2, 4), watched(1, 1), y, watched(1, 20), x, watched(4, 7, name = "same name"))
        assertEquals(listOf(2L, 3L, 4L), previousLiveHistory(history, 1).map { it.channel.id })
        assertEquals(x, previousLiveHistory(history, 1).first())
        // On the next tune the old Z becomes the first shortcut without waiting for another DB write.
        assertEquals(listOf(1L, 3L, 4L), previousLiveHistory(history, 2).map { it.channel.id })
        assertEquals(6, history.size)
    }

    @Test fun `filtering and deduplication happen before the twelve visible slots are filled`() {
        val history = (1L..18L).map { watched(it, it) } + watched(16, 40)
        val previous = previousLiveHistory(history, 18).map { it.channel }
        val rows = recentLiveRows(previous, expanded = true)
        assertEquals(listOf(6, 6), rows.map { it.size })
        assertEquals(listOf(16L, 17L, 15L, 14L, 13L, 12L, 11L, 10L, 9L, 8L, 7L, 6L), rows.flatten().map { it.id })
        assertEquals(rows.take(1), recentLiveRows(previous, expanded = false))
    }

    @Test fun `vertical navigation never targets a filler or uncomposed lower row`() {
        assertNull(lowerRecentSlot(0, 0))
        assertEquals(6, lowerRecentSlot(0, 3))
        assertEquals(8, lowerRecentSlot(5, 3))
        assertEquals(11, lowerRecentSlot(5, 6))
    }

    @Test fun `empty history stays empty and partial rows do not invent channels`() {
        val entries = (1L..8L).map { watched(it, 100) }
        assertTrue(recentLiveRows(previousLiveHistory(listOf(watched(1, 1)), 1).map { it.channel }, true).isEmpty())
        // Ties preserve DAO order rather than alphabetizing or comparing provider names.
        assertTrue(previousLiveHistory(entries, null).isEmpty())
        val previous = previousLiveHistory(entries, 99).map { it.channel }
        assertEquals((1L..8L).toList(), previous.map { it.id })
        assertEquals(listOf(6, 2), recentLiveRows(previous, true).map { it.size })
    }
}
