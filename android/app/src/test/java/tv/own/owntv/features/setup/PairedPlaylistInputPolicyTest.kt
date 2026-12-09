package tv.own.owntv.features.setup

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PairedPlaylistInputPolicyTest {
    @Test fun routeIsOnlyAvailableToAnExistingAdultProfile() {
        assertFalse(shouldShowPairedPhonePlaylistInput(-1, isKids = false))
        assertFalse(shouldShowPairedPhonePlaylistInput(3, isKids = true))
        assertTrue(shouldShowPairedPhonePlaylistInput(3, isKids = false))
    }
}
