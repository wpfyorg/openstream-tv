package tv.own.owntv.features.playback

import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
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

    @Test
    fun `only uninterrupted rebuffering after playback can trigger a timeout`() {
        val gates = mutableListOf<CompletableDeferred<Unit>>()
        var timeouts = 0
        val watch = NativeRebufferWatch(
            CoroutineScope(Dispatchers.Unconfined),
            waitForTimeout = { CompletableDeferred<Unit>().also { gates += it }.await() },
        ) { timeouts++ }
        fun buffer() = watch.update(playing = false, buffering = true, wanted = true, suppressed = false)
        fun play() = watch.update(playing = true, buffering = false, wanted = true, suppressed = false)

        buffer() // startup
        assertTrue(gates.isEmpty())
        play()
        buffer()
        play() // recovered before the deadline
        buffer()
        watch.update(playing = false, buffering = true, wanted = false, suppressed = false)
        buffer()
        watch.update(playing = false, buffering = true, wanted = true, suppressed = true)
        buffer()
        watch.cancel() // tune replaced
        assertEquals(4, gates.size)
        gates.forEach { it.complete(Unit) }
        assertEquals(0, timeouts)

        buffer()
        buffer() // unrelated player events must not restart the deadline
        assertEquals(5, gates.size)
        gates.last().complete(Unit)
        assertEquals(1, timeouts)
    }
}
