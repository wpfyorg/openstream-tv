package tv.own.owntv.features.live

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.core.live.LiveBuiltIns
import tv.own.owntv.core.live.LiveKey

class LiveRailVisibilityTest {

    private fun keys(hasCatchup: Boolean, showAll: Boolean = true, showCatchup: Boolean = true) =
        LiveViewModel.railWithCatchup(hasCatchup, LiveBuiltIns(showAll, showCatchup)).map { it.key }

    @Test
    fun `defaults without catch-up are today's rail`() {
        val rail = LiveViewModel.railWithCatchup(false)
        assertSame(LiveViewModel.defaultRail, rail)
        assertEquals(listOf(LiveKey.Favorites, LiveKey.History, LiveKey.All), rail.map { it.key })
    }

    @Test
    fun `defaults with catch-up insert Catchup before All`() {
        assertEquals(
            listOf(LiveKey.Favorites, LiveKey.History, LiveKey.Catchup, LiveKey.All),
            keys(true),
        )
    }

    @Test
    fun `showAll false drops All only`() {
        assertEquals(listOf(LiveKey.Favorites, LiveKey.History), keys(false, showAll = false))
        assertEquals(
            listOf(LiveKey.Favorites, LiveKey.History, LiveKey.Catchup),
            keys(true, showAll = false),
        )
    }

    @Test
    fun `showCatchup false drops Catchup only even when hasCatchup`() {
        assertEquals(
            listOf(LiveKey.Favorites, LiveKey.History, LiveKey.All),
            keys(true, showCatchup = false),
        )
    }

    @Test
    fun `fallbackKey follows the rail as shown`() {
        val open = LiveRailItem(LiveKey.Folder(2), title = "B")
        assertEquals(LiveKey.All, LiveViewModel.fallbackKey(LiveViewModel.railWithCatchup(false) + open))
        assertEquals(LiveKey.Folder(2), LiveViewModel.fallbackKey(LiveViewModel.railWithCatchup(true, LiveBuiltIns(showAll = false)) + open))
    }

    @Test
    fun `scope shortcuts are exactly the built-ins the default rail shows`() {
        assertEquals(
            listOf(LiveKey.Favorites, LiveKey.History, LiveKey.All),
            liveScopeShortcuts(LiveViewModel.railWithCatchup(false)).map { it.key },
        )
        assertEquals(
            listOf(LiveKey.Favorites, LiveKey.History, LiveKey.Catchup, LiveKey.All),
            liveScopeShortcuts(LiveViewModel.railWithCatchup(true)).map { it.key },
        )
    }

    @Test
    fun `hiding all removes the all shortcut and hiding catch-up removes catch-up`() {
        assertEquals(
            listOf(LiveKey.Favorites, LiveKey.History),
            liveScopeShortcuts(LiveViewModel.railWithCatchup(false, LiveBuiltIns(showAll = false))).map { it.key },
        )
        assertEquals(
            listOf(LiveKey.Favorites, LiveKey.History, LiveKey.Catchup),
            liveScopeShortcuts(LiveViewModel.railWithCatchup(true, LiveBuiltIns(showAll = false))).map { it.key },
        )
        assertEquals(
            listOf(LiveKey.Favorites, LiveKey.History, LiveKey.All),
            liveScopeShortcuts(LiveViewModel.railWithCatchup(true, LiveBuiltIns(showCatchup = false))).map { it.key },
        )
        // Favorites and Recents are not configurable, so they always remain as shortcuts.
        assertEquals(
            listOf(LiveKey.Favorites, LiveKey.History),
            liveScopeShortcuts(
                LiveViewModel.railWithCatchup(false, LiveBuiltIns(showAll = false, showCatchup = false)),
            ).map { it.key },
        )
    }

    @Test
    fun `folders and user categories never become scope shortcuts`() {
        val rail = LiveViewModel.railWithCatchup(false) +
            LiveRailItem(LiveKey.Folder(7), title = "News") +
            LiveRailItem(LiveKey.Custom("mine"), title = "Mine")

        assertEquals(listOf(LiveKey.Favorites, LiveKey.History, LiveKey.All), liveScopeShortcuts(rail).map { it.key })
        assertTrue(liveScopeShortcuts(rail).all { it.title != "News" && it.title != "Mine" })
    }
}
