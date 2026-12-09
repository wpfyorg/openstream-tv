package tv.own.owntv.features.live

import androidx.paging.PagingConfig
import androidx.paging.PagingSource
import androidx.paging.PagingSource.LoadParams
import androidx.paging.PagingSource.LoadResult
import androidx.paging.PagingState
import java.io.IOException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.core.database.entity.ChannelEntity
import tv.own.owntv.core.live.LiveKey

/**
 * Offline regression tests for the Live TV browse filters: the Favorites / Recents / All channels
 * scopes stay as they were, the All topics and All countries resets fall back to the unfiltered
 * list, a topic and the country intersect instead of replacing each other, and the country join
 * never guesses — a channel is in a country only when the provider's own rows carry the metadata
 * id. The paging tests pin the filtered walk: it must keep the underlying query's order (recents
 * are newest-first), stop only at a full page, and resume without skipping or duplicating rows.
 */
class LiveBrowseFiltersTest {

    private fun channel(
        id: Long,
        sourceId: Long = 1,
        category: Long? = null,
        remoteId: String = "r$id",
    ) = ChannelEntity(
        id = id, sourceId = sourceId, categoryId = category, name = "Ch $id",
        streamUrl = "http://x/$id.ts", remoteId = remoteId,
    )

    // --- All / reset / default --------------------------------------------------------------

    @Test
    fun `the default is all topics in all countries and hides nothing`() {
        val filters = LiveBrowseFilters()

        assertEquals(null, filters.topicId)
        assertEquals(null, filters.countryCode)
        assertEquals(LiveBrowseFilters(), filters.available(topicIds = setOf(1, 2), countryCodes = setOf("US")))

        val match = LiveBrowseMatch()
        assertFalse(match.active)
        // Every channel stays listed under All countries, including ones no metadata row covers.
        assertTrue(match.includes(channel(1)))
        assertTrue(match.includes(channel(2, remoteId = "not-in-any-metadata")))
    }

    @Test
    fun `stale topic and country selections fall back to all when they disappear`() {
        val selected = LiveBrowseFilters(topicId = 7, countryCode = "IN")

        assertEquals(LiveBrowseFilters(), selected.available(topicIds = setOf(3), countryCodes = emptySet()))
        // Each resets independently: a topic that still exists survives a lost country, and the
        // other way round. The country list is empty whenever the filter is hidden, so switching
        // away from the provider's source also drops a chosen country.
        assertEquals(LiveBrowseFilters(topicId = 7), selected.available(setOf(7), emptySet()))
        assertEquals(LiveBrowseFilters(countryCode = "IN"), selected.available(emptySet(), setOf("IN")))
    }

    @Test
    fun `available topics and countries keep the user's selection`() {
        val selected = LiveBrowseFilters(topicId = 7, countryCode = "IN")

        assertEquals(selected, selected.available(setOf(7), setOf("IN")))
        // A country the metadata never listed is not offered or kept: no guessing.
        assertEquals(LiveBrowseFilters(topicId = 7), selected.available(setOf(7), setOf("US")))
    }

    // --- Country and topic intersection -----------------------------------------------------

    @Test
    fun `a topic and a country intersect so a channel must match both`() {
        val match = LiveBrowseMatch(
            topicId = 10,
            countryChannelIds = setOf("r1", "r4"),
            countrySourceId = 5,
        )

        assertTrue(match.active)
        assertTrue(match.includes(channel(1, sourceId = 5, category = 10, remoteId = "r1")))
        // Right country, wrong topic.
        assertFalse(match.includes(channel(2, sourceId = 5, category = 11, remoteId = "r1")))
        // Right topic, other country or missing from the metadata join.
        assertFalse(match.includes(channel(3, sourceId = 5, category = 10, remoteId = "r3")))
        assertTrue(match.includes(channel(4, sourceId = 5, category = 10, remoteId = "r4")))
    }

