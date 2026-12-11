package tv.own.owntv.features.live

import org.junit.Assert.assertEquals
import org.junit.Test
import tv.own.owntv.core.database.entity.ChannelEntity

class ChannelLineupOrderTest {
    private fun channel(
        id: Long,
        source: Long,
        name: String,
        position: Int,
        number: Int? = null,
    ) = ChannelEntity(
        id = id,
        sourceId = source,
        categoryId = null,
        name = name,
        streamUrl = "https://example.invalid/$id",
        number = number,
        sortOrder = position,
        remoteId = "provider-$id",
    )

    @Test
    fun `provider order uses profile source grouping and supplied positions not names or row ids`() {
        val input = listOf(
            channel(90, 20, "Zulu", 8, 80),
            channel(2, 10, "Yankee", 12, 120),
            channel(30, 10, "Alpha", 3, 30),
            channel(1, 20, "Beta", 1, 10),
            channel(40, 10, "Mike", 3, 31), // equal position: provider number breaks tie
            channel(5, 10, "Delta", -1, null), // missing position and number sorts last in source
        )

        assertEquals(
            listOf(30L, 40L, 2L, 5L, 1L, 90L),
            providerChannelOrder(input, sourceOrder = listOf(10, 20)).map { it.id },
        )
    }

    @Test
    fun `favorites float first while preserving provider ordering and visible-row filtering`() {
        val visible = listOf(
            channel(50, 10, "Zulu", 4, 40),
            channel(4, 10, "Alpha", 1, 10),
            channel(8, 20, "Beta", 0, null),
            channel(9, 20, "Hidden", -1, null),
        ).filterNot { it.id == 9L }

        assertEquals(
            listOf(50L, 8L, 4L),
            favoriteFirstProviderOrder(visible, listOf(10, 20), setOf(50, 8)).map { it.id },
        )
    }

    @Test
    fun `duplicate or absent provider metadata retains input order rather than using db ids`() {
        val input = listOf(
            channel(100, 10, "First", 2),
            channel(1, 10, "Second", 2),
            channel(50, 10, "Third", -1),
            channel(2, 10, "Fourth", -1),
        )

        assertEquals(listOf(100L, 1L, 50L, 2L), providerChannelOrder(input, listOf(10)).map { it.id })
    }
}
