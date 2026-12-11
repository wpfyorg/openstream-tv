package tv.own.owntv.features.live

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.core.database.entity.ChannelEntity

class AddonSearchIdentityTest {
    private fun row(name: String) = ChannelEntity(
        id = -42L, sourceId = 0L, categoryId = null, name = name, streamUrl = "", remoteId = null,
    )

    @Test fun `a rebuilt equal row does not authorize an action from the previous projection`() {
        val oldProjectionRow = row("News")
        val rebuiltProjectionRow = row("News")

        assertEquals(oldProjectionRow, rebuiltProjectionRow)
        assertFalse(isCurrentAddonSearchResult(listOf(rebuiltProjectionRow), oldProjectionRow))
        assertTrue(isCurrentAddonSearchResult(listOf(rebuiltProjectionRow), rebuiltProjectionRow))
    }
}
