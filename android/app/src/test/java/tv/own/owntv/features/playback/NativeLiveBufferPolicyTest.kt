package tv.own.owntv.features.playback

import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import org.junit.Assert.assertTrue
import org.junit.Test

@androidx.annotation.OptIn(UnstableApi::class)
class NativeLiveBufferPolicyTest {
    @Test
    fun `native live starts with a smaller threshold but retains default rebuffer protection`() {
        assertTrue(NativeLiveBufferPolicy.START_BUFFER_MS < DefaultLoadControl.DEFAULT_BUFFER_FOR_PLAYBACK_MS)
        // The engine passes Media3's defaults through unchanged for queue size and every
        // post-rebuffer threshold; only DEFAULT_BUFFER_FOR_PLAYBACK_MS is overridden.
        assertTrue(DefaultLoadControl.DEFAULT_MIN_BUFFER_MS > NativeLiveBufferPolicy.START_BUFFER_MS)
        assertTrue(DefaultLoadControl.DEFAULT_MAX_BUFFER_MS > NativeLiveBufferPolicy.START_BUFFER_MS)
        assertTrue(
            DefaultLoadControl.DEFAULT_BUFFER_FOR_PLAYBACK_AFTER_REBUFFER_MS >
                NativeLiveBufferPolicy.START_BUFFER_MS,
        )
    }
}
