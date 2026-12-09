package tv.own.owntv.features.home

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import tv.own.owntv.core.database.entity.EpgProgrammeEntity

class HomeSpotlightProgrammeTest {
    @Test fun `home spotlight selects the airing interval and the next nonoverlapping show`() {
        val selected = homeSpotlightProgramme(listOf(
            entry(20, 40, "Next"), entry(6, 15, "Earlier overlap"),
            entry(8, 20, "Now"), entry(17, 25, "Later overlap"),
        ), now = 12)
        assertEquals("Now", selected.current?.title)
        assertEquals("Next", selected.next?.title)
    }

    @Test fun `expired or unavailable listings do not make a fake live title`() {
        assertNull(homeSpotlightProgramme(emptyList(), now = 10).current)
        val selected = homeSpotlightProgramme(listOf(
            entry(1, 10, "Expired"), entry(22, 20, "Invalid"), entry(20, 40, "Scheduled"),
        ), now = 10)
        assertNull(selected.current)
        assertEquals("Scheduled", selected.next?.title)
    }

    private fun entry(start: Long, stop: Long, title: String) = EpgProgrammeEntity(
        sourceId = 1L, epgChannelId = "fixture", startMs = start, stopMs = stop,
        title = title, description = null, contentHash = 0,
    )
}
