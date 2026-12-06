package tv.own.owntv.providers.iptvorg

import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.CookieJar
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okio.Buffer
import okio.ForwardingSource
import okio.Source
import okio.buffer

private const val IPTV_ORG_FEED_FAILED = "iptv-org feed read failed"
private const val IPTV_ORG_FEED_FRESH_FOR_MILLIS = 60_000L
private const val IPTV_ORG_FEED_RETRY_AFTER_MILLIS = 30_000L

/**
 * The one network reader for the fixed official iptv-org index.
 *
 * This deliberately does not reuse the app's panel-facing client. It starts from a clean
 * [OkHttpClient] (no cookie jar, interceptors, authenticator or provider headers), refuses
 * redirects, and issues exactly one `GET` to the hard-coded public URL. No session credential,
 * account token, profile or user-supplied URL can reach it, and the response is read through a
 * byte-counting source so the feed cannot exceed [IptvOrgLimits.maxBytes].
 *
 * A refresh updates an immutable snapshot only after a complete, valid parse. A failed read leaves
 * the previous snapshot in place, which lets the catalogue sync keep the last projected rows rather
 * than wiping them for a transient GitHub Pages failure. Forced refreshes are also coalesced under
 * one mutex with a short freshness window after a success and a short backoff after a failure, so a
 * burst of missing-channel resolves, catalogue switches or concurrent callers cannot each download
 * the multi-megabyte feed.
 *
 * The last snapshot whose Room rows committed is also persisted through [IptvOrgSnapshotStore]. A
 * new process hydrates that file on the first cached read, so retained rows stay tunable across a
 * restart even while the feed is unreachable. Only validated committed entries are restored, and a
 * failed refresh or write never replaces a good file.
 */
