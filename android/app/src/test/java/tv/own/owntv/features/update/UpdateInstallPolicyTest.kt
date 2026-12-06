package tv.own.owntv.features.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateInstallPolicyTest {

    private val packageName = "org.wpfy.openstreamtv"
    private val installed = InstalledBuild(
        packageName = packageName,
        versionCode = 10_700L,
        versionName = "1.7.0",
        signerHashes = setOf("release-cert"),
        debuggable = false,
    )
    private val release = NativeRelease(
        version = "1.8.0",
        versionCode = 10_800L,
        notes = "",
        assetUrl = "https://github.com/wpfyorg/openstream-tv/releases/download/v1.8.0/" +
            "openstream-tv-native-android-1.8.0-standard-arm.apk",
        assetName = "openstream-tv-native-android-1.8.0-standard-arm.apk",
        flavor = UpdateFlavor.STANDARD_ARM,
    )
    private val downloaded = DownloadedApk(
        packageName = packageName,
        versionCode = 10_800L,
        versionName = "1.8.0",
        signerHashes = setOf("release-cert"),
        debuggable = false,
        minSdkVersion = 26,
    )

    private fun decide(
        installed: InstalledBuild = this.installed,
        downloaded: DownloadedApk = this.downloaded,
        expected: NativeRelease = release,
        debugBuild: Boolean = false,
        deviceSdkInt: Int = 36,
    ): InstallDecision = UpdateInstallPolicy.decide(
        installed,
        downloaded,
        expected,
        debugBuild,
        packageName,
        deviceSdkInt,
    )

    @Test
    fun `matching package signer version and metadata is allowed`() {
        assertEquals(InstallDecision.Allowed, decide())
    }

    @Test
    fun `a rotated signer set is not accepted`() {
        assertEquals(
            InstallDecision.Blocked(UnsafeInstallReason.SignerMismatch),
            decide(
                installed = installed.copy(signerHashes = setOf("old-cert", "release-cert")),
                downloaded = downloaded.copy(signerHashes = setOf("release-cert")),
            ),
        )
    }

    @Test
    fun `adding or dropping a co-signer is refused`() {
        assertEquals(
            InstallDecision.Blocked(UnsafeInstallReason.SignerMismatch),
            decide(
                installed = installed.copy(signerHashes = setOf("release-cert", "co-signer")),
                downloaded = downloaded.copy(signerHashes = setOf("release-cert")),
            ),
        )
        assertEquals(
            InstallDecision.Blocked(UnsafeInstallReason.SignerMismatch),
            decide(
                installed = installed.copy(signerHashes = setOf("release-cert")),
                downloaded = downloaded.copy(signerHashes = setOf("release-cert", "co-signer")),
            ),
        )
    }

    @Test
    fun `debug builds check metadata but never install`() {
        assertEquals(
            InstallDecision.Blocked(UnsafeInstallReason.DebugBuild),
            decide(debugBuild = true),
        )
        assertEquals(
            InstallDecision.Blocked(UnsafeInstallReason.DebugBuild),
            UpdateInstallPolicy.preflight(installed, release, debugBuild = true),
        )
    }

    @Test
    fun `debuggable installed builds are never replaced`() {
        assertEquals(
            InstallDecision.Blocked(UnsafeInstallReason.DebuggableBuild),
            decide(installed = installed.copy(debuggable = true)),
        )
    }

    @Test
    fun `a debuggable downloaded APK is refused`() {
        assertEquals(
            InstallDecision.Blocked(UnsafeInstallReason.DebuggableBuild),
            decide(downloaded = downloaded.copy(debuggable = true)),
        )
    }

    @Test
    fun `unreadable archive metadata is unverifiable`() {
        assertEquals(
            InstallDecision.Blocked(UnsafeInstallReason.Unverifiable),
            decide(downloaded = downloaded.copy(debuggable = null)),
        )
        assertEquals(
            InstallDecision.Blocked(UnsafeInstallReason.Unverifiable),
            decide(downloaded = downloaded.copy(minSdkVersion = null)),
        )
    }

    @Test
    fun `a release requiring a newer Android is refused`() {
        assertEquals(
            InstallDecision.Blocked(UnsafeInstallReason.IncompatibleSdk),
            decide(downloaded = downloaded.copy(minSdkVersion = 37)),
        )
    }

    @Test
    fun `a different package is refused`() {
        assertEquals(
            InstallDecision.Blocked(UnsafeInstallReason.WrongPackage),
            decide(downloaded = downloaded.copy(packageName = "com.example.other")),
        )
    }

    @Test
    fun `an equal or older versionCode is refused`() {
        assertEquals(
            InstallDecision.Blocked(UnsafeInstallReason.NotNewer),
            decide(
                downloaded = downloaded.copy(versionCode = 10_700L),
                expected = release.copy(versionCode = 10_700L),
            ),
        )
    }

    @Test
    fun `a versionCode that disagrees with the release tag is refused`() {
        assertEquals(
            InstallDecision.Blocked(UnsafeInstallReason.WrongVersionCode),
            decide(downloaded = downloaded.copy(versionCode = 10_801L)),
        )
    }

    @Test
    fun `a versionName that disagrees with the release tag is refused`() {
        assertEquals(
            InstallDecision.Blocked(UnsafeInstallReason.WrongVersionName),
            decide(downloaded = downloaded.copy(versionName = "1.8.1")),
        )
    }

    @Test
    fun `a different signer is refused`() {
        assertEquals(
            InstallDecision.Blocked(UnsafeInstallReason.SignerMismatch),
            decide(downloaded = downloaded.copy(signerHashes = setOf("other-cert"))),
        )
    }

    @Test
    fun `missing archive or installed signatures are refused`() {
        assertEquals(
            InstallDecision.Blocked(UnsafeInstallReason.Unverifiable),
            decide(installed = installed.copy(signerHashes = emptySet())),
        )
        assertEquals(
            InstallDecision.Blocked(UnsafeInstallReason.Unverifiable),
            decide(downloaded = downloaded.copy(signerHashes = emptySet())),
        )
    }

    @Test
    fun `the high STB debug versionCode blocks the download before it starts`() {
        assertEquals(
            InstallDecision.Blocked(UnsafeInstallReason.NotNewer),
            UpdateInstallPolicy.preflight(
                installed.copy(versionCode = 99_999L),
                release,
                debugBuild = false,
            ),
        )
    }

    @Test
    fun `preflight allows a normal release build`() {
        assertEquals(
            InstallDecision.Allowed,
            UpdateInstallPolicy.preflight(installed, release, debugBuild = false),
        )
    }

    @Test
    fun `only the committed session callback is accepted`() {
        assertTrue(UpdateInstallPolicy.isCurrentSession(activeSessionId = 42, callbackSessionId = 42))
        assertFalse(UpdateInstallPolicy.isCurrentSession(activeSessionId = 42, callbackSessionId = 41))
        assertFalse(UpdateInstallPolicy.isCurrentSession(activeSessionId = null, callbackSessionId = 42))
        assertFalse(UpdateInstallPolicy.isCurrentSession(activeSessionId = -1, callbackSessionId = -1))
    }
}
