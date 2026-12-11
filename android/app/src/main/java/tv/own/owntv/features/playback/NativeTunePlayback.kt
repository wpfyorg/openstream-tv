package tv.own.owntv.features.playback

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.combine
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

/** The one selected provider channel and its chrome; the shell owns the surrounding zap list. */
data class NativeTuneChannel(val id: String, val name: String, val logoUrl: String? = null, val numberLabel: String? = null)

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
 * Same-provider fullscreen picks can reuse the open ExoPlayer and its surface. Each new channel
 * still resolves and prepares its own media; leaving playback releases the player.
 */
class NativeLiveTuneHost internal constructor(
    private val context: Context,
    private val client: OkHttpClient,
    manager: ProviderSessionManager,
    resolver: NativePlaybackResolver,
    private val scope: CoroutineScope,
    private val previewOnly: Boolean = false,
) {
    private val tunes: NativeLiveTuneSource = ResolverNativeLiveTuneSource(
        manager, resolver, allowsAuthRefresh = !previewOnly,
    )

    private val _tune = MutableStateFlow<NativeTuneUi?>(null)
    val tune: StateFlow<NativeTuneUi?> = _tune.asStateFlow()
    private val _dismissals = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val dismissals = _dismissals.asSharedFlow()

    private var open: OpenTune? = null
    private var addon: AddonDirectNativeTune? = null

    // A channel change builds a new engine; the viewer's player-local volume and mute must survive it.
    private var lastVolume = 100
    private var lastAudibleVolume = 100

    /** Opens the selected channel on the native engine, replacing any open tune. */
    fun open(provider: ProviderId, channel: NativeTuneChannel, previewMuted: Boolean = true) {
        closeAddon()
        val previous = open
        val selected = NativeLiveChannel(channel.id, channel.name)
        if (!previewOnly && previous?.controller?.tuneOnOpenPlayer(provider, selected) == true) {
            previous.adapter.updateChannel(channel)
            return
        }
        open = null
        previous?.let {
            if (!previewOnly) {
                lastVolume = it.engine.volume.value
                if (lastVolume > 0) lastAudibleVolume = lastVolume
            }
            closeHolder(it)
        }
        val silent = previewOnly && previewMuted
        val engine = Media3NativePlayerEngine(
            context, client, if (silent) 0 else lastVolume, lastAudibleVolume,
            // Only foreground viewing is attached to OwnTVShell's PlaybackSession. An audible
            // preview gets its own Media3 focus, while a silent one has no audio track at all.
            audioManagedByPlaybackSession = !previewOnly,
            silentPreview = silent,
        )
        val controller = NativeLivePlayerController(tunes, engine, scope)
        val tuneScope = CoroutineScope(scope.coroutineContext + SupervisorJob(scope.coroutineContext[Job]))
        val adapter = NativePlaybackEngineAdapter(
            context, engine, channel.name, tuneScope,
            controller.state.map { it?.phase }, controller.state.map { it?.failure },
            controller::togglePlayPause, controller::retry, channelLogoUrl = channel.logoUrl, channelNumberLabel = channel.numberLabel,
        )
        val holder = OpenTune(controller, engine, adapter, tuneScope)
        open = holder
        _tune.value = NativeTuneUi(player = adapter, sink = engine, aspectRatio = engine.videoAspectRatio)
        if (!previewOnly) tuneScope.launch {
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
            channels = listOf(selected),
            startChannelId = channel.id,
        )
    }

    /** The Live TV add-on source shares the provider player's surface, controls and engine. */
    internal fun openAddon(
        title: String,
        previewMuted: Boolean = true,
        automaticFallback: Boolean = false,
        canContinue: suspend () -> Boolean = { true },
        newCandidateResolver: () -> (suspend () -> tv.own.owntv.features.addons.AddonStream?),
    ) {
        stop()
        val silent = previewOnly && previewMuted
        val holder = AddonDirectNativeTune(
            context, client, scope, title, previewOnly, silent, lastVolume, lastAudibleVolume,
            newCandidateResolver, automaticFallback && !previewOnly, canContinue,
        )
        addon = holder
        _tune.value = holder.ui
        holder.start()
    }

    private fun closeAddon() {
        val current = addon ?: return
        addon = null
        if (!previewOnly) {
            lastVolume = current.ui.player.volume.value
            if (lastVolume > 0) lastAudibleVolume = lastVolume
        }
        current.close()
    }

    /** Stops the open tune and releases its player. Idempotent. */
    fun stop() {
        closeAddon()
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
    fun background() { open?.controller?.onBackground(); addon?.background() }

    /** The app is back: retune at the live edge unless the viewer paused it. */
    fun foreground() { open?.controller?.onForeground(); addon?.foreground() }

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
    private val engine: Media3NativePlayerEngine,
    channelTitle: String,
    scope: CoroutineScope,
    phase: Flow<NativeLivePhase?>,
    failure: Flow<NativeLiveFailure?>,
    private val onPlayPause: () -> Unit,
    private val onRetry: () -> Unit,
    private val authorizationErrorId: Int = R.string.ost_providers_error_session,
    channelLogoUrl: String? = null,
    channelNumberLabel: String? = null,
) : PlaybackEngine {

    override val isPlaying: StateFlow<Boolean> = phase
        .map { it == NativeLivePhase.PLAYING }
        .stateIn(scope, SharingStarted.Eagerly, false)

    override val buffering: StateFlow<Boolean> = phase.combine(engine.waitingForPresentation, ::nativeTransportLoading)
        .stateIn(scope, SharingStarted.Eagerly, true)

    override val error: StateFlow<PlaybackFailure?> = failure
        .map { it?.let(::describeFailure) }
        .stateIn(scope, SharingStarted.Eagerly, null)

    override val videoRes: StateFlow<String> = engine.videoRes

    override val volume: StateFlow<Int> = engine.volume

    override val zoomMode: StateFlow<ZoomMode> = MutableStateFlow(ZoomMode.FIT)

    override val audioCount: StateFlow<Int> = MutableStateFlow(0)

    override val subCount: StateFlow<Int> = MutableStateFlow(0)

    private val meta = MutableStateFlow(MediaMeta(title = channelTitle, subtitle = channelNumberLabel, logoUrl = channelLogoUrl))
    override val currentMeta: StateFlow<MediaMeta> = meta.asStateFlow()

    fun updateChannel(channel: NativeTuneChannel) {
        meta.value = MediaMeta(title = channel.name, subtitle = channel.numberLabel, logoUrl = channel.logoUrl)
    }

    override val isLiveContent: Boolean = true

    override fun togglePlayPause() = onPlayPause()

    override fun retry() = onRetry()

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
            PlaybackFailure.Raw(context.getString(authorizationErrorId))
        NativeLiveFailure.CHANNEL_DENIED ->
            PlaybackFailure.Raw(context.getString(R.string.native_playback_channel_denied))
        NativeLiveFailure.UNAVAILABLE ->
            PlaybackFailure.StreamUnavailable(customUserAgentHint = false)
        NativeLiveFailure.UNSUPPORTED ->
            PlaybackFailure.Raw(context.getString(R.string.ost_providers_error_unsupported))
    }
}
