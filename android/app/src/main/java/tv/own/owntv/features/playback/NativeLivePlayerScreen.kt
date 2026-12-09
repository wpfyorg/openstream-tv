package tv.own.owntv.features.playback

import android.content.pm.PackageManager
import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.tv.material3.Text
import okhttp3.OkHttpClient
import org.koin.compose.koinInject
import tv.own.owntv.R
import tv.own.owntv.providers.ProviderId
import tv.own.owntv.ui.components.OwnTVSpinner
import tv.own.owntv.ui.stage.StageFocus
import tv.own.owntv.ui.stage.StageSurface
import tv.own.owntv.ui.theme.LocalMainFontFamily
import tv.own.owntv.ui.theme.LocalStagePalette
import tv.own.owntv.ui.theme.StageColors
import tv.own.owntv.ui.theme.mpx
import tv.own.owntv.ui.theme.stageAccent
import tv.own.owntv.ui.theme.stageText

/** The dark control fill of the Pen; light keeps the Stage control fill so it reads on the page. */
private val controlFill: Color
    @Composable
    get() = if (LocalStagePalette.current.isLight) StageColors.ControlFill else Color(0xFF141C23)

private val pageFill: Color
    @Composable
    get() = LocalStagePalette.current.page

/**
 * The ratio the picture should be fitted to inside its bounded rectangle, or null to fill it.
 *
 * Media3 reports the decoded display ratio (after pixel-aspect-ratio correction) once it knows the
 * video size, and null again on a retune. The value can be zero, negative, NaN or infinite while a
 * tune is settling; [androidx.compose.foundation.layout.aspectRatio] rejects those, so they fall
 * back to the existing bounds instead of collapsing or crashing the picture.
 */
internal fun safeVideoAspectRatio(ratio: Float?): Float? =
    ratio?.takeIf { it.isFinite() && it > 0f }

/** The Pen's phone transport row: Previous 102dp, Play/Pause 104dp, Next 104dp, two 16dp gaps. */
private const val PHONE_TRANSPORT_GAP_DP = 16f
private const val PHONE_TRANSPORT_MIN_TARGET_DP = 48f
private const val PHONE_TRANSPORT_BUTTON_HEIGHT_DP = 52f
private const val PHONE_TRANSPORT_FIXED_WIDTH_DP =
    102f + 104f + 104f + PHONE_TRANSPORT_GAP_DP * 2f

/** How the phone's Previous / Play-Pause / Next row fits the width available to it. */
internal enum class PhoneTransportLayout {
    /** The Pen's fixed widths fit exactly as drawn. */
    FIXED,

    /** Equal flexible widths fit and every touch target stays at least 48dp wide. */
    FLEXIBLE,

    /** Too narrow for three 48dp targets in a row: stack the controls instead of compressing them. */
    STACKED,
}

/**
 * Picks the transport-row layout for [availableWidthDp].
 *
 * At 320dp the column padding leaves 272dp for the Pen's 342dp row, which compressed the trailing
 * Next button to roughly 34dp. Equal weights share that 272dp as three 80dp targets; when even a
 * 48dp share no longer fits, the controls stack so no target or enlarged-text label is crushed.
 * A negative or NaN width falls through to [PhoneTransportLayout.STACKED].
 */
internal fun phoneTransportLayout(availableWidthDp: Float): PhoneTransportLayout {
    if (availableWidthDp >= PHONE_TRANSPORT_FIXED_WIDTH_DP) return PhoneTransportLayout.FIXED
    val flexibleWidth = (availableWidthDp - PHONE_TRANSPORT_GAP_DP * 2f) / 3f
    return if (flexibleWidth >= PHONE_TRANSPORT_MIN_TARGET_DP) {
        PhoneTransportLayout.FLEXIBLE
    } else {
        PhoneTransportLayout.STACKED
    }
}

/** Phone text: real sp, so the user's font-size setting scales it. */
@Composable
private fun phoneText(size: Number, weight: Int): TextStyle = TextStyle(
    fontFamily = LocalMainFontFamily.current,
    fontSize = size.toFloat().sp,
    fontWeight = FontWeight(weight),
)

