package tv.own.owntv.features.addons

import java.io.IOException
import java.util.concurrent.TimeUnit
import androidx.media3.common.MimeTypes
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Authenticator
import okhttp3.Call
import okhttp3.Callback
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okio.Buffer
import tv.own.owntv.providers.catalog.CatalogHttp

/**
 * The narrow data boundary the add-on screens use. Its production implementation is
 * [AddonTransport]; tests supply a synthetic source so no test ever contacts a real add-on.
 */
internal interface AddonSource {
    suspend fun fetchManifest(url: HttpUrl): AddonManifest

    suspend fun fetchCatalog(
        entry: AddonEntry,
        catalog: AddonCatalog,
        search: String?,
        skip: Int?,
        genre: String? = null,
    ): List<AddonMetaPreview>

    suspend fun fetchMeta(entry: AddonEntry, type: String, id: String): AddonMeta?

    suspend fun fetchStreams(entry: AddonEntry, type: String, id: String): List<AddonStream>
}

/**
 * HTTP access to one Stremio-compatible add-on.
 *
 * Requests are read through the app's existing bounded [CatalogHttp] reader: it refuses redirects,
 * has a whole-read deadline, cancels the in-flight call when the coroutine is cancelled, and never
 * forwards an exception message. At most two add-on reads run at once. The client is derived from
 * the app client so proxy/DNS settings still apply, but it carries no cookie jar and every request
 * — add-on, catalog, meta or stream — is stripped of authorization and cookie headers before it
 * leaves the process. No provider session, account header or credential is ever attached here.
 */
internal class AddonTransport(
    private val http: CatalogHttp,
    private val requests: Semaphore = Semaphore(MAX_CONCURRENT_REQUESTS),
) : AddonSource {

    override suspend fun fetchManifest(url: HttpUrl): AddonManifest =
        read(Request.Builder().url(url).get().build(), AddonLimits.MAX_MANIFEST_BYTES)
            .let(AddonJson::parseManifest)

    override suspend fun fetchCatalog(
        entry: AddonEntry,
        catalog: AddonCatalog,
        search: String?,
        skip: Int?,
        genre: String?,
    ): List<AddonMetaPreview> {
        if (catalog.unsupportedRequiredExtra != null) throw AddonException(AddonFailure.NOT_SUPPORTED)
        val extras = AddonUrls.catalogExtras(catalog, search, skip, genre)
        if ((catalog.requiresSearch && search.isNullOrBlank()) || (catalog.requiresGenre && genre == null)) {
            // Do not request an unfiltered feed when the manifest requires an input.
            return emptyList()
        }
        val url = AddonUrls.resource(entry.urlAsHttpUrl(), "catalog", catalog.type, catalog.id, extras)
        return read(Request.Builder().url(url).get().build(), AddonLimits.MAX_RESPONSE_BYTES)
            .let { AddonJson.parseCatalog(it, catalog.type, AddonLimits.MAX_CATALOG_RESPONSE_ITEMS) }
    }

    override suspend fun fetchMeta(entry: AddonEntry, type: String, id: String): AddonMeta? {
        if (entry.manifest.resourceFor("meta", type, id) == null) return null
        val url = AddonUrls.resource(entry.urlAsHttpUrl(), "meta", type, id)
        return read(Request.Builder().url(url).get().build(), AddonLimits.MAX_RESPONSE_BYTES)
            .let { AddonJson.parseMeta(it, type) }
    }

    override suspend fun fetchStreams(entry: AddonEntry, type: String, id: String): List<AddonStream> {
        if (entry.manifest.resourceFor("stream", type, id) == null) return emptyList()
        val url = AddonUrls.resource(entry.urlAsHttpUrl(), "stream", type, id)
        return read(Request.Builder().url(url).get().build(), AddonLimits.MAX_RESPONSE_BYTES)
            .let(AddonJson::parseStreams)
    }

    private suspend fun read(request: Request, maxBytes: Long): String = requests.withPermit {
        try {
            http.read(request, maxBytes)
        } catch (e: IOException) {
            throw AddonException(classify(e))
        }
    }

    /**
     * The narrow, safe failure classifier. Only the reader's own typed status integer is
     * consulted: an HTTP 401/403 becomes one opaque authorization denial — no realm, header,
     * message or body from the source is read, kept or logged — while the reader's fixed
     * oversize text stays TOO_LARGE and everything else stays the same opaque network failure.
     */
    private fun classify(e: IOException): AddonFailure = when {
        e is CatalogHttp.CatalogFailure && (e.status == 401 || e.status == 403) -> AddonFailure.AUTHORIZATION
        e.message == "catalog response too large" -> AddonFailure.TOO_LARGE
        else -> AddonFailure.NETWORK
    }

    private fun AddonEntry.urlAsHttpUrl(): HttpUrl = AddonUrls.validateManifest(url)

    private companion object {
        const val MAX_CONCURRENT_REQUESTS = 2
    }
}

