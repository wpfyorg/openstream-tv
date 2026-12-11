package tv.own.owntv.features.playback

import android.util.Log
import androidx.media3.common.PlaybackException
import tv.own.owntv.BuildConfig
import tv.own.owntv.providers.playback.PlaybackDrmScheme
import tv.own.owntv.providers.playback.PlaybackProtocol

/**
 * The fixed set of diagnostics the native live player may emit under the `OSTNativePlayback` tag,
 * and only in debug or opt-in diagnostic builds. Allowlisted on purpose: [androidx.media3.common.MediaItem]s, errors and
 * DRM callbacks all carry URLs, headers, tokens, keys and account identifiers that must never reach
 * a log. Everything a marker may say is in the enum labels below, an enum name, a numeric HTTP
 * status or a numeric buffer count.
 */
internal enum class NativePlaybackMarker(val label: String) {
    READY("ready"),
    DASH_MEDIA_UPDATED("DASH media updated in place"),
    FIRST_FRAME("first frame"),
    DRM_KEYS("DRM keys loaded"),
    POSITION_ADVANCING("position advancing"),
}

/** Fixed monotonic timing stages; never include channel, provider, URL or session identifiers. */
internal enum class NativePlaybackTiming(val label: String) {
    RESOLUTION("resolution"),
    PREPARE_SETUP("prepare_setup"),
    FIRST_MANIFEST("first_manifest_loaded"),
    CLOCK_SYNC("clock_sync_loaded"),
    FIRST_MEDIA_LOAD("first_media_loaded"),
    DRM_SESSION("drm_session_acquired"),
    KEYS_READY("keys_ready"),
    DECODER_READY("video_decoder_ready"),
    FIRST_FRAME("first_frame"),
}

internal fun nativePlaybackDurationMessage(stage: NativePlaybackTiming, elapsedMillis: Long): String =
    "${stage.label}_ms=${elapsedMillis.coerceAtLeast(0)}"

/** Height-only track summary: deliberately excludes format IDs, codecs, and all request metadata. */
internal fun nativeVideoTracksMessage(heights: Iterable<Int>, selectedHeight: Int?): String {
    val available = heights.filter { it > 0 }.distinct().sortedDescending()
    return "video_tracks=${available.joinToString(",").ifEmpty { "none" }} " +
        "available_max=${available.firstOrNull() ?: 0} selected=${selectedHeight?.takeIf { it > 0 } ?: 0}"
}

internal fun nativeVideoSizeMessage(width: Int, height: Int): String =
    "video_size=${width.takeIf { it > 0 } ?: 0}x${height.takeIf { it > 0 } ?: 0}"

/**
 * The sanitized reason a tune failed. The player reduces every Media3 error to one of these labels
 * and (when there is one) the numeric HTTP status; the exception itself, its message and any
 * URL/header material inside it never cross this boundary.
 */
internal enum class NativePlaybackErrorReason(val label: String) {
    AUTH("auth"),
    HTTP("http"),
    NETWORK("network"),
    LIVE_WINDOW("live_window"),
    STALLED("stalled"),
    DRM("drm"),
    UNSUPPORTED("unsupported"),
    UNKNOWN("unknown"),
}

/** The opt-in marker channel of the native live player. */
internal object NativePlaybackLog {
    const val TAG = "OSTNativePlayback"
    val enabled = BuildConfig.DEBUG || BuildConfig.DIAGNOSTIC_BUILD

    fun marker(marker: NativePlaybackMarker) {
        if (enabled) Log.d(TAG, marker.label)
    }

    /** Coarse monotonic stage duration. [stage] is supplied only by fixed call sites. */
    fun duration(stage: NativePlaybackTiming, elapsedMillis: Long) {
        if (enabled) Log.d(TAG, nativePlaybackDurationMessage(stage, elapsedMillis))
    }

    fun videoSize(width: Int, height: Int) {
        if (enabled) Log.d(TAG, nativeVideoSizeMessage(width, height))
    }

    fun videoTracks(heights: Iterable<Int>, selectedHeight: Int?) {
        if (enabled) Log.d(TAG, nativeVideoTracksMessage(heights, selectedHeight))
    }

    fun error(reason: NativePlaybackErrorReason, httpStatus: Int?) {
        if (enabled) Log.d(TAG, "error reason=${reason.label} status=${httpStatus ?: "none"}")
    }

    fun playerState(state: Int, playing: Boolean, wanted: Boolean, suppression: Int) {
        if (enabled) Log.d(TAG, "player state=$state playing=$playing wanted=$wanted suppression=$suppression")
    }

    fun playIntent(wanted: Boolean, reason: Int) {
        if (enabled) Log.d(TAG, "play intent wanted=$wanted reason=$reason")
    }

    fun playerGain(percent: Int) {
        if (enabled) Log.d(TAG, "player gain percent=$percent")
    }

    fun frameSample(intervalMs: Long, positionDeltaMs: Long, rendered: Int, dropped: Int, audio: Boolean) {
        if (enabled) Log.d(
            TAG, "player sample ms=$intervalMs position_delta_ms=$positionDeltaMs rendered=$rendered dropped=$dropped audio_track=$audio",
        )
    }

    /** Jio HLS resource refusal; [stage] is a fixed label and [httpStatus] is numeric only. */
    fun hlsFailure(
        stage: HlsDataSourceStage,
        httpStatus: Int,
        keyDiagnostics: HlsKeyFailureDiagnostics? = null,
    ) {
        if (enabled) {
            Log.d(TAG, hlsFailureMessage(stage, httpStatus, keyDiagnostics))
        }
    }

    /**
     * The prepared stream's container and, when it is protected, its key system. Both are enum
     * names: QA can tell an HLS fallback from a DASH/DRM tune without any provider URL or header.
     */
    fun stream(protocol: PlaybackProtocol, drm: PlaybackDrmScheme?) {
        if (enabled) {
            Log.d(TAG, "stream protocol=${protocol.name} drm=${drm?.name ?: "none"}")
        }
    }

    /**
     * The decoder's rendered video buffer count when the position first advanced. A non-zero count
     * proves the video pipeline produced frames even when a screen capture of the player is black
     * (a surface/hardware-overlay symptom), and the count itself carries no provider material.
     */
    fun positionAdvancing(renderedVideoBuffers: Int) {
        if (enabled) {
            Log.d(
                TAG,
                "${NativePlaybackMarker.POSITION_ADVANCING.label} " +
                    "renderedVideoBuffers=$renderedVideoBuffers",
            )
        }
    }
}

internal fun hlsFailureMessage(
    stage: HlsDataSourceStage,
    httpStatus: Int,
    keyDiagnostics: HlsKeyFailureDiagnostics? = null,
): String = buildString {
    append("hls stage=${stage.label} status=$httpStatus")
    keyDiagnostics?.let { details ->
        append(" request_parse_valid=${details.requestParseValid}")
        append(" key_scheme_match=${details.keySchemeMatches}")
        append(" key_host_match=${details.keyHostMatches}")
        append(" key_port_match=${details.keyPortMatches}")
        append(" key_path_match=${details.keyPathMatches}")
        append(" external_identity_present=${details.externalIdentityPresent}")
        append(" key_target_matches=${details.keyTargetMatches}")
        append(" alternate_path_authorized=${details.alternatePathAuthorized}")
        append(" key_headers_present=${details.keyHeadersPresent}")
        append(" key_profile=${details.headerProfile.label}")
        append(" cookie_source=${details.cookieSource.label}")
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

        PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW -> NativePlaybackErrorReason.LIVE_WINDOW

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
