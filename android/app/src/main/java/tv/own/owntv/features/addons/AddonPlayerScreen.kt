package tv.own.owntv.features.addons

import android.content.Context
import androidx.activity.compose.BackHandler
import android.net.Uri
import android.view.Surface
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.drm.DefaultDrmSessionManagerProvider
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.tv.material3.Text
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import org.koin.compose.koinInject
import tv.own.owntv.R
import tv.own.owntv.features.playback.NativeVideoSink
import tv.own.owntv.features.playback.NativeVideoSurface
import tv.own.owntv.features.playback.VideoAspectRatioTracker
import tv.own.owntv.ui.components.OwnTVIcon
import tv.own.owntv.ui.stage.StageTool
import tv.own.owntv.ui.theme.LocalStagePalette
import tv.own.owntv.ui.theme.StagePalette
import tv.own.owntv.ui.theme.mpx
import tv.own.owntv.ui.theme.stageText

private val PlayerOnVideoText = Color(0xFFF1F5F3)
private val PlayerOnVideoMuted = Color(0xFFA7B3AE)

internal enum class AddonPlayerPhase { CONNECTING, PLAYING, PAUSED, ENDED, FAILED }

/**
 * The Media3 engine for one direct add-on stream. It is built from the credential-free add-on media
 * client, so it carries no cookie jar, no provider headers and no authenticator; every request and
 * redirect destination is reduced to a scheme/host check by [AddonMediaUrlGuard]. It renders on the
 * same [NativeVideoSurface] as the native provider player.
 */
@androidx.annotation.OptIn(UnstableApi::class)
internal class AddonMediaEngine(
    private val context: Context,
    private val client: okhttp3.OkHttpClient,
) : NativeVideoSink {

    private val aspect = VideoAspectRatioTracker()
    val videoAspectRatio = aspect.ratio

    private val player: ExoPlayer = ExoPlayer.Builder(context).build().apply {
        setAudioAttributes(androidx.media3.common.AudioAttributes.DEFAULT, /* handleAudioFocus = */ true)
        setHandleAudioBecomingNoisy(true)
    }
    private var released = false
    private var onPhase: ((AddonPlayerPhase) -> Unit)? = null
    private var prepareGeneration = 0

    init {
        player.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                when (playbackState) {
                    Player.STATE_READY -> onPhase?.invoke(if (player.playWhenReady) AddonPlayerPhase.PLAYING else AddonPlayerPhase.PAUSED)
                    Player.STATE_ENDED -> onPhase?.invoke(AddonPlayerPhase.ENDED)
                }
            }

            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                if (player.playbackState == Player.STATE_READY) {
                    onPhase?.invoke(if (playWhenReady) AddonPlayerPhase.PLAYING else AddonPlayerPhase.PAUSED)
                }
            }

            override fun onVideoSizeChanged(videoSize: VideoSize) = aspect.onVideoSize(videoSize)

            override fun onPlayerError(error: PlaybackException) {
                onPhase?.invoke(AddonPlayerPhase.FAILED)
            }
        })
    }

    suspend fun prepare(url: HttpUrl, headers: AddonMediaHeaders, onPhase: (AddonPlayerPhase) -> Unit) {
        if (released) return
        val generation = ++prepareGeneration
        clear()
        this.onPhase = onPhase
        player.playWhenReady = true
        onPhase(AddonPlayerPhase.CONNECTING)
        val mediaClient = addonMediaClient(client, headers)
        // An extensionless direct link is commonly an HLS playlist. Media3 would otherwise choose
        // a progressive source before it sees the body; one bounded, credential-free probe picks
        // the right source, and any probe failure keeps the previous progressive fallback.
        val mimeType = addonMediaMimeType(url) ?: probeMediaMimeType(mediaClient, url)
        // A newer prepare (retry, or a new URL) or close won while the probe was suspended.
        if (released || generation != prepareGeneration) return
        val mediaItem = MediaItem.Builder()
            .setUri(Uri.parse(url.toString()))
            .apply { mimeType?.let(::setMimeType) }
            .build()
        val dataSourceFactory = OkHttpDataSource.Factory(mediaClient)
        val source = DefaultMediaSourceFactory(context)
            .setDataSourceFactory(dataSourceFactory)
            // Licences use the guarded transport, but never inherit add-on playback hints.
            .setDrmSessionManagerProvider(
                DefaultDrmSessionManagerProvider().apply {
                    setDrmHttpDataSourceFactory(OkHttpDataSource.Factory(addonMediaClient(client)))
                },
            )
            .createMediaSource(mediaItem)
        player.setMediaSource(source)
        player.prepare()
    }

    fun togglePlayPause() {
        if (released) return
        when {
            player.playbackState == Player.STATE_ENDED -> {
                player.seekTo(0)
                player.play()
            }
            player.playWhenReady -> player.pause()
            else -> player.play()
        }
    }

    fun pause() {
        if (!released) player.pause()
    }

    fun play() {
        if (!released) player.play()
    }

    fun clear() {
        onPhase = null
        aspect.clear()
        if (released) return
        player.stop()
        player.clearMediaItems()
    }

    fun release() {
        if (released) return
        released = true
        onPhase = null
        aspect.clear()
        player.stop()
        player.clearMediaItems()
        player.clearVideoSurface()
        player.release()
    }

    override fun setSurface(surface: Surface) {
        if (!released) player.setVideoSurface(surface)
    }

    override fun clearSurface() {
        if (!released) player.clearVideoSurface()
    }

}