    @Test
    fun `a country matches only its own source rows so remote ids cannot collide`() {
        val match = LiveBrowseMatch(countryChannelIds = setOf("r1"), countrySourceId = 5)

        // Another playlist or provider reusing the same remote id is not that country's channel.
        assertFalse(match.includes(channel(9, sourceId = 6, remoteId = "r1")))
        // The provider's own rows need the metadata id to appear at all.
        assertFalse(match.includes(channel(1, sourceId = 5, remoteId = "r2")))
        assertTrue(match.includes(channel(1, sourceId = 5, remoteId = "r1")))
    }

    // --- Scope transitions: a folder and a topic cannot both pick the category -----------------

    private fun selection(scope: LiveKey = LiveKey.All, filters: LiveBrowseFilters = LiveBrowseFilters()) =
        LiveBrowseSelection(scope, filters)

    @Test
    fun `opening a folder then choosing a disjoint topic leaves the folder for all channels`() {
        val selection = selection(filters = LiveBrowseFilters(countryCode = "IN"))
            .withScope(LiveKey.Folder(10))
            .withTopic(20)

        // Folder 10 + topic 20 would only ever be empty: the topic becomes the category selection
        // and the scope moves to All channels, with the country untouched.
        assertEquals(LiveKey.All, selection.scope)
        assertEquals(LiveBrowseFilters(topicId = 20, countryCode = "IN"), selection.filters)
    }

    @Test
    fun `choosing a topic then opening a folder replaces the topic`() {
        val selection = selection(filters = LiveBrowseFilters(countryCode = "IN"))
            .withTopic(20)
            .withScope(LiveKey.Folder(10))

        // The folder already selects the category; the disjoint topic gives way, the country stays.
        assertEquals(LiveKey.Folder(10), selection.scope)
        assertEquals(LiveBrowseFilters(countryCode = "IN"), selection.filters)
    }

    @Test
    fun `favorites recents catchup and all keep a topic because they are sets, not categories`() {
        listOf(LiveKey.Favorites, LiveKey.History, LiveKey.Catchup, LiveKey.All).forEach { scope ->
            val selection = selection(scope, LiveBrowseFilters(countryCode = "US")).withTopic(20)

            assertEquals(scope, selection.scope)
            assertEquals(LiveBrowseFilters(topicId = 20, countryCode = "US"), selection.filters)
        }
    }

    @Test
    fun `all topics keeps the open folder`() {
        val selection = selection().withScope(LiveKey.Folder(10)).withTopic(null)

        assertEquals(LiveKey.Folder(10), selection.scope)
        assertEquals(LiveBrowseFilters(), selection.filters)
    }

    @Test
    fun `reopening the folder that is also the selected topic drops the redundant topic`() {
        val selection = selection().withTopic(10).withScope(LiveKey.Folder(10))

        assertEquals(LiveKey.Folder(10), selection.scope)
        assertEquals(LiveBrowseFilters(), selection.filters)
    }

    @Test
    fun `a hidden all is kept only while a topic needs it`() {
        assertTrue(topicKeepsHiddenAll(LiveKey.All, 20))
        assertFalse(topicKeepsHiddenAll(LiveKey.All, null))
        assertFalse(topicKeepsHiddenAll(LiveKey.Favorites, 20))
        assertFalse(topicKeepsHiddenAll(LiveKey.History, 20))
        assertFalse(topicKeepsHiddenAll(LiveKey.Folder(10), 20))
    }

    @Test
    fun `a topic is only effective while the rail offers its open folder`() {
        val rail = listOf(LiveRailItem(LiveKey.Folder(1)), LiveRailItem(LiveKey.Folder(2), sealed = true))

        assertEquals(1L, availableTopic(1, rail))
        assertEquals(null, availableTopic(2, rail))
        assertEquals(null, availableTopic(null, rail))
    }

    @Test
    fun `resetting to All topics keeps the country filter`() {
        val selection = selection(LiveKey.All, LiveBrowseFilters(topicId = 20, countryCode = "IN")).withTopic(null)

        assertEquals(LiveKey.All, selection.scope)
        assertEquals(LiveBrowseFilters(countryCode = "IN"), selection.filters)
    }

    // --- The More-screen pin: a placement under the pin, then release -------------------------

