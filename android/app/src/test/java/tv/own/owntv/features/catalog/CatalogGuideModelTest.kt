package tv.own.owntv.features.catalog

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.providers.catalog.ProviderChannel
import tv.own.owntv.providers.catalog.ProviderProgramme

class CatalogGuideModelTest {
    private val zone = ZoneId.of("UTC")
    private val day = LocalDate.of(2026, 12, 4)
    private val start = dayStartMillis(day, zone)
    private val hour = 60L * 60L * 1000L

    private fun channel(
        id: String,
        category: String? = null,
        number: Int? = null,
    ) = ProviderChannel(id = id, name = "Channel $id", category = category, number = number)

    private fun programme(
        channelId: String,
        title: String,
        startHour: Int,
        endHour: Int,
        description: String? = null,
    ) = ProviderProgramme(
        channelId = channelId,
        title = title,
        startMillis = start + startHour * hour,
        endMillis = start + endHour * hour,
        description = description,
    )

    @Test
    fun `categories keep provider order and drop blanks and duplicates`() {
        val channels = listOf(
            channel("1", "News"),
            channel("2", "Sports"),
            channel("3", " News "),
            channel("4", null),
            channel("5", "   "),
            channel("6", "Movies"),
        )

        assertEquals(listOf("News", "Sports", "Movies"), categoriesFor(channels))
    }

    @Test
    fun `category filter uses trimmed categories and preserves catalogue order`() {
        val channels = listOf(channel("1", "News"), channel("2", "Sports"), channel("3", " News "))

        assertEquals(listOf("1", "3"), channelsInCategory(channels, "News").map { it.id })
        assertEquals(listOf("1", "2", "3"), channelsInCategory(channels, null).map { it.id })
    }

    @Test
    fun `selection keeps a valid channel and otherwise falls back to the first in category`() {
        val channels = listOf(channel("1", "News"), channel("2", "Sports"), channel("3", "News"))

        assertEquals("3", resolveSelectedChannelId(channels, "News", "3"))
        assertEquals("1", resolveSelectedChannelId(channels, "News", "2"))
        assertEquals(null, resolveSelectedChannelId(channels, "Music", "1"))
    }

    @Test
    fun `day filtering includes programmes crossing midnight and orders by start`() {
        val programmes = listOf(
            programme("a", "Late", 22, 26),
            programme("a", "Morning", 6, 7),
            programme("b", "Other", 8, 9),
        )

        val result = channelProgrammesForDay(programmes, "a", day, zone)

        assertEquals(listOf("Morning", "Late"), result.map { it.title })
        assertEquals(listOf("Late"), channelProgrammesForDay(programmes, "a", day.plusDays(1), zone).map { it.title })
    }

    @Test
    fun `programme at now is end exclusive and up next starts at the current end`() {
        val programmes = listOf(programme("a", "One", 10, 11), programme("a", "Two", 11, 12))

        assertEquals("One", programmeAt(programmes, start + 10 * hour)?.title)
        assertEquals("Two", programmeAt(programmes, start + 11 * hour)?.title)
        assertNull(programmeAt(programmes, start + 12 * hour))
        assertEquals("Two", nextProgramme(programmes, start + 11 * hour)?.title)
        assertEquals("One", nextProgramme(programmes, start + 10 * hour)?.title)
    }

    @Test
    fun `cursor prefers the current programme then the first in the window`() {
        val programmes = listOf(programme("a", "Early", 8, 9), programme("a", "Now", 10, 11))

        assertEquals(
            "Now",
            cursorProgramme(programmes, "a", day, zone, start + 10 * hour, start + 9 * hour, start + 13 * hour)?.title,
        )
        assertEquals(
            "Early",
            cursorProgramme(programmes, "a", day, zone, start + 1 * hour, start + 7 * hour, start + 13 * hour)?.title,
        )
        assertNull(cursorProgramme(programmes, "b", day, zone, start + 10 * hour, start + 9 * hour, start + 13 * hour))
    }

    @Test
    fun `cursor never pulls an off-window programme back after the window moved`() {
        val programmes = listOf(programme("a", "Early", 8, 9), programme("a", "Now", 10, 11))

        // The cursor was left at 08:30 after the window moved to 10:00-14:00: the anchor is now Now,
        // not the off-screen Early.
        assertEquals(
            "Now",
            cursorProgramme(
                programmes, "a", day, zone,
                start + 8 * hour + 30 * 60_000L,
                start + 10 * hour,
                start + 14 * hour,
            )?.title,
        )
        // A preferred time after the window picks the last programme inside it.
        assertEquals(
            "Now",
            cursorProgramme(
                programmes, "a", day, zone,
                start + 13 * hour,
                start + 9 * hour,
                start + 12 * hour,
            )?.title,
        )
    }

    @Test
    fun `cursor is null when no programme overlaps the visible window`() {
        val programmes = listOf(programme("a", "Dawn", 6, 7), programme("a", "Prime", 20, 21))

        // A late window must not pull the 06:00 programme into the footer; the guide shows its
        // select prompt until a programme actually overlaps the visible span.
        assertNull(cursorProgramme(programmes, start + 23 * hour, start + 22 * hour, start + 24 * hour))
        assertNull(
            cursorProgramme(
                programmes, "a", day, zone,
                start + 23 * hour,
                start + 22 * hour,
                start + 24 * hour,
            ),
        )
    }

