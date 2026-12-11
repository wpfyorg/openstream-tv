package tv.own.owntv.features.live

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import tv.own.owntv.core.database.entity.ChannelEntity

/**
 * Which channel a browse pane's native (provider) preview may take.
 *
 * The Guide's tile and Live TV's stage decide through this one function, so these cases pin the wiring
 * the owner's screenshot showed missing: a JioTV+ row was drawn with its logo and programme metadata but
 * no picture, because the pane only ever drove the playlist engine, which a provider marker must never
 * enter. Playlist rows stay on that shared engine, a highlight moved elsewhere releases the old tune at
 * once, and no picture is acquired while the pane may not show one (preview off, guide preview off, or a
 * full/mini player owning the surface).
 */
class NativePanePreviewTest {

    private fun channel(id: Long, streamUrl: String = "http://x/$id.ts") = ChannelEntity(
        id = id, sourceId = 1, categoryId = 10, name = "Ch $id",
        streamUrl = streamUrl, remoteId = "$id",
    )

    private val jio = channel(1, streamUrl = "provider://jiotvplus/1")
    private val playlist = channel(2)
    private val isProvider = { ch: ChannelEntity -> ch.id == jio.id }

    @Test
    fun `one selected row supplies the provider ID to preview and fullscreen`() {
        val selected = jio.copy(remoteId = "provider-channel-A", logoUrl = "https://fixture.invalid/logo.png")
        val target = selected.nativeTuneChannel()
        assertEquals("provider-channel-A", target.id)
        assertEquals(selected.name, target.name)
        assertEquals(selected.logoUrl, target.logoUrl)
        assertEquals(selected.id.toString(), selected.copy(remoteId = null).nativeTuneChannel().id)
    }

    @Test
    fun `a provider row on the pane channel is previewed natively`() {
        assertEquals(jio, nativePaneChannel(jio, isProvider, paneChannelId = jio.id, showVideo = true))
    }

    @Test
    fun `a playlist row keeps the shared playlist preview`() {
        assertNull(nativePaneChannel(playlist, isProvider, paneChannelId = playlist.id, showVideo = true))
    }

    @Test
    fun `nobody is previewed before the pane is asked to play, or after it was stopped`() {
        assertNull(nativePaneChannel(jio, isProvider, paneChannelId = null, showVideo = true))
    }

    @Test
    fun `another channel releases the old tune instead of leaving it under the new name`() {
        // The pane was asked for channel 3; the highlight (and the tile) moved on to the provider row.
        assertNull(nativePaneChannel(jio, isProvider, paneChannelId = 3L, showVideo = true))
        // …and the channel that did play no longer matches once the pane is asked for another.
        val next = channel(3, streamUrl = "provider://jiotvplus/3")
        assertNull(nativePaneChannel(jio, isProvider, paneChannelId = next.id, showVideo = true))
    }

    @Test
    fun `no picture while the pane may not show one`() {
        // Live preview off / guide preview off / full or mini player owns the surface (previewEnabled false).
        assertNull(nativePaneChannel(jio, isProvider, paneChannelId = jio.id, showVideo = false))
    }

    @Test
    fun `empty grid or cleared preview shows nothing`() {
        assertNull(nativePaneChannel(null, isProvider, paneChannelId = null, showVideo = true))
        assertNull(nativePaneChannel(null, isProvider, paneChannelId = jio.id, showVideo = true))
    }
}