    @Test
    fun `a pinned placement on a folder is released through the folder-topic invariant`() {
        val pin = LiveBrowsePin()
        // Browsing All channels with a topic; More pins Live on Favorites.
        pin.lock(LiveKey.Favorites, currentScope = LiveKey.All)
        // While pinned the app parks the browse section on the playing channel's folder.
        pin.place(LiveKey.Folder(10))

        val restored = pin.release(LiveBrowseFilters(topicId = 20, countryCode = "IN"))

        // Restoring the placed folder now applies the same rule a user pick does: the folder
        // replaces the disjoint topic, and the country survives the pin.
        assertEquals(LiveKey.Folder(10), restored?.scope)
        assertEquals(LiveBrowseFilters(countryCode = "IN"), restored?.filters)
    }

    @Test
    fun `a pinned placement on a set scope keeps the topic on release`() {
        val pin = LiveBrowsePin()
        pin.lock(LiveKey.Favorites, currentScope = LiveKey.History)
        pin.place(LiveKey.All)

        val restored = pin.release(LiveBrowseFilters(topicId = 20, countryCode = "US"))

        assertEquals(LiveKey.All, restored?.scope)
        assertEquals(LiveBrowseFilters(topicId = 20, countryCode = "US"), restored?.filters)
    }

    @Test
    fun `a release without a pin restores nothing and a placement while unpinned is ignored`() {
        assertTrue(LiveBrowsePin().release(LiveBrowseFilters(topicId = 20)) == null)

        val pin = LiveBrowsePin()
        pin.place(LiveKey.Folder(10))
        assertTrue(pin.release(LiveBrowseFilters()) == null)
        assertEquals(null, pin.restoreKey)
    }

    @Test
    fun `a second pin keeps the scope the first pin must restore`() {
        val pin = LiveBrowsePin()
        pin.lock(LiveKey.Favorites, currentScope = LiveKey.All)
        pin.lock(LiveKey.History, currentScope = LiveKey.Folder(10))

        assertEquals(LiveKey.All, pin.release(LiveBrowseFilters())?.scope)
    }

    @Test
    fun `a lost remembered folder is replaced by its fallback before release`() {
        val pin = LiveBrowsePin()
        pin.lock(LiveKey.Favorites, currentScope = LiveKey.Folder(10))
        pin.replaceRestore(LiveKey.All)

        assertEquals(LiveKey.All, pin.release(LiveBrowseFilters(topicId = 20))?.scope)
    }

    // --- The filtered walk over the ordered query -------------------------------------------

    /**
     * An upstream shaped like Room 2.8.5's [androidx.room.paging.LimitOffsetPagingSource] (the
     * androidx.room:room-paging in this project), not a naive "key is the slice start" source.
     *
     * Room's [androidx.room.paging.util.RoomPagingUtil] treats an Append key as the slice start but
     * a Prepend key as its *exclusive end*: a prepend at key K loads [max(0, K - loadSize), K). It
     * returns the loaded slice's start as prevKey when that start is above zero and the slice is
     * non-empty, and its exclusive end as nextKey only when a full requested page was returned and
     * rows remain after it. Refresh with a key is its offset (clamped to the last page near the
     * end); a refresh with a null key starts at the top. Keys stay Room offsets throughout.
     */
    private class OffsetSource(
        private val items: List<ChannelEntity>,
        private val failure: IOException? = null,
    ) : PagingSource<Int, ChannelEntity>() {
        var loads = 0

        override fun getRefreshKey(state: PagingState<Int, ChannelEntity>): Int? = null

        override suspend fun load(params: LoadParams<Int>): LoadResult<Int, ChannelEntity> {
            loads++
            failure?.let { return LoadResult.Error(it) }
            val itemCount = items.size
            val key = params.key ?: 0
            val limit = when (params) {
                is LoadParams.Prepend -> minOf(key, params.loadSize)
                else -> params.loadSize
            }
            val offset = when (params) {
                is LoadParams.Append -> key
                is LoadParams.Prepend -> if (key < params.loadSize) 0 else key - params.loadSize
                is LoadParams.Refresh ->
                    if (key >= itemCount - params.loadSize) maxOf(0, itemCount - params.loadSize) else key
            }
            if (limit <= 0 || offset >= itemCount) {
                return LoadResult.Page(emptyList(), null, null)
            }
            val end = minOf(offset + limit, itemCount)
            val data = items.subList(offset, end)
            val nextKey = if (data.size == limit && end < itemCount) end else null
            val prevKey = if (offset > 0 && data.isNotEmpty()) offset else null
            return LoadResult.Page(data, prevKey, nextKey)
        }
    }

