package tv.own.owntv.features.playback

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.hls.HlsDataSourceFactory
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy.LoadErrorInfo
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.util.concurrent.atomic.AtomicBoolean
import tv.own.owntv.providers.playback.NativePlayback
import tv.own.owntv.providers.ProviderId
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
    fun originMatches(url: HttpUrl): Boolean = PlaybackOrigin.of(url) == origin

    /** Headers bound to the pinned origin, irrespective of the endpoint's exact key path. */
    fun headersForPinnedOrigin(url: HttpUrl): Map<String, String> =
        if (originMatches(url)) headers else emptyMap()

    /** Compare this policy's pinned destination without rendering either endpoint. */
    fun endpointMatch(url: HttpUrl): PlaybackEndpointMatch = PlaybackEndpointMatch(
        scheme = url.scheme == origin.scheme,
        host = url.host == origin.host,
        port = url.port == origin.port,
        path = path == null || url.encodedPath == path,
    )

    /** The headers this policy allows for [url]; empty when it is not this policy's exact target. */
    fun headersFor(url: HttpUrl): Map<String, String> =
        if (endpointMatch(url).matches) {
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
        return applySelectedHeaders(request, selected)
    }

    /** Apply pinned-origin credentials only after playlist provenance authorizes an exact key URI. */
    fun applyStrictlyToPinnedOrigin(request: Request): Request {
        if (headers.isEmpty()) return request
        return applySelectedHeaders(request, headersForPinnedOrigin(request.url))
    }

    private fun applySelectedHeaders(request: Request, selected: Map<String, String>): Request {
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

internal data class PlaybackEndpointMatch(
    val scheme: Boolean,
    val host: Boolean,
    val port: Boolean,
    val path: Boolean,
) {
    val matches: Boolean get() = scheme && host && port && path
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
 * The provider's HLS AES-key request: the fixed key URL whose origin/path may receive [headers].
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
    val diagnosticProvider: ProviderId?,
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
    isolatedLicenseBase.newBuilder()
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

// Keep idle sockets and TLS setup warm, not tune state. These bases are private, have
// no interceptors, credentials, cookie storage, cache or authenticator, and are never
// used to send a request themselves. A new derived client owns each tune's policy.
private val isolatedKeyBase by lazy { OkHttpClient() }
private val isolatedLicenseBase by lazy { OkHttpClient() }

/**
 * The dedicated transport for one tune's HLS AES-key requests.
 *
 * It uses its own clean base, like [licenseTransport], so it carries no cookie jar, authenticator or
 * app interceptor: a key request can never inherit the media session by accident. [policy] is a
 * value bound to one tune's fixed key origin/path. JioTV+ can additionally use [keyUriAuthorization]
 * to permit only the exact key URI proven by a parsed playlist fetched from that tune's origin;
 * requests to other paths still lose key headers. A retune invalidates this proof. Redirects are
 * refused by OkHttp and their `Location` is removed before Media3 can surface it.
 */
internal fun keyTransport(
    policy: PlaybackHeaderPolicy,
    mediaFallback: PlaybackHeaderPolicy? = null,
    allowKeyUriHdnea: Boolean = false,
    keyUriAuthorization: HlsKeyUriAuthorization? = null,
): OkHttpClient =
    isolatedKeyBase.newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .addNetworkInterceptor { chain ->
            val original = chain.request()
            val exactKeyHeaders = policy.headersFor(original.url)
            val playlistAuthorized = exactKeyHeaders.isEmpty() &&
                keyUriAuthorization?.authorizes(original.url) == true
            val keyTargetMatches = exactKeyHeaders.isNotEmpty() || playlistAuthorized
            val scoped = if (playlistAuthorized) {
                policy.applyStrictlyToPinnedOrigin(original)
            } else {
                policy.applyStrictlyTo(original)
            }
            val keyCookie = if (allowKeyUriHdnea && keyTargetMatches) {
                keyUriHdneaToken(original.url)
            } else {
                null
            }
            val keyScoped = if (keyCookie != null) {
                scoped.newBuilder().header("Cookie", "__hdnea__=$keyCookie").build()
            } else {
                scoped
            }
            val request = if (mediaFallback != null && !keyTargetMatches) {
                mediaFallback.applyStrictlyTo(keyScoped)
            } else {
                keyScoped
            }
            chain.proceed(request).withoutRedirectLocation()
        }
        .build()

/** A key URI can provide its own media token, but only the exact key origin/path may use it. */
private fun keyUriHdneaToken(url: HttpUrl): String? {
    for (index in 0 until url.querySize) {
        val name = url.queryParameterName(index)
        if (name == "__hdnea__" || name == "hdnea") {
            val value = url.queryParameterValue(index).orEmpty()
            return value.takeIf { it.isNotEmpty() && isSafeCookieValue(it) }
        }
    }
    return null
}

internal fun isSafeCookieValue(value: String): Boolean =
    value.isNotEmpty() && value.all { char ->
        val code = char.code
        code == 0x21 || code in 0x23..0x2B || code in 0x2D..0x3A ||
            code in 0x3C..0x5B || code in 0x5D..0x7E
    }

internal enum class HlsKeyHeaderProfile(val label: String) {
    KEY("key"),
    MEDIA_FALLBACK("media_fallback"),
    NONE("none"),
}

internal enum class HlsKeyCookieSource(val label: String) {
    KEY_URI("key_uri"),
    ROOT_MANIFEST("root_manifest"),
    NONE("none"),
}

/** Fixed safe facts attached only to a JioTV+ AES-key refusal; never contains credential values. */
internal data class HlsKeyFailureDiagnostics(
    val requestParseValid: Boolean,
    val keySchemeMatches: Boolean,
    val keyHostMatches: Boolean,
    val keyPortMatches: Boolean,
    val keyPathMatches: Boolean,
    val externalIdentityPresent: Boolean,
    val keyTargetMatches: Boolean,
    val alternatePathAuthorized: Boolean,
    val keyHeadersPresent: Boolean,
    val headerProfile: HlsKeyHeaderProfile,
    val cookieSource: HlsKeyCookieSource,
)

internal fun hlsKeyFailureDiagnostics(
    requestUri: Uri,
    key: NativeKeyRequest,
    keyPolicy: PlaybackHeaderPolicy,
    mediaPolicy: PlaybackHeaderPolicy,
    keyUriAuthorization: HlsKeyUriAuthorization? = null,
    allowKeyUriHdnea: Boolean = false,
): HlsKeyFailureDiagnostics {
    val url = runCatching { requestUri.toString().toHttpUrl() }.getOrNull()
    val endpoint = url?.let(keyPolicy::endpointMatch)
    val exactKeyHeaders = url?.let(keyPolicy::headersFor).orEmpty()
    val playlistAuthorized = url != null && exactKeyHeaders.isEmpty() &&
        keyUriAuthorization?.authorizes(url) == true
    val keyHeaders = if (playlistAuthorized) {
        keyPolicy.headersForPinnedOrigin(requireNotNull(url))
    } else {
        exactKeyHeaders
    }
    val mediaHeaders = url?.let(mediaPolicy::headersFor).orEmpty()
    val keyHeadersPresent = keyHeaders.isNotEmpty()
    // Match keyTransport's authorization decision: exact headers or playlist proof, not just URL shape.
    val keyTargetMatches = exactKeyHeaders.isNotEmpty() || playlistAuthorized
    val mediaFallbackMatches = mediaHeaders.isNotEmpty()
    val profile = when {
        keyHeadersPresent -> HlsKeyHeaderProfile.KEY
        mediaFallbackMatches -> HlsKeyHeaderProfile.MEDIA_FALLBACK
        else -> HlsKeyHeaderProfile.NONE
    }
    val cookieSource = when {
        allowKeyUriHdnea && keyTargetMatches && url?.let(::keyUriHdneaToken) != null -> HlsKeyCookieSource.KEY_URI
        keyHeadersPresent && hasHdneaCookie(keyHeaders) -> HlsKeyCookieSource.ROOT_MANIFEST
        mediaFallbackMatches && hasHdneaCookie(mediaHeaders) -> HlsKeyCookieSource.ROOT_MANIFEST
        else -> HlsKeyCookieSource.NONE
    }
    val externalIdentityPresent = key.headers.entries.any { (name, value) ->
        name.equals("channelId", ignoreCase = true) && value.isNotEmpty()
    }
    return HlsKeyFailureDiagnostics(
        requestParseValid = url != null,
        keySchemeMatches = endpoint?.scheme == true,
        keyHostMatches = endpoint?.host == true,
        keyPortMatches = endpoint?.port == true,
        keyPathMatches = endpoint?.path == true,
        externalIdentityPresent = externalIdentityPresent,
        keyTargetMatches = keyTargetMatches,
        alternatePathAuthorized = playlistAuthorized,
        keyHeadersPresent = keyHeadersPresent,
        headerProfile = profile,
        cookieSource = cookieSource,
    )
}

private fun hasHdneaCookie(headers: Map<String, String>): Boolean =
    headers.entries.any { (name, value) ->
        name.equals("Cookie", ignoreCase = true) && value.split(';').any { part ->
            val cookie = part.trim()
            (cookie.startsWith("__hdnea__=") && cookie.substringAfter('=').isNotEmpty()) ||
                (cookie.startsWith("hdnea=") && cookie.substringAfter('=').isNotEmpty())
        }
    }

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
    private val rootManifestUri: Uri? = null,
    private val onHttpFailure: ((HlsDataSourceStage, Int, Uri) -> Unit)? = null,
    private val keyUriAuthorization: HlsKeyUriAuthorization? = null,
    private val logicalPlaylistUri: ((Uri, Uri) -> Uri?)? = null,
    private val manifest: DataSource.Factory = media,
) : HlsDataSourceFactory {
    override fun createDataSource(dataType: Int): DataSource {
        var source = when (dataType) {
            C.DATA_TYPE_DRM -> key.createDataSource()
            C.DATA_TYPE_MANIFEST -> manifest.createDataSource()
            else -> media.createDataSource()
        }
        if (dataType == C.DATA_TYPE_MANIFEST && keyUriAuthorization != null) {
            source = HlsPlaylistProvenanceDataSource(source, keyUriAuthorization, logicalPlaylistUri)
        }
        val listener = onHttpFailure ?: return source
        return HlsStageDataSource(source, dataType, rootManifestUri, listener)
    }
}

/**
 * Don't retry a provider-denied playlist with the same credentials. Media3 may still switch to
 * a working HLS rendition using its normal fallback policy. If Media3 asks whether to retry a
 * denied playlist, notify the tune explicitly: a paused player can retain the fatal loader error
 * without reporting it to Player.Listener. The controller still owns the one-time recovery.
 */
@androidx.annotation.OptIn(UnstableApi::class)
internal class JioTvPlusHlsLoadErrorPolicy(
    private val onPlaylistRefused: (JioTvPlusHlsLoadErrorPolicy, Int) -> Unit,
) : DefaultLoadErrorHandlingPolicy() {
    private val reported = AtomicBoolean(false)

    fun isReporting(status: Int?): Boolean = (status == 401 || status == 403) && reported.get()

    override fun getRetryDelayMsFor(loadErrorInfo: LoadErrorInfo): Long {
        val status = (loadErrorInfo.exception as? HttpDataSource.InvalidResponseCodeException)?.responseCode
        return if (loadErrorInfo.mediaLoadData.dataType == C.DATA_TYPE_MANIFEST && (status == 401 || status == 403)) {
            if (reported.compareAndSet(false, true)) onPlaylistRefused(this, status)
            C.TIME_UNSET
        } else {
            super.getRetryDelayMsFor(loadErrorInfo)
        }
    }
}

/** Fixed Media3 HLS resource categories; labels are safe debug-log literals. */
internal enum class HlsDataSourceStage(val label: String) {
    ROOT_MANIFEST("root_manifest"),
    CHILD_PLAYLIST("child_playlist"),
    SEGMENT("segment"),
    AES_KEY("aes_key"),
    UNKNOWN("unknown"),
}

/** Adds only an allowlisted failure-stage callback around one tune's actual HLS data source. */
private class HlsStageDataSource(
    private val delegate: DataSource,
    private val dataType: Int,
    private val rootManifestUri: Uri?,
    private val onHttpFailure: (HlsDataSourceStage, Int, Uri) -> Unit,
) : DataSource by delegate {
    override fun open(dataSpec: DataSpec): Long = try {
        delegate.open(dataSpec)
    } catch (failure: HttpDataSource.InvalidResponseCodeException) {
        onHttpFailure(stageFor(dataType, dataSpec.uri, rootManifestUri), failure.responseCode, dataSpec.uri)
        throw failure
    }
}

private fun stageFor(dataType: Int, uri: Uri, rootManifestUri: Uri?): HlsDataSourceStage = when (dataType) {
    C.DATA_TYPE_MANIFEST -> if (uri == rootManifestUri) {
        HlsDataSourceStage.ROOT_MANIFEST
    } else {
        HlsDataSourceStage.CHILD_PLAYLIST
    }

    C.DATA_TYPE_MEDIA -> HlsDataSourceStage.SEGMENT
    C.DATA_TYPE_DRM -> HlsDataSourceStage.AES_KEY
    else -> HlsDataSourceStage.UNKNOWN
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
        diagnosticProvider = playback.diagnosticProvider,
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
