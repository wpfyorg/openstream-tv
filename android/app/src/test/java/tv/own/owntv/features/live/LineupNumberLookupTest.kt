package tv.own.owntv.features.live

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.core.database.entity.ChannelEntity

class LineupNumberLookupTest {
    private fun channel(id: Long, source: Long = 1, name: String = "Channel $id", number: Int = 7) = ChannelEntity(
        id = id, sourceId = source, categoryId = null, name = name,
        streamUrl = "https://fixture.invalid/$id", number = number,
    )

    private fun lookup(
        number: Int = 7,
        current: Long = 1,
        sources: List<Long> = listOf(1, 2),
        candidates: Map<Long, List<ChannelEntity>>,
        zap: List<ChannelEntity> = emptyList(),
        visible: Set<Long> = candidates.values.flatten().map { it.id }.toSet(),
    ) = runBlocking {
        lookupLineupNumber(
            currentSource = current,
            sources = sources,
            number = number,
            zapContext = zap,
            find = { ids, requested -> candidates.filterKeys { it in ids }.values.flatten().filter { it.number == requested } },
            visible = { it.id in visible },
        )
    }

    @Test fun `the playing source answers first and a fallback source is searched only when it has no match`() {
        val one = channel(1)
        val two = channel(2, source = 2)
        assertEquals(LineupNumberMatch.One(one), lookup(candidates = mapOf(1L to listOf(one), 2L to listOf(two))))
        assertEquals(LineupNumberMatch.One(two), lookup(candidates = mapOf(2L to listOf(two))))
    }

    @Test fun `hidden and failed candidates are not returned as a number match`() {
        assertEquals(
            LineupNumberMatch.One(channel(2)),
            lookup(candidates = mapOf(1L to listOf(channel(1), channel(2))), visible = setOf(2)),
        )
        assertEquals(LineupNumberMatch.None, lookup(candidates = mapOf(1L to listOf(channel(1))), visible = emptySet()))
    }

    @Test fun `a duplicate number is ambiguous unless exactly one candidate is in the zap context`() {
        val a = channel(10, name = "Zulu")
        val b = channel(20, name = "Alpha")
        assertEquals(LineupNumberMatch.Many(2), lookup(candidates = mapOf(1L to listOf(a, b))))
        assertEquals(LineupNumberMatch.One(b), lookup(candidates = mapOf(1L to listOf(a, b)), zap = listOf(b)))
    }

    @Test fun `numbers come from the stored lineup not the visible position and a removed source is not searched`() {
        val row = channel(5, source = 9)
        assertEquals(LineupNumberMatch.None, lookup(current = 1, sources = listOf(1), candidates = mapOf(9L to listOf(row))))
        assertTrue(row.number == 7)
    }

    @Test fun `a different stored number is honoured and an absent number is not found`() {
        val eleven = channel(11, number = 11)
        val twelve = channel(12, source = 2, number = 12)
        val candidates = mapOf(1L to listOf(eleven), 2L to listOf(twelve))
        assertEquals(LineupNumberMatch.One(eleven), lookup(number = 11, candidates = candidates))
        assertEquals(LineupNumberMatch.One(twelve), lookup(number = 12, candidates = candidates))
        assertEquals(LineupNumberMatch.None, lookup(number = 9, candidates = candidates))
    }
}
