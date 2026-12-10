package tv.own.owntv.features.live

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AddonPlaybackHandoffTest {
    @Test
    fun `accepted zap suppresses the older tune while the newer tune is still deferred`() = runBlocking {
        val handoffs = AddonPlaybackHandoff()
        val frames = CompletableDeferred<Unit>()
        val opened = mutableListOf<String>()
        val old = handoffs.begin()
        val oldTune = launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                frames.await()
                if (handoffs.isCurrent(old)) opened += "old"
            } finally {
                handoffs.finish(old)
            }
        }

        assertTrue(handoffs.acceptZap(playable = true))
        assertNull(handoffs.active.value)
        // Let the older frame wait finish before the new tune starts.
        frames.complete(Unit)
        oldTune.join()
        assertTrue(opened.isEmpty())

        val newer = handoffs.begin()
        assertNotEquals(old, newer)
        assertTrue(handoffs.isCurrent(newer))
    }

    @Test
    fun `rejected zap keeps ownership and an older cleanup cannot clear a fresh pick`() {
        val handoffs = AddonPlaybackHandoff()
        val old = handoffs.begin()
        assertFalse(handoffs.acceptZap(playable = false))
        assertEquals(old, handoffs.active.value)
        assertTrue(handoffs.isCurrent(old))

        val newer = handoffs.begin()
        handoffs.finish(old)
        assertFalse(handoffs.isCurrent(old))
        assertEquals(newer, handoffs.active.value)
        handoffs.finish(newer)
        assertNull(handoffs.active.value)
    }
}
