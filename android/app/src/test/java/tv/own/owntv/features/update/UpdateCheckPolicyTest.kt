package tv.own.owntv.features.update

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateCheckPolicyTest {

    @Test
    fun `startup check runs once when enabled`() {
        assertTrue(
            UpdateCheckPolicy.shouldStartStartupCheck(
                enabled = true,
                alreadyCheckedThisSession = false,
                statusCardVisible = false,
            ),
        )
    }

    @Test
    fun `startup check respects the setting and the once-per-session gate`() {
        assertFalse(
            UpdateCheckPolicy.shouldStartStartupCheck(
                enabled = false,
                alreadyCheckedThisSession = false,
                statusCardVisible = false,
            ),
        )
        assertFalse(
            UpdateCheckPolicy.shouldStartStartupCheck(
                enabled = true,
                alreadyCheckedThisSession = true,
                statusCardVisible = false,
            ),
        )
        assertFalse(
            UpdateCheckPolicy.shouldStartStartupCheck(
                enabled = true,
                alreadyCheckedThisSession = false,
                statusCardVisible = true,
            ),
        )
    }
}
