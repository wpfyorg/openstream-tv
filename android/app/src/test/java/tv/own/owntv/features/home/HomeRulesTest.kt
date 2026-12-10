package tv.own.owntv.features.home

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import tv.own.owntv.core.database.entity.ChannelEntity
import tv.own.owntv.core.home.GuideSliceState

class HomeRulesTest {

    @Test
    fun `pending source switch hides only published live rows immediately`() {
        val channel = ChannelEntity(
            id = 4, sourceId = 1, categoryId = 2, name = "Fixture",
            streamUrl = "http://fixture/live", remoteId = "fixture",
        )
        val state = HomeUiState(
            recentLive = listOf(channel), favoriteLive = listOf(channel),
            recentGuide = GuideSliceState(channels = listOf(channel), programmes = mapOf(4L to emptyList())),
            favoriteGuide = GuideSliceState(channels = listOf(channel), programmes = mapOf(4L to emptyList())),
        )

        val hidden = hideLiveHomeRows(state)

        assertEquals(emptyList<ChannelEntity>(), hidden.recentLive)
        assertEquals(emptyList<ChannelEntity>(), hidden.favoriteLive)
        assertEquals(emptyList<ChannelEntity>(), hidden.recentGuide.channels)
        assertEquals(emptyList<ChannelEntity>(), hidden.favoriteGuide.channels)
        assertEquals(emptyMap<Long, List<Nothing>>(), hidden.recentGuide.programmes)
        assertEquals(emptyMap<Long, List<Nothing>>(), hidden.favoriteGuide.programmes)
        assertEquals(state.favoriteMovies, hidden.favoriteMovies)
        assertEquals(state.favoriteSeries, hidden.favoriteSeries)
    }

    // --- Keep watching stills: TMDB backdrop → provider backdrop → poster → channel logo ---

    @Test
    fun tmdbBackdropWins() = assertEquals(HomeStill.Picture("tmdb"), homeStill("tmdb", "prov", "poster", null))

    @Test
    fun providerBackdropWhenNoTmdb() = assertEquals(HomeStill.Picture("prov"), homeStill(null, "prov", "poster", null))

    @Test
    fun posterIsCroppedWhenNoBackdrop() = assertEquals(HomeStill.Picture("poster"), homeStill(" ", null, "poster", null))

    @Test
    fun channelShowsItsLogo() = assertEquals(HomeStill.Logo("logo"), homeStill(null, null, null, "logo"))

    @Test
    fun nothingAtAll() = assertEquals(HomeStill.None, homeStill(null, "", null, ""))

    // --- the Trending pager ---

    @Test
    fun rightGoesToNext() = assertEquals(3, trendingPagerTarget(2, 6, 1))

    @Test
    fun rightOnLastWraps() = assertEquals(0, trendingPagerTarget(5, 6, 1))

    @Test
    fun leftGoesToPrevious() = assertEquals(1, trendingPagerTarget(2, 6, -1))

    @Test
    fun leftOnFirstIsNotThePagers() = assertNull(trendingPagerTarget(0, 6, -1))

    @Test
    fun singleTitleNeverPages() = assertNull(trendingPagerTarget(0, 1, 1))
}
