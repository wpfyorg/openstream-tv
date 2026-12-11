package tv.own.owntv.features.playback

import android.content.Context
import android.net.Uri
import android.os.SystemClock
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
import androidx.media3.exoplayer.dash.DashMediaSource
import androidx.media3.exoplayer.dash.DefaultDashChunkSource
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.DefaultLoadControl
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
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import tv.own.owntv.providers.ProviderId
import tv.own.owntv.providers.playback.NativePlayback
import tv.own.owntv.providers.playback.PlaybackDrmScheme

/** Startup-only policy for the native live engine; queue and rebuffer defaults stay Media3-owned. */
internal object NativeLiveBufferPolicy {
    /** Start after the first decodable media is ready instead of waiting for a full second. */
    const val START_BUFFER_MS = 250
}

/** One prepare only. Let Media3 handle startup and brief interruptions itself. */
internal class NativeRebufferWatch(
    private val scope: CoroutineScope,
    private val waitForTimeout: suspend () -> Unit = { delay(15_000L) },
    private val onTimeout: () -> Unit,
) {
    private var hasPlayed = false
    private var pending: Job? = null

    fun update(playing: Boolean, buffering: Boolean, wanted: Boolean, suppressed: Boolean) {
        if (playing) hasPlayed = true
        if (!hasPlayed || !buffering || !wanted || suppressed) {
            cancel()
        } else if (pending == null) {
            pending = scope.launch {
                waitForTimeout()
                onTimeout()
            }
        }
    }

    fun cancel() {
        pending?.cancel()
        pending = null
    }
}

/** Avoid repeating ExoPlayer's synchronous stop/clear work when a tune is already media-empty. */
internal class NativePlayerMediaClearGuard {
    private var hasMedia = false

    fun mediaAssigned() {
        hasMedia = true
    }

    fun clearIfNeeded(clear: () -> Unit) {
        if (!hasMedia) return
        hasMedia = false
        clear()
    }
}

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
 * The engine emits only the allowlisted [NativePlaybackLog] markers in debug or diagnostic builds — plus the
 * container/DRM enum names and a rendered video buffer count — so no URL, header, token, key,
 * account identifier, provider response body or exception is ever logged.
 */