internal class IptvOrgFeed(
    client: OkHttpClient = OkHttpClient(),
    private val limits: IptvOrgLimits = IptvOrgLimits(),
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val freshForMillis: Long = IPTV_ORG_FEED_FRESH_FOR_MILLIS,
    private val retryAfterMillis: Long = IPTV_ORG_FEED_RETRY_AFTER_MILLIS,
    private val snapshotStore: IptvOrgSnapshotStore? = null,
) : IptvOrgCatalog {

    init {
        require(freshForMillis >= 0)
        require(retryAfterMillis >= 0)
    }

    private val http: OkHttpClient = client.newBuilder()
        .cookieJar(CookieJar.NO_COOKIES)
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(false)
        .callTimeout(REQUEST_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)
        .build()

    private val gate = Mutex()

    /** The last snapshot whose Room rows committed; the only source for cached playback lookups. */
    @Volatile
    private var cache: List<IptvOrgCatalogEntry>? = null

    /** Whether the persisted snapshot has been read once in this process. */
    @Volatile
    private var hydrated = false

    /** The latest successfully fetched snapshot, waiting for its catalogue write to commit. */
    private var pending: List<IptvOrgCatalogEntry>? = null

    private var lastSuccessAtMillis: Long? = null
    private var lastFailureAtMillis: Long? = null
    private var lastFailure: IOException? = null

    override suspend fun entries(forceRefresh: Boolean): List<IptvOrgCatalogEntry> {
        if (!forceRefresh) return cache ?: hydrate()
        return gate.withLock {
            val now = clock()
            // Read the committed snapshot under the same lock as publish(); a pre-lock read could
            // miss a just-published snapshot and refetch or return the stale one.
            val published = cache
            val awaitingPublish = pending
            // A fetched snapshot remains the catalogue's answer while it is fresh: a retry after a
            // failed Room write must write that same snapshot, not download a different one.
            if (awaitingPublish != null && isWithin(now, lastSuccessAtMillis, freshForMillis)) {
                return@withLock awaitingPublish
            }
            if (awaitingPublish == null && published != null && isWithin(now, lastSuccessAtMillis, freshForMillis)) {
                return@withLock published
            }
            if (isWithin(now, lastFailureAtMillis, retryAfterMillis)) {
                // Reuse the last good snapshot during the backoff window instead of hammering the
                // feed for every missing id or repeated sync. With no snapshot, re-surface a read
                // failure or the empty result that caused the backoff.
                val fallback = awaitingPublish ?: published
                if (fallback != null) return@withLock fallback
                lastFailure?.let { throw it }
                return@withLock emptyList()
            }
            val fetched = try {
                readFeed()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                lastFailureAtMillis = clock()
                lastFailure = failure as? IOException ?: IOException(IPTV_ORG_FEED_FAILED)
                throw failure
            }
            if (fetched.isEmpty()) {
                // An empty document is not a usable refresh: keep the last good snapshot and back
                // off. The attempt itself still reports empty so the catalogue sync can fail.
                lastFailureAtMillis = clock()
                lastFailure = null
                return@withLock fetched
            }
            pending = fetched
            lastSuccessAtMillis = clock()
            lastFailureAtMillis = null
            lastFailure = null
            fetched
        }
    }

    override suspend fun publish(snapshot: List<IptvOrgCatalogEntry>) {
        // One mutex covers the in-memory publication and its file write, so a later publish can
        // never leave an older snapshot on disk than the one cached. Only a snapshot whose Room
        // rows committed reaches this call; a failed write keeps the previous file.
        gate.withLock {
            cache = snapshot
            if (pending === snapshot) pending = null
            if (snapshot.isNotEmpty()) {
                withContext(Dispatchers.IO) { snapshotStore?.save(snapshot) }
            }
        }
    }

    /** Reads the committed file once, so a cold playback lookup performs no provider I/O. */
    private suspend fun hydrate(): List<IptvOrgCatalogEntry> {
        if (hydrated) return cache ?: emptyList()
        return gate.withLock {
            if (!hydrated) {
                val stored = withContext(Dispatchers.IO) { snapshotStore?.load().orEmpty() }
                if (cache == null && stored.isNotEmpty()) cache = stored
                hydrated = true
            }
            cache ?: emptyList()
        }
    }

    private fun isWithin(now: Long, marker: Long?, window: Long): Boolean =
        marker != null && now - marker in 0 until window

    private suspend fun readFeed(): List<IptvOrgCatalogEntry> =
        suspendCancellableCoroutine { continuation ->
            val call = http.newCall(feedRequest())
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(
                object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        if (continuation.isActive) {
                            continuation.resumeWithException(IOException(IPTV_ORG_FEED_FAILED))
                        }
                    }

                    override fun onResponse(call: Call, response: Response) {
                        val result: Result<List<IptvOrgCatalogEntry>> = try {
                            Result.success(response.use { open -> parseResponse(open) })
                        } catch (_: Exception) {
                            // A transport, status, content-type or parse failure is reduced to one
                            // fixed reason; no feed body, URL or remote message is forwarded.
                            Result.failure(IOException(IPTV_ORG_FEED_FAILED))
                        }
                        if (continuation.isActive) {
                            result.onSuccess { continuation.resume(it) }
                            result.onFailure { continuation.resumeWithException(it) }
                        }
                    }
                },
            )
        }

    private fun parseResponse(response: Response): List<IptvOrgCatalogEntry> {
        if (!response.isSuccessful) throw IOException(IPTV_ORG_FEED_FAILED)
        val contentType = response.body.contentType()?.toString().orEmpty()
        if (contentType.startsWith(HTML_CONTENT_TYPE, ignoreCase = true)) {
            // An error page served with HTTP 200 is not an M3U document, even if its text happens
            // to contain an EXTINF-looking line.
            throw IOException(IPTV_ORG_FEED_FAILED)
        }
        val source = BoundedSource(response.body.source(), limits.maxBytes).buffer()
        val lines = generateSequence { source.readUtf8Line() }
        return IptvOrgM3u.parse(lines, limits)
    }

    private fun feedRequest(): Request = Request.Builder()
        .url(IptvOrgUrls.feedUrl)
        .get()
        .build()

    /** Counts every byte pulled from the network, not just the parsed line text. */
    private class BoundedSource(
        delegate: Source,
        private val maxBytes: Long,
    ) : ForwardingSource(delegate) {
        private var total = 0L

        override fun read(sink: Buffer, byteCount: Long): Long {
            val read = super.read(sink, byteCount)
            if (read > 0L) {
                total += read
                if (total > maxBytes) throw IOException(IPTV_ORG_FEED_FAILED)
            }
            return read
        }
    }

    private companion object {
        const val REQUEST_TIMEOUT_MILLIS = 30_000L
        const val HTML_CONTENT_TYPE = "text/html"
    }
}
