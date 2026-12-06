package tv.own.owntv.features.playback

import android.content.Context
import android.net.Uri
import android.view.Surface
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.drm.DefaultDrmSessionManagerProvider
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import tv.own.owntv.BuildConfig
import tv.own.owntv.providers.playback.NativePlayback
import tv.own.owntv.providers.playback.PlaybackDrmScheme

/**
 * The Media3/ExoPlayer engine of the native live player.
 *
 * One engine, one media item at a time: [prepare] clears whatever the player held before it opens
 * the new stream. Media requests go through an OkHttp data source whose network interceptor
 * enforces the tune's origin-scoped header policy, so a manifest/segment request only ever carries
 * the provider's media headers to the exact origin that resolved them — never to a redirect target
 * or an unrelated request. DRM requests use a dedicated transport (see [licenseTransport]): it
 * shares no cookie jar, authenticator or interceptor with the app client, so a licence request never
 * sees the media cookie and a media request never sees a licence credential. It refuses redirects
 * and, per prepared tune, sends the key-request headers only to the exact resolved licence origin.
 *
 * Every transport belongs to exactly one prepare: [prepare] builds a local [DefaultMediaSourceFactory]
 * with the media client and the DRM provider's licence client derived from that tune's immutable
 * policy, then hands the created source straight to the player. Nothing on the engine can re-policy
 * a transport that is already sending, so a request still in flight from the previous tune finishes
 * under the previous tune's policy (or with no licence headers at all) instead of being mutated by
 * the tune that replaced it. The engine keeps no per-tune factory: [clear] and [release] drop the
 * stopped source through the player.
 *
 * The engine emits only the allowlisted [NativePlaybackLog] markers in debug builds — plus the
 * container/DRM enum names and a rendered video buffer count — so no URL, header, token, key,
 * account identifier, provider response body or exception is ever logged.
 */
