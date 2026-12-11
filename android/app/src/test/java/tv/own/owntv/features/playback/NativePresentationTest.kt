package tv.own.owntv.features.playback

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NativePresentationTest {
    @Test fun `ready with selected video is not a first frame and rebuffer needs no second first-frame callback`() {
        val feedback = NativePresentation()
        val tag = feedback.begin(Any())
        feedback.state(tag, readyToPlay = true, onlyAudio = false)
        assertTrue(feedback.pending.value)
        feedback.firstFrame(tag)
        assertFalse(feedback.pending.value)
        feedback.state(tag, readyToPlay = false, onlyAudio = false)
        assertTrue(feedback.pending.value)
        feedback.state(tag, readyToPlay = true, onlyAudio = false)
        assertFalse(feedback.pending.value)
    }

    @Test fun `a superseded frame cannot hide loading and radio does not wait for video`() {
        val feedback = NativePresentation()
        val old = feedback.begin(Any())
        val next = feedback.begin(Any())
        feedback.state(next, readyToPlay = true, onlyAudio = false)
        feedback.firstFrame(old)
        assertTrue(feedback.pending.value)
        feedback.state(next, readyToPlay = true, onlyAudio = true)
        assertFalse(feedback.pending.value)
        // Audio-only rebuffering has no video to present; it must not take over Play/Pause.
        feedback.state(next, readyToPlay = false, onlyAudio = true)
        assertFalse(feedback.pending.value)
        feedback.clear()
        feedback.state(next, readyToPlay = false, onlyAudio = false)
        assertFalse(feedback.pending.value)
    }

    @Test fun `out of order readiness and frame still need both and terminal and paused states never spin`() {
        val feedback = NativePresentation()
        val tag = feedback.begin(Any())
        feedback.firstFrame(tag)
        assertTrue(feedback.pending.value)
        feedback.state(tag, readyToPlay = true, onlyAudio = false)
        assertFalse(feedback.pending.value)
        assertTrue(nativeTransportLoading(NativeLivePhase.CONNECTING, false))
        assertTrue(nativeTransportLoading(NativeLivePhase.PLAYING, true))
        assertFalse(nativeTransportLoading(NativeLivePhase.PLAYING, false))
        for (phase in listOf(null, NativeLivePhase.PAUSED, NativeLivePhase.FAILED)) {
            assertFalse(nativeTransportLoading(phase, true))
        }
    }
}
