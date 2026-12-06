package tv.own.owntv.features.playback

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import tv.own.owntv.R
import tv.own.owntv.player.MediaMeta
import tv.own.owntv.player.PlaybackEngine
import tv.own.owntv.player.PlaybackFailure
import tv.own.owntv.player.TrackOption
import tv.own.owntv.player.ZoomMode
import tv.own.owntv.providers.ProviderId
import tv.own.owntv.providers.ProviderSessionManager
import tv.own.owntv.providers.playback.NativePlaybackResolver

/** One channel as a provider tune's list needs it: the provider channel id and the name to show. */
data class NativeTuneChannel(val id: String, val name: String)

/**
 * One open provider tune as the shell renders it: the [PlaybackEngine] view the imported player
 * chrome drives, the surface sink its decoded picture is drawn on, and the decoded video aspect ratio
 * for the fullscreen fit.
 */
data class NativeTuneUi(
    val player: PlaybackEngine,
    val sink: NativeVideoSink,
    val aspectRatio: StateFlow<Float?>,
)

/**
 * The app's single entry point to native provider live playback, held by `LiveViewModel`.
 *
 * This is the *same* Media3 pipeline the standalone native player screen used — provider playback is
 * resolved per tune through [NativePlaybackResolver] (origin-scoped media/HLS-key/licence headers,
 * DRM, the one permitted media 401/403 credential refresh) and the controller dismisses the tune
 * when the provider session switches, logs out or is reauthenticated elsewhere. Nothing here writes
 * to the session store, and nothing logs a URL or a header.
 *
 * The engine is per tune: a closed tune releases its ExoPlayer, exactly as the standalone screen's
 * lifecycle did, so a later tune builds a fresh one.
 */
class NativeLiveTuneHost internal constructor(
    private val context: Context,
    private val client: OkHttpClient,
    manager: ProviderSessionManager,
    resolver: NativePlaybackResolver,
    private val scope: CoroutineScope,
) {
    private val tunes: NativeLiveTuneSource = ResolverNativeLiveTuneSource(manager, resolver)

    private val _tune = MutableStateFlow<NativeTuneUi?>(null)
    val tune: StateFlow<NativeTuneUi?> = _tune.asStateFlow()
    private val _dismissals = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val dismissals = _dismissals.asSharedFlow()

    private var open: OpenTune? = null

    // A channel change builds a new engine; the viewer's player-local volume and mute must survive it.
    private var lastVolume = 100
    private var lastAudibleVolume = 100

    /** Opens [startChannelId] of [channels] on the native engine, replacing any open tune. */
    fun open(provider: ProviderId, channels: List<NativeTuneChannel>, startChannelId: String) {
        if (channels.isEmpty()) { stop(); return }
        val previous = open
        open = null
        previous?.let {
            lastVolume = it.engine.volume.value
            if (lastVolume > 0) lastAudibleVolume = lastVolume
            closeHolder(it)
        }
        val engine = Media3NativePlayerEngine(context, client, lastVolume, lastAudibleVolume)
        val controller = NativeLivePlayerController(tunes, engine, scope)
        val title = channels.firstOrNull { it.id == startChannelId }?.name ?: channels.first().name
        val tuneScope = CoroutineScope(scope.coroutineContext + SupervisorJob(scope.coroutineContext[Job]))
        val adapter = NativePlaybackEngineAdapter(context, controller, engine, title, tuneScope)
        val holder = OpenTune(controller, engine, adapter, tuneScope)
        open = holder
        _tune.value = NativeTuneUi(player = adapter, sink = engine, aspectRatio = engine.videoAspectRatio)
        tuneScope.launch {
            engine.volume.collect { volume ->
                lastVolume = volume
                if (volume > 0) lastAudibleVolume = volume
            }
        }
        holder.closedJob = tuneScope.launch {
            // A dismiss (provider switch/logout/reauthentication) releases the engine; drop the
            // holder so the shell stops rendering its surface.
            controller.closed.collect { closed ->
                if (closed && open === holder) {
                    open = null
                    _tune.value = null
                    _dismissals.tryEmit(Unit)
                    tuneScope.cancel()
                }
            }
        }
        controller.open(
            provider = provider,
            channels = channels.map { NativeLiveChannel(it.id, it.name) },
            startChannelId = startChannelId,
        )
    }

    /** Stops the open tune and releases its player. Idempotent. */
    fun stop() {
        val previous = open
        open = null
        previous?.let(::closeHolder)
        _tune.value = null
    }

    private fun closeHolder(holder: OpenTune) {
        runCatching { holder.controller.close() }
        holder.tuneScope.cancel()
    }

    /** The app became invisible: free the decoder like the playlist engines do. */
    fun background() { open?.controller?.onBackground() }

    /** The app is back: retune at the live edge unless the viewer paused it. */
    fun foreground() { open?.controller?.onForeground() }

    private class OpenTune(
        val controller: NativeLivePlayerController,
        val engine: Media3NativePlayerEngine,
        val adapter: NativePlaybackEngineAdapter,
        val tuneScope: CoroutineScope,
        var closedJob: Job? = null,
    )
}

