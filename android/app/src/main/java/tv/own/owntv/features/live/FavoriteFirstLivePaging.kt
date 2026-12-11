package tv.own.owntv.features.live

import android.database.Cursor
import androidx.paging.PagingSource
import androidx.paging.PagingState
import androidx.room.InvalidationTracker
import androidx.room.RoomDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import tv.own.owntv.core.database.entity.ChannelEntity

/**
 * The default Live "All" lineup: favourites first, then the profile's source order and each
 * carrier's own position. SQLite sorts and windows the whole table, so a favourite late in a huge
 * playlist is still row one; the UI never loads or scans the catalogue to build the list.
 *
 * Explicit A-Z, Catch-up and search keep their existing query. Manual folder/custom/favourite order
 * is also untouched: this only replaces the no-search All query in PLAYLIST mode.
 */
/** One source page for offset-key refresh tests; no UI or database state. */
internal data class FavoriteFirstRefreshPage(val size: Int, val prevKey: Int?, val nextKey: Int?)

/**
 * The offset page size. It matches the pager's pageSize so every returned page, refresh or
 * prepend has the same boundary; initialLoadSize (120) is a request, not a promise, and returning
 * a smaller first page is valid. A fixed boundary is what makes prevKey exact after a refresh.
 */
internal const val FAVORITE_FIRST_PAGE_SIZE = 80

/**
 * The database offset of the page containing [anchorPosition], or null for an empty page list.
 * Paging presents only retained pages after maxSize drops earlier ones; its anchor is relative to
 * those pages, never to the SQL result. Start from the retained keys, then keep the returned key on
 * a page boundary so every later prepend joins the following page without a gap.
 */
internal fun favoriteFirstRefreshOffset(
    pages: List<FavoriteFirstRefreshPage>,
    anchorPosition: Int?,
): Int? {
    val anchor = anchorPosition ?: return null
    if (pages.isEmpty() || anchor < 0) return null
    var seen = 0
    for (page in pages) {
        if (page.size <= 0) continue
        if (anchor < seen + page.size) {
            val start = page.nextKey?.minus(page.size)
                ?: page.prevKey?.plus(FAVORITE_FIRST_PAGE_SIZE)
                ?: 0
            return start - (start % FAVORITE_FIRST_PAGE_SIZE)
        }
        seen += page.size
    }
    return null
}

