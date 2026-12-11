package tv.own.owntv.features.playback

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import tv.own.owntv.R
import tv.own.owntv.features.addons.AddonException
import tv.own.owntv.features.addons.AddonFailure
import tv.own.owntv.features.addons.AddonStream
import tv.own.owntv.features.addons.addonMediaClient
import tv.own.owntv.features.addons.addonMediaMimeType
import tv.own.owntv.features.addons.probeMediaMimeType

/** Same native live player and HUD as provider tunes, with an independent no-credentials client. */
internal class AddonDirectNativeTune(
    context: Context,
    private val client: OkHttpClient,
    owner: CoroutineScope,
    title: String,
    preview: Boolean,
    muted: Boolean,
    volume: Int,
    audibleVolume: Int,
    private val newCandidateResolver: () -> (suspend () -> AddonStream?),
    private val automaticFallback: Boolean,
    private val canContinue: suspend () -> Boolean,
) {
    private val scope = CoroutineScope(owner.coroutineContext + SupervisorJob(owner.coroutineContext[Job]))
    private val engine = Media3NativePlayerEngine(
        context, client, if (muted) 0 else volume, audibleVolume,
        audioManagedByPlaybackSession = !preview,
        silentPreview = muted,
    )
    private val phase = MutableStateFlow<NativeLivePhase?>(NativeLivePhase.CONNECTING)
    private val failure = MutableStateFlow<NativeLiveFailure?>(null)
    private var generation = 0L
    private var work: Job? = null
    private var wanted = true
    private var visible = true
    private var closed = false
    private var attempts: AddonAutoFallback? = null
    private var fallbackCheckPending = false

    val ui = NativeTuneUi(
        NativePlaybackEngineAdapter(
            context, engine, title, scope, phase, failure, ::toggle, ::retry,
            authorizationErrorId = R.string.ost_addons_error_authorization,
        ),
        engine,
        engine.videoAspectRatio,
    )

    fun start() {
        if (closed || !visible) return
        stopMedia()
        val expected = generation
        phase.value = NativeLivePhase.CONNECTING
        failure.value = null
        work = scope.launch {
            try {
                val cursor = AddonAutoFallback(newCandidateResolver(), automaticFallback)
                ensureActive()
                if (!isCurrent(expected)) return@launch
                attempts = cursor
                val candidate = cursor.first()
                ensureActive()
                if (!isCurrent(expected)) return@launch
                if (candidate == null) { fail(NativeLiveFailure.UNAVAILABLE); return@launch }
                prepare(candidate, expected)
            } catch (error: AddonException) {
                ensureActive()
                if (isCurrent(expected)) {
                    fail(if (error.failure == AddonFailure.AUTHORIZATION) NativeLiveFailure.UNAUTHORIZED else NativeLiveFailure.UNAVAILABLE)
                }
            } catch (_: Exception) {
                ensureActive()
                if (isCurrent(expected)) fail(NativeLiveFailure.UNAVAILABLE)
            }
        }
    }

    private fun prepare(candidate: AddonStream, expected: Long) {
        val url = candidate.url ?: run { fail(NativeLiveFailure.UNAVAILABLE); return }
        val transport = addonMediaClient(client, candidate.mediaHeaders)
        work = scope.launch {
            try {
                val mime = addonMediaMimeType(url) ?: probeMediaMimeType(transport, url, stopOnAuthDenial = true)
                ensureActive()
                if (!isCurrent(expected)) return@launch
                engine.prepareDirect(url, mime, transport, addonMediaClient(client)) { event ->
                    if (isCurrent(expected)) onEvent(event, expected)
                }
                if (!wanted) engine.pause()
            } catch (error: AddonException) {
                ensureActive()
                if (error.failure == AddonFailure.AUTHORIZATION) fail(NativeLiveFailure.UNAUTHORIZED)
                else advance(AddonPlaybackFailure.HTTP, expected)
            } catch (_: IllegalArgumentException) {
                ensureActive()
                advance(AddonPlaybackFailure.UNSUPPORTED, expected)
            } catch (_: Exception) {
                ensureActive()
                if (isCurrent(expected)) fail(NativeLiveFailure.UNAVAILABLE)
            }
        }
    }

    private fun onEvent(event: NativePlayerEvent, expected: Long) {
        when (event) {
            NativePlayerEvent.Ready -> phase.value = if (wanted) NativeLivePhase.PLAYING else NativeLivePhase.PAUSED
            NativePlayerEvent.PausedExternally -> { wanted = false; phase.value = NativeLivePhase.PAUSED }
            NativePlayerEvent.Ended, NativePlayerEvent.PlaylistRefused -> fail(NativeLiveFailure.UNAVAILABLE)
            is NativePlayerEvent.Failed -> when {
                event.httpStatus == 401 || event.httpStatus == 403 || event.reason == NativePlaybackErrorReason.AUTH ->
                    fail(NativeLiveFailure.UNAUTHORIZED)
                event.reason == NativePlaybackErrorReason.DRM -> fail(NativeLiveFailure.UNAVAILABLE)
                event.reason == NativePlaybackErrorReason.HTTP -> {
                    val status = event.httpStatus
                    if (status != null && status in 400..499 && status !in RETRYABLE_CLIENT_STATUSES) {
                        fail(NativeLiveFailure.UNAVAILABLE)
                    } else {
                        advance(AddonPlaybackFailure.HTTP, expected)
                    }
                }
                event.reason == NativePlaybackErrorReason.NETWORK -> advance(AddonPlaybackFailure.NETWORK, expected)
                event.reason == NativePlaybackErrorReason.UNSUPPORTED -> advance(AddonPlaybackFailure.UNSUPPORTED, expected)
                else -> fail(NativeLiveFailure.UNAVAILABLE)
            }
            NativePlayerEvent.SteadyPlayback -> Unit
        }
    }

    private fun advance(reason: AddonPlaybackFailure, expected: Long) {
        if (!isCurrent(expected) || fallbackCheckPending) return
        if (!wanted) {
            fail(NativeLiveFailure.UNAVAILABLE)
            return
        }
        fallbackCheckPending = true
        work = scope.launch {
            try {
                val authorized = canContinue()
                ensureActive()
                if (!isCurrent(expected)) return@launch
                if (!authorized) { fail(NativeLiveFailure.UNAVAILABLE); return@launch }
                val next = attempts?.afterFailure(reason, stillCurrent = true)
                ensureActive()
                if (!isCurrent(expected)) return@launch
                fallbackCheckPending = false
                if (next == null) { fail(NativeLiveFailure.UNAVAILABLE); return@launch }
                engine.clear()
                phase.value = NativeLivePhase.CONNECTING
                prepare(next, expected)
            } catch (error: AddonException) {
                ensureActive()
                fallbackCheckPending = false
                if (isCurrent(expected)) {
                    fail(if (error.failure == AddonFailure.AUTHORIZATION) NativeLiveFailure.UNAUTHORIZED else NativeLiveFailure.UNAVAILABLE)
                }
            } catch (_: Exception) {
                ensureActive()
                fallbackCheckPending = false
                if (isCurrent(expected)) fail(NativeLiveFailure.UNAVAILABLE)
            }
        }
    }

    private fun isCurrent(expected: Long): Boolean = generation == expected && !closed && visible

    private companion object {
        // These identify a missing/expired resource rather than an unclassified auth/policy denial.
        val RETRYABLE_CLIENT_STATUSES = setOf(404, 410, 416)
    }

    private fun fail(reason: NativeLiveFailure) {
        engine.clear()
        failure.value = reason
        phase.value = NativeLivePhase.FAILED
    }

    private fun toggle() {
        if (closed || !visible) return
        if (phase.value == NativeLivePhase.FAILED) { retry(); return }
        wanted = !wanted
        if (wanted && phase.value == NativeLivePhase.PAUSED && work == null) { start(); return }
        if (wanted) engine.play() else engine.pause()
        if (phase.value != NativeLivePhase.CONNECTING) phase.value = if (wanted) NativeLivePhase.PLAYING else NativeLivePhase.PAUSED
    }

    private fun retry() { wanted = true; start() }

    fun background() {
        visible = false
        stopMedia()
        if (phase.value != NativeLivePhase.FAILED) phase.value = NativeLivePhase.PAUSED
    }

    fun foreground() {
        if (visible) return
        visible = true
        if (wanted && phase.value != NativeLivePhase.FAILED) start()
    }

    private fun stopMedia() {
        generation++
        attempts = null
        fallbackCheckPending = false
        work?.cancel()
        work = null
        engine.clear()
    }

    fun close() {
        if (closed) return
        closed = true
        stopMedia()
        scope.cancel()
        engine.release()
    }
}
