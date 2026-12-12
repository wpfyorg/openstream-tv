package tv.own.owntv.features.playback

import okhttp3.Cookie
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.Request
import okhttp3.Response

/**
 * JioTV and JioTV+ playlist-only media cookies. Like the Rust proxy, use a replacement cookie from the
 * upstream response before asking for another playback URL. Scope it to the exact requested
 * playlist of this tune; it is never shared with other renditions, segments, keys or licences.
 */
internal class HlsPlaylistCookies(
    private val origin: PlaybackOrigin,
    private val nowMillis: () -> Long = System::currentTimeMillis,
) {
    private class Observed(val cookie: Cookie, val at: Long)
    // Avoid a data class: an OkHttp request tag must not render the cookie or URL via toString().
    private class Replacement(val target: HttpUrl, val logical: HttpUrl, val cookie: Cookie)
    private val cache = LinkedHashMap<HttpUrl, Observed>()
    private val verifiedLogicalUris = LinkedHashMap<HttpUrl, HttpUrl>()
    private var invalidated = false

    fun invalidate() = synchronized(cache) {
        invalidated = true
        cache.clear()
        verifiedLogicalUris.clear()
    }

    /** A direct denial can retry once with a new cookie or the original signed request. */
    fun captureAndRetry(): Interceptor = Interceptor { chain ->
        val original = chain.request()
        if (original.method != "GET" || !matchesRoute(original.url)) return@Interceptor chain.proceed(original)
        val identity = identity(original.url)
        val cached = current(identity)
        val attempt = cached?.let { withReplacement(original, it) } ?: original
        val response = chain.proceed(attempt)
        val received = observe(identity, attempt.url, response)
        if ((response.code != 401 && response.code != 403) || !active()) return@Interceptor response

        if (received != null) {
            // A newly issued usable cookie can replace the rejected one, but is still scoped
            // to this exact playlist identity and the single bounded retry.
            response.close()
            val retry = withReplacement(original, received)
            return@Interceptor chain.proceed(retry).also { observe(identity, retry.url, it) }
        }
        if (cached == null || directPlaylistExchange(attempt.url, response) == null ||
            original.url.queryParameterNames.none { it in COOKIE_PARAMETERS }
        ) return@Interceptor response

        // The cached replacement was rejected and no usable successor arrived. Retry the
        // exact signed request once, byte-for-byte in URL/header identity; never strip or
        // replay it to another route/origin.
        response.close()
        chain.proceed(original).also { observe(identity, original.url, it) }
    }

    /** Install last, after the ordinary media-header policy, so redirects cannot carry a replacement. */
    fun applyReplacement(): Interceptor = Interceptor { chain ->
        val request = chain.request()
        val replacement = request.tag(Replacement::class.java) ?: return@Interceptor chain.proceed(request)
        if (!active() || request.url != replacement.target || !matchesRoute(request.url)) {
            return@Interceptor chain.proceed(request.newBuilder().removeHeader("Cookie").build())
        }
        val others = request.header("Cookie").orEmpty().split(';').map(String::trim)
            .filter { it.isNotEmpty() && it.substringBefore('=').trim() !in COOKIE_PARAMETERS }
        val header = (others + "$NAME=${replacement.cookie.value}").joinToString("; ")
        val response = chain.proceed(request.newBuilder().header("Cookie", header).build())
        if (response.code in 200..299 && response.priorResponse == null &&
            response.request.url == replacement.target
        ) synchronized(cache) {
            if (!invalidated) {
                verifiedLogicalUris[replacement.target] = replacement.logical
                while (verifiedLogicalUris.size > MAX_PLAYLISTS) verifiedLogicalUris.remove(verifiedLogicalUris.keys.first())
            }
        }
        // Do not follow redirects with the replacement cookie. The unmodified path retains
        // the media client's normal redirect handling.
        if (response.code in 300..399) response.newBuilder().removeHeader("Location").build() else response
    }

    private fun withReplacement(request: Request, cookie: Cookie): Request {
        val target = request.url.newBuilder().apply {
            COOKIE_PARAMETERS.forEach { removeAllQueryParameters(it) }
        }.build()
        return request.newBuilder().url(target)
            .tag(Replacement::class.java, Replacement(target, request.url, cookie)).build()
    }

    /** Only restore the logical query of this exact load, not another load of the same wire URL. */
    fun logicalHttpUrlFor(requested: HttpUrl, wire: HttpUrl): HttpUrl? {
        val logical = synchronized(cache) { if (invalidated) null else verifiedLogicalUris[wire] } ?: return null
        return logical.takeIf { it == requested && matchesRoute(it) && matchesRoute(wire) && identity(it) == wire }
    }

    fun logicalUriFor(requestedUri: android.net.Uri, wireUri: android.net.Uri): android.net.Uri? {
        val requested = requestedUri.toString().toHttpUrlOrNull() ?: return null
        val wire = wireUri.toString().toHttpUrlOrNull() ?: return null
        return logicalHttpUrlFor(requested, wire)?.let { android.net.Uri.parse(it.toString()) }
    }

    private fun directPlaylistExchange(attempted: HttpUrl, response: Response): Response? =
        response.networkResponse?.takeIf {
            response.priorResponse == null && it.request.url == attempted && matchesRoute(attempted)
        }

    private fun observe(identity: HttpUrl, attempted: HttpUrl, response: Response): Cookie? {
        val wire = directPlaylistExchange(attempted, response) ?: return null
        if (response.code !in 200..299 && response.code != 401 && response.code != 403) return null
        val denied = response.code == 401 || response.code == 403
        val cookie = Cookie.parseAll(attempted, wire.headers).singleOrNull { it.name == NAME && it.matches(attempted) }
        if (cookie == null) {
            if (denied) synchronized(cache) { cache.remove(identity) }
            return null
        }
        val now = nowMillis()
        val sentCookie = wire.request.header("Cookie")
            ?.split(';')?.any { it.trim() == "$NAME=${cookie.value}" } == true
        val sentQuery = COOKIE_PARAMETERS.any { attempted.queryParameterValues(it).contains(cookie.value) }
        return synchronized(cache) {
            if (invalidated) return@synchronized null
            if (cookie.expiresAt <= now || !isSafeCookieValue(cookie.value) || denied && (sentCookie || sentQuery)) {
                cache.remove(identity)
                null
            } else {
                cache.remove(identity)
                if (cache.size >= MAX_PLAYLISTS) cache.remove(cache.keys.first())
                cache[identity] = Observed(cookie, now)
                cookie
            }
        }
    }

    private fun current(identity: HttpUrl): Cookie? = synchronized(cache) {
        val entry = cache[identity] ?: return@synchronized null
        val now = nowMillis()
        if (now < entry.at || now - entry.at >= TTL_MS || entry.cookie.expiresAt <= now) {
            cache.remove(identity)
            null
        } else {
            entry.cookie
        }
    }

    private fun active(): Boolean = synchronized(cache) { !invalidated }

    /** Match only the same permitted route; strip the two known token query names, not other data. */
    private fun identity(url: HttpUrl): HttpUrl = url.newBuilder().apply {
        COOKIE_PARAMETERS.forEach(::removeAllQueryParameters)
    }.build()

    // The dedicated playlist client can load a master and multiple renditions. Each HTTPS
    // route still establishes its own cookie; identity() never merges different paths.
    private fun matchesRoute(url: HttpUrl): Boolean = url.isHttps && PlaybackOrigin.of(url) == origin

    private companion object {
        const val NAME = "__hdnea__"
        val COOKIE_PARAMETERS = setOf(NAME, "hdnea")
        const val TTL_MS = 60_000L
        const val MAX_PLAYLISTS = 16
    }
}