@androidx.annotation.OptIn(UnstableApi::class)
internal class Media3NativePlayerEngine(
    private val context: Context,
    private val baseClient: OkHttpClient,
    initialVolume: Int = 100,
    initialVolumeBeforeMute: Int = 100,
) : NativePlayerEngine, NativeVideoSink {

    /** Marker sampling cadence for the debug "position advancing" marker. */
    private val markers = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    // No engine-level MediaSourceFactory: prepare builds a local one per tune and passes the
    // created source to the player, so a retune has no shared factory to mutate.
    private val player: ExoPlayer = ExoPlayer.Builder(context).build()

    // The decoded display ratio of the tune's current video, cleared by clear(), which prepare()
    // calls before every retune, and by release(). The screen collects this to fit the picture
    // inside its bounds without distortion.
    private val aspectRatio = VideoAspectRatioTracker()
    val videoAspectRatio: StateFlow<Float?> = aspectRatio.ratio

    private val _volume = MutableStateFlow(initialVolume.coerceIn(0, 100))
    val volume: StateFlow<Int> = _volume.asStateFlow()
    private var volumeBeforeMute = initialVolumeBeforeMute.coerceIn(1, 100)

    /** Player-local gain only; system stream volume is deliberately untouched. */
    fun adjustVolume(delta: Int) {
        setVolume((_volume.value + delta).coerceIn(0, 100))
    }

    fun toggleMute() {
        setVolume(if (_volume.value > 0) 0 else volumeBeforeMute.coerceAtLeast(1))
    }

    private fun setVolume(value: Int) {
        if (released) return
        if (value > 0) volumeBeforeMute = value
        _volume.value = value
        player.volume = value / 100f
    }

    private var eventSink: ((NativePlayerEvent) -> Unit)? = null
    private var released = false
    private var positionJob: Job? = null

    init {
        player.volume = _volume.value / 100f
        // Live audio behaves like the rest of the app: it takes audio focus (duck, don't pause) and
        // pauses when headphones disconnect or a noisy route appears.
        player.setAudioAttributes(
            androidx.media3.common.AudioAttributes.DEFAULT,
            /* handleAudioFocus = */ true,
        )
        player.setHandleAudioBecomingNoisy(true)
        player.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                val sink = eventSink ?: return
                when (playbackState) {
                    Player.STATE_READY -> {
                        NativePlaybackLog.marker(NativePlaybackMarker.READY)
                        sink.invoke(NativePlayerEvent.Ready)
                    }

                    // A live item that finishes without a player error is over, not playing: the
                    // provider ended the playlist (or the live window collapsed). Report it so the
                    // controller offers Retry instead of leaving the panel in PLAYING forever.
                    // Temporary buffering stays a separate state and reports nothing.
                    Player.STATE_ENDED -> sink.invoke(NativePlayerEvent.Ended)
                }
            }

            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                if (playWhenReady) return
                // Media3 clears playWhenReady after a noisy route or permanent audio focus loss.
                // Transient focus loss suppresses playback separately and Media3 resumes it.
                if (reason != Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_BECOMING_NOISY &&
                    reason != Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS
                ) return
                eventSink?.invoke(NativePlayerEvent.PausedExternally)
            }

            override fun onRenderedFirstFrame() {
                if (eventSink == null) return
                NativePlaybackLog.marker(NativePlaybackMarker.FIRST_FRAME)
            }

            override fun onVideoSizeChanged(videoSize: VideoSize) {
                aspectRatio.onVideoSize(videoSize)
            }

            override fun onPlayerError(error: PlaybackException) {
                val sink = eventSink ?: return
                val status = httpStatusOf(error)
                val reason = playbackErrorReason(error.errorCode, status)
                NativePlaybackLog.error(reason, status)
                sink.invoke(NativePlayerEvent.Failed(reason, status))
            }
        })
        player.addAnalyticsListener(object : AnalyticsListener {
            override fun onDrmKeysLoaded(eventTime: AnalyticsListener.EventTime) {
                if (eventSink == null) return
                NativePlaybackLog.marker(NativePlaybackMarker.DRM_KEYS)
            }
        })
    }

    override fun prepare(playback: NativePlayback, onEvent: (NativePlayerEvent) -> Unit) {
        if (released) return
        clear()
        eventSink = onEvent

        val request = nativeMediaRequest(playback)
        NativePlaybackLog.stream(playback.protocol, playback.drm?.scheme)
        // This tune's media headers live only in this tune's client and this tune's local factory.
        // A later prepare builds a different factory; it cannot reach into the client an earlier
        // manifest/segment request is using.
        val policy = PlaybackHeaderPolicy.forPlayback(playback)
        val mediaClient = baseClient
            .newBuilder()
            .addNetworkInterceptor(policy.interceptor())
            .build()
        // A fresh factory and provider per tune. Media3's DefaultDrmSessionManagerProvider caches
        // the manager it built for one DrmConfiguration, and that manager keeps the data source
        // factory it was built with, so reusing a provider would let a cached manager outlive the
        // tune whose licence policy it captured. Here both objects belong only to this prepare,
        // and an unprotected tune gets a provider with no licence factory at all.
        val mediaDataSourceFactory = OkHttpDataSource.Factory(mediaClient)
        val drmProvider = DefaultDrmSessionManagerProvider()
        request.drm?.let { drm ->
            // The transport is handed this tune's policy by value. It cannot read engine state, so
            // an in-flight request from the previous tune keeps the previous tune's policy (or the
            // null policy of an earlier unprotected tune) no matter when the retune swaps anything.
            val licensePolicy = PlaybackHeaderPolicy.forLicense(drm)
            drmProvider.setDrmHttpDataSourceFactory(
                OkHttpDataSource.Factory(licenseTransport(licensePolicy)),
            )
        }

        val mediaItem = mediaItemOf(request)
        val key = request.key
        val mediaSource = if (key != null && request.mimeType == MimeTypes.APPLICATION_M3U8) {
            // Media3 asks an HlsDataSourceFactory for a data source per data type. The media
            // factory is used for the manifest and the segments; a separate, from-scratch key
            // transport is used only for the AES-128 encryption keys (C.DATA_TYPE_DRM), with this
            // tune's exact key origin/path policy and redirects refused.
            val keyFactory = OkHttpDataSource.Factory(keyTransport(PlaybackHeaderPolicy.forKey(key), policy))
            HlsMediaSource.Factory(
                NativeHlsDataSourceFactory(media = mediaDataSourceFactory, key = keyFactory),
            )
                .setDrmSessionManagerProvider(drmProvider)
                .createMediaSource(mediaItem)
        } else {
            DefaultMediaSourceFactory(context)
                .setDataSourceFactory(mediaDataSourceFactory)
                .setDrmSessionManagerProvider(drmProvider)
                .createMediaSource(mediaItem)
        }

        player.setMediaSource(mediaSource)
        player.playWhenReady = true
        player.prepare()
        startPositionMarker()
    }

    /** Stops playback and forgets the media, keeping the player and surface for the next tune. */
    override fun clear() {
        positionJob?.cancel()
        positionJob = null
        eventSink = null
        aspectRatio.clear()
        if (released) return
        player.stop()
        player.clearMediaItems()
    }

    override fun play() {
        if (released) return
        player.play()
    }

    override fun pause() {
        if (released) return
        player.pause()
    }

    /** Terminal: frees the player and its surface. Idempotent; the controller never retunes after. */
    override fun release() {
        if (released) return
        released = true
        positionJob?.cancel()
        positionJob = null
        eventSink = null
        aspectRatio.clear()
        player.stop()
        player.clearMediaItems()
        player.clearVideoSurface()
        player.release()
        markers.cancel()
    }

    override fun setSurface(surface: Surface) {
        if (!released) player.setVideoSurface(surface)
    }

    override fun clearSurface() {
        if (!released) player.clearVideoSurface()
    }

    /**
     * The numeric HTTP status a data-source failure carried, when it carried one. Only the integer
     * is read out; the exception and everything attached to it are dropped here.
     */
    private fun httpStatusOf(error: PlaybackException): Int? {
        var cause: Throwable? = error
        var depth = 0
        while (cause != null && depth < 8) {
            if (cause is HttpDataSource.InvalidResponseCodeException) return cause.responseCode
            cause = cause.cause
            depth++
        }
        return null
    }

    private fun mediaItemOf(request: NativeMediaRequest): MediaItem {
        val builder = MediaItem.Builder()
            .setUri(Uri.parse(request.manifestUrl))
            .setMimeType(request.mimeType)
        request.drm?.let { drm ->
            val uuid = when (drm.scheme) {
                PlaybackDrmScheme.WIDEVINE -> C.WIDEVINE_UUID
                PlaybackDrmScheme.CLEARKEY -> C.CLEARKEY_UUID
            }
            builder.setDrmConfiguration(
                MediaItem.DrmConfiguration.Builder(uuid)
                    .setLicenseUri(drm.licenseUrl)
                    .setLicenseRequestHeaders(drm.headers)
                    // The licence URL the provider resolved is the only one this player authorizes:
                    // a key request must never substitute a URL from the manifest or MediaDrm.
                    .setForceDefaultLicenseUri(true)
                    .build(),
            )
        }
        return builder.build()
    }

    /** Debug-only: reports once when the position is actually advancing for this prepare. */
    private fun startPositionMarker() {
        if (!BuildConfig.DEBUG) return
        var lastPosition = -1L
        positionJob = markers.launch {
            while (isActive) {
                delay(POSITION_SAMPLE_MS)
                if (!player.isPlaying) continue
                val position = player.currentPosition
                if (lastPosition >= 0 && position > lastPosition) {
                    NativePlaybackLog.positionAdvancing(renderedVideoBuffers())
                    return@launch
                }
                lastPosition = position
            }
        }
    }

    /**
     * Rendered video buffers so far. `ensureUpdated` applies the decoder thread's pending counters,
     * so the number is the one QA needs when a black screen accompanies "position advancing".
     */
    private fun renderedVideoBuffers(): Int {
        val counters = player.videoDecoderCounters ?: return 0
        counters.ensureUpdated()
        return counters.renderedOutputBufferCount
    }

    private companion object {
        const val POSITION_SAMPLE_MS = 2_000L
    }
}

