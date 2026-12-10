package tv.own.owntv.features.home

import android.net.SyntheticUri
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import tv.own.owntv.core.database.entity.ChannelEntity
import tv.own.owntv.core.database.entity.MovieEntity
import tv.own.owntv.core.home.GuideSliceState
import tv.own.owntv.core.home.HeroItem
import tv.own.owntv.core.launcher.LauncherContinuationItem
import tv.own.owntv.core.launcher.LauncherContinuationKind
import tv.own.owntv.core.launcher.LauncherWatchNextType

class HomeRulesTest {

    @Test
    fun `pending source switch hides only published live rows immediately`() {
        val channel = ChannelEntity(
            id = 4, sourceId = 1, categoryId = 2, name = "Fixture",
            streamUrl = "http://fixture/live", remoteId = "fixture",
        )
        val firstMovie = movieHero(10, "First film")
        val secondMovie = movieHero(20, "Second film")
        val state = HomeUiState(
            heroItems = listOf(firstMovie, HeroItem.LiveHero(channel, watchedAt = 3L), secondMovie),
            activeHeroIndex = 2,
            favoriteMovies = listOf(firstMovie.movie, secondMovie.movie),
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
        assertEquals(listOf(firstMovie, secondMovie), hidden.heroItems)
        assertEquals(1, hidden.activeHeroIndex)
        assertEquals(secondMovie, hidden.heroItems[hidden.activeHeroIndex])

        val selectedLive = hideLiveHomeRows(state.copy(activeHeroIndex = 1))
        assertEquals(listOf(firstMovie, secondMovie), selectedLive.heroItems)
        assertEquals(0, selectedLive.activeHeroIndex)
        assertEquals(firstMovie, selectedLive.heroItems[selectedLive.activeHeroIndex])
    }

    private fun movieHero(id: Long, title: String): HeroItem.MovieHero = HeroItem.MovieHero(
        movie = MovieEntity(id = id, sourceId = 1, name = title, streamUrl = "http://fixture/movie/$id"),
        item = LauncherContinuationItem(
            kind = LauncherContinuationKind.MOVIE,
            sourceItemId = id,
            targetItemId = id,
            stableKey = "movie:$id",
            title = title,
            playbackUri = SyntheticUri("http://fixture/movie/$id"),
            lastEngagementAt = 2L,
            durationMs = 120_000L,
            positionMs = 20_000L,
            watchNextType = LauncherWatchNextType.CONTINUE,
        ),
    )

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
