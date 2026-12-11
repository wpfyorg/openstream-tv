package tv.own.owntv.player

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlayerLoadingStateTest {
    @Test
    fun loadingOnlyAppearsWhileBufferingWithoutAnError() {
        assertTrue(shouldShowPlayerLoading(buffering = true, hasError = false))
        assertFalse(shouldShowPlayerLoading(buffering = false, hasError = false))
        assertFalse(shouldShowPlayerLoading(buffering = true, hasError = true))
        assertFalse(shouldShowPlayerLoading(buffering = false, hasError = true))
    }
}