/**
 * The decoded video's display width-to-height ratio, or null while no valid size is known.
 *
 * Media3 reports the pixel width-to-height ratio alongside the decoded size. A settling or malformed
 * report (zero/negative dimensions, a zero/negative/non-finite pixel ratio, or a non-finite result)
 * is reported as null so the surface falls back to its designed bounds instead of collapsing.
 */
internal fun videoDisplayAspectRatio(videoSize: VideoSize): Float? {
    if (videoSize.width <= 0 || videoSize.height <= 0) return null
    val pixelRatio = videoSize.pixelWidthHeightRatio
    if (!pixelRatio.isFinite() || pixelRatio <= 0f) return null
    val ratio = videoSize.width * pixelRatio / videoSize.height
    return ratio.takeIf { it.isFinite() && it > 0f }
}

/**
 * Holds one tune's decoded aspect ratio. The engine feeds it from
 * [Player.Listener.onVideoSizeChanged] and clears it on every retune (via [clear]) and on release, so
 * the screen never fits a new channel to the previous channel's shape.
 */
internal class VideoAspectRatioTracker {
    private val _ratio = MutableStateFlow<Float?>(null)
    val ratio: StateFlow<Float?> = _ratio.asStateFlow()

    fun onVideoSize(videoSize: VideoSize) {
        _ratio.value = videoDisplayAspectRatio(videoSize)
    }

    fun clear() {
        _ratio.value = null
    }
}