internal fun addonMediaMimeType(url: HttpUrl): String? =
    when (url.encodedPath.substringAfterLast('/').substringAfterLast('.', "").lowercase()) {
        "m3u8" -> MimeTypes.APPLICATION_M3U8
        "mpd" -> MimeTypes.APPLICATION_MPD
        "mp4", "m4v" -> MimeTypes.VIDEO_MP4
        "webm" -> MimeTypes.VIDEO_WEBM
        "ts" -> MimeTypes.VIDEO_MP2T
        "mkv" -> MimeTypes.VIDEO_MATROSKA
        else -> null
    }

/**
 * The add-on player: the same full-screen Stage/window treatment as the native live player, on a
 * Media3 surface, with Back, play/pause and retry. It never opens a browser, an external player or
 * a local server, and it never attaches provider headers to the add-on's URL.
 */
@Composable
internal fun AddonPlayerScreen(
    url: HttpUrl,
    title: String,
    mediaHeaders: AddonMediaHeaders,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val baseClient = koinInject<OkHttpClient>()
    val engine = remember(context, baseClient) { AddonMediaEngine(context.applicationContext, baseClient) }
    var phase by remember { mutableStateOf(AddonPlayerPhase.CONNECTING) }
    val ratio by engine.videoAspectRatio.collectAsStateWithLifecycle()
    val backFocus = remember { FocusRequester() }
    val primaryFocus = remember { FocusRequester() }
    val retryFocus = remember { FocusRequester() }
    val start: suspend () -> Unit = { engine.prepare(url, mediaHeaders) { phase = it } }
    var attempt by remember { androidx.compose.runtime.mutableIntStateOf(0) }

    BackHandler { onClose() }
    LaunchedEffect(url, attempt) { start() }
    LaunchedEffect(phase) {
        // The player lives in a Dialog window; wait one layout beat before requesting focus so
        // the control exists in the attached window.
        kotlinx.coroutines.delay(40)
        when (phase) {
            AddonPlayerPhase.FAILED -> runCatching { retryFocus.requestFocus() }
            AddonPlayerPhase.CONNECTING -> runCatching { backFocus.requestFocus() }
            AddonPlayerPhase.PLAYING, AddonPlayerPhase.PAUSED, AddonPlayerPhase.ENDED ->
                runCatching { primaryFocus.requestFocus() }
        }
    }
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, engine) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) engine.pause()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            engine.release()
        }
    }

    CompositionLocalProvider(LocalStagePalette provides StagePalette.Dark) {
    Box(modifier.fillMaxSize().background(Color.Black)) {
        NativeVideoSurface(
            sink = engine,
            keepAwake = phase == AddonPlayerPhase.PLAYING || phase == AddonPlayerPhase.CONNECTING,
            videoAspectRatio = ratio,
            modifier = Modifier.fillMaxSize(),
        )
        Box(
            Modifier
                .fillMaxWidth()
                .align(Alignment.TopCenter)
                .background(Brush.verticalGradient(listOf(Color(0xE605080A), Color.Transparent)))
                .safeDrawingPadding()
                .padding(horizontal = 32.mpx, vertical = 24.mpx),
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(20.mpx)) {
                StageTool(
                    stringResource(R.string.common_back),
                    onClick = onClose,
                    icon = OwnTVIcon.CHEVRON_LEFT,
                    modifier = Modifier.focusRequester(backFocus),
                )
                Text(title, style = stageText(22, 700), color = PlayerOnVideoText, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        Column(
            Modifier
                .align(Alignment.BottomCenter)
                .widthIn(max = 760.mpx)
                .background(Brush.verticalGradient(listOf(Color.Transparent, Color(0xEE05080A))))
                .safeDrawingPadding()
                .padding(horizontal = 32.mpx, vertical = 30.mpx),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(18.mpx),
        ) {
            when (phase) {
                AddonPlayerPhase.FAILED -> {
                    Text(stringResource(R.string.ost_addons_player_failed), style = stageText(20, 600), color = PlayerOnVideoMuted)
                    StageTool(
                        stringResource(R.string.ost_addons_player_retry),
                        onClick = { attempt++ },
                        icon = OwnTVIcon.REFRESH,
                        boxed = true,
                        modifier = Modifier.focusRequester(retryFocus),
                    )
                }
                AddonPlayerPhase.CONNECTING -> Text(
                    stringResource(R.string.ost_addons_player_loading),
                    style = stageText(20, 600),
                    color = PlayerOnVideoMuted,
                )
                AddonPlayerPhase.ENDED -> {
                    Text(stringResource(R.string.ost_addons_player_finished), style = stageText(20, 600), color = PlayerOnVideoMuted)
                    StageTool(
                        stringResource(R.string.ost_addons_player_replay),
                        onClick = { engine.togglePlayPause() },
                        icon = OwnTVIcon.REFRESH,
                        boxed = true,
                        modifier = Modifier.focusRequester(primaryFocus),
                    )
                }
                AddonPlayerPhase.PLAYING, AddonPlayerPhase.PAUSED -> StageTool(
                    text = stringResource(if (phase == AddonPlayerPhase.PLAYING) R.string.ost_addons_player_pause else R.string.ost_addons_player_play),
                    onClick = { engine.togglePlayPause() },
                    icon = if (phase == AddonPlayerPhase.PLAYING) OwnTVIcon.PAUSE else OwnTVIcon.PLAY,
                    boxed = true,
                    modifier = Modifier.focusRequester(primaryFocus),
                )
            }
        }
    }
}
}
