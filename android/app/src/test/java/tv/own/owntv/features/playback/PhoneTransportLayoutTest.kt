package tv.own.owntv.features.playback

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The transport row must keep the Pen's fixed widths when they fit, share the width equally on
 * narrow phones, and stack rather than compress a control below the 48dp touch target. These tests
 * pin the boundaries with the content widths the phone column actually hands the row.
 */
class PhoneTransportLayoutTest {
    @Test
    fun `keeps the Pen widths when the whole row fits`() {
        assertEquals(PhoneTransportLayout.FIXED, phoneTransportLayout(342f))
        assertEquals(PhoneTransportLayout.FIXED, phoneTransportLayout(400f))
        // A width the layout cannot bound (horizontal scroller) is treated as plenty.
        assertEquals(PhoneTransportLayout.FIXED, phoneTransportLayout(Float.POSITIVE_INFINITY))
    }

    @Test
    fun `shares equal flexible widths on narrow phones`() {
        // 320dp phone: 24dp padding each side leaves 272dp for the former 342dp row.
        assertEquals(PhoneTransportLayout.FLEXIBLE, phoneTransportLayout(272f))
        // 360dp phone leaves 312dp, just short of the Pen row.
        assertEquals(PhoneTransportLayout.FLEXIBLE, phoneTransportLayout(312f))
        // 224dp window is the last width where an equal share is exactly the 48dp minimum.
        assertEquals(PhoneTransportLayout.FLEXIBLE, phoneTransportLayout(176f))
        assertEquals(PhoneTransportLayout.FLEXIBLE, phoneTransportLayout(341.9f))
    }

    @Test
    fun `stacks when an equal share would fall below the touch target`() {
        assertEquals(PhoneTransportLayout.STACKED, phoneTransportLayout(175.9f))
        assertEquals(PhoneTransportLayout.STACKED, phoneTransportLayout(120f))
        assertEquals(PhoneTransportLayout.STACKED, phoneTransportLayout(0f))
        assertEquals(PhoneTransportLayout.STACKED, phoneTransportLayout(-1f))
        assertEquals(PhoneTransportLayout.STACKED, phoneTransportLayout(Float.NaN))
    }
}
