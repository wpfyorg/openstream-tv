package tv.own.owntv.features.live

import androidx.paging.PagingSource
import androidx.paging.PagingState
import androidx.room.InvalidationTracker
import androidx.room.RoomDatabase
import androidx.room.useReaderConnection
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
            // Core builds Room with a BundledSQLiteDriver, so the SupportSQLiteOpenHelper-based
            // RoomDatabase.query() throws here and every page used to fail silently as an empty list.
            // Run the raw SQL through the database's own driver connection instead.
            val rows = withContext(Dispatchers.IO) {
                database.useReaderConnection { transactor ->
                    transactor.usePrepared(query + " LIMIT ? OFFSET ?") { statement ->
                        bind(statement, queryArgs + listOf(limit, offset))
                        readChannels(statement)
                    }
                }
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

    private fun bind(statement: androidx.sqlite.SQLiteStatement, args: List<Any>) {
        args.forEachIndexed { index, value ->
            val position = index + 1
            when (value) {
                is Long -> statement.bindLong(position, value)
                is Int -> statement.bindLong(position, value.toLong())
                is String -> statement.bindText(position, value)
                else -> statement.bindText(position, value.toString())
            }
        }
    }

    private fun readChannels(statement: androidx.sqlite.SQLiteStatement): List<ChannelEntity> {
        val columns = (0 until statement.getColumnCount()).associateBy { statement.getColumnName(it) }
        fun index(name: String): Int = columns.getValue(name)
        val id = index("id")
        val sourceId = index("sourceId")
        val categoryId = index("categoryId")
        val name = index("name")
        val logoUrl = index("logoUrl")
        val streamUrl = index("streamUrl")
        val epgChannelId = index("epgChannelId")
        val number = index("number")
        val remoteId = index("remoteId")
        val sortOrder = index("sortOrder")
        val catchup = index("catchup")
        val catchupDays = index("catchupDays")
        val catchupSource = index("catchupSource")
        val catchupType = index("catchupType")
        val httpHeaders = index("httpHeaders")
        val drmConfig = index("drmConfig")
        val manifestType = index("manifestType")
        val directSource = index("directSource")
        val contentHash = index("contentHash")
        val correction = index("catchupCorrectionMin")
        val providerName = index("providerName")
        return buildList {
            while (statement.step()) {
                add(
                    ChannelEntity(
                        id = statement.getLong(id),
                        sourceId = statement.getLong(sourceId),
                        categoryId = statement.nullableLong(categoryId),
                        name = statement.getText(name),
                        logoUrl = statement.nullableString(logoUrl),
                        streamUrl = statement.getText(streamUrl),
                        epgChannelId = statement.nullableString(epgChannelId),
                        number = statement.nullableInt(number),
                        remoteId = statement.nullableString(remoteId),
                        sortOrder = statement.getLong(sortOrder).toInt(),
                        catchup = statement.getLong(catchup) != 0L,
                        catchupDays = statement.getLong(catchupDays).toInt(),
                        catchupSource = statement.nullableString(catchupSource),
                        catchupType = statement.nullableString(catchupType),
                        httpHeaders = statement.nullableString(httpHeaders),
                        drmConfig = statement.nullableString(drmConfig),
                        manifestType = statement.nullableString(manifestType),
                        directSource = statement.nullableString(directSource),
                        contentHash = statement.getLong(contentHash).toInt(),
                        catchupCorrectionMin = statement.getLong(correction).toInt(),
                        providerName = statement.nullableString(providerName),
                    ),
                )
            }
        }
    }

    private fun androidx.sqlite.SQLiteStatement.nullableString(index: Int): String? =
        if (isNull(index)) null else getText(index)
    private fun androidx.sqlite.SQLiteStatement.nullableLong(index: Int): Long? =
        if (isNull(index)) null else getLong(index)
    private fun androidx.sqlite.SQLiteStatement.nullableInt(index: Int): Int? =
        if (isNull(index)) null else getLong(index).toInt()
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
