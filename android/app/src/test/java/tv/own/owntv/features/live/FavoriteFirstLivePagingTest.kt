package tv.own.owntv.features.live

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FavoriteFirstLivePagingTest {
    @Test fun `SQL orders favourites before carrier position and never by name`() {
        val sql = favoriteFirstLiveQuery(listOf(30, 10, 20))
        assertTrue(sql.contains("ORDER BY (f.itemId IS NULL) ASC"))
        assertTrue(sql.contains("CASE c.sourceId WHEN ? THEN 0 WHEN ? THEN 1 WHEN ? THEN 2 ELSE 2147483647 END"))
        assertTrue(sql.contains("c.sortOrder ASC"))
        assertTrue(sql.contains("COALESCE(c.number, 2147483647) ASC"))
        assertFalse(sql.contains("ORDER BY name"))
        assertFalse(sql.contains("c.name ASC"))
    }

    @Test fun `bind arguments are profile then profile source order twice and no favourite IDs`() {
        assertEquals(listOf<Any>(7L, 30L, 10L, 20L, 30L, 10L, 20L), favoriteFirstLiveArgs(listOf(30, 10, 20), 7))
        assertEquals(listOf<Any>(1L, -1L, -1L), favoriteFirstLiveArgs(emptyList(), 1))
    }

    @Test fun `a profile switch cannot reuse the old favourite partition`() {
        val args = favoriteFirstLiveArgs(listOf(2, 1), 7)
        assertFalse(args == favoriteFirstLiveArgs(listOf(2, 1), 8))
    }
}