    /** Newest first, ids 1..8; only the even ids match the filter. */
    private fun recentFirst() = (1L..8L).map { channel(it) }

    private val evenIds: (ChannelEntity) -> Boolean = { it.id % 2L == 0L }

    private fun refresh(key: Int? = null, loadSize: Int = 2) =
        LoadParams.Refresh(key, loadSize, false)

    private fun append(key: Int, loadSize: Int = 2) =
        LoadParams.Append(key, loadSize, false)

    private fun prepend(key: Int, loadSize: Int = 2) =
        LoadParams.Prepend(key, loadSize, false)

    @Suppress("UNCHECKED_CAST")
    private fun <T : Any> items(page: LoadResult.Page<Int, T>) = page.data

    @Test
    fun `a filtered load keeps the recent-first order while walking sparse pages`() = runBlocking {
        val upstream = OffsetSource(recentFirst())
        val filtered = LiveFilteredPagingSource(upstream, evenIds)

        val first = filtered.load(refresh()) as LoadResult.Page<Int, ChannelEntity>
        val second = filtered.load(append(first.nextKey!!)) as LoadResult.Page<Int, ChannelEntity>

        // 1..8 newest first, evens only, still newest first — no re-sorting, no duplicates.
        assertEquals(listOf(2L, 4L, 6L, 8L), (items(first) + items(second)).map { it.id })
    }

    @Test
    fun `a filtered load stops at a full page and the next append resumes without skipping`() = runBlocking {
        val upstream = OffsetSource(recentFirst())
        val filtered = LiveFilteredPagingSource(upstream, evenIds)

        val first = filtered.load(refresh()) as LoadResult.Page<Int, ChannelEntity>

        // Two raw pages (rows 0..3) hold only the two matches asked for; the walk stopped on a
        // full page and hands back the raw offset it stopped after, so nothing is skipped.
        assertEquals(listOf(2L, 4L), items(first).map { it.id })
        assertTrue("expected the raw resume key 4, got ${first.nextKey}", first.nextKey == 4)
        assertEquals(2, upstream.loads)

        val second = filtered.load(append(first.nextKey!!)) as LoadResult.Page<Int, ChannelEntity>
        assertEquals(listOf(6L, 8L), items(second).map { it.id })
        assertTrue("expected no further raw key, got ${second.nextKey}", second.nextKey == null)
        assertEquals(4, upstream.loads)
    }

    @Test
    fun `a filtered prepend walks back in order without skipping raw rows`() = runBlocking {
        val upstream = OffsetSource(recentFirst())
        val filtered = LiveFilteredPagingSource(upstream, evenIds)

        // Room reads a Prepend key as the exclusive end: Prepend(6) loads rows [4, 6) — ids 5,6,
        // leaving match 6 — then resumes at prevKey 4 and loads [2, 4) for match 4. The page is the
        // two raw rows Room would actually hand back, still in recency order.
        val page = filtered.load(prepend(6)) as LoadResult.Page<Int, ChannelEntity>

        assertEquals(listOf(4L, 6L), items(page).map { it.id })
        assertTrue("expected the raw resume key 2, got ${page.prevKey}", page.prevKey == 2)
        assertTrue("expected the exclusive end 6, got ${page.nextKey}", page.nextKey == 6)
        assertEquals(2, upstream.loads)
    }

