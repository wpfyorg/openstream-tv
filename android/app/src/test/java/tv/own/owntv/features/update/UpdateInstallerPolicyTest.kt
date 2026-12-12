package tv.own.owntv.features.update

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateInstallerPolicyTest {

    @Test
    fun `android 8 and later need the per-app install grant`() {
        assertTrue(UpdateInstallerPolicy.needsInstallPermission(26, canRequestPackageInstalls = false))
        assertTrue(UpdateInstallerPolicy.needsInstallPermission(30, canRequestPackageInstalls = false))
        assertTrue(UpdateInstallerPolicy.needsInstallPermission(36, canRequestPackageInstalls = false))
    }

    @Test
    fun `an allowed source installs without another settings screen`() {
        assertFalse(UpdateInstallerPolicy.needsInstallPermission(26, canRequestPackageInstalls = true))
        assertFalse(UpdateInstallerPolicy.needsInstallPermission(36, canRequestPackageInstalls = true))
    }

    @Test
    fun `a platform without the per-app gate never shows one`() {
        assertFalse(UpdateInstallerPolicy.needsInstallPermission(25, canRequestPackageInstalls = false))
    }

    @Test
    fun `a hand-off needs both the staged apk and its release`() {
        assertTrue(UpdateInstallerPolicy.canHandOff(stagedApk = true, releaseKnown = true))
        // The APK alone cannot name the update the Activity hands over, so it is never published.
        assertFalse(UpdateInstallerPolicy.canHandOff(stagedApk = true, releaseKnown = false))
        assertFalse(UpdateInstallerPolicy.canHandOff(stagedApk = false, releaseKnown = true))
        assertFalse(UpdateInstallerPolicy.canHandOff(stagedApk = false, releaseKnown = false))
    }
}