/**
 * The clean client every add-on request uses. Derived from [base] so the app's proxy, DNS and TLS
 * settings still apply, then made credential-free: its own no-cookie jar, no redirect-following for
 * API reads (CatalogHttp builds on it), and a guard that removes authorization/cookie headers from
 * every request. Nothing here reads provider state.
 */
internal fun addonHttpClient(base: OkHttpClient): OkHttpClient =
    base.newBuilder()
        .cookieJar(CookieJar.NO_COOKIES)
        .followRedirects(false)
        .followSslRedirects(false)
        .callTimeout(ADDON_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .cache(null)
        .authenticator(Authenticator.NONE)
        .addInterceptor(AddonCredentialGuard)
        .build()

/**
 * Strips headers that could carry another feature's credentials if a shared client ever gained an
 * interceptor that adds them. Add-ons never receive a provider session, so this guard is a hard
 * boundary rather than a redaction.
 */
internal object AddonCredentialGuard : Interceptor {
    private val forbidden = setOf("authorization", "cookie", "proxy-authorization", "set-cookie")

    override fun intercept(chain: Interceptor.Chain): okhttp3.Response {
        val request = chain.request()
        val builder = request.newBuilder()
        request.headers.names().forEach { name ->
            if (name.lowercase(java.util.Locale.ROOT) in forbidden) builder.removeHeader(name)
        }
        return chain.proceed(builder.build())
    }
}

/**
 * The media client for a direct add-on stream: no cookie jar, no authorization headers, redirects
 * followed by [AddonMediaRedirectGuard] only between validated http(s) destinations, and HTTPS never
 * downgraded to HTTP. There is intentionally no whole-call timeout: a progressive or live stream is
 * a long-lived response, so only connect/read stalls are bounded.
 */
internal fun addonMediaClient(
    base: OkHttpClient,
    playbackHeaders: AddonMediaHeaders = AddonMediaHeaders.empty,
): OkHttpClient =
    base.newBuilder()
        .cookieJar(CookieJar.NO_COOKIES)
        .followRedirects(false)
        .followSslRedirects(false)
        .callTimeout(0, TimeUnit.MILLISECONDS)
        .cache(null)
        .authenticator(Authenticator.NONE)
        .connectTimeout(MEDIA_STALL_SECONDS, TimeUnit.SECONDS)
        .readTimeout(MEDIA_STALL_SECONDS, TimeUnit.SECONDS)
        .addInterceptor(AddonMediaUrlGuard)
        .addInterceptor(AddonMediaRedirectGuard)
        .addInterceptor(AddonCredentialGuard)
        // Inside the redirect loop: each hop is compared against the original HTTPS origin.
        // The outer redirect handler never receives a request with these hints attached.
        .addInterceptor(AddonPlaybackHeaderGuard(playbackHeaders))
        .addNetworkInterceptor(AddonMediaUrlGuard)
        .build()

internal class AddonPlaybackHeaderGuard(private val hints: AddonMediaHeaders) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): okhttp3.Response {
        val request = chain.request()
        if (!hints.appliesTo(request.url)) return chain.proceed(request)
        val scoped = request.newBuilder()
        hints.userAgent?.let { scoped.header("User-Agent", it) }
        hints.referer?.let { scoped.header("Referer", it.toString()) }
        return chain.proceed(scoped.build())
    }
}

/**
 * Artwork is a short, bounded download, not a live stream: keep the media client's credential-free
 * redirect guard but add a whole-call deadline so a poster that trickles forever cannot hold a
 * connection for the life of the screen.
 */
