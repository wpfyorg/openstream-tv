package tv.own.owntv.features.sources

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.core.database.entity.SourceEntity
import tv.own.owntv.core.model.SourceType
import tv.own.owntv.providers.ProviderId
import tv.own.owntv.providers.sync.providerSourceUrl

class SourceInventoryTest {

    private fun playlist(id: Long, name: String, type: SourceType = SourceType.M3U) = SourceEntity(
        id = id,
        name = name,
        type = type,
        url = "https://private.example/$id",
        syncLive = true,
        createdAt = 0,
    )

    private fun projection(id: Long, provider: ProviderId) = SourceEntity(
        id = id,
        name = provider.name,
        type = SourceType.M3U,
        url = providerSourceUrl(provider),
        syncLive = true,
        createdAt = 0,
    )

    @Test
    fun `two Xtream accounts remain two rows by their own ids`() {
        val sources = listOf(
            playlist(11, "Living room", SourceType.XTREAM),
            playlist(12, "Bedroom", SourceType.XTREAM),
        )

        val inventory = buildSourceInventory(
            signedInProviders = emptyList(),
            activeProvider = null,
            sources = sources,
            defaultSourceId = 12,
            addonAvailable = false,
            addonSelected = false,
            includeAll = true,
        )

        val playlists = inventory.filter { it.kind == SourceInventoryKind.PLAYLIST }
        assertEquals(listOf(11L, 12L), playlists.map { it.sourceId })
        assertEquals(listOf("Living room", "Bedroom"), playlists.map { it.name })
        assertEquals(listOf(false, true), playlists.map { it.active })
    }

    @Test
    fun `provider add-ons and playlists share one ordered inventory without a duplicate projection`() {
        val sources = listOf(
            projection(91, ProviderId.JIOTV_PLUS),
            playlist(5, "House playlist"),
        )

        val inventory = buildSourceInventory(
            signedInProviders = listOf(ProviderId.JIOTV, ProviderId.JIOTV_PLUS),
            activeProvider = ProviderId.JIOTV_PLUS,
            sources = sources,
            defaultSourceId = 91,
            addonAvailable = true,
            addonSelected = false,
            includeAll = true,
        )

        assertEquals(
            listOf(
                SourceInventoryKind.PROVIDER,
                SourceInventoryKind.PROVIDER,
                SourceInventoryKind.ADDON,
                SourceInventoryKind.PLAYLIST,
                SourceInventoryKind.ALL,
            ),
            inventory.map { it.kind },
        )
        // JioTV+ first in this installation, and active.
        assertEquals(ProviderId.JIOTV_PLUS, inventory[0].provider)
        assertTrue(inventory[0].active)
        // The projection is not repeated as an ordinary playlist.
        assertEquals(listOf(5L), inventory.filter { it.kind == SourceInventoryKind.PLAYLIST }.map { it.sourceId })
        assertTrue(inventory.none { it.sourceId == 91L })
    }

    @Test
    fun `JioTV plus leads the provider rows when no provider is active`() {
        val inventory = buildSourceInventory(
            signedInProviders = listOf(ProviderId.JIOTV, ProviderId.JIOTV_PLUS),
            activeProvider = null,
            sources = emptyList(),
            defaultSourceId = -1,
            addonAvailable = false,
            addonSelected = false,
            includeAll = false,
        )

        assertEquals(
            listOf(ProviderId.JIOTV_PLUS, ProviderId.JIOTV),
            inventory.mapNotNull { it.provider },
        )
    }

    @Test
    fun `pending provider switch does not claim All is active`() {
        val inventory = buildSourceInventory(
            signedInProviders = listOf(ProviderId.JIOTV_PLUS),
            activeProvider = ProviderId.JIOTV_PLUS,
            sources = emptyList(),
            defaultSourceId = Long.MIN_VALUE,
            addonAvailable = false,
            addonSelected = false,
            includeAll = true,
        )

        assertTrue(inventory.none { it.active })
    }

    @Test
    fun `an unavailable or unauthorized add-on is not offered`() {
        val inventory = buildSourceInventory(
            signedInProviders = listOf(ProviderId.JIOTV_PLUS),
            activeProvider = ProviderId.JIOTV_PLUS,
            sources = listOf(projection(91, ProviderId.JIOTV_PLUS)),
            defaultSourceId = 91,
            addonAvailable = false,
            addonSelected = true,
            includeAll = true,
        )

        assertTrue(inventory.none { it.kind == SourceInventoryKind.ADDON })
        assertTrue(inventory.none { it.active })
    }

    @Test
    fun `add-on selection is the active row while the previous filter is remembered`() {
        val inventory = buildSourceInventory(
            signedInProviders = listOf(ProviderId.JIOTV_PLUS),
            activeProvider = ProviderId.JIOTV_PLUS,
            sources = listOf(projection(91, ProviderId.JIOTV_PLUS), playlist(5, "House playlist")),
            defaultSourceId = 5,
            addonAvailable = true,
            addonSelected = true,
            includeAll = true,
        )

        val active = inventory.filter { it.active }
        assertEquals(1, active.size)
        assertEquals(SourceInventoryKind.ADDON, active.single().kind)
        assertFalse(inventory.first { it.kind == SourceInventoryKind.PLAYLIST }.active)
    }
}
