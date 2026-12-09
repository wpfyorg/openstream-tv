package tv.own.owntv.features.live

import androidx.paging.PagingSource
import androidx.paging.PagingState
import tv.own.owntv.core.database.entity.ChannelEntity
import tv.own.owntv.core.live.LiveKey

internal data class LiveBrowseFilters(
    val topicId: Long? = null,
    val countryCode: String? = null,
) {
    fun available(topicIds: Set<Long>, countryCodes: Set<String>) = LiveBrowseFilters(
        topicId = topicId?.takeIf { it in topicIds },
        countryCode = countryCode?.takeIf { it in countryCodes },
    )
}

/**
 * A category folder is itself a category, so it cannot be intersected with a disjoint topic: both
 * constrain the same channel field and the pair can only ever be empty. Choosing a concrete topic
 * on a folder scope therefore moves the list to All channels (the topic then selects the category);
 * Favorites/Recents keep the topic because those scopes are sets, not categories.
 */
internal fun scopeForTopic(scope: LiveKey, topicId: Long?): LiveKey =
    if (topicId != null && scope is LiveKey.Folder) LiveKey.All else scope

/**
 * A hidden All stays selected while a topic is active: the topic chip is an explicit request for
 * that topic's channels across categories, and All is the only scope that means them. The hidden-
 * selection reconciler must not drag that pairing to a folder, where it would intersect back to
 * (often) an empty list; with no topic, a hidden All still falls back as before.
 */
internal fun topicKeepsHiddenAll(scope: LiveKey, topicId: Long?): Boolean =
    scope == LiveKey.All && topicId != null

/**
 * The requested topic if the rail still offers it as an open category folder; null when it was
 * cleared, its folder disappeared with a playlist switch, or it is sealed. This is the same
 * availability the topic chips use, so a hidden All kept for a topic falls back as soon as that
 * topic is no longer effective instead of surviving on stale state.
 */
internal fun availableTopic(topicId: Long?, rail: List<LiveRailItem>): Long? =
    topicId?.takeIf { id -> rail.any { it.key == LiveKey.Folder(id) && !it.sealed } }

/**
 * The reverse order: opening a category folder replaces a topic (the folder already selects the
 * category). Choosing All/Favorites/Recents/Catch-up keeps it, and the country is never touched.
 */
internal fun filtersForScope(filters: LiveBrowseFilters, scope: LiveKey): LiveBrowseFilters =
    if (scope is LiveKey.Folder) filters.copy(topicId = null) else filters

/**
 * One browse position: the rail scope plus the topic/country filters. The two user actions the
 * filter strip and the rail offer are [withScope] and [withTopic], and they keep the pair
 * consistent: a category folder and a topic both select the channel category, so they never
 * intersect, while the country and the set scopes (Favorites/Recents) are independent.
 */
internal data class LiveBrowseSelection(
    val scope: LiveKey,
    val filters: LiveBrowseFilters = LiveBrowseFilters(),
) {
    /** The user picks [key] (rail, scope chip): a category folder replaces a topic. */
    fun withScope(key: LiveKey) = LiveBrowseSelection(key, filtersForScope(filters, key))

    /** The user picks a topic chip: on a category folder it becomes the category and shows All. */
    fun withTopic(topicId: Long?) =
        LiveBrowseSelection(scopeForTopic(scope, topicId), filters.copy(topicId = topicId))
}

/**
 * The More-screen pin: while [lockedKey] holds, the browse section shows that key and a release
 * puts back [restoreKey]. The app may park the browse section elsewhere with [place] while pinned,
 * so release recomputes the position through the same invariant as a user selection — a folder
 * replaces a topic instead of restoring a disjoint pair, and the country is independent.
 */
internal class LiveBrowsePin {
    var lockedKey: LiveKey? = null
        private set

    var restoreKey: LiveKey? = null
        private set

    fun lock(pinned: LiveKey, currentScope: LiveKey) {
        if (lockedKey == null) restoreKey = currentScope
        lockedKey = pinned
    }

    /** A programmatic placement under the pin becomes what a release restores. */
    fun place(key: LiveKey) {
        if (lockedKey != null) restoreKey = key
    }

    /** A rail switch can drop the remembered folder; the caller supplies the fallback. */
    fun replaceRestore(key: LiveKey?) {
        restoreKey = key
    }

    /** Clears the pin and returns the browse position to restore, or null when nothing was pinned. */
    fun release(filters: LiveBrowseFilters): LiveBrowseSelection? {
        val restore = restoreKey ?: return null
        lockedKey = null
        restoreKey = null
        return LiveBrowseSelection(restore, filters).withScope(restore)
    }
}

internal data class LiveBrowseMatch(
    val topicId: Long? = null,
    val countryChannelIds: Set<String>? = null,
    val countrySourceId: Long? = null,
) {
    val active: Boolean get() = topicId != null || countryChannelIds != null

    fun includes(channel: ChannelEntity): Boolean =
        (topicId == null || channel.categoryId == topicId) &&
            (countryChannelIds == null ||
                (channel.sourceId == countrySourceId && channel.remoteId in countryChannelIds))
}

/**
 * Apply a browse predicate over the existing ordered Room query. Walk past sparse pages so a
 * country or topic with no matches in the first raw page cannot strand the list on an empty screen.
 * Keys remain Room offsets, and invalidation still comes from the underlying query.
 */
internal class LiveFilteredPagingSource<T : Any>(
    private val upstream: PagingSource<Int, T>,
    private val includes: (T) -> Boolean,
) : PagingSource<Int, T>() {
    private val invalidated = { invalidate() }

    init {
        upstream.registerInvalidatedCallback(invalidated)
        registerInvalidatedCallback {
            upstream.unregisterInvalidatedCallback(invalidated)
            upstream.invalidate()
        }
    }

    override fun getRefreshKey(state: PagingState<Int, T>): Int? {
        val anchor = state.anchorPosition ?: return null
        val page = state.closestPageToPosition(anchor) ?: return null
        // Keys are upstream offsets, never filtered row counts. Resuming at the previous page's
        // nextKey starts the refresh exactly where the anchor page's upstream range begins, so the
        // anchor row is reloaded and the list can restore its position instead of jumping to top.
        val index = state.pages.indexOfFirst { it === page }
        return if (index > 0) state.pages[index - 1].nextKey else page.prevKey
    }

    override suspend fun load(params: LoadParams<Int>): LoadResult<Int, T> {
        val prepend = params is LoadParams.Prepend
        var request = params
        var prevKey: Int? = null
        var nextKey: Int? = null
        val matches = ArrayDeque<T>()
        while (!invalid) {
            when (val result = upstream.load(request)) {
                is LoadResult.Error -> return result
                is LoadResult.Invalid -> return result
                is LoadResult.Page -> {
                    val filtered = result.data.filter(includes)
                    if (prepend) {
                        if (request === params) nextKey = result.nextKey
                        prevKey = result.prevKey
                        filtered.asReversed().forEach(matches::addFirst)
                    } else {
                        if (request === params) prevKey = result.prevKey
                        nextKey = result.nextKey
                        matches.addAll(filtered)
                    }
                    val next = if (prepend) prevKey else nextKey
                    if (matches.size >= params.loadSize || next == null) {
                        return LoadResult.Page(matches.toList(), prevKey, nextKey)
                    }
                    request = if (prepend) LoadParams.Prepend(next, params.loadSize, false)
                    else LoadParams.Append(next, params.loadSize, false)
                }
            }
        }
        return LoadResult.Invalid()
    }
}
