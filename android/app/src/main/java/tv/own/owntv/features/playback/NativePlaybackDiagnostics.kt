package tv.own.owntv.features.playback

import android.util.Log
import androidx.media3.common.PlaybackException
import tv.own.owntv.BuildConfig
import tv.own.owntv.providers.playback.PlaybackDrmScheme
import tv.own.owntv.providers.playback.PlaybackProtocol

/**
 * The fixed set of diagnostics the native live player may emit under the `OSTNativePlayback` tag,
 * and only in debug builds. Allowlisted on purpose: [androidx.media3.common.MediaItem]s, errors and
 * DRM callbacks all carry URLs, headers, tokens, keys and account identifiers that must never reach
 * a log. Everything a marker may say is in the enum labels below, an enum name, a numeric HTTP
 * status or a numeric buffer count.
 */
internal enum class NativePlaybackMarker(val label: String) {
    READY("ready"),
    FIRST_FRAME("first frame"),
    DRM_KEYS("DRM keys loaded"),
    POSITION_ADVANCING("position advancing"),
}

/**
 * The sanitized reason a tune failed. The player reduces every Media3 error to one of these labels
 * and (when there is one) the numeric HTTP status; the exception itself, its message and any
 * URL/header material inside it never cross this boundary.
 */
internal enum class NativePlaybackErrorReason(val label: String) {
    AUTH("auth"),
    HTTP("http"),
    NETWORK("network"),
    DRM("drm"),
    UNSUPPORTED("unsupported"),
    UNKNOWN("unknown"),
}

/** The debug-only marker channel of the native live player. */
internal object NativePlaybackLog {
    const val TAG = "OSTNativePlayback"

    fun marker(marker: NativePlaybackMarker) {
        if (BuildConfig.DEBUG) Log.d(TAG, marker.label)
    }

    fun error(reason: NativePlaybackErrorReason, httpStatus: Int?) {
        if (BuildConfig.DEBUG) Log.d(TAG, "error reason=${reason.label} status=${httpStatus ?: "none"}")
    }

    /**
     * The prepared stream's container and, when it is protected, its key system. Both are enum
     * names: QA can tell an HLS fallback from a DASH/DRM tune without any provider URL or header.
     */
    fun stream(protocol: PlaybackProtocol, drm: PlaybackDrmScheme?) {
        if (BuildConfig.DEBUG) {
            Log.d(TAG, "stream protocol=${protocol.name} drm=${drm?.name ?: "none"}")
        }
    }

    /**
     * The decoder's rendered video buffer count when the position first advanced. A non-zero count
     * proves the video pipeline produced frames even when a screen capture of the player is black
     * (a surface/hardware-overlay symptom), and the count itself carries no provider material.
     */
    fun positionAdvancing(renderedVideoBuffers: Int) {
        if (BuildConfig.DEBUG) {
            Log.d(
                TAG,
                "${NativePlaybackMarker.POSITION_ADVANCING.label} " +
                    "renderedVideoBuffers=$renderedVideoBuffers",
            )
        }
    }
}

/**
 * Reduces a Media3 failure to its sanitized reason. [httpStatus] comes from the exception's
 * `InvalidResponseCodeException` cause when there is one, so the player can react to a media
 * 401/403 without ever reading (or logging) the request that produced it.
 *
 * DRM is classified before the media 401/403 rule. Media3 keeps the licence POST's HTTP status
 * exception inside the DRM failure, so a licence 403 also reports status 403. It must stay a
 * [NativePlaybackErrorReason.DRM] failure rather than enter the provider credential recovery that
 * a denied manifest is eligible for.
 */
internal fun playbackErrorReason(errorCode: Int, httpStatus: Int?): NativePlaybackErrorReason {
    if (errorCode in DRM_ERROR_CODES) return NativePlaybackErrorReason.DRM
    if (httpStatus == 401 || httpStatus == 403) return NativePlaybackErrorReason.AUTH
    return when (errorCode) {
        PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS,
        PlaybackException.ERROR_CODE_IO_INVALID_HTTP_CONTENT_TYPE,
        -> NativePlaybackErrorReason.HTTP

        PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
        PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
        PlaybackException.ERROR_CODE_TIMEOUT,
        PlaybackException.ERROR_CODE_DISCONNECTED,
        -> NativePlaybackErrorReason.NETWORK

        PlaybackException.ERROR_CODE_PARSING_MANIFEST_UNSUPPORTED,
        PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED,
        PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
        PlaybackException.ERROR_CODE_NOT_SUPPORTED,
        -> NativePlaybackErrorReason.UNSUPPORTED

        else -> NativePlaybackErrorReason.UNKNOWN
    }
}

private val DRM_ERROR_CODES = setOf(
    PlaybackException.ERROR_CODE_DRM_UNSPECIFIED,
    PlaybackException.ERROR_CODE_DRM_SCHEME_UNSUPPORTED,
    PlaybackException.ERROR_CODE_DRM_PROVISIONING_FAILED,
    PlaybackException.ERROR_CODE_DRM_CONTENT_ERROR,
    PlaybackException.ERROR_CODE_DRM_LICENSE_ACQUISITION_FAILED,
    PlaybackException.ERROR_CODE_DRM_DISALLOWED_OPERATION,
    PlaybackException.ERROR_CODE_DRM_SYSTEM_ERROR,
    PlaybackException.ERROR_CODE_DRM_DEVICE_REVOKED,
    PlaybackException.ERROR_CODE_DRM_LICENSE_EXPIRED,
)