/**
 * The native player seen through the interface the imported OwnTV player chrome ([PlayerHud], the
 * docked mini player, the media keys, the playback session) already drives. Only what a live
 * provider stream actually has is implemented — playing/buffering/error state, play/pause, retry
 * and the channel's title — and the engine-specific extras (track menus, seeking, speed, VOD
 * navigation, subtitle delay) report empty or stay inert, which is what the live HUD expects of a
 * live-only engine. This keeps the provider's origin-scoped Media3 pipeline behind the original
 * chrome instead of routing provider streams through the playlist engines, which cannot carry
 * provider credentials.
 */
internal class NativePlaybackEngineAdapter(
    private val context: Context,
    private val controller: NativeLivePlayerController,
    private val engine: Media3NativePlayerEngine,
    private val channelTitle: String,
    scope: CoroutineScope,
) : PlaybackEngine {

    private val state = controller.state

    override val isPlaying: StateFlow<Boolean> = state
        .map { it?.phase == NativeLivePhase.PLAYING }
        .stateIn(scope, SharingStarted.Eagerly, false)

    override val buffering: StateFlow<Boolean> = state
        .map { it?.phase == NativeLivePhase.CONNECTING }
        .stateIn(scope, SharingStarted.Eagerly, false)

    override val error: StateFlow<PlaybackFailure?> = state
        .map { it?.failure?.let(::describeFailure) }
        .stateIn(scope, SharingStarted.Eagerly, null)

    override val videoRes: StateFlow<String> = MutableStateFlow("")

    override val volume: StateFlow<Int> = engine.volume

    override val zoomMode: StateFlow<ZoomMode> = MutableStateFlow(ZoomMode.FIT)

    override val audioCount: StateFlow<Int> = MutableStateFlow(0)

    override val subCount: StateFlow<Int> = MutableStateFlow(0)

    override val currentMeta: StateFlow<MediaMeta> = MutableStateFlow(MediaMeta(title = channelTitle))

    override val isLiveContent: Boolean = true

    override fun togglePlayPause() = controller.togglePlayPause()

    override fun retry() = controller.retry()

    override fun setZoomMode(mode: ZoomMode) = Unit

    override fun adjustVolume(delta: Int) = engine.adjustVolume(delta)

    override fun toggleMute() = engine.toggleMute()

    override fun selectAudio(index: Int) = Unit

    override fun selectSubtitle(index: Int) = Unit

    override fun disableSubtitles() = Unit

    override fun audioTracks(): List<TrackOption> = emptyList()

    override fun textTracks(): List<TrackOption> = emptyList()

    /** A provider failure in the vocabulary the HUD's error overlay already renders. */
    private fun describeFailure(failure: NativeLiveFailure): PlaybackFailure = when (failure) {
        NativeLiveFailure.UNAUTHORIZED ->
            PlaybackFailure.Raw(context.getString(R.string.ost_providers_error_session))
        NativeLiveFailure.UNAVAILABLE ->
            PlaybackFailure.StreamUnavailable(customUserAgentHint = false)
        NativeLiveFailure.UNSUPPORTED ->
            PlaybackFailure.Raw(context.getString(R.string.ost_providers_error_unsupported))
    }
}
