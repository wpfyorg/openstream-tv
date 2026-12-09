package tv.own.owntv.features.playback

import okhttp3.Cookie
import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.Request
import okhttp3.Response

/**
 * JioTV+ playlist-only media cookies. Like the Rust proxy, use a replacement cookie from the
 * upstream response before asking for another playback URL. Scope it to the exact requested
 * playlist of this tune; it is never shared with other renditions, segments, keys or licences.
 */
internal class HlsPlaylistCookies(
    private val origin: PlaybackOrigin,
    private val nowMillis: () -> Long = System::currentTimeMillis,
) {
    private class Observed(val cookie: Cookie, val at: Long)
    // Avoid a data class: an OkHttp request tag must not render the cookie or URL via toString().
    private class Replacement(val target: HttpUrl, val cookie: Cookie)
    private val cache = LinkedHashMap<HttpUrl, Observed>()
    private var invalidated = false

    fun invalidate() = synchronized(cache) {
        invalidated = true
        cache.clear()
    }

    /** Install as an application interceptor: one retry is allowed only when the reply sent a new cookie. */
    fun captureAndRetry(): Interceptor = Interceptor { chain ->
        val original = chain.request()
        if (original.method != "GET" || !matchesOrigin(original.url)) return@Interceptor chain.proceed(original)
        val cached = current(original.url)
        val attempt = cached?.let { withReplacement(original, it) } ?: original
        val response = chain.proceed(attempt)
        val received = observe(original.url, attempt.url, response)
        if ((response.code != 401 && response.code != 403) || received == null || !active()) {
            return@Interceptor response
        }

        response.close()
        val retry = withReplacement(original, received)
        chain.proceed(retry).also { observe(original.url, retry.url, it) }
    }

    /** Install last, after the ordinary media-header policy, so redirects cannot carry a replacement. */
    fun applyReplacement(): Interceptor = Interceptor { chain ->
        val request = chain.request()
        val replacement = request.tag(Replacement::class.java) ?: return@Interceptor chain.proceed(request)
        if (!active() || request.url != replacement.target || !matchesOrigin(request.url)) {
            return@Interceptor chain.proceed(request.newBuilder().removeHeader("Cookie").build())
        }
        val others = request.header("Cookie").orEmpty().split(';').map(String::trim)
            .filter { it.isNotEmpty() && it.substringBefore('=').trim() !in COOKIE_PARAMETERS }
        val header = (others + "$NAME=${replacement.cookie.value}").joinToString("; ")
        val response = chain.proceed(request.newBuilder().header("Cookie", header).build())
        // Do not follow redirects with the replacement cookie. The unmodified path retains
        // the media client's normal redirect handling.
        if (response.code in 300..399) response.newBuilder().removeHeader("Location").build() else response
    }

    private fun withReplacement(request: Request, cookie: Cookie): Request {
        val target = request.url.newBuilder().apply {
            COOKIE_PARAMETERS.forEach { removeAllQueryParameters(it) }
        }.build()
        return request.newBuilder().url(target).tag(Replacement::class.java, Replacement(target, cookie)).build()
    }

    private fun observe(original: HttpUrl, attempted: HttpUrl, response: Response): Cookie? {
        val wire = response.networkResponse ?: return null // not an HTTP cache hit
        if (response.priorResponse != null || wire.request.url != attempted ||
            !matchesOrigin(attempted) || (response.code !in 200..299 && response.code != 401 && response.code != 403)
        ) return null
        val denied = response.code == 401 || response.code == 403
        val cookie = Cookie.parseAll(attempted, wire.headers).singleOrNull { it.name == NAME && it.matches(attempted) }
        if (cookie == null) {
            if (denied) synchronized(cache) { cache.remove(original) }
            return null
        }
        val now = nowMillis()
        val sentCookie = wire.request.header("Cookie")
            ?.split(';')?.any { it.trim() == "$NAME=${cookie.value}" } == true
        val sentQuery = COOKIE_PARAMETERS.any { attempted.queryParameterValues(it).contains(cookie.value) }
        return synchronized(cache) {
            if (invalidated) return@synchronized null
            if (cookie.expiresAt <= now || !isSafeCookieValue(cookie.value) || denied && (sentCookie || sentQuery)) {
                cache.remove(original)
                null
            } else {
                cache.remove(original)
                if (cache.size >= MAX_PLAYLISTS) cache.remove(cache.keys.first())
                cache[original] = Observed(cookie, now)
                cookie
            }
        }
    }

    private fun current(original: HttpUrl): Cookie? = synchronized(cache) {
        val entry = cache[original] ?: return@synchronized null
        val now = nowMillis()
        if (now < entry.at || now - entry.at >= TTL_MS || entry.cookie.expiresAt <= now) {
            cache.remove(original)
            null
        } else {
            entry.cookie
        }
    }

    private fun active(): Boolean = synchronized(cache) { !invalidated }

    private fun matchesOrigin(url: HttpUrl): Boolean = url.isHttps && PlaybackOrigin.of(url) == origin

    private companion object {
        const val NAME = "__hdnea__"
        val COOKIE_PARAMETERS = setOf(NAME, "hdnea")
        const val TTL_MS = 60_000L
        const val MAX_PLAYLISTS = 16
    }
}
