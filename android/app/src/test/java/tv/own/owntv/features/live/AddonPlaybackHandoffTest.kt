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
import tv.own.owntv.features.addons.AddonCombinedCollection
import tv.own.owntv.features.addons.AddonCombinedStatus
import tv.own.owntv.features.addons.AddonPlaylistSnapshot

class AddonPlaybackHandoffTest {
    @Test
    fun `a new playlist publication invalidates a pending pick before Live replaces its projection`() {
        val first = AddonPlaylistSnapshot(
            profileId = 7,
            updatedAtMs = 1234,
            installBindings = mapOf("fixture" to "unchanged-binding"),
            collection = AddonCombinedCollection(emptyList(), AddonCombinedStatus(1, 0, 0, 0, 0, 0, 0, 1, 0)),
            publicationOrder = 1,
        )
        val second = first.copy(publicationOrder = 2)
        assertTrue(matchesPendingAddonPublication(first, first, first, 7))
        // The installation and adult profile still match, but the visible row came from S1.
        assertFalse(matchesPendingAddonPublication(first, first, second, 7))
        assertFalse(matchesPendingAddonPublication(first, first, null, 7))
        assertFalse(matchesPendingAddonPublication(second, first, second, 7))
        assertFalse(matchesPendingAddonPublication(second, second, second, 8))
        assertTrue(matchesPendingAddonPublication(second, second, second, 7))
    }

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
    fun `background preserves pending pick until authorized foreground and rejects stale callback`() {
        val handoffs = AddonPlaybackHandoff()
        val pending = handoffs.begin()
        val oldFrameEpoch = checkNotNull(handoffs.frameEpoch(pending))

        handoffs.background()
        assertEquals(pending, handoffs.active.value)
        assertNull(handoffs.frameEpoch(pending))
        val staleForeground = handoffs.requestForeground()

        handoffs.background() // overtakes the asynchronous seal-check callback
        assertFalse(handoffs.authorizeForeground(staleForeground))
        assertNull(handoffs.frameEpoch(pending))
        assertEquals(pending, handoffs.active.value)

        val supersededForeground = handoffs.requestForeground()
        val currentForeground = handoffs.requestForeground()
        assertFalse(handoffs.authorizeForeground(supersededForeground))
        assertTrue(handoffs.authorizeForeground(currentForeground))
        assertFalse(handoffs.authorizeForeground(currentForeground))
        assertFalse(handoffs.canFinishFrames(pending, oldFrameEpoch))
        assertTrue(handoffs.canFinishFrames(pending, checkNotNull(handoffs.frameEpoch(pending))))
        handoffs.finish(pending)
        assertNull(handoffs.active.value)
    }

    @Test
    fun `accepted zap cancels a background-preserved pick but rejected zap does not`() {
        val handoffs = AddonPlaybackHandoff()
        val pending = handoffs.begin()
        handoffs.background()
        assertFalse(handoffs.acceptZap(playable = false))
        assertEquals(pending, handoffs.active.value)
        assertTrue(handoffs.acceptZap(playable = true))
        assertNull(handoffs.active.value)
        handoffs.finish(pending)
        assertNull(handoffs.active.value)
    }

    @Test
    fun `rejected restored pick resumes only a still eligible retained tune`() {
        val handoffs = AddonPlaybackHandoff()
        val pick = handoffs.begin()
        handoffs.background()
        val foreground = handoffs.requestForeground()
        assertTrue(handoffs.authorizeForeground(foreground))

        assertEquals(AddonPlaybackHandoff.FrameResult.RESUME_RETAINED, handoffs.frameResult(pick, foreground, false, true))
        assertEquals(AddonPlaybackHandoff.FrameResult.DROP_PICK, handoffs.frameResult(pick, foreground, false, false))
        assertEquals(AddonPlaybackHandoff.FrameResult.OPEN_PICK, handoffs.frameResult(pick, foreground, true, true))

        handoffs.background()
        assertEquals(AddonPlaybackHandoff.FrameResult.SUPERSEDED, handoffs.frameResult(pick, foreground, false, true))
        val newerForeground = handoffs.requestForeground()
        assertTrue(handoffs.authorizeForeground(newerForeground))
        handoffs.begin()
        assertEquals(AddonPlaybackHandoff.FrameResult.SUPERSEDED, handoffs.frameResult(pick, newerForeground, false, true))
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