internal fun addonImageClient(base: OkHttpClient): OkHttpClient =
    addonMediaClient(base).newBuilder()
        .callTimeout(IMAGE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .build()

/** Sniff a stream body for the playlists Media3 cannot infer from an extensionless URL. */
internal object AddonMediaFormats {
    fun sniff(body: String): String? {
        val text = body.removePrefix("\uFEFF").trimStart()
        return when {
            text.startsWith("#EXTM3U") -> MimeTypes.APPLICATION_M3U8
            text.contains("<MPD") -> MimeTypes.APPLICATION_MPD
            else -> null
        }
    }
}

/**
 * One bounded, credential-free probe for an extensionless direct stream URL. It reads only the
 * first few KiB, uses the same validated redirect chain as playback, and returns null for any
 * failure so the caller falls back to Media3's progressive source rather than failing playback.
 */
internal suspend fun probeMediaMimeType(client: OkHttpClient, url: HttpUrl, stopOnAuthDenial: Boolean = false): String? =
    withTimeoutOrNull(PROBE_TIMEOUT_SECONDS * 1_000L) {
        withContext(Dispatchers.IO) {
        val probeClient = client.newBuilder()
            .callTimeout(PROBE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .build()
        val request = Request.Builder().url(url).header("Range", "bytes=0-4095").get().build()
        val call = probeClient.newCall(request)
        suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(
                object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        if (continuation.isActive) continuation.resume(null)
                    }

                    override fun onResponse(call: Call, response: okhttp3.Response) {
                        if (stopOnAuthDenial && (response.code == 401 || response.code == 403)) {
                            response.close()
                            if (continuation.isActive) continuation.resumeWithException(AddonException(AddonFailure.AUTHORIZATION))
                            return
                        }
                        val result = try {
                            response.use { open ->
                                if (open.code !in 200..299) {
                                    null
                                } else {
                                    val buffer = okio.Buffer()
                                    val source = open.body.source()
                                    while (buffer.size < MAX_PROBE_BYTES) {
                                        val read = source.read(buffer, MAX_PROBE_BYTES - buffer.size)
                                        if (read == -1L) break
                                    }
                                    AddonMediaFormats.sniff(buffer.readUtf8())
                                }
                            }
                        } catch (_: IOException) {
                            null
                        }
                        if (continuation.isActive) continuation.resume(result)
                    }
                },
            )
        }
    }
    }

/**
 * Follows a bounded number of media redirects itself, so each destination is validated before any
 * socket is opened and the request never carries the previous hop's headers. OkHttp's automatic
 * redirect engine would connect first and only then run a network interceptor.
 */
internal object AddonMediaRedirectGuard : Interceptor {
    private const val MAX_REDIRECTS = 5
    private val REDIRECT_CODES = setOf(301, 302, 303, 307, 308)

    override fun intercept(chain: Interceptor.Chain): okhttp3.Response {
        var request = chain.request()
        var response = chain.proceed(request)
        var hops = 0
        while (response.code in REDIRECT_CODES && hops < MAX_REDIRECTS) {
            val location = response.header("Location") ?: return response
            response.close()
            val next = request.url.resolve(location) ?: throw IOException("addon media redirect rejected")
            if (!isAllowedMediaUrl(next)) throw IOException("addon media redirect rejected")
            if (request.url.isHttps && next.scheme == "http") throw IOException("addon media redirect rejected")
            hops++
            request = request.newBuilder()
                .url(next)
                .removeHeader("Authorization")
                .removeHeader("Cookie")
                .removeHeader("Proxy-Authorization")
                .build()
            response = chain.proceed(request)
        }
        return response
    }
}

internal object AddonMediaUrlGuard : Interceptor {
    override fun intercept(chain: Interceptor.Chain): okhttp3.Response {
        val url = chain.request().url
        if (!isAllowedMediaUrl(url)) throw IOException("addon media URL rejected")
        return chain.proceed(chain.request())
    }
}

internal fun isAllowedMediaUrl(url: HttpUrl): Boolean =
    (url.scheme == "http" || url.scheme == "https") &&
        url.host.isNotBlank() &&
        url.username.isEmpty() &&
        url.password.isEmpty()

private const val ADDON_TIMEOUT_SECONDS = 20L
private const val MEDIA_STALL_SECONDS = 30L
private const val IMAGE_TIMEOUT_SECONDS = 30L
private const val PROBE_TIMEOUT_SECONDS = 5L
private const val MAX_PROBE_BYTES = 4096L
