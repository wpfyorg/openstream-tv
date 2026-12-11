package tv.own.owntv.features.playback

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class NativeStartupWindowTest {
    @Test fun `each milestone is timed from prepare once even for repeated manifest and segment loads`() {
        val tune = NativeStartupWindow(100)
        assertNull(tune.elapsedOnce(tune, NativePlaybackTiming.FIRST_MANIFEST, 99))
        assertEquals(30L, tune.elapsedOnce(tune, NativePlaybackTiming.FIRST_MANIFEST, 130))
        assertNull(tune.elapsedOnce(tune, NativePlaybackTiming.FIRST_MANIFEST, 180))
        assertEquals(200L, tune.elapsedOnce(tune, NativePlaybackTiming.DRM_SESSION, 300))
        assertEquals(250L, tune.elapsedOnce(tune, NativePlaybackTiming.KEYS_READY, 350))
        assertEquals(300L, tune.elapsedOnce(tune, NativePlaybackTiming.FIRST_FRAME, 400))
        assertNull(tune.elapsedOnce(tune, NativePlaybackTiming.FIRST_MEDIA_LOAD, 450))
        assertNull(tune.elapsedOnce(tune, NativePlaybackTiming.FIRST_FRAME, 500))
    }

    @Test fun `late and unattributed events cannot finish the replacement tune`() {
        val old = NativeStartupWindow(100)
        val next = NativeStartupWindow(160)
        assertNull(next.elapsedOnce(old, NativePlaybackTiming.FIRST_FRAME, 200))
        assertNull(next.elapsedOnce(null, NativePlaybackTiming.KEYS_READY, 210))
        assertEquals(70L, next.elapsedOnce(next, NativePlaybackTiming.KEYS_READY, 230))
        assertEquals(80L, next.elapsedOnce(next, NativePlaybackTiming.FIRST_FRAME, 240))
    }
}