internal class FavoriteFirstLivePagingSource(
    private val database: RoomDatabase,
    private val sourceOrder: List<Long>,
    private val profileId: Long,
) : PagingSource<Int, ChannelEntity>() {
    private val query = favoriteFirstLiveQuery(sourceOrder)
    private val queryArgs = favoriteFirstLiveArgs(sourceOrder, profileId)

    private val observer = object : InvalidationTracker.Observer("channels", "favorites") {
        override fun onInvalidated(tables: Set<String>) = invalidate()
    }

    init {
        database.invalidationTracker.addObserver(observer)
        registerInvalidatedCallback { database.invalidationTracker.removeObserver(observer) }
    }

    override fun getRefreshKey(state: PagingState<Int, ChannelEntity>): Int? =
        favoriteFirstRefreshOffset(
            state.pages.map { FavoriteFirstRefreshPage(it.data.size, it.prevKey, it.nextKey) },
            state.anchorPosition,
        )

    override suspend fun load(params: LoadParams<Int>): PagingSource.LoadResult<Int, ChannelEntity> {
        val offset = params.key ?: 0
        val limit = FAVORITE_FIRST_PAGE_SIZE
        return try {
            val rows = withContext(Dispatchers.IO) {
                val sql = query + " LIMIT ? OFFSET ?"
                val args = (queryArgs + listOf(limit, offset)).toTypedArray()
                database.query(sql, args).use { cursor -> readChannels(cursor) }
            }
            if (invalid) return PagingSource.LoadResult.Invalid()
            val previous = (offset - FAVORITE_FIRST_PAGE_SIZE).takeIf { it >= 0 }
            val next = (offset + rows.size).takeIf { rows.size == FAVORITE_FIRST_PAGE_SIZE }
            PagingSource.LoadResult.Page(rows, previous, next)
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            PagingSource.LoadResult.Error(error)
        }
    }

    private fun readChannels(cursor: Cursor): List<ChannelEntity> {
        val id = cursor.getColumnIndexOrThrow("id")
        val sourceId = cursor.getColumnIndexOrThrow("sourceId")
        val categoryId = cursor.getColumnIndexOrThrow("categoryId")
        val name = cursor.getColumnIndexOrThrow("name")
        val logoUrl = cursor.getColumnIndexOrThrow("logoUrl")
        val streamUrl = cursor.getColumnIndexOrThrow("streamUrl")
        val epgChannelId = cursor.getColumnIndexOrThrow("epgChannelId")
        val number = cursor.getColumnIndexOrThrow("number")
        val remoteId = cursor.getColumnIndexOrThrow("remoteId")
        val sortOrder = cursor.getColumnIndexOrThrow("sortOrder")
        val catchup = cursor.getColumnIndexOrThrow("catchup")
        val catchupDays = cursor.getColumnIndexOrThrow("catchupDays")
        val catchupSource = cursor.getColumnIndexOrThrow("catchupSource")
        val catchupType = cursor.getColumnIndexOrThrow("catchupType")
        val httpHeaders = cursor.getColumnIndexOrThrow("httpHeaders")
        val drmConfig = cursor.getColumnIndexOrThrow("drmConfig")
        val manifestType = cursor.getColumnIndexOrThrow("manifestType")
        val directSource = cursor.getColumnIndexOrThrow("directSource")
        val contentHash = cursor.getColumnIndexOrThrow("contentHash")
        val correction = cursor.getColumnIndexOrThrow("catchupCorrectionMin")
        val providerName = cursor.getColumnIndexOrThrow("providerName")
        return buildList(cursor.count) {
            while (cursor.moveToNext()) {
                add(
                    ChannelEntity(
                        id = cursor.getLong(id),
                        sourceId = cursor.getLong(sourceId),
                        categoryId = cursor.nullableLong(categoryId),
                        name = cursor.getString(name),
                        logoUrl = cursor.nullableString(logoUrl),
                        streamUrl = cursor.getString(streamUrl),
                        epgChannelId = cursor.nullableString(epgChannelId),
                        number = cursor.nullableInt(number),
                        remoteId = cursor.nullableString(remoteId),
                        sortOrder = cursor.getInt(sortOrder),
                        catchup = cursor.getInt(catchup) != 0,
                        catchupDays = cursor.getInt(catchupDays),
                        catchupSource = cursor.nullableString(catchupSource),
                        catchupType = cursor.nullableString(catchupType),
                        httpHeaders = cursor.nullableString(httpHeaders),
                        drmConfig = cursor.nullableString(drmConfig),
                        manifestType = cursor.nullableString(manifestType),
                        directSource = cursor.nullableString(directSource),
                        contentHash = cursor.getInt(contentHash),
                        catchupCorrectionMin = cursor.getInt(correction),
                        providerName = cursor.nullableString(providerName),
                    ),
                )
            }
        }
    }

    private fun Cursor.nullableString(index: Int): String? = if (isNull(index)) null else getString(index)
    private fun Cursor.nullableLong(index: Int): Long? = if (isNull(index)) null else getLong(index)
    private fun Cursor.nullableInt(index: Int): Int? = if (isNull(index)) null else getInt(index)
}

/** Scoped to the profile's current source order; favourites are compared by profile. */
internal fun favoriteFirstLiveQuery(sourceOrder: List<Long>): String {
    val ids = sourceOrder.ifEmpty { listOf(-1L) }
    val inList = ids.joinToString(",") { "?" }
    val ranks = ids.mapIndexed { index, _ -> "WHEN ? THEN " + index }.joinToString(" ")
    val last = Int.MAX_VALUE.toString()
    return "SELECT c.* FROM channels AS c " +
        "LEFT JOIN favorites AS f ON f.itemId = c.id AND f.mediaType = 'LIVE' AND f.profileId = ? " +
        "WHERE c.sourceId IN (" + inList + ") " +
        "ORDER BY (f.itemId IS NULL) ASC, " +
        "CASE c.sourceId " + ranks + " ELSE " + last + " END ASC, " +
        "c.sortOrder ASC, COALESCE(c.number, " + last + ") ASC, c.id ASC"
}

internal fun favoriteFirstLiveArgs(sourceOrder: List<Long>, profileId: Long): List<Any> {
    require(profileId >= 0) { "a lineup query needs an active profile" }
    val ids = sourceOrder.ifEmpty { listOf(-1L) }
    return buildList { add(profileId); addAll(ids); addAll(ids) }
}
