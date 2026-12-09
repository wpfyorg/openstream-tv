package tv.own.owntv.features.playback

import okhttp3.Cookie
import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.Request
import tv.own.owntv.providers.playback.NativePlayback
import tv.own.owntv.providers.playback.PlaybackProtocol

/** One ordinary JioTV DASH presentation. Never shared with DRM, another tune, or a redirect origin. */
internal class RollingDashMedia(
    private val initial: NativePlayback,
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    private val root = initial.manifestUrl
    private val origin = PlaybackOrigin.of(root)
    private var current: NativePlayback? = initial
    private var manifestCookie: Cookie? = null
    private var lastAsk = clockMs()
    // Media3 can reload the URI of the preceding successful fetch rather than the MediaItem URI.
    // Accept only exact, provider-issued manifest aliases from this tune, never an arbitrary URL.
    private val issued = linkedSetOf(root)

    @Synchronized fun close() { current = null; manifestCookie = null; issued.clear() }

    /** A different destination or DRM configuration needs a normal retune, not an in-place edit. */
    @Synchronized fun update(next: NativePlayback): Boolean {
        if (current == null || next.protocol != PlaybackProtocol.DASH || !next.renewMediaUrlOnDenial ||
            !root.isHttps || PlaybackOrigin.of(next.manifestUrl) != origin || next.manifestUrl.encodedPath != root.encodedPath ||
            next.drm?.scheme != initial.drm?.scheme || next.drm?.licenseUrl?.let { PlaybackOrigin.of(it) } != initial.drm?.licenseUrl?.let { PlaybackOrigin.of(it) } ||
            next.drm?.licenseUrl?.encodedPath != initial.drm?.licenseUrl?.encodedPath || next.key != null ||
            next.headers.keys.any { !it.equals("User-Agent", true) && !it.equals("Cookie", true) }
        ) return false
        issued.remove(next.manifestUrl)
        issued.add(next.manifestUrl)
        if (issued.size > 4) issued.remove(issued.first())
        current = next
        manifestCookie = null
        return true
    }

    /** Only the dedicated MPD factory calls this. Leave segments, UTCTiming and unrelated URIs intact. */
    fun manifests(ask: () -> Unit): Interceptor = Interceptor { chain ->
        val req = chain.request()
        val snapshot = synchronized(this) { current.takeIf { req.url == root || req.url in issued } }
        if (snapshot == null || req.method != "GET") {
            return@Interceptor chain.proceed(req)
        }
        val due = synchronized(this) {
            val now = clockMs()
            (current === snapshot && now - lastAsk >= 45_000L).also { if (it) lastAsk = now }
        }
        if (due) ask() // asynchronous: keep serving the current live timeline while resolving
        val attempted = snapshot.manifestUrl
        val response = chain.proceed(req.newBuilder().url(attempted).build())
        if (response.isSuccessful && response.priorResponse == null && response.networkResponse?.request?.url == attempted) {
            val issued = Cookie.parseAll(attempted, response.headers).singleOrNull {
                it.name == "__hdnea__" && it.matches(attempted) && isSafeCookieValue(it.value)
            }
            if (issued != null) synchronized(this) { if (current === snapshot) manifestCookie = issued }
        }
        response
    }

    /** Applied per wire request, including redirects. Only the provider's media headers are eligible. */
    @Synchronized internal fun authorize(request: Request): Request {
        val clean = request.newBuilder().removeHeader("Cookie").removeHeader("User-Agent").build()
        val playback = current ?: return clean
        if (!request.url.isHttps || PlaybackOrigin.of(request.url) != origin) return clean
        val builder = clean.newBuilder()
        playback.headers.forEach { (k, v) -> if (k.equals("Cookie", true) || k.equals("User-Agent", true)) builder.header(k, v) }
        manifestCookie?.takeIf { it.matches(request.url) && it.expiresAt > System.currentTimeMillis() }?.let {
            builder.header("Cookie", "__hdnea__=${it.value}")
        }
        return builder.build()
    }

    fun media(): Interceptor = Interceptor { chain -> chain.proceed(authorize(chain.request())) }
}
