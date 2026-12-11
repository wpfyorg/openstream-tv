package tv.own.owntv.features.epg

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.core.settings.SettingsRepository.GuideSort

class EpgFavoriteReloadTest {
    @Test fun `a favourite can reorder Provider and Live TV rows as well as Favourites`() {
        assertTrue(favoriteChangeReordersGuide(GuideSort.FAVORITES))
        assertTrue(favoriteChangeReordersGuide(GuideSort.PROVIDER))
        assertTrue(favoriteChangeReordersGuide(GuideSort.LIVE_TV))
    }

    @Test fun `A-Z and Catch-up keep their independent order on a favourite toggle`() {
        assertFalse(favoriteChangeReordersGuide(GuideSort.ALPHA))
        assertFalse(favoriteChangeReordersGuide(GuideSort.CATCHUP))
    }
}
