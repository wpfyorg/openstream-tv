package tv.own.owntv.features.playback

import okhttp3.Cookie
import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.Request
import tv.own.owntv.providers.playback.NativePlayback
import tv.own.owntv.providers.playback.PlaybackProtocol

/** One JioTV or JioTV+ DASH presentation. Never shared with DRM, another tune, or a redirect origin. */
internal class RollingDashMedia(
    private val initial: NativePlayback,
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    private val root = initial.manifestUrl
    private val origin = PlaybackOrigin.of(root)
    private var current: NativePlayback? = initial
    private var manifestCookie: Cookie? = null
    private var lastAsk = clockMs()
    private val refreshIntervalMs = 45_000L
    // Media3 can reload the URI of the preceding successful fetch rather than the MediaItem URI.
    // Accept only exact, provider-issued manifest aliases from this tune, never an arbitrary URL.
    private val issued = linkedSetOf(root)
    // An MPD URL and its headers/cookie must travel as one immutable generation even if renewal
    // completes between the manifest interceptor and the media authorization interceptor.
    private class ManifestGeneration(val playback: NativePlayback, val cookie: Cookie?)

    @Synchronized fun close() { current = null; manifestCookie = null; issued.clear() }

    /**
     * A different destination or DRM authority needs a terminal tune boundary, not an in-place
     * edit. The engine deliberately keeps the original DrmConfiguration and license transport for
     * this tune; only MPD credentials rotate, so changing provider-supplied license headers here
     * cannot silently rewrite the already-authorized DRM context.
     */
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

    /** Claim the interval only after the player thread confirms a renewal can actually start. */
    @Synchronized fun tryStartRefresh(): Boolean {
        val now = clockMs()
        if (current == null || now - lastAsk < refreshIntervalMs) return false
        lastAsk = now
        return true
    }

    /** Only the dedicated MPD factory calls this. Leave segments, UTCTiming and unrelated URIs intact. */
    fun manifests(ask: () -> Unit): Interceptor = Interceptor { chain ->
        val req = chain.request()
        val generation = synchronized(this) {
            current?.takeIf { req.url == root || req.url in issued }?.let { ManifestGeneration(it, manifestCookie) }
        }
        val snapshot = generation?.playback
        if (snapshot == null || req.method != "GET") {
            return@Interceptor chain.proceed(req)
        }
        val due = synchronized(this) { current === snapshot && clockMs() - lastAsk >= refreshIntervalMs }
        if (due) ask()
        val attempted = snapshot.manifestUrl
        val tagged = req.newBuilder().url(attempted)
            .tag(ManifestGeneration::class.java, requireNotNull(generation)).build()
        val response = chain.proceed(tagged)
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
        val active = current ?: return clean
        val manifest = request.tag(ManifestGeneration::class.java)
        val playback = manifest?.playback ?: active
        if (!request.url.isHttps || PlaybackOrigin.of(request.url) != origin) return clean
        if (manifest != null && request.url != playback.manifestUrl) return clean
        val builder = clean.newBuilder()
        playback.headers.forEach { (k, v) -> if (k.equals("Cookie", true) || k.equals("User-Agent", true)) builder.header(k, v) }
        // Keep the provider-issued URI untouched. If it already carries an HDNEA query value,
        // never add a different cookie credential beside it; the query remains the authorized
        // request identity until the provider supplies a fresh MPD URL.
        val uriHdnea = request.url.queryParameterValues("hdnea") + request.url.queryParameterValues("__hdnea__")
        if (uriHdnea.isNotEmpty()) {
            val cookies = builder.build().header("Cookie").orEmpty().split(';').map(String::trim)
            val consistent = cookies.filter { part ->
                val name = part.substringBefore('=').trim()
                name !in setOf("hdnea", "__hdnea__") ||
                    part.substringAfter('=', "") in uriHdnea
            }
            if (consistent.isEmpty()) builder.removeHeader("Cookie")
            else builder.header("Cookie", consistent.joinToString("; "))
        }
        // Null in a manifest snapshot means that generation has no CDN override.
        val cookie = if (manifest != null) manifest.cookie else manifestCookie
        cookie?.takeIf {
            it.matches(request.url) && it.expiresAt > System.currentTimeMillis() &&
                (uriHdnea.isEmpty() || uriHdnea.all { value -> value == it.value })
        }?.let {
            builder.header("Cookie", "__hdnea__=${it.value}")
        }
        return builder.build()
    }

    fun media(): Interceptor = Interceptor { chain -> chain.proceed(authorize(chain.request())) }
}