/**
 * The native live player surface: one tune at a time, D-pad on television and touch on phone,
 * previous/next from the viewer's active channel list, and the Pen's retry panel on failure.
 *
 * The screen owns no session state and never opens another app or a local server: it asks
 * [NativeLiveTuneSource] for the active provider's native stream and hands the result to a single
 * Media3 engine. Back, background and disposal all stop that engine; the catalogue underneath stays
 * composed so the list position it returns to is exactly the one the viewer left.
 */
@Composable
internal fun NativeLivePlayerScreen(
    provider: ProviderId,
    channels: List<NativeLiveChannel>,
    startChannelId: String,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val tuneSource = koinInject<NativeLiveTuneSource>()
    val client = koinInject<OkHttpClient>()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val engine = remember(context, client) {
        Media3NativePlayerEngine(context.applicationContext, client)
    }
    val controller = remember(tuneSource, engine, scope) {
        NativeLivePlayerController(tunes = tuneSource, engine = engine, scope = scope)
    }
    val state by controller.state.collectAsStateWithLifecycle()
    val closed by controller.closed.collectAsStateWithLifecycle()
    // Null until the tune's first decoded video size, cleared by the engine on every retune.
    val videoAspectRatio by engine.videoAspectRatio.collectAsStateWithLifecycle()
    val isTelevision = remember(context) {
        context.packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK)
    }

    LaunchedEffect(provider, startChannelId, channels) {
        controller.open(provider = provider, channels = channels, startChannelId = startChannelId)
    }
    LaunchedEffect(closed) {
        if (closed) onClose()
    }

    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, controller) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> controller.onForeground()
                Lifecycle.Event.ON_STOP -> controller.onBackground()
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            controller.close()
        }
    }

    BackHandler {
        controller.close()
        onClose()
    }

    val current = state
    if (current == null) {
        Box(modifier.fillMaxSize().background(pageFill))
        return
    }

    Box(modifier.fillMaxSize().background(Color.Black)) {
        if (isTelevision) {
            NativeLiveTv(
                state = current,
                controller = controller,
                sink = engine,
                videoAspectRatio = videoAspectRatio,
                onClose = onClose,
            )
        } else {
            NativeLivePhone(
                state = current,
                controller = controller,
                sink = engine,
                videoAspectRatio = videoAspectRatio,
                onClose = onClose,
            )
        }
    }
}

@Composable
internal fun NativeVideoSurface(
    sink: NativeVideoSink,
    keepAwake: Boolean,
    videoAspectRatio: Float?,
    modifier: Modifier = Modifier,
) {
    // The caller's bounds stay exactly as designed (full screen on television, the phone's 16:9
    // frame). The picture is contained inside them, centred, so a 4:3 or anamorphic channel keeps
    // its decoded shape and the leftover bounds read as black bars.
    val fittedRatio = safeVideoAspectRatio(videoAspectRatio)
    Box(modifier.background(Color.Black), contentAlignment = Alignment.Center) {
        val surfaceModifier = if (fittedRatio != null) {
            Modifier.aspectRatio(fittedRatio)
        } else {
            Modifier.fillMaxSize()
        }
        AndroidView(
            // The picture is a passive surface: D-pad focus belongs to the controls drawn over it.
            modifier = surfaceModifier
                .background(Color.Black)
                .focusProperties { canFocus = false },
            factory = { context ->
                SurfaceView(context).apply {
                    isFocusable = false
                    isFocusableInTouchMode = false
                    holder.addCallback(object : SurfaceHolder.Callback {
                        override fun surfaceCreated(holder: SurfaceHolder) = sink.setSurface(holder.surface)

                        override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit

                        override fun surfaceDestroyed(holder: SurfaceHolder) = sink.clearSurface()
                    })
                }
            },
            update = { view -> view.keepScreenOn = keepAwake },
            onRelease = { sink.clearSurface() },
        )
    }
}

