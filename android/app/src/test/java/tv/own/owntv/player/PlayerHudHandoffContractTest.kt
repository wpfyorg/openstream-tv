package tv.own.owntv.player

import androidx.compose.ui.input.key.Key
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.core.settings.PlayerRemoteOptions
import tv.own.owntv.player.PlayerHudHandoffPolicy.PreviewKeyRoute

/** Deterministic JVM tests of the visibility and input policy used by the mounted HUD. */
class PlayerHudHandoffContractTest {
    private val normal = PlayerHudHandoffPolicy.NORMAL
    private val handoff = PlayerHudHandoffPolicy.SUPPRESSED

    @Test
    fun `handoff hides chrome and restoring it keeps the previous controls choice`() {
        for (initiallyVisible in listOf(false, true)) {
            assertEquals(initiallyVisible, normal.showsControls(initiallyVisible))

            assertFalse(handoff.showsChrome)
            assertFalse(handoff.showsControls(initiallyVisible))
            val afterTransientError = handoff.forceShow(initiallyVisible, forced = true)
            assertFalse(handoff.canAutoHide(afterTransientError, forced = false, inert = false))

            assertTrue(normal.showsChrome)
            assertEquals(initiallyVisible, normal.showsControls(afterTransientError))
        }
        assertTrue(normal.forceShow(visible = false, forced = true))
        assertTrue(normal.canAutoHide(visible = true, forced = false, inert = false))
        assertFalse(normal.canAutoHide(visible = true, forced = false, inert = true))
    }

    @Test
    fun `channel presses dispatch during handoff and releases are consumed without dispatch`() {
        for ((swapped, expected) in listOf(false to listOf(1, -1), true to listOf(-1, 1))) {
            val options = PlayerRemoteOptions(swapChannelKeys = swapped)
            val calls = mutableListOf<Int>()
            val zap: (Int) -> Unit = { calls += it }
            for (key in listOf(Key.ChannelUp, Key.ChannelDown)) {
                assertEquals(PreviewKeyRoute.CONSUMED, handoff.routePreviewKey(key, true, true, options, zap))
                assertEquals(PreviewKeyRoute.CONSUMED, handoff.routePreviewKey(key, false, true, options, zap))
            }
            assertEquals(expected, calls)
        }
    }

    @Test
    fun `during handoff back and other keys pass through without a zap or HUD action`() {
        val normalOptions = PlayerRemoteOptions()
        val unexpectedZap: (Int) -> Unit = { error("unexpected channel callback") }
        for (pressed in listOf(false, true)) {
            for ((key, canZap) in listOf(Key.Back to true, Key.DirectionCenter to true, Key.ChannelUp to false)) {
                assertEquals(PreviewKeyRoute.PASS_THROUGH, handoff.routePreviewKey(key, pressed, canZap, normalOptions, unexpectedZap))
                assertEquals(PreviewKeyRoute.CONTINUE, normal.routePreviewKey(key, pressed, canZap, normalOptions, unexpectedZap))
            }
        }
    }
}
