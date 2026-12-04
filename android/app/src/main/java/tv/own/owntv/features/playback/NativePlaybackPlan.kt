package tv.own.owntv.features.playback

import androidx.media3.common.MimeTypes
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import tv.own.owntv.providers.playback.NativePlayback
import tv.own.owntv.providers.playback.PlaybackDrmScheme
import tv.own.owntv.providers.playback.PlaybackProtocol

/**
 * One request origin. A media header is only ever sent to the exact scheme, host and port the
 * provider resolved for this tune, never to a CDN the manifest happens to redirect to and never to
 * the licence endpoint.
 */
internal data class PlaybackOrigin(val scheme: String, val host: String, val port: Int) {
    companion object {
        fun of(url: HttpUrl): PlaybackOrigin = PlaybackOrigin(
            scheme = url.scheme,
            host = url.host,
            port = url.port,
        )
    }
}

/**
 * The origin-scoped header policy of one request origin: the media headers of a [NativePlayback], or
 * its licence key-request headers.
 *
 * Media3's data sources are the only consumers: a network interceptor asks this policy for the
 * headers of each *actual* request, so a same-origin redirect and a normal segment request keep
 * working while a cross-origin redirect or an unrelated request loses them. The policy never
 * renders a URL or a header value.
 */
internal class PlaybackHeaderPolicy(
    private val origin: PlaybackOrigin,
    private val headers: Map<String, String>,
) {
    /** The headers this policy allows for [url]; empty when it is not the manifest's origin. */
    fun headersFor(url: HttpUrl): Map<String, String> =
        if (PlaybackOrigin.of(url) == origin) headers else emptyMap()

    /**
     * The form both transports install: a request to any other origin does not merely skip the
     * headers, it loses them, while its URL and query string stay byte-for-byte intact.
     *
     * Redirect follow-ups can already carry headers from an earlier request. The media interceptor
     * and licence transport remove this policy's keys before applying it to the destination.
     * This also strips licence headers from provisioning requests to a different origin while
     * retaining base-client headers outside the policy.
     */
    fun applyStrictlyTo(request: Request): Request {
        if (headers.isEmpty()) return request
        val selected = headersFor(request.url)
        val builder = request.newBuilder()
        headers.keys.forEach { name -> builder.removeHeader(name) }
        selected.forEach { (name, value) -> builder.header(name, value) }
        return builder.build()
    }

    /** The network interceptor Media3's media data source installs. */
    fun interceptor(): Interceptor =
        Interceptor { chain -> chain.proceed(applyStrictlyTo(chain.request())) }

    companion object {
        /** The policy for [playback]'s manifest origin and media headers. */
        fun forPlayback(playback: NativePlayback): PlaybackHeaderPolicy =
            PlaybackHeaderPolicy(
                origin = PlaybackOrigin.of(playback.manifestUrl),
                headers = playback.headers,
            )

        /** The policy for [drm]'s exact resolved licence origin and key-request headers. */
        fun forLicense(drm: NativeDrmRequest): PlaybackHeaderPolicy = PlaybackHeaderPolicy(
            origin = PlaybackOrigin.of(drm.licenseUrl.toHttpUrl()),
            headers = drm.headers,
        )
    }
}

/**
 * The key system and licence request of one protected tune.
 *
 * The URL carries a signed query string and the headers are integration credentials, so [toString]
 * renders only the scheme and the header count. A request is routinely a log argument; it must never
 * be able to print what it holds.
 */
internal data class NativeDrmRequest(
    val scheme: PlaybackDrmScheme,
    val licenseUrl: String,
    val headers: Map<String, String>,
) {
    override fun toString(): String = "NativeDrmRequest(scheme=$scheme, headers=${headers.size})"
}

/**
 * Everything the Media3 player needs, with media headers and licence headers deliberately kept
 * apart: a media request never sees a licence credential and a licence request never sees the media
 * cookie/session header. [toString] redacts the manifest URL and both header sets for the same
 * reason [NativeDrmRequest] does.
 */
internal data class NativeMediaRequest(
    val manifestUrl: String,
    val mimeType: String,
    val mediaHeaders: Map<String, String>,
    val drm: NativeDrmRequest?,
) {
    override fun toString(): String =
        "NativeMediaRequest(mimeType=$mimeType, mediaHeaders=${mediaHeaders.size}, drm=$drm, " +
            "manifestUrl=<redacted>)"
}

/**
 * The dedicated transport for one tune's DRM requests.
 *
 * It is built from scratch — not derived from the app/media client — so it carries no cookie jar,
 * no authenticator and none of the app's interceptors: a licence request can never carry the media
 * session, and a media request can never carry a licence credential. Redirects are refused both by
 * OkHttp and, via [withoutRedirectLocation], by Media3's own DRM request path, so a 3xx answer
 * becomes a sanitized HTTP failure instead of a follow-up request that would take the licence
 * request body and its headers to another destination.
 *
 * [policy] is a value, not a supplier: the transport is bound to exactly the policy of the tune
 * whose licence factory it becomes, so a request still in flight cannot observe a retune's policy.
 * The engine builds one transport per protected tune. Every other request on that transport —
 * notably a Widevine provisioning request on a different origin — loses the licence headers and
 * still works.
 */
internal fun licenseTransport(policy: PlaybackHeaderPolicy?): OkHttpClient =
    OkHttpClient.Builder()
        .followRedirects(false)
        .followSslRedirects(false)
        .addNetworkInterceptor { chain ->
            val request = if (policy == null) chain.request() else policy.applyStrictlyTo(chain.request())
            chain.proceed(request).withoutRedirectLocation()
        }
        .build()

/**
 * Removes `Location` from a 3xx licence response.
 *
 * OkHttp's redirect policy is not the only redirect in this path: Media3's `DrmUtil.executePost`
 * reads `Location` from the response headers itself and, on 307/308, re-opens the request at that
 * destination — re-posting the same licence body and request headers, up to five times. Stripping
 * the header before the data source can surface it turns a redirecting licence endpoint into a
 * plain, sanitized HTTP failure, so the resolved licence URL is the only destination that ever
 * receives the request body.
 */
internal fun Response.withoutRedirectLocation(): Response =
    if (code in 300..399) newBuilder().removeHeader("Location").build() else this

/** Maps the provider's playback contract to the Media3 container type and a separate DRM request. */
internal fun nativeMediaRequest(playback: NativePlayback): NativeMediaRequest {
    val mimeType = when (playback.protocol) {
        PlaybackProtocol.HLS -> MimeTypes.APPLICATION_M3U8
        PlaybackProtocol.DASH -> MimeTypes.APPLICATION_MPD
    }
    return NativeMediaRequest(
        manifestUrl = playback.manifestUrl.toString(),
        mimeType = mimeType,
        mediaHeaders = playback.headers,
        drm = playback.drm?.let { drm ->
            NativeDrmRequest(
                scheme = drm.scheme,
                licenseUrl = drm.licenseUrl.toString(),
                headers = drm.headers,
            )
        },
    )
}