@Composable
private fun NativeLiveTv(
    state: NativeLivePlayerState,
    controller: NativeLivePlayerController,
    sink: NativeVideoSink,
    videoAspectRatio: Float?,
    onClose: () -> Unit,
) {
    val accent = stageAccent
    val backFocus = remember { FocusRequester() }
    val previousFocus = remember { FocusRequester() }
    val pauseFocus = remember { FocusRequester() }
    val nextFocus = remember { FocusRequester() }
    val retryFocus = remember { FocusRequester() }
    val canChangeChannel = state.count > 1
    var previousPhase by remember { mutableStateOf<NativeLivePhase?>(null) }
    // True while one of the Previous/Pause/Next controls holds focus. Pause is disabled during a
    // connecting tune and drops focus, so the phase effect uses this to notice an orphaned focus.
    var controlsFocused by remember { mutableStateOf(false) }
    // True while Back holds focus, so the viewer's own Back is not mistaken for the automatic park.
    var backFocused by remember { mutableStateOf(false) }
    // Set only when the connecting transition moved focus to Back itself. READY returns to Pause
    // while that park is still in place; a viewer-chosen Back or channel control keeps focus.
    var parkedOnBack by remember { mutableStateOf(false) }
    val pauseEnabled = state.phase != NativeLivePhase.CONNECTING

    // Keyed on focus as well as phase: disabling Pause for a connecting tune can drop focus after
    // the phase already changed, so the orphaned state only appears through onFocusChanged.
    LaunchedEffect(state.phase, controlsFocused, backFocused) {
        val lastPhase = previousPhase
        if (lastPhase != state.phase) previousPhase = state.phase
        when {
            state.phase == NativeLivePhase.FAILED -> {
                parkedOnBack = false
                // The Retry panel replaces the controls, so nothing in them can hold focus.
                controlsFocused = false
                backFocused = false
                runCatching { retryFocus.requestFocus() }
            }
            state.phase == NativeLivePhase.CONNECTING -> {
                if (controlsFocused) {
                    // The viewer reached an enabled channel control; Back is no longer a park.
                    parkedOnBack = false
                } else if (!backFocused) {
                    // Pause cannot take focus for this tune. Park on Back only when no control
                    // holds focus, so a viewer-chosen Previous/Next or Back keeps it.
                    parkedOnBack = true
                    runCatching { backFocus.requestFocus() }
                }
            }
            else -> {
                val returnToPause = when {
                    controlsFocused -> false
                    backFocused -> parkedOnBack
                    else -> lastPhase == NativeLivePhase.CONNECTING
                }
                parkedOnBack = false
                if (returnToPause) {
                    // The connecting transition parked focus on Back and the viewer left it there:
                    // Pause is enabled again, so hand the primary control back.
                    runCatching { pauseFocus.requestFocus() }
                } else if (lastPhase == null || lastPhase == NativeLivePhase.FAILED) {
                    // The first observed state is already playing (or its connecting state was
                    // coalesced): land on the primary control. A phase change after that never
                    // pulls focus off a control the viewer chose.
                    runCatching { pauseFocus.requestFocus() }
                }
            }
        }
    }

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        NativeVideoSurface(
            sink = sink,
            keepAwake = state.phase == NativeLivePhase.PLAYING ||
                state.phase == NativeLivePhase.CONNECTING,
            videoAspectRatio = videoAspectRatio,
            modifier = Modifier.fillMaxSize(),
        )

        // The Pen's two scrims keep the white chrome legible over any picture.
        Box(
            Modifier.fillMaxWidth().height(146.mpx).align(Alignment.TopCenter)
                .background(
                    Brush.verticalGradient(
                        0f to Color(0xE805080A),
                        1f to Color(0x0005080A),
                    ),
                ),
        )
        Box(
            Modifier.fillMaxWidth().height(250.mpx).align(Alignment.BottomCenter)
                .background(
                    Brush.verticalGradient(
                        0f to Color(0x0005080A),
                        1f to Color(0xEE05080A),
                    ),
                ),
        )

        when (state.phase) {
            NativeLivePhase.FAILED -> {
                PlayerErrorPanel(
                    state = state,
                    onRetry = controller::retry,
                    onClose = onClose,
                    retryFocus = retryFocus,
                    television = true,
                    modifier = Modifier.align(Alignment.Center).width(606.mpx),
                )
            }

            else -> {
                TvPlayerButton(
                    text = stringResource(R.string.native_playback_back),
                    onClick = onClose,
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .padding(start = 76.mpx, top = 58.mpx)
                        .width(96.mpx)
                        .height(54.mpx)
                        .focusRequester(backFocus)
                        .onFocusChanged { backFocused = it.hasFocus }
                        .focusProperties {
                            // While connecting, Pause is disabled: skip it so the D-pad still
                            // reaches the enabled channel controls.
                            down = when {
                                pauseEnabled -> pauseFocus
                                canChangeChannel -> previousFocus
                                else -> FocusRequester.Cancel
                            }
                        },
                )

                Text(
                    stringResource(R.string.native_playback_live),
                    style = stageText(22, 800),
                    color = accent.accent,
                    maxLines = 1,
                    modifier = Modifier.align(Alignment.TopEnd).padding(end = 80.mpx, top = 68.mpx),
                )

                if (state.phase == NativeLivePhase.CONNECTING) {
                    Column(
                        Modifier.align(Alignment.Center),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(16.mpx),
                    ) {
                        OwnTVSpinner(sizeDp = 38)
                        Text(
                            stringResource(R.string.native_playback_connecting),
                            style = stageText(20, 600),
                            color = Color.White,
                        )
                    }
                }

                Column(
                    Modifier
                        .align(Alignment.BottomStart)
                        .padding(start = 76.mpx, end = 76.mpx, bottom = 64.mpx),
                ) {
                    Text(
                        state.channel.name,
                        style = stageText(46, 800),
                        color = Color(0xFFF1F5F3),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Row(
                        Modifier
                            .padding(top = 55.mpx)
                            .onFocusChanged { controlsFocused = it.hasFocus }
                            .focusGroup(),
                        horizontalArrangement = Arrangement.spacedBy(15.mpx),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        TvPlayerButton(
                            text = stringResource(R.string.native_playback_previous_channel),
                            onClick = controller::previous,
                            modifier = Modifier
                                .width(211.mpx)
                                .height(58.mpx)
                                .focusRequester(previousFocus)
                                .focusProperties {
                                    canFocus = canChangeChannel
                                    left = FocusRequester.Cancel
                                    // A disabled Pause is not a D-pad stop; jump to the next
                                    // enabled control while connecting.
                                    right = when {
                                        pauseEnabled -> pauseFocus
                                        canChangeChannel -> nextFocus
                                        else -> FocusRequester.Cancel
                                    }
                                    up = backFocus
                                },
                            enabled = canChangeChannel,
                        )
                        TvPlayerButton(
                            text = stringResource(
                                if (state.phase == NativeLivePhase.PAUSED) {
                                    R.string.native_playback_play
                                } else {
                                    R.string.native_playback_pause
                                },
                            ),
                            onClick = controller::togglePlayPause,
                            modifier = Modifier
                                .width(119.mpx)
                                .height(58.mpx)
                                .focusRequester(pauseFocus)
                                .focusProperties {
                                    left = if (canChangeChannel) previousFocus else FocusRequester.Cancel
                                    right = if (canChangeChannel) nextFocus else FocusRequester.Cancel
                                    up = backFocus
                                },
                            primary = true,
                            // The controller has nothing to pause until the tune is playing: an
                            // enabled action here would start the stream after a press.
                            enabled = pauseEnabled,
                        )
                        TvPlayerButton(
                            text = stringResource(R.string.native_playback_next_channel),
                            onClick = controller::next,
                            modifier = Modifier
                                .width(185.mpx)
                                .height(58.mpx)
                                .focusRequester(nextFocus)
                                .focusProperties {
                                    canFocus = canChangeChannel
                                    left = when {
                                        pauseEnabled -> pauseFocus
                                        canChangeChannel -> previousFocus
                                        else -> FocusRequester.Cancel
                                    }
                                    right = FocusRequester.Cancel
                                    up = backFocus
                                },
                            enabled = canChangeChannel,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun NativeLivePhone(
    state: NativeLivePlayerState,
    controller: NativeLivePlayerController,
    sink: NativeVideoSink,
    videoAspectRatio: Float?,
    onClose: () -> Unit,
) {
    val accent = stageAccent
    val retryFocus = remember { FocusRequester() }
    LaunchedEffect(state.phase) {
        if (state.phase == NativeLivePhase.FAILED) runCatching { retryFocus.requestFocus() }
    }

    Column(
        Modifier
            .fillMaxSize()
            .background(pageFill)
            .safeDrawingPadding()
            // Short phone viewports (landscape, 640 × 320 dp) fit the header and the full-width
            // 16:9 picture but not the actions under it. Scrolling keeps Play/Previous/Next and
            // the Retry panel reachable without shrinking the picture on taller screens, and is a
            // no-op when the content already fits.
            .verticalScroll(rememberScrollState()),
    ) {
        Row(
            Modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, top = 20.dp),
            horizontalArrangement = Arrangement.spacedBy(16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            PhonePlayerButton(
                text = stringResource(R.string.native_playback_back),
                onClick = onClose,
                modifier = Modifier.width(76.dp).height(45.dp),
            )
            Text(
                stringResource(R.string.native_playback_watch_live),
                style = phoneText(28, 800),
                color = StageColors.Text,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }

        Spacer(Modifier.height(22.dp))
        NativeVideoSurface(
            sink = sink,
            keepAwake = state.phase == NativeLivePhase.PLAYING ||
                state.phase == NativeLivePhase.CONNECTING,
            videoAspectRatio = videoAspectRatio,
            modifier = Modifier.fillMaxWidth().aspectRatio(16f / 9f),
        )

        Column(Modifier.padding(horizontal = 24.dp, vertical = 24.dp)) {
            if (state.phase == NativeLivePhase.FAILED) {
                PlayerErrorPanel(
                    state = state,
                    onRetry = controller::retry,
                    onClose = onClose,
                    retryFocus = retryFocus,
                    television = false,
                    modifier = Modifier.fillMaxWidth(),
                )
            } else {
                Text(
                    stringResource(R.string.native_playback_live),
                    style = phoneText(14, 800),
                    color = accent.accent,
                    maxLines = 1,
                )
                Text(
                    state.channel.name,
                    style = phoneText(32, 800),
                    color = StageColors.Text,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 4.dp),
                )
                if (state.phase == NativeLivePhase.CONNECTING) {
                    Row(
                        Modifier.padding(top = 18.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        OwnTVSpinner(sizeDp = 22)
                        Text(
                            stringResource(R.string.native_playback_connecting),
                            style = phoneText(15, 600),
                            color = StageColors.Muted,
                        )
                    }
                }
                PhoneTransportControls(
                    state = state,
                    controller = controller,
                    modifier = Modifier.padding(top = 32.dp),
                )
            }
        }
    }
}

@Composable
private fun PhoneTransportControls(
    state: NativeLivePlayerState,
    controller: NativeLivePlayerController,
    modifier: Modifier = Modifier,
) {
    val actions = listOf(
        PhoneTransportAction(
            labelRes = R.string.native_playback_previous,
            onClick = controller::previous,
            enabled = state.count > 1,
            primary = false,
            fixedWidthDp = 102f,
        ),
        PhoneTransportAction(
            labelRes = if (state.phase == NativeLivePhase.PAUSED) {
                R.string.native_playback_play
            } else {
                R.string.native_playback_pause
            },
            onClick = controller::togglePlayPause,
            // Nothing can pause until the tune is playing; a press during CONNECTING would
            // otherwise let the stream start.
            enabled = state.phase != NativeLivePhase.CONNECTING,
            primary = true,
            fixedWidthDp = 104f,
        ),
        PhoneTransportAction(
            labelRes = R.string.native_playback_next,
            onClick = controller::next,
            enabled = state.count > 1,
            primary = false,
            fixedWidthDp = 104f,
        ),
    )
    BoxWithConstraints(modifier.fillMaxWidth()) {
        when (phoneTransportLayout(maxWidth.value)) {
            PhoneTransportLayout.FIXED -> Row(
                horizontalArrangement = Arrangement.spacedBy(PHONE_TRANSPORT_GAP_DP.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                for (action in actions) {
                    PhoneTransportButton(action, Modifier.width(action.fixedWidthDp.dp))
                }
            }

            PhoneTransportLayout.FLEXIBLE -> Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(PHONE_TRANSPORT_GAP_DP.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                for (action in actions) {
                    PhoneTransportButton(action, Modifier.weight(1f))
                }
            }

            PhoneTransportLayout.STACKED -> Column(
                Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(PHONE_TRANSPORT_GAP_DP.dp),
            ) {
                for (action in actions) {
                    PhoneTransportButton(action, Modifier.fillMaxWidth())
                }
            }
        }
    }
}

/** One transport action, so the row, flexible row and stacked fallback share the same controls. */
private data class PhoneTransportAction(
    val labelRes: Int,
    val onClick: () -> Unit,
    val enabled: Boolean,
    val primary: Boolean,
    val fixedWidthDp: Float,
)

@Composable
private fun PhoneTransportButton(
    action: PhoneTransportAction,
    modifier: Modifier = Modifier,
) {
    PhonePlayerButton(
        text = stringResource(action.labelRes),
        onClick = action.onClick,
        modifier = modifier.height(PHONE_TRANSPORT_BUTTON_HEIGHT_DP.dp),
        primary = action.primary,
        enabled = action.enabled,
    )
}

@Composable
private fun PlayerErrorPanel(
    state: NativeLivePlayerState,
    onRetry: () -> Unit,
    onClose: () -> Unit,
    retryFocus: FocusRequester,
    television: Boolean,
    modifier: Modifier = Modifier,
) {
    val body = when (state.failure) {
        NativeLiveFailure.UNAUTHORIZED -> stringResource(R.string.native_playback_error_unauthorized)
        NativeLiveFailure.CHANNEL_DENIED -> stringResource(R.string.native_playback_channel_denied)
        NativeLiveFailure.UNSUPPORTED -> stringResource(R.string.native_playback_error_unsupported)
        NativeLiveFailure.UNAVAILABLE, null -> stringResource(R.string.native_playback_error_unavailable)
    }
    val radius = if (television) 25.mpx else 20.dp
    Column(
        modifier
            .background(controlFill, RoundedCornerShape(radius))
            .padding(if (television) 36.mpx else 20.dp),
        verticalArrangement = Arrangement.spacedBy(if (television) 18.mpx else 12.dp),
    ) {
        Text(
            stringResource(R.string.native_playback_error_title),
            style = if (television) stageText(32, 800) else phoneText(24, 800),
            color = StageColors.Text,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            body,
            style = if (television) stageText(17, 500) else phoneText(15, 500),
            color = StageColors.Muted,
            maxLines = 3,
            overflow = TextOverflow.Ellipsis,
        )
        Row(
            Modifier.padding(top = if (television) 14.mpx else 8.dp),
            horizontalArrangement = Arrangement.spacedBy(if (television) 16.mpx else 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (television) {
                TvPlayerButton(
                    text = stringResource(R.string.native_playback_retry),
                    onClick = onRetry,
                    modifier = Modifier.width(144.mpx).height(58.mpx).focusRequester(retryFocus),
                    primary = true,
                )
                TvPlayerButton(
                    text = stringResource(R.string.native_playback_back),
                    onClick = onClose,
                    modifier = Modifier.width(129.mpx).height(58.mpx),
                )
            } else {
                PhonePlayerButton(
                    text = stringResource(R.string.native_playback_retry),
                    onClick = onRetry,
                    modifier = Modifier.width(120.dp).height(48.dp).focusRequester(retryFocus),
                    primary = true,
                )
                PhonePlayerButton(
                    text = stringResource(R.string.native_playback_back),
                    onClick = onClose,
                    modifier = Modifier.width(110.dp).height(48.dp),
                )
            }
        }
    }
}

@Composable
private fun TvPlayerButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    primary: Boolean = false,
    enabled: Boolean = true,
) {
    val accent = stageAccent
    val shape = RoundedCornerShape(14.mpx)
    StageSurface(
        onClick = onClick,
        radius = 14.mpx,
        modifier = modifier,
        focusStyle = if (primary) StageFocus.PRIMARY else StageFocus.FILLED,
        idle = if (primary) {
            Modifier.background(accent.accent, shape)
        } else {
            Modifier.background(controlFill, shape)
        },
        enabled = enabled,
        contentAlignment = Alignment.Center,
    ) { focused ->
        Text(
            text,
            style = stageText(20, 700),
            color = if (primary || focused) accent.onAccent else Color(0xFFF1F5F3),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center,
        )
    }
}

@Composable
private fun PhonePlayerButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    primary: Boolean = false,
    enabled: Boolean = true,
) {
    val accent = stageAccent
    StageSurface(
        onClick = onClick,
        radius = 14.dp,
        modifier = modifier,
        focusStyle = if (primary) StageFocus.PRIMARY else StageFocus.FILLED,
        idle = if (primary) {
            Modifier.background(accent.accent, RoundedCornerShape(14.dp))
        } else {
            Modifier.background(controlFill, RoundedCornerShape(14.dp))
        },
        enabled = enabled,
        contentAlignment = Alignment.Center,
    ) { focused ->
        Text(
            text,
            style = phoneText(15, 700),
            color = if (primary || focused) accent.onAccent else StageColors.Text,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center,
        )
    }
}
