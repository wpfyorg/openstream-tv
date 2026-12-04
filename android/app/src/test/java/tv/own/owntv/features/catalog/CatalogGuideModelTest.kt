package tv.own.owntv.features.catalog

import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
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
    private val dayEnd = dayEndMillis(day, zone)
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
    fun `phone guide window dedupes only when the visible ids actually loaded`() {
        val loaded = phoneGuideWindow(
            visibleIds = listOf("a", "b"),
            attemptedIds = listOf("a", "b", "c"),
            coveredIds = setOf("a", "b", "c"),
            maxIds = 16,
        )
        assertTrue(!loaded.needsRequest)
        assertEquals(listOf("a", "b", "c"), loaded.requestIds)

        // Attempted but failed ids are not coverage: the same window asks again.
        val retry = phoneGuideWindow(
            visibleIds = listOf("a", "b"),
            attemptedIds = listOf("a", "b"),
            coveredIds = setOf("a"),
            maxIds = 16,
        )
        assertTrue(retry.needsRequest)
        assertEquals(listOf("a", "b"), retry.requestIds)

        // An empty viewport never requests.
        assertTrue(!phoneGuideWindow(emptyList(), listOf("a"), setOf("a"), 16).needsRequest)
    }

    @Test
    fun `phone guide window keeps the visible ids first and stays capped`() {
        val plan = phoneGuideWindow(
            visibleIds = listOf("new_1", "new_2", "seen"),
            attemptedIds = listOf("old_1", "old_2", "seen"),
            coveredIds = setOf("seen"),
            maxIds = 4,
        )

        assertTrue(plan.needsRequest)
        assertEquals(listOf("new_1", "new_2", "seen", "old_1"), plan.requestIds)

        // A window whose visible ids all landed needs no request even if older ids remain.
        val covered = phoneGuideWindow(
            visibleIds = listOf("seen"),
            attemptedIds = listOf("new_1", "new_2", "seen", "old_1"),
            coveredIds = setOf("seen"),
            maxIds = 4,
        )
        assertTrue(!covered.needsRequest)
    }

    @Test
    fun `phone guide window retries a channel the replacement window evicted`() {
        // A previous window covered a and b; a late replacement kept only b and failed, so the
        // published coverage was pruned to b. Scrolling back to a must ask again instead of
        // trusting the earlier a/b success.
        val plan = phoneGuideWindow(
            visibleIds = listOf("a", "b"),
            attemptedIds = listOf("b", "c"),
            coveredIds = setOf("b"),
            maxIds = 16,
        )

        assertTrue(plan.needsRequest)
        assertEquals(listOf("a", "b", "c"), plan.requestIds)

        // Once the read lands and covers both visible ids, scrolling back is deduplicated again.
        val covered = phoneGuideWindow(
            visibleIds = listOf("a", "b"),
            attemptedIds = listOf("a", "b", "c"),
            coveredIds = setOf("a", "b", "c"),
            maxIds = 16,
        )
        assertTrue(!covered.needsRequest)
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

        assertEquals(
            start + 11 * hour,
            stepProgrammeStart(programmes, start + 10 * hour, +1, start, dayEnd),
        )
        assertEquals(
            start + 10 * hour,
            stepProgrammeStart(programmes, start + 10 * hour, -1, start, dayEnd),
        )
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

        assertEquals(
            start + 11 * hour,
            stepProgrammeStart(programmes, "a", day, zone, start + 10 * hour, +1),
        )
        assertEquals(
            start + 10 * hour,
            stepProgrammeStart(programmes, "a", day, zone, start + 10 * hour, -1),
        )
        assertEquals(
            start + 11 * hour,
            stepProgrammeStart(programmes, "a", day, zone, start + 11 * hour, +1),
        )
        assertNull(
            stepProgrammeStart(programmes, "b", day, zone, start + 10 * hour, +1),
        )
    }

    @Test
    fun `stepping follows the intervals the lane draws when programmes overlap`() {
        val programmes = listOf(
            programme("a", "A", 10, 12),
            programme("a", "B", 11, 13),
        )
        val windowStart = start + 10 * hour
        val windowEnd = start + 14 * hour

        // The lane draws B from 12:00, where A's effective span ends, not from B's raw 11:00 start:
        // a raw-start step here used to leave the cursor inside A with no way forward.
        assertEquals(
            start + 12 * hour,
            stepProgrammeStart(programmes, start + 10 * hour, +1, start, dayEnd),
        )
        assertEquals(
            start + 10 * hour,
            stepProgrammeStart(programmes, start + 12 * hour, -1, start, dayEnd),
        )
        // Stepping from anywhere inside A's drawn span, or at rest on B, still lands on B at 12:00.
        assertEquals(
            start + 12 * hour,
            stepProgrammeStart(programmes, start + 11 * hour, +1, start, dayEnd),
        )
        assertEquals(
            start + 12 * hour,
            stepProgrammeStart(programmes, start + 12 * hour, +1, start, dayEnd),
        )
        // The cursor details share the drawn intervals: A covers 11:00 even though B started then.
        assertEquals("A", cursorProgramme(programmes, start + 11 * hour, windowStart, windowEnd)?.title)
        assertEquals("B", cursorProgramme(programmes, start + 12 * hour, windowStart, windowEnd)?.title)
    }

    @Test
    fun `stepping skips a programme fully covered by an earlier overlap`() {
        val programmes = listOf(
            programme("a", "A", 10, 12),
            programme("a", "B", 11, 13),
            programme("a", "Covered", 11, 12),
        )
        val windowStart = start + 10 * hour
        val windowEnd = start + 14 * hour

        // Covered never gets a drawn span of its own: stepping A -> B goes straight to 12:00 and
        // the cursor details never surface a programme the lane did not draw.
        assertEquals(
            start + 12 * hour,
            stepProgrammeStart(programmes, start + 10 * hour, +1, start, dayEnd),
        )
        assertEquals(
            start + 10 * hour,
            stepProgrammeStart(programmes, start + 12 * hour, -1, start, dayEnd),
        )
        assertEquals("A", cursorProgramme(programmes, start + 11 * hour, windowStart, windowEnd)?.title)
    }

    @Test
    fun `stepping crosses the visible window edge to the full-day effective start`() {
        val programmes = listOf(
            programme("a", "Before", 8, 11),
            programme("a", "Now", 10, 12),
            programme("a", "After", 15, 16),
        )
        val windowStart = start + 10 * hour
        val windowEnd = start + 14 * hour

        // The lane draws Before from 10:00, but its effective start on the day is 08:00. Stepping
        // back from Now's effective 11:00 start must leave the window so the cursor effect can
        // scroll back; a window-clipped step used to return 10:00 and clamp inside the window.
        val back = stepProgrammeStart(programmes, start + 11 * hour, -1, start, dayEnd)
        assertEquals(start + 8 * hour, back)
        assertTrue(back != null && back < windowStart)
        // Forward is the mirror: the step crosses the right edge to After's full-day 15:00 start.
        val forward = stepProgrammeStart(programmes, start + 11 * hour, +1, start, dayEnd)
        assertEquals(start + 15 * hour, forward)
        assertTrue(forward != null && forward >= windowEnd)
        // Drawing and the footer still normalize to the visible window, not the whole day.
        assertEquals("Before", cursorProgramme(programmes, start + 10 * hour, windowStart, windowEnd)?.title)
        assertEquals("Now", cursorProgramme(programmes, start + 11 * hour, windowStart, windowEnd)?.title)
    }

    @Test
    fun `stepping keeps gap behavior inside the selected day`() {
        val programmes = listOf(
            programme("a", "One", 10, 11),
            programme("a", "Two", 13, 14),
        )

        // A cursor resting in the gap steps to the next effective start, and back to the previous.
        assertEquals(
            start + 13 * hour,
            stepProgrammeStart(programmes, start + 12 * hour, +1, start, dayEnd),
        )
        assertEquals(
            start + 10 * hour,
            stepProgrammeStart(programmes, start + 12 * hour, -1, start, dayEnd),
        )
        // An empty channel still has nothing to step to.
        assertNull(stepProgrammeStart(emptyList(), start + 12 * hour, +1, start, dayEnd))
    }

    @Test
    fun `stepping forward before the first programme selects that first programme`() {
        val programmes = listOf(
            programme("a", "First", 10, 11),
            programme("a", "Second", 12, 13),
        )

        // The cursor is before every effective start, so no programme contains it. A forward step
        // used to treat that as resting on index zero and move on to Second, skipping First.
        assertEquals(
            start + 10 * hour,
            stepProgrammeStart(programmes, start + 9 * hour, +1, start, dayEnd),
        )
        assertEquals(
            start + 10 * hour,
            stepProgrammeStart(programmes, start + 10 * hour - 1, +1, start, dayEnd),
        )
        // Backward and zero deltas still clamp to that same first programme, and an empty channel
        // still has nowhere to go.
        assertEquals(
            start + 10 * hour,
            stepProgrammeStart(programmes, start + 9 * hour, -1, start, dayEnd),
        )
        assertEquals(
            start + 10 * hour,
            stepProgrammeStart(programmes, start + 9 * hour, 0, start, dayEnd),
        )
        assertNull(stepProgrammeStart(emptyList(), start + 9 * hour, +1, start, dayEnd))
    }

    @Test
    fun `stepping keeps a midnight crossing clipped to the next day`() {
        val programmes = listOf(
            programme("a", "Late", 22, 26),
            programme("a", "Morning", 6, 7),
        )
        val tomorrow = day.plusDays(1)
        val midnight = dayEndMillis(day, zone)
        val windowStart = midnight
        val windowEnd = midnight + 4 * hour

        // Only Late is on tomorrow, and its effective start is midnight (00:00-02:00); stepping
        // never reaches its raw 22:00 start on the previous day, in either direction.
        assertEquals(
            midnight,
            stepProgrammeStart(programmes, "a", tomorrow, zone, midnight, +1),
        )
        assertEquals(
            midnight,
            stepProgrammeStart(programmes, "a", tomorrow, zone, midnight + hour, -1),
        )
        // The footer stays window-clipped: at 01:00 tomorrow it still shows Late.
        assertEquals(
            "Late",
            cursorProgramme(programmes, "a", tomorrow, zone, midnight + hour, windowStart, windowEnd)?.title,
        )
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

    @Test
    fun `ruler keeps the first half hour tick after a Lord Howe spring gap`() {
        val lordHowe = ZoneId.of("Australia/Lord_Howe")
        // Lord Howe jumps from 02:00 to 02:30 on 2026-10-04, so the skipped 02:00 resolves forward
        // to the transition instant, which reads 02:30.
        val transition = LocalDateTime.of(2026, 10, 4, 2, 0).atZone(lordHowe).toInstant().toEpochMilli()
        val three = LocalDateTime.of(2026, 10, 4, 3, 0).atZone(lordHowe).toInstant().toEpochMilli()
        assertEquals(
            LocalDateTime.of(2026, 10, 4, 2, 30).atZone(lordHowe).toInstant().toEpochMilli(),
            transition,
        )

        // An exact tick boundary is left alone.
        assertEquals(transition, firstHalfHourAtOrAfter(transition, lordHowe))
        // Just after 02:30 the next tick is the real 03:00. Normalizing through the top of the hour
        // first resolved 02:00 forward to 02:30 and then added an elapsed hour, returning 03:30 and
        // dropping 03:00 from the ruler.
        assertEquals(three, firstHalfHourAtOrAfter(transition + 1, lordHowe))
        // A pre-gap non-boundary still resolves across the skipped half hour to 02:30, including
        // the last instant before the jump.
        assertEquals(transition, firstHalfHourAtOrAfter(transition - 15 * 60_000L, lordHowe))
        assertEquals(transition, firstHalfHourAtOrAfter(transition - 1, lordHowe))
    }

    @Test
    fun `ruler ticks stay ordered and on half hours across the Lord Howe spring gap`() {
        val lordHowe = ZoneId.of("Australia/Lord_Howe")
        val transition = LocalDateTime.of(2026, 10, 4, 2, 0).atZone(lordHowe).toInstant().toEpochMilli()

        // The ruler draws firstHalfHourAtOrAfter(windowStart) and then advances by elapsed
        // half-hours: 01:30, the gap's first real tick at 02:30, 03:00 and 03:30.
        var tick = firstHalfHourAtOrAfter(transition - 45 * 60_000L, lordHowe)
        val ticks = mutableListOf(tick)
        repeat(3) {
            tick += 30 * 60_000L
            ticks += tick
        }

        assertEquals(transition, ticks[1])
        assertEquals(transition + 30 * 60_000L, ticks[2])
        assertTrue(ticks.zipWithNext().all { (earlier, later) -> later > earlier })
        ticks.forEach { value ->
            val local = Instant.ofEpochMilli(value).atZone(lordHowe)
            assertEquals(0, local.minute % 30)
            assertEquals(0, local.second)
            assertEquals(0, local.nano)
        }
    }
}
