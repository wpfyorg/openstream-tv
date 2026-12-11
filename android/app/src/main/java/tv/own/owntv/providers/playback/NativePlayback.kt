package tv.own.owntv.providers.playback

import okhttp3.HttpUrl
import tv.own.owntv.providers.ProviderId
import tv.own.owntv.providers.ProviderSession

/** The streaming container a provider resolved a channel to. */
internal enum class PlaybackProtocol {
    HLS,
    DASH,
}

/** The key-system family a manifest's licence request uses. */
internal enum class PlaybackDrmScheme {
    WIDEVINE,
    CLEARKEY,
}

/**
 * The licence endpoint one DRM-protected manifest needs, with the headers its request requires.
 *
 * The URL and headers are integration data: they routinely carry a signed query string or a
 * provider authorization header. [toString] therefore renders only the scheme and the header count,
 * so logging a [NativePlayback] can never expose them.
 */
internal data class PlaybackDrm(
    val scheme: PlaybackDrmScheme,
    val licenseUrl: HttpUrl,
    val headers: Map<String, String> = emptyMap(),
) {
    override fun toString(): String =
        "PlaybackDrm(scheme=$scheme, headers=${headers.size})"
}

/**
 * The provider's HLS AES-128 key authorization: the exact key endpoint that may receive [headers].
 *
 * Jio's key endpoint rejects a UA/cookie-only request, but its account headers must never travel to
 * the manifests, the segments or an arbitrary redirect target. [keyUrl] supplies the provider's
 * fixed key origin and canonical path, never the manifest origin. For JioTV+ HLS, the native player
 * may also authorize the exact key URI parsed from a same-origin tune playlist; that URI must keep
 * this pinned scheme/host/port and the key transport still refuses redirects. [toString] renders
 * neither the URL nor a header value.
 */
internal data class PlaybackKeyRequest(
    val keyUrl: HttpUrl,
    val headers: Map<String, String> = emptyMap(),
) {
    override fun toString(): String =
        "PlaybackKeyRequest(headers=${headers.size}, keyUrl=<redacted>)"
}

/**
 * One playable provider stream: the manifest URL the player opens, the container it uses, the
 * headers every manifest/segment request needs, the trusted HLS key request when it has one, and
 * the licence request when it is protected.
 *
 * Manifest query parameters are integration data, not identity: they can carry short-lived
 * signatures, so the URL, the headers, the key request and the DRM licence URL are never rendered
 * by [toString] or a log. [key] and [drm] apply the same rule through their own [toString]s.
 */
internal data class NativePlayback(
    val manifestUrl: HttpUrl,
    val protocol: PlaybackProtocol,
    val headers: Map<String, String> = emptyMap(),
    val key: PlaybackKeyRequest? = null,
    val drm: PlaybackDrm? = null,
    /** Opt-in provider tag for narrowly scoped HLS resource-stage diagnostics. */
    val diagnosticProvider: ProviderId? = null,
    /** A media 401/403 warrants a fresh provider-issued URL, not a new login. Excludes DRM errors. */
    val renewMediaUrlOnDenial: Boolean = false,
) {
    override fun toString(): String =
        "NativePlayback(protocol=$protocol, headers=${headers.size}, key=$key, drm=$drm, " +
            "manifestUrl=<redacted>)"
}

/**
 * A resolved stream plus the exact active-session generation that produced it. The player may
 * apply [playback] only while [revision] is still the live active revision, so a provider switch,
 * logout or external reauthentication cannot let a late answer reuse an older login. The
 * resolver's own bounded credential refresh returns the revision it committed, which is what lets
 * the same tune continue through that one refresh.
 */
internal data class ResolvedNativePlayback(
    val playback: NativePlayback,
    val revision: Long,
    /** Whether an access-credential refresh was attempted; SSO-only revision changes do not count. */
    val authRefreshAttempted: Boolean = false,
)

/** The sanitized reason a provider stream could not be resolved. */
internal enum class PlaybackFailure {
    /** No compiled source serves this provider at all. */
    UNSUPPORTED,

    /** The provider denied the session, and no permitted refresh recovered it. */
    UNAUTHORIZED,

    /** The provider refused this channel request. This is not evidence of an expired login. */
    CHANNEL_DENIED,

    /** The stream or the session needed to reach it is temporarily unavailable or superseded. */
    UNAVAILABLE,
}

/**
 * A resolution failure that is safe to show, log and map to UI: it carries one of the fixed
 * [PlaybackFailure] reasons and never a provider URL, header, credential or response body.
 *
 * [producingRevision] is the exact active generation the resolver confirmed when the provider
 * produced this failure. It is set only for a failure whose snapshot was still live at that
 * moment, so the player can keep a retryable panel for that generation (including a retry after
 * the resolver's own permitted refresh) and still dismiss it once any newer login is active.
 */
internal class PlaybackResolutionException(
    val reason: PlaybackFailure,
    val producingRevision: Long? = null,
    /** True when this resolution already made its one permitted access-credential refresh attempt. */
    val authRefreshAttempted: Boolean = false,
) : Exception("playback resolution failed: $reason")

/**
 * One provider's playback boundary: the only code that turns a [ProviderSession] and a channel id
 * into a [NativePlayback]. Implementations perform provider requests only; they never read or
 * mutate [tv.own.owntv.providers.ProviderSessionManager], persist a session, or log their inputs.
 *
 * All methods are cancellable. Implementations must translate provider transport, HTTP and parse
 * failures into [PlaybackResolutionException] with a sanitized [PlaybackFailure] and must not
 * forward an exception whose message can contain a URL, header or credential.
 */
internal interface ProviderPlaybackSource {
    val provider: ProviderId

    /**
     * Resolves [channelId] for [session]. Throws [PlaybackResolutionException] when the provider
     * refuses the stream or the session; the resolver performs any permitted auth retry.
     */
    suspend fun resolve(session: ProviderSession, channelId: String): NativePlayback

    /**
     * Attempts one credential rotation for [session] after a media denial.
     *
     * Returns the replacement session when the provider rotated its credentials, or `null` when
     * there is no refresh flow or the stored credentials do not permit one. A provider must not
     * persist or log out anything here: the resolver commits a genuinely different result under
     * compare-and-replace for the same active session.
     */
    suspend fun refresh(session: ProviderSession): ProviderSession? = null

    /** Pre-playback rotation, distinct from reacting to an access denial. */
    suspend fun refreshDue(session: ProviderSession, nowMillis: Long): ProviderSession? = refresh(session)
}
