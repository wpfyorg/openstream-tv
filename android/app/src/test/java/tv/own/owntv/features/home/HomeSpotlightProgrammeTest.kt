package tv.own.owntv.features.home

import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import tv.own.owntv.core.database.entity.EpgProgrammeEntity
import tv.own.owntv.core.parser.XtEpgEntry

class HomeSpotlightProgrammeTest {
    @Test fun `a resolved spotlight is reusable only while its current interval is airing`() {
        val resolved = HomeSpotlightProgramme(summary(10, 20, "Current"), summary(20, 30, "Next"))
        assertEquals(true, hasUsableSpotlightProgramme(resolved, now = 19))
        assertEquals(false, hasUsableSpotlightProgramme(resolved, now = 20))
        assertEquals(false, hasUsableSpotlightProgramme(HomeSpotlightProgramme(null, null), now = 19))
        val upcomingOnly = HomeSpotlightProgramme(null, summary(20, 60, "Soon"))
        assertEquals(true, hasUsableSpotlightProgramme(upcomingOnly, now = 19))
        assertEquals(false, hasUsableSpotlightProgramme(upcomingOnly, now = 20))
    }

    @Test fun `a guide correction for the focused channel invalidates its debounced result`() {
        val before = listOf(entry(10, 20, "Old title"))
        val corrected = listOf(entry(10, 20, "Updated title"))
        assertEquals("Updated title", homeSpotlightProgramme(corrected, now = 15).current?.title)
        assertEquals(false, before == corrected)
        val screen = File("src/main/java/tv/own/owntv/features/home/HomeScreen.kt").readText()
        org.junit.Assert.assertTrue(screen.contains("remember(liveSpotlight?.id, spotlightEntries)"))
        org.junit.Assert.assertTrue(screen.contains("LaunchedEffect(liveSpotlight?.id, spotlightEntries, homeClock)"))
    }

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

    @Test fun `spotlight lookup seeks past the overlapping candidate using the shifted end`() = runBlocking {
        val current = summary(50, 70, "Shifted current")
        val overlapping = summary(65, 75, "Shifted overlap")
        val selected = resolveHomeSpotlightNext(current, overlapping) { boundary ->
            assertEquals(70L, boundary)
            summary(70, 90, "Shifted boundary")
        }
        assertEquals("Shifted boundary", selected?.title)
    }

    @Test fun `spotlight uses a valid compact result or no-current fallback without another lookup`() = runBlocking {
        val next = summary(40, 60, "Already next")
        val noExtraLookup: suspend (Long) -> XtEpgEntry? = { error("unnecessary guide read") }
        assertEquals(next, resolveHomeSpotlightNext(summary(10, 40, "Current"), next, noExtraLookup))
        assertEquals(next, resolveHomeSpotlightNext(null, next, noExtraLookup))
    }

    @Test fun `spotlight next remains absent when no valid candidate clears current stop`() = runBlocking {
        val current = summary(10, 40, "Current")
        val overlapping = summary(35, 60, "Overlap")
        assertNull(resolveHomeSpotlightNext(current, overlapping) { null })
        assertNull(resolveHomeSpotlightNext(current, overlapping) { summary(40, 40, "Empty slot") })
    }

    private fun summary(start: Long, stop: Long, title: String) = XtEpgEntry(title, "", start, stop, 0)

    private fun entry(start: Long, stop: Long, title: String) = EpgProgrammeEntity(
        sourceId = 1L, epgChannelId = "fixture", startMs = start, stopMs = stop,
        title = title, description = null, contentHash = 0,
    )
}