    @Test
    fun `a deep refresh then prepend and append keeps Room offsets contiguous`() = runBlocking {
        val filtered = LiveFilteredPagingSource(OffsetSource(sparse()), everyFifth)

        // A refresh anchored at raw offset 20 loads [20, 30) to collect matches 25 and 30. Room gives
        // the slice start as prevKey and its exclusive end as nextKey.
        val refreshed = filtered.load(refresh(20, loadSize = 2)) as LoadResult.Page<Int, ChannelEntity>
        assertEquals(listOf(25L, 30L), items(refreshed).map { it.id })
        assertTrue("expected start 20, got ${refreshed.prevKey}", refreshed.prevKey == 20)
        assertTrue("expected end 30, got ${refreshed.nextKey}", refreshed.nextKey == 30)

        // Paging prepends at the first page's prevKey (Room's exclusive end for the older slice) and
        // appends at its nextKey; both walks stay on raw offsets.
        val prepended = filtered.load(prepend(refreshed.prevKey!!, loadSize = 2)) as LoadResult.Page<Int, ChannelEntity>
        assertEquals(listOf(15L, 20L), items(prepended).map { it.id })
        assertTrue("expected start 14, got ${prepended.prevKey}", prepended.prevKey == 14)
        assertTrue("expected end 20, got ${prepended.nextKey}", prepended.nextKey == 20)

        val appended = filtered.load(append(refreshed.nextKey!!, loadSize = 2)) as LoadResult.Page<Int, ChannelEntity>
        assertEquals(listOf(35L, 40L), items(appended).map { it.id })
        assertTrue("expected start 30, got ${appended.prevKey}", appended.prevKey == 30)

        // The loaded window is the contiguous filtered slice around the refresh anchor: no skipped
        // or repeated rows.
        val window = items(prepended) + items(refreshed) + items(appended)
        assertEquals(listOf(15L, 20L, 25L, 30L, 35L, 40L), window.map { it.id })
        assertEquals(window.size, window.map { it.id }.distinct().size)

        // The anchor sits in the refreshed middle page; its refresh key is the previous page's next
        // key (the raw start of the anchor page), so a re-refresh returns that same page.
        val key = filtered.getRefreshKey(pagingState(listOf(prepended, refreshed, appended), anchor = 2))
        assertTrue("expected the raw anchor 20, got $key", key == 20)
        val again = filtered.load(refresh(key, loadSize = 2)) as LoadResult.Page<Int, ChannelEntity>
        assertEquals(items(refreshed).map { it.id }, items(again).map { it.id })
    }

    @Test
    fun `a refresh anchored in the first loaded page uses its Room start key`() = runBlocking {
        val filtered = LiveFilteredPagingSource(OffsetSource(sparse()), everyFifth)
        val page = filtered.load(refresh(20, loadSize = 2)) as LoadResult.Page<Int, ChannelEntity>

        // A deep first page carries its Room start (20) as prevKey, not an earlier one.
        val key = filtered.getRefreshKey(pagingState(listOf(page), anchor = 0))
        assertTrue("expected the raw anchor 20, got $key", key == 20)
    }

    @Test
    fun `a topic with no match in the first raw page still lists its channels`() = runBlocking {
        // Only channel 7 (last raw page) matches a niche topic.
        val upstream = OffsetSource(recentFirst())
        val filtered = LiveFilteredPagingSource(upstream) { it.id == 7L }

        val page = filtered.load(refresh()) as LoadResult.Page<Int, ChannelEntity>

        assertEquals(listOf(7L), items(page).map { it.id })
        assertEquals(4, upstream.loads)
    }

    @Test
    fun `an upstream failure surfaces instead of an empty list`() = runBlocking {
        val filtered = LiveFilteredPagingSource(
            OffsetSource(recentFirst(), failure = IOException("upstream")),
            evenIds,
        )

        val result = filtered.load(refresh())

        assertTrue(result is LoadResult.Error<*, *>)
    }

    // --- The refresh anchor after invalidation ------------------------------------------------

    /** Sparse fixture: ids 1..60 in recency order; only multiples of five match the filter. */
    private fun sparse() = (1L..60L).map { channel(it) }

