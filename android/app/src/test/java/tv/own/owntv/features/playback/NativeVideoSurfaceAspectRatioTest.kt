package tv.own.owntv.features.playback

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The only pure sizing rule of the native player surface: a usable decoded ratio is passed to the
 * aspect-ratio fit unchanged, and anything Media3 cannot size a rectangle from (unknown, zero,
 * negative, NaN or infinite) falls back to the bounded rectangle instead of crashing the layout.
 */
class NativeVideoSurfaceAspectRatioTest {
    private fun fitted(ratio: Float): Float =
        requireNotNull(safeVideoAspectRatio(ratio)) { "expected a usable ratio for $ratio" }

    @Test
    fun `keeps usable ratios including wide and tall pictures`() {
        assertEquals(16f / 9f, fitted(16f / 9f), 0f)
        assertEquals(4f / 3f, fitted(4f / 3f), 0f)
        // Cinema-scope-wide and portrait-tall pictures both fit inside the bounded rectangle.
        assertEquals(2.39f, fitted(2.39f), 0f)
        assertEquals(9f / 16f, fitted(9f / 16f), 0f)
        assertEquals(1f, fitted(1f), 0f)
    }

    @Test
    fun `rejects unusable ratios in favor of the bounded rectangle`() {
        assertNull(safeVideoAspectRatio(null))
        assertNull(safeVideoAspectRatio(0f))
        assertNull(safeVideoAspectRatio(-16f / 9f))
        assertNull(safeVideoAspectRatio(Float.NaN))
        assertNull(safeVideoAspectRatio(Float.POSITIVE_INFINITY))
        assertNull(safeVideoAspectRatio(Float.NEGATIVE_INFINITY))
    }
}