@androidx.annotation.OptIn(UnstableApi::class)
internal class Media3NativePlayerEngine(
    private val context: Context,
    private val baseClient: OkHttpClient,
    initialVolume: Int = 100,
    initialVolumeBeforeMute: Int = 100,
    audioManagedByPlaybackSession: Boolean = false,
    silentPreview: Boolean = false,
) : NativePlayerEngine, NativeVideoSink {

    /** Marker sampling cadence for the debug "position advancing" marker. */
    private val markers = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    // No engine-level MediaSourceFactory: prepare builds a local one per tune and passes the
    // created source to the player, so a retune has no shared factory to mutate. This engine is
    // exclusively for live provider/add-on tunes (including the muted native preview); lower only
    // the first-start threshold while keeping Media3's default queue and post-rebuffer protection.
    private val player: ExoPlayer = ExoPlayer.Builder(context)
        .setLoadControl(
            DefaultLoadControl.Builder().setBufferDurationsMs(
                DefaultLoadControl.DEFAULT_MIN_BUFFER_MS,
                DefaultLoadControl.DEFAULT_MAX_BUFFER_MS,
                NativeLiveBufferPolicy.START_BUFFER_MS,
                DefaultLoadControl.DEFAULT_BUFFER_FOR_PLAYBACK_AFTER_REBUFFER_MS,
            ).build(),
        )
        .build()

    // The decoded display ratio of the tune's current video, cleared by clear(), which prepare()
    // calls before every retune, and by release(). The screen collects this to fit the picture
    // inside its bounds without distortion.
    private val aspectRatio = VideoAspectRatioTracker()
    val videoAspectRatio: StateFlow<Float?> = aspectRatio.ratio
    val videoRes: StateFlow<String> = aspectRatio.resolution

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
        if (eventSink != null) NativePlaybackLog.playerGain(value)
    }

    private var eventSink: ((NativePlayerEvent) -> Unit)? = null
    private val mediaClearGuard = NativePlayerMediaClearGuard()
    private val startupAnalytics = if (NativePlaybackLog.enabled) NativeStartupAnalytics() else null
    private val presentation = NativePresentation()
    val waitingForPresentation: StateFlow<Boolean> = presentation.pending
    private var activeHlsKeyUriAuthorization: HlsKeyUriAuthorization? = null
    private var activeHlsLoadErrorPolicy: JioHlsLoadErrorPolicy? = null
    private var activeHlsPlaylistCookies: HlsPlaylistCookies? = null
    private var released = false
    private var positionJob: Job? = null
    private var rebufferWatch: NativeRebufferWatch? = null
    private var diagnosticsJob: Job? = null
    /** Incremented on every observed pause/buffer transition so unsampled interruptions break steady time. */
    private var playbackInterruptionGeneration = 0L

    init {
        player.volume = _volume.value / 100f
        // Standalone playback owns Android audio focus and noisy-route handling itself. In the
        // shell, PlaybackSession already does both for the active engine. A second focus request
        // from Media3 would let one of the app's own listeners pause the other after Ready.
        val ownsAudioFocus = !audioManagedByPlaybackSession && !silentPreview
        player.setAudioAttributes(androidx.media3.common.AudioAttributes.DEFAULT, ownsAudioFocus)
        // PlaybackSession owns focus, not route-disconnect semantics: audible shell playback still
        // pauses on headphone removal. Silent previews disable both behaviors.
        player.setHandleAudioBecomingNoisy(!silentPreview)
        if (silentPreview) {
            // Muted browse previews neither decode audio nor compete for system audio focus.
            player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
                .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, true).build()
        }
        player.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState != Player.STATE_READY) playbackInterruptionGeneration++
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

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (!isPlaying) playbackInterruptionGeneration++
            }

            override fun onEvents(player: Player, events: Player.Events) {
                if (events.containsAny(Player.EVENT_PLAYBACK_STATE_CHANGED, Player.EVENT_TRACKS_CHANGED)) {
                    val tracks = player.currentTracks
                    presentation.state(
                        player.currentMediaItem?.localConfiguration?.tag,
                        readyToPlay = player.playbackState == Player.STATE_READY,
                        onlyAudio = !tracks.isTypeSelected(C.TRACK_TYPE_VIDEO) && tracks.isTypeSelected(C.TRACK_TYPE_AUDIO),
                    )
                }
                rebufferWatch?.update(
                    playing = player.isPlaying,
                    buffering = player.playbackState == Player.STATE_BUFFERING,
                    wanted = player.playWhenReady,
                    suppressed = player.playbackSuppressionReason != Player.PLAYBACK_SUPPRESSION_REASON_NONE,
                )
                if (NativePlaybackLog.enabled && eventSink != null && events.containsAny(
                        Player.EVENT_PLAYBACK_STATE_CHANGED,
                        Player.EVENT_IS_PLAYING_CHANGED,
                        Player.EVENT_PLAY_WHEN_READY_CHANGED,
                        Player.EVENT_PLAYBACK_SUPPRESSION_REASON_CHANGED,
                    )
                ) {
                    NativePlaybackLog.playerState(
                        player.playbackState, player.isPlaying, player.playWhenReady, player.playbackSuppressionReason,
                    )
                }
            }

            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                if (eventSink != null) NativePlaybackLog.playIntent(playWhenReady, reason)
                if (playWhenReady) return
                // Media3 clears playWhenReady after a noisy route or permanent audio focus loss.
                // Transient focus loss suppresses playback separately and Media3 resumes it.
                if (reason != Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_BECOMING_NOISY &&
                    reason != Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS
                ) return
                eventSink?.invoke(NativePlayerEvent.PausedExternally)
            }

            override fun onVideoSizeChanged(videoSize: VideoSize) {
                aspectRatio.onVideoSize(videoSize)
                NativePlaybackLog.videoSize(videoSize.width, videoSize.height)
            }

            override fun onTracksChanged(tracks: androidx.media3.common.Tracks) {
                if (!NativePlaybackLog.enabled) return
                val videoGroups = tracks.groups.filter { it.type == C.TRACK_TYPE_VIDEO }
                val heights = videoGroups.flatMap { group ->
                    (0 until group.length).map { group.getTrackFormat(it).height }
                }
                // An adaptive group can select several eligible tracks. Report the active
                // format, not the first (often lowest) eligible rendition.
                val selectedHeight = player.videoFormat?.height
                NativePlaybackLog.videoTracks(heights, selectedHeight)
            }

            override fun onPlayerError(error: PlaybackException) {
                val sink = eventSink ?: return
                val status = httpStatusOf(error)
                // The playlist policy already claimed this refusal for media-URL recovery.
                if (activeHlsLoadErrorPolicy?.isReporting(status) == true) return
                val reason = playbackErrorReason(error.errorCode, status)
                NativePlaybackLog.error(reason, status)
                sink.invoke(NativePlayerEvent.Failed(reason, status))
            }
        })
        // READY can precede the first video frame; audio-only items legitimately have none.
        // Media3 attributes this callback to the emitting item, even during a rapid retune.
        player.addAnalyticsListener(object : AnalyticsListener {
            override fun onRenderedFirstFrame(eventTime: AnalyticsListener.EventTime, output: Any, renderTimeMs: Long) {
                presentation.firstFrame(eventTime.itemTag())
            }
        })
        startupAnalytics?.let(player::addAnalyticsListener)
    }

    private var rollingDash: RollingDashMedia? = null
    private var dashRefresh: Job? = null

    override fun prepare(playback: NativePlayback, onEvent: (NativePlayerEvent) -> Unit) =
        prepareNative(playback, null, onEvent)

    override fun prepareRollingDash(playback: NativePlayback, renew: suspend () -> NativePlayback?, onEvent: (NativePlayerEvent) -> Unit) =
        prepareNative(playback, renew, onEvent)

    private fun prepareNative(playback: NativePlayback, renew: (suspend () -> NativePlayback?)?, onEvent: (NativePlayerEvent) -> Unit) {
        if (released) return
        clear()
        val setupStartedAt = SystemClock.elapsedRealtime()
        eventSink = onEvent

        if (playback.renewMediaUrlOnDenial) {
            rebufferWatch = NativeRebufferWatch(markers) {
                if (eventSink === onEvent && player.playbackState == Player.STATE_BUFFERING &&
                    player.playWhenReady && player.playbackSuppressionReason == Player.PLAYBACK_SUPPRESSION_REASON_NONE
                ) {
                    NativePlaybackLog.error(NativePlaybackErrorReason.STALLED, null)
                    onEvent(NativePlayerEvent.Failed(NativePlaybackErrorReason.STALLED, null))
                }
            }
        }
        val request = nativeMediaRequest(playback)
        NativePlaybackLog.stream(playback.protocol, playback.drm?.scheme)
        NativePlaybackLog.playerGain(_volume.value)
        // This tune's media headers live only in this tune's client and this tune's local factory.
        // A later prepare builds a different factory; it cannot reach into the client an earlier
        // manifest/segment request is using.
        val policy = PlaybackHeaderPolicy.forPlayback(playback)
        val rolling = renew?.let { RollingDashMedia(playback) }.also { rollingDash = it }
        val mediaClientBuilder = baseClient.newBuilder().addNetworkInterceptor(rolling?.media() ?: policy.interceptor())
        val key = request.key
        val jioTvPlusHls = request.diagnosticProvider == ProviderId.JIOTV_PLUS &&
            request.mimeType == MimeTypes.APPLICATION_M3U8
        val keyPolicy = key?.let(PlaybackHeaderPolicy::forKey)
        // Both Jio APIs can issue a signed playlist whose exact AES key URL differs from
        // the historical default path. Trust only Media3's parsed URI for this tune on
        // the pinned HTTPS key origin, never a redirect or arbitrary path on that host.
        val jioHls = jioTvPlusHls || (request.diagnosticProvider == ProviderId.JIOTV &&
            request.mimeType == MimeTypes.APPLICATION_M3U8)
        val keyUriAuthorization = if (jioHls && keyPolicy != null) {
            HlsKeyUriAuthorization(
                trustedTuneOrigin = PlaybackOrigin.of(playback.manifestUrl),
                keyPolicy = keyPolicy,
            ).also { activeHlsKeyUriAuthorization = it }
        } else {
            null
        }
        keyUriAuthorization?.let {
            mediaClientBuilder.addNetworkInterceptor(it.provenanceInterceptor())
        }
        val mediaClient = mediaClientBuilder.build()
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

        val mediaItem = mediaItemOf(request, setupStartedAt)
        val mediaSource = if (key != null && request.mimeType == MimeTypes.APPLICATION_M3U8) {
            // Media3 asks an HlsDataSourceFactory for a data source per data type. The media
            // factory is used for the manifest and the segments; a separate, from-scratch key
            // transport is used only for the AES-128 encryption keys (C.DATA_TYPE_DRM), with this
            // tune's pinned key origin, with redirects refused. Alternate paths require
            // exact per-tune proof from the HTTPS playlist consumed by Media3.
            val diagnoseHlsMediaStages = NativePlaybackLog.enabled && jioHls
            val keyPolicy = requireNotNull(keyPolicy)
            var playlistLogicalUri: ((Uri, Uri) -> Uri?)? = null
            val playlistFactory = keyUriAuthorization?.let { authorization ->
                val playlistBuilder = mediaClient.newBuilder().cache(null).cookieJar(CookieJar.NO_COOKIES)
                val cookies = HlsPlaylistCookies(PlaybackOrigin.of(playback.manifestUrl))
                activeHlsPlaylistCookies = cookies
                playlistLogicalUri = cookies::logicalUriFor
                playlistBuilder.addInterceptor(cookies.captureAndRetry())
                    .addNetworkInterceptor(cookies.applyReplacement())
                val playlistClient = playlistBuilder.build()
                OkHttpDataSource.Factory(authorization.playlistCallFactory(playlistClient))
            } ?: mediaDataSourceFactory
            val hlsFactory = HlsMediaSource.Factory(
                NativeHlsDataSourceFactory(
                    media = mediaDataSourceFactory,
                    key = OkHttpDataSource.Factory(
                        keyTransport(
                            keyPolicy,
                            policy,
                            allowKeyUriHdnea = jioTvPlusHls,
                            keyUriAuthorization = keyUriAuthorization,
                        ),
                    ),
                    rootManifestUri = if (diagnoseHlsMediaStages) Uri.parse(request.manifestUrl) else null,
                    onHttpFailure = if (diagnoseHlsMediaStages) { stage, status, uri ->
                        val keyDiagnostics = if (stage == HlsDataSourceStage.AES_KEY) {
                            hlsKeyFailureDiagnostics(uri, key, keyPolicy, policy, keyUriAuthorization, allowKeyUriHdnea = jioTvPlusHls)
                        } else {
                            null
                        }
                        NativePlaybackLog.hlsFailure(stage, status, keyDiagnostics)
                    } else {
                        null
                    },
                    keyUriAuthorization = keyUriAuthorization,
                    logicalPlaylistUri = playlistLogicalUri,
                    manifest = playlistFactory,
                ),
            )
            keyUriAuthorization?.let { hlsFactory.setPlaylistParserFactory(it.parserFactory()) }
            if (jioHls) {
                val manifestErrors = JioHlsLoadErrorPolicy { owner, status ->
                    // Media3 calls its retry policy from the playback looper. Controller calls
                    // must stay on the application thread and must not outlive this prepare().
                    markers.launch {
                        if (activeHlsLoadErrorPolicy === owner && eventSink === onEvent) {
                            positionJob?.cancel()
                            positionJob = null
                            NativePlaybackLog.error(NativePlaybackErrorReason.AUTH, status)
                            onEvent(NativePlayerEvent.PlaylistRefused)
                        }
                    }
                }
                activeHlsLoadErrorPolicy = manifestErrors
                hlsFactory.setLoadErrorHandlingPolicy(manifestErrors)
            }
            hlsFactory
                .setDrmSessionManagerProvider(drmProvider)
                .createMediaSource(mediaItem)
        } else if (rolling != null && renew != null) {
            val manifestClient = mediaClient.newBuilder().cache(null).cookieJar(CookieJar.NO_COOKIES)
                .addInterceptor(rolling.manifests {
                    // OkHttp runs this callback off the player thread. Check play intent and
                    // reserve the interval only once back on Media3's application looper.
                    markers.launch {
                        if (rollingDash !== rolling || !player.playWhenReady ||
                            dashRefresh?.isActive == true || !rolling.tryStartRefresh()
                        ) return@launch
                        dashRefresh = markers.launch {
                            val next = renew()
                            if (next != null && rollingDash === rolling) {
                                if (rolling.update(next)) {
                                    NativePlaybackLog.marker(NativePlaybackMarker.DASH_MEDIA_UPDATED)
                                }
                                // A renewal response that cannot safely update this MPD in place
                                // is ignored. Keep the current healthy DASH presentation and its
                                // original DRM authority; a later attributed denial may use the
                                // controller's bounded recovery path.
                            }
                        }
                    }
                }).build()
            DashMediaSource.Factory(DefaultDashChunkSource.Factory(mediaDataSourceFactory), OkHttpDataSource.Factory(manifestClient))
                .setDrmSessionManagerProvider(drmProvider)
                .createMediaSource(mediaItem)
        } else {
            DefaultMediaSourceFactory(context)
                .setDataSourceFactory(mediaDataSourceFactory)
                .setDrmSessionManagerProvider(drmProvider)
                .createMediaSource(mediaItem)
        }

        mediaClearGuard.mediaAssigned()
        player.setMediaSource(mediaSource)
        player.playWhenReady = true
        player.prepare()
        NativePlaybackLog.duration(
            NativePlaybackTiming.PREPARE_SETUP,
            SystemClock.elapsedRealtime() - setupStartedAt,
        )
        observePosition(playback.renewMediaUrlOnDenial)
        samplePlaybackForQa()
    }

    /** A direct add-on tune uses this same engine, but never the provider's request transport. */
    fun prepareDirect(
        url: HttpUrl,
        mimeType: String?,
        mediaClient: OkHttpClient,
        licenseClient: OkHttpClient,
        onEvent: (NativePlayerEvent) -> Unit,
    ) {
        if (released) return
        clear()
        val setupStartedAt = SystemClock.elapsedRealtime()
        eventSink = onEvent
        val item = MediaItem.Builder()
            .setTag(presentation.begin(startupAnalytics?.begin(setupStartedAt) ?: Any()))
            .setUri(Uri.parse(url.toString()))
            .apply { if (mimeType != null) setMimeType(mimeType) }
            .build()
        val drm = DefaultDrmSessionManagerProvider().apply {
            setDrmHttpDataSourceFactory(OkHttpDataSource.Factory(licenseClient))
        }
        val source = DefaultMediaSourceFactory(context)
            .setDataSourceFactory(OkHttpDataSource.Factory(mediaClient))
            .setDrmSessionManagerProvider(drm)
            .createMediaSource(item)
        mediaClearGuard.mediaAssigned()
        player.setMediaSource(source)
        player.playWhenReady = true
        player.prepare()
        NativePlaybackLog.duration(NativePlaybackTiming.PREPARE_SETUP, SystemClock.elapsedRealtime() - setupStartedAt)
        samplePlaybackForQa()
    }

    /** Stops playback and forgets the media, keeping the player and surface for the next tune. */
    override fun clear() {
        invalidateTuneRequests()
        positionJob?.cancel()
        positionJob = null
        diagnosticsJob?.cancel()
        diagnosticsJob = null
        eventSink = null
        aspectRatio.clear()
        if (released) return
        mediaClearGuard.clearIfNeeded {
            player.stop()
            player.clearMediaItems()
        }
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
        invalidateTuneRequests()
        positionJob?.cancel()
        positionJob = null
        diagnosticsJob?.cancel()
        diagnosticsJob = null
        eventSink = null
        aspectRatio.clear()
        mediaClearGuard.clearIfNeeded {
            player.stop()
            player.clearMediaItems()
        }
        player.clearVideoSurface()
        player.release()
        markers.cancel()
    }

    private fun invalidateTuneRequests() {
        rebufferWatch?.cancel()
        rebufferWatch = null
        presentation.clear()
        startupAnalytics?.clear()
        rollingDash?.close()
        rollingDash = null
        dashRefresh?.cancel()
        dashRefresh = null
        activeHlsLoadErrorPolicy = null
        activeHlsKeyUriAuthorization?.invalidate()
        activeHlsKeyUriAuthorization = null
        activeHlsPlaylistCookies?.invalidate()
        activeHlsPlaylistCookies = null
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

    private fun mediaItemOf(request: NativeMediaRequest, setupStartedAt: Long): MediaItem {
        val builder = MediaItem.Builder()
            .setTag(presentation.begin(startupAnalytics?.begin(setupStartedAt) ?: Any()))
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

    private fun samplePlaybackForQa() {
        if (!NativePlaybackLog.enabled) return
        diagnosticsJob = markers.launch {
            var lastTime = android.os.SystemClock.elapsedRealtime()
            var lastPosition = player.currentPosition
            var lastRendered = 0
            var lastDropped = 0
            // Closely sample startup, then cover a few HLS expiry windows without flooding logcat.
            repeat(36) { sample ->
                delay(if (sample < 6) POSITION_SAMPLE_MS else 10_000L)
                val time = android.os.SystemClock.elapsedRealtime()
                val position = player.currentPosition
                val counters = player.videoDecoderCounters
                counters?.ensureUpdated()
                val rendered = counters?.renderedOutputBufferCount ?: 0
                val dropped = counters?.droppedBufferCount ?: 0
                NativePlaybackLog.frameSample(
                    time - lastTime, position - lastPosition, (rendered - lastRendered).coerceAtLeast(0),
                    (dropped - lastDropped).coerceAtLeast(0), player.audioFormat != null,
                )
                lastTime = time
                lastPosition = position
                lastRendered = rendered
                lastDropped = dropped
            }
        }
    }

    /** A ready frame alone cannot re-arm recovery; the replacement must actually play. */
    private fun observePosition(allowMediaRenewal: Boolean) {
        positionJob?.cancel()
        if (!NativePlaybackLog.enabled && !allowMediaRenewal) return
        positionJob = markers.launch {
            var lastPosition = -1L
            var lastRendered = -1
            var advancingMs = 0L
            var logged = false
            var interruptionGeneration = playbackInterruptionGeneration
            while (isActive) {
                delay(POSITION_SAMPLE_MS)
                val currentInterruptionGeneration = playbackInterruptionGeneration
                if (currentInterruptionGeneration != interruptionGeneration) {
                    interruptionGeneration = currentInterruptionGeneration
                    lastPosition = -1L
                    lastRendered = -1
                    advancingMs = 0L
                }
                if (!player.isPlaying) {
                    lastPosition = -1L
                    lastRendered = -1
                    advancingMs = 0L
                    continue
                }
                val position = player.currentPosition
                val rendered = renderedVideoBuffers()
                val positionAdvanced = lastPosition >= 0 && position > lastPosition
                if (NativePlaybackLog.enabled && !logged && positionAdvanced) {
                    NativePlaybackLog.positionAdvancing(rendered)
                    logged = true
                    if (!allowMediaRenewal) return@launch
                }
                // A sliding live window can move the relative position backward while frames
                // are playing. Use the decoder counter for video, and position for audio-only.
                val advancing = if (player.videoDecoderCounters != null) {
                    lastRendered >= 0 && rendered > lastRendered
                } else {
                    positionAdvanced
                }
                advancingMs = if (advancing) advancingMs + POSITION_SAMPLE_MS else 0L
                if (allowMediaRenewal && advancingMs >= MEDIA_RENEWAL_REARM_MS) {
                    eventSink?.invoke(NativePlayerEvent.SteadyPlayback)
                    return@launch
                }
                lastPosition = position
                lastRendered = rendered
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
        const val MEDIA_RENEWAL_REARM_MS = 30_000L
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

    private val _resolution = MutableStateFlow(String())
    val resolution = _resolution.asStateFlow()

    fun onVideoSize(videoSize: VideoSize) {
        val lines = minOf(videoSize.width, videoSize.height)
        _resolution.value = if (lines > 0) lines.toString() + 'p' else String()
        _ratio.value = videoDisplayAspectRatio(videoSize)
    }

    fun clear() {
        _resolution.value = String()
        _ratio.value = null
    }
}