    private val everyFifth: (ChannelEntity) -> Boolean = { it.id % 5L == 0L }

    /** Loads the whole filtered list, page by page, in the order Paging would hold it. */
    private suspend fun pagesOf(
        source: LiveFilteredPagingSource<ChannelEntity>,
        loadSize: Int = 2,
    ): List<LoadResult.Page<Int, ChannelEntity>> {
        val pages = mutableListOf<LoadResult.Page<Int, ChannelEntity>>()
        var page = source.load(refresh(loadSize = loadSize)) as LoadResult.Page<Int, ChannelEntity>
        pages += page
        while (page.nextKey != null) {
            page = source.load(append(page.nextKey!!, loadSize)) as LoadResult.Page<Int, ChannelEntity>
            pages += page
        }
        return pages
    }

    private fun pagingState(
        pages: List<LoadResult.Page<Int, ChannelEntity>>,
        anchor: Int,
    ) = PagingState(pages, anchor, PagingConfig(pageSize = 2), 0)

    @Test
    fun `a deep sparse anchor refreshes from its upstream offset, not its filtered position`() = runBlocking {
        val pages = pagesOf(LiveFilteredPagingSource(OffsetSource(sparse()), everyFifth))

        // Loaded matches are 5,10 / 15,20 / 25,30 / ...; anchor index 4 is channel 25, whose page
        // starts at raw offset 20 (the previous page's nextKey), not at filtered row 4.
        val key = LiveFilteredPagingSource(OffsetSource(sparse()), everyFifth)
            .getRefreshKey(pagingState(pages, anchor = 4))

        assertTrue("expected raw offset 20, got $key", key == 20)

        // The invalidated list reloads through a fresh source (as Paging recreates it) anchored at
        // that offset: the anchor is present, order is kept, and nothing is skipped or duplicated.
        val refreshed = LiveFilteredPagingSource(OffsetSource(sparse()), everyFifth)
            .load(refresh(key, loadSize = 2)) as LoadResult.Page<Int, ChannelEntity>
        assertEquals(listOf(25L, 30L), items(refreshed).map { it.id })

        val expected = (5L..60L step 5L).toList()
        assertEquals(expected.subList(4, 6), items(refreshed).map { it.id })
        assertEquals(items(refreshed).map { it.id }.distinct().size, items(refreshed).size)
        val allLoaded = pages.flatMap { items(it).map(ChannelEntity::id) }
        assertEquals(expected, allLoaded)
        assertEquals(expected.size, allLoaded.distinct().size)
    }

    @Test
    fun `a middle-page anchor refreshes from the raw key before its page`() = runBlocking {
        val pages = pagesOf(LiveFilteredPagingSource(OffsetSource(sparse()), everyFifth))

        // Anchor index 2 is the first item of page two (channel 15); its upstream start is offset 10.
        val key = LiveFilteredPagingSource(OffsetSource(sparse()), everyFifth)
            .getRefreshKey(pagingState(pages, anchor = 2))

        assertTrue("expected raw offset 10, got $key", key == 10)
        val refreshed = LiveFilteredPagingSource(OffsetSource(sparse()), everyFifth)
            .load(refresh(key, loadSize = 2)) as LoadResult.Page<Int, ChannelEntity>
        assertEquals(listOf(15L, 20L), items(refreshed).map { it.id })
    }

    @Test
    fun `an anchor in the first filtered page refreshes from the top`() = runBlocking {
        val pages = pagesOf(LiveFilteredPagingSource(OffsetSource(sparse()), everyFifth))

        val key = LiveFilteredPagingSource(OffsetSource(sparse()), everyFifth)
            .getRefreshKey(pagingState(pages, anchor = 0))

        // The first page begins at the top of the query; there is no earlier raw offset to resume.
        assertTrue("expected the top key, got $key", key == null)
        val refreshed = LiveFilteredPagingSource(OffsetSource(sparse()), everyFifth)
            .load(refresh(key, loadSize = 2)) as LoadResult.Page<Int, ChannelEntity>
        assertEquals(listOf(5L, 10L), items(refreshed).map { it.id })
    }
}
