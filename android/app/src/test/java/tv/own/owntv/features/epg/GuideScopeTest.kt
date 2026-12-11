package tv.own.owntv.features.epg

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GuideScopeTest {

    @Test
    fun `all playlists keeps the merged guide read`() {
        assertNull(scopedGuideSourceIds(selectedSourceId = -1L, sourceIds = listOf(1L, 2L), epgSourceIds = listOf(-1L)))
        assertNull(scopedGuideSourceIds(selectedSourceId = 9L, sourceIds = listOf(1L, 2L), epgSourceIds = listOf(-1L)))
    }

    @Test
    fun `pending provider selection rejects all stored guide sources instead of becoming All`() {
        val scope = scopedGuideSourceIds(
            selectedSourceId = tv.own.owntv.providers.sync.SOURCE_SWITCH_PENDING_ID,
            sourceIds = listOf(1L, 2L),
            epgSourceIds = listOf(-1L),
        )

        assertEquals(emptySet<Long>(), scope)
        assertFalse(sourceAllowedInGuide(scope, 1L))
        assertFalse(sourceAllowedInGuide(scope, -1L))
    }

    @Test
    fun `the selected source and its explicit standalone guide are allowed`() {
        val scope = scopedGuideSourceIds(selectedSourceId = 2L, sourceIds = listOf(1L, 2L), epgSourceIds = listOf(-1L, -2L))

        assertEquals(setOf(2L, -1L, -2L), scope)
        assertTrue(sourceAllowedInGuide(scope, 2L))
        assertTrue(sourceAllowedInGuide(scope, -1L))
        // Another playlist with the same XMLTV id is not allowed to answer.
        assertFalse(sourceAllowedInGuide(scope, 1L))
    }

    @Test
    fun `a stale guide row from another playlist cannot take over the same EPG id`() {
        val rows = listOf(
            GuideRow(sourceId = 1L, epgId = "shared.news", title = "Old provider show"),
            GuideRow(sourceId = 2L, epgId = "shared.news", title = "Selected source show"),
        )
        val scope = scopedGuideSourceIds(selectedSourceId = 2L, sourceIds = listOf(1L, 2L), epgSourceIds = emptyList())

        val visible = rows.filter { sourceAllowedInGuide(scope, it.sourceId) }

        assertEquals(listOf("Selected source show"), visible.map { it.title })
    }

    private data class GuideRow(val sourceId: Long, val epgId: String, val title: String)
}
