package tv.own.owntv.features.playback

import androidx.media3.common.C
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.exoplayer.hls.HlsDataSourceFactory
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
 * The origin-scoped header policy of one request: the media headers of a [NativePlayback], its
 * licence key-request headers, or its HLS AES-key headers.
 *
 * Media3's data sources are the only consumers: a network interceptor asks this policy for the
 * headers of each *actual* request, so a same-origin redirect and a normal segment request keep
 * working while a cross-origin redirect or an unrelated request loses them. A key policy adds the
 * exact key path to the origin, so the same origin but a different path is still refused. The policy
 * never renders a URL or a header value.
 */
internal class PlaybackHeaderPolicy(
    private val origin: PlaybackOrigin,
    private val headers: Map<String, String>,
    /** Exact encoded path for a key request; null lets the whole origin use the policy. */
    private val path: String? = null,
) {
    /** The headers this policy allows for [url]; empty when it is not this policy's exact target. */
    fun headersFor(url: HttpUrl): Map<String, String> =
        if (PlaybackOrigin.of(url) == origin && (path == null || url.encodedPath == path)) {
            headers
        } else {
            emptyMap()
        }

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

        /**
         * The policy for [key]'s exact provider key origin and path. A request to any other origin,
         * or to the same origin at another path, gets no key header.
         */
        fun forKey(key: NativeKeyRequest): PlaybackHeaderPolicy = PlaybackHeaderPolicy(
            origin = PlaybackOrigin.of(key.keyUrl),
            headers = key.headers,
            path = key.keyUrl.encodedPath,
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
 * The provider's HLS AES-key request: the exact key URL whose origin/path may receive [headers].
 *
 * The URL often carries a provider signature and the headers are account credentials, so [toString]
 * renders only the header count. A key request is routinely a log argument; it must never be able
 * to print what it holds.
 */
internal data class NativeKeyRequest(
    val keyUrl: HttpUrl,
    val headers: Map<String, String>,
) {
    override fun toString(): String = "NativeKeyRequest(headers=${headers.size}, keyUrl=<redacted>)"
}

/**
 * Everything the Media3 player needs, with media, HLS key and licence headers deliberately kept
 * apart: a manifest/segment request never sees a key or licence credential, an HLS key request never
 * sees the media cookie or a licence header, and a licence request never sees either media header.
 * [toString] redacts the manifest URL and every header set for the same reason [NativeDrmRequest]
 * does.
 */
internal data class NativeMediaRequest(
    val manifestUrl: String,
    val mimeType: String,
    val mediaHeaders: Map<String, String>,
    val key: NativeKeyRequest?,
    val drm: NativeDrmRequest?,
) {
    override fun toString(): String =
        "NativeMediaRequest(mimeType=$mimeType, mediaHeaders=${mediaHeaders.size}, key=$key, " +
            "drm=$drm, manifestUrl=<redacted>)"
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

/**
 * The dedicated transport for one tune's HLS AES-key requests.
 *
 * It is built from scratch, like [licenseTransport], so it carries no cookie jar, authenticator or
 * app interceptor: a key request can never inherit the media session by accident. [policy] is a
 * value bound to one tune's exact key origin/path, so a request still in flight from a previous tune
 * keeps that tune's policy (or no key headers at all). Redirects are refused by OkHttp and their
 * `Location` is removed before Media3 can surface it, so provider key credentials only ever reach the
 * resolved key endpoint.
 */
internal fun keyTransport(
    policy: PlaybackHeaderPolicy,
    mediaFallback: PlaybackHeaderPolicy? = null,
): OkHttpClient =
    OkHttpClient.Builder()
        .followRedirects(false)
        .followSslRedirects(false)
        .addNetworkInterceptor { chain ->
            val scoped = policy.applyStrictlyTo(chain.request())
            val request = if (mediaFallback != null && policy.headersFor(scoped.url).isEmpty()) {
                mediaFallback.applyStrictlyTo(scoped)
            } else {
                scoped
            }
            chain.proceed(request).withoutRedirectLocation()
        }
        .build()

/**
 * Media3 1.11.1's HLS chunk source creates its manifest, media and encryption data sources with
 * `HlsDataSourceFactory.createDataSource(C.DATA_TYPE_MANIFEST {4})`, `C.DATA_TYPE_MEDIA {1}` and
 * `C.DATA_TYPE_DRM {3}` respectively. There is no separate `DATA_TYPE_KEY`, so the AES-128 key data
 * source is exactly the `C.DATA_TYPE_DRM` one; this factory is the only place that choice is made.
 */
@androidx.annotation.OptIn(UnstableApi::class)
internal class NativeHlsDataSourceFactory(
    private val media: DataSource.Factory,
    private val key: DataSource.Factory,
) : HlsDataSourceFactory {
    override fun createDataSource(dataType: Int): DataSource =
        if (dataType == C.DATA_TYPE_DRM) key.createDataSource() else media.createDataSource()
}

/** Maps the provider's playback contract to the Media3 container type and separate key/DRM requests. */
internal fun nativeMediaRequest(playback: NativePlayback): NativeMediaRequest {
    val mimeType = when (playback.protocol) {
        PlaybackProtocol.HLS -> MimeTypes.APPLICATION_M3U8
        PlaybackProtocol.DASH -> MimeTypes.APPLICATION_MPD
    }
    return NativeMediaRequest(
        manifestUrl = playback.manifestUrl.toString(),
        mimeType = mimeType,
        mediaHeaders = playback.headers,
        key = playback.key?.let { key ->
            NativeKeyRequest(keyUrl = key.keyUrl, headers = key.headers)
        },
        drm = playback.drm?.let { drm ->
            NativeDrmRequest(
                scheme = drm.scheme,
                licenseUrl = drm.licenseUrl.toString(),
                headers = drm.headers,
            )
        },
    )
}