    @Test
    fun `list overloads step and cursor without re-filtering a channel`() {
        val programmes = listOf(programme("a", "One", 10, 11), programme("a", "Two", 11, 12))

        assertEquals(start + 11 * hour, stepProgrammeStart(programmes, start + 10 * hour, +1))
        assertEquals(start + 10 * hour, stepProgrammeStart(programmes, start + 10 * hour, -1))
        assertEquals(
            "Two",
            cursorProgramme(programmes, start + 11 * hour, start + 10 * hour, start + 13 * hour)?.title,
        )
    }

    @Test
    fun `day programmes are grouped once per channel and sorted`() {
        val programmes = listOf(
            programme("b", "B2", 12, 13),
            programme("a", "A2", 11, 12),
            programme("a", "A1", 10, 11),
            programme("b", "Yesterday", -2, -1),
        )

        val byChannel = programmesByChannelForDay(programmes, day, zone)

        assertEquals(listOf("A1", "A2"), byChannel.getValue("a").map { it.title })
        assertEquals(listOf("B2"), byChannel.getValue("b").map { it.title })
        assertTrue(byChannel.keys.containsAll(setOf("a", "b")))
    }

    @Test
    fun `cursor opens on the clock today and on the day window tomorrow`() {
        val now = start + 10 * hour + 20 * 60_000L
        val tomorrow = day.plusDays(1)

        assertEquals(now, initialGuideCursor(day, now, zone))
        assertEquals(guideWindowStart(tomorrow, now, zone), initialGuideCursor(tomorrow, now, zone))
    }

    @Test
    fun `stepping the cursor stays inside the day`() {
        val programmes = listOf(programme("a", "One", 10, 11), programme("a", "Two", 11, 12))

        assertEquals(start + 11 * hour, stepProgrammeStart(programmes, "a", day, zone, start + 10 * hour, +1))
        assertEquals(start + 10 * hour, stepProgrammeStart(programmes, "a", day, zone, start + 10 * hour, -1))
        assertEquals(start + 11 * hour, stepProgrammeStart(programmes, "a", day, zone, start + 11 * hour, +1))
        assertNull(stepProgrammeStart(programmes, "b", day, zone, start + 10 * hour, +1))
    }

    @Test
    fun `window starts around now and always stays on the selected day`() {
        val now = start + 10 * hour + 20 * 60_000L
        val todayStart = guideWindowStart(day, now, zone)

        assertEquals(start + 9 * hour + 30 * 60_000L, todayStart)
        assertEquals(todayStart + GUIDE_WINDOW_MINUTES * 60_000L, guideWindowEnd(todayStart, day, zone))

        val tomorrow = day.plusDays(1)
        assertEquals(dayStartMillis(tomorrow, zone) + 6 * hour, guideWindowStart(tomorrow, now, zone))

        val last = clampWindowStart(dayStartMillis(tomorrow, zone) + 23 * hour, tomorrow, zone)
        assertEquals(dayEndMillis(tomorrow, zone) - GUIDE_WINDOW_MINUTES * 60_000L, last)
    }

    @Test
    fun `shifting the window clamps instead of crossing a day`() {
        val tomorrow = day.plusDays(1)
        val first = guideWindowStart(tomorrow, start + 10 * hour, zone)

        assertEquals(
            dayStartMillis(tomorrow, zone) + 4 * hour,
            shiftGuideWindow(first, -GUIDE_WINDOW_SHIFT_MINUTES, tomorrow, zone),
        )
        assertEquals(dayStartMillis(tomorrow, zone), shiftGuideWindow(first, -24 * 60, tomorrow, zone))
        assertEquals(
            dayEndMillis(tomorrow, zone) - GUIDE_WINDOW_MINUTES * 60_000L,
            shiftGuideWindow(first, 24 * 60, tomorrow, zone),
        )
    }

    @Test
    fun `window overlap is half open`() {
        val one = programme("a", "One", 10, 11)

        assertTrue(overlapsWindow(one, start + 9 * hour, start + 10 * hour + 1))
        assertTrue(!overlapsWindow(one, start + 11 * hour, start + 12 * hour))
        assertTrue(!overlapsWindow(one, start + 9 * hour, start + 10 * hour))
    }

    @Test
    fun `first half hour rounds forward and leaves a boundary alone`() {
        assertEquals(start + 10 * hour, firstHalfHourAtOrAfter(start + 10 * hour, zone))
        assertEquals(start + 10 * hour + 30 * 60_000L, firstHalfHourAtOrAfter(start + 10 * hour + 1, zone))
        assertEquals(
            Instant.ofEpochMilli(start + 10 * hour).atZone(zone).toLocalDate(),
            day,
        )
    }

    @Test
    fun `half hour boundaries follow a non-whole-hour local offset`() {
        val kathmandu = ZoneId.of("Asia/Kathmandu")
        val localDay = LocalDate.of(2026, 12, 4)
        val localStart = dayStartMillis(localDay, kathmandu)
        // 10:00 in Kathmandu is :15 past the hour in epoch minutes.
        val ten = localStart + 10 * hour
        assertEquals(localStart + 10 * hour, firstHalfHourAtOrAfter(ten, kathmandu))
        assertEquals(localStart + 10 * hour + 30 * 60_000L, firstHalfHourAtOrAfter(ten + 1, kathmandu))
    }
}
