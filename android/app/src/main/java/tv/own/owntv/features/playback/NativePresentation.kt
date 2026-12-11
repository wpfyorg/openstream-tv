package tv.own.owntv.features.playback

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Presentation feedback only: never drives prepare, playback, audio, recovery or buffer policy. */
internal class NativePresentation {
    private var item: Any? = null
    private var ready = false
    private var presented = false
    private var audioOnly = false
    private val waiting = MutableStateFlow(false)
    val pending: StateFlow<Boolean> = waiting.asStateFlow()

    fun begin(tag: Any): Any {
        item = tag
        ready = false
        presented = false
        audioOnly = false
        waiting.value = true
        return tag
    }

    fun state(tag: Any?, readyToPlay: Boolean, onlyAudio: Boolean) {
        if (item == null || item !== tag) return
        ready = readyToPlay
        audioOnly = onlyAudio
        update()
    }

    fun firstFrame(tag: Any?) {
        if (item == null || item !== tag) return
        presented = true
        update()
    }

    fun clear() {
        item = null
        waiting.value = false
    }

    private fun update() { waiting.value = !ready || (!presented && !audioOnly) }
}

internal fun nativeTransportLoading(phase: NativeLivePhase?, waitingForPresentation: Boolean): Boolean =
    phase == NativeLivePhase.CONNECTING || (phase == NativeLivePhase.PLAYING && waitingForPresentation)
