package tv.own.owntv.features.shell

import org.junit.Assert.assertEquals
import org.junit.Test
import tv.own.owntv.core.database.entity.SourceEntity
import tv.own.owntv.core.model.SourceType

class PlaylistFilterTest {

    private fun source(id: Long, name: String = "source-$id") = SourceEntity(
        id = id,
        name = name,
        type = SourceType.M3U,
        url = "https://playlist.example/$id.m3u",
        syncLive = true,
        createdAt = 0,
    )

    @Test
    fun `a default that is no longer visible falls back to all playlists`() {
        val visible = listOf(source(1), source(2))
        assertEquals(-1L, visibleActivePlaylistId(3, visible))
    }

    @Test
    fun `a visible playlist default is preserved`() {
        val visible = listOf(source(1), source(2))
        assertEquals(2L, visibleActivePlaylistId(2, visible))
    }

    @Test
    fun `all playlists and no default stay all playlists`() {
        val visible = listOf(source(1), source(2))
        assertEquals(-1L, visibleActivePlaylistId(-1, visible))
        assertEquals(-1L, visibleActivePlaylistId(0, visible))
    }
}
