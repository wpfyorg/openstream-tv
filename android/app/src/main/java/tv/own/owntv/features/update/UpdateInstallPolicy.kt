package tv.own.owntv.features.update

/** The identity Android compares before it will replace an installed package. */
internal data class InstalledBuild(
    val packageName: String,
    val versionCode: Long,
    val versionName: String,
    val signerHashes: Set<String>,
    val debuggable: Boolean,
)

/** The pieces of a downloaded APK the manager reads before handing it to the installer. */
internal data class DownloadedApk(
    val packageName: String,
    val versionCode: Long,
    val versionName: String,
    val signerHashes: Set<String>,
    /** Null when PackageManager could not read the archive's application info. */
    val debuggable: Boolean?,
    val minSdkVersion: Int?,
)

internal enum class UnsafeInstallReason {
    DebugBuild,
    DebuggableBuild,
    IncompatibleSdk,
    WrongPackage,
    NotNewer,
    WrongVersionCode,
    WrongVersionName,
    SignerMismatch,
    Unverifiable,
}

internal sealed interface InstallDecision {
    data object Allowed : InstallDecision
    data class Blocked(val reason: UnsafeInstallReason) : InstallDecision
}

/**
 * Pure install gate, kept separate from PackageManager so JVM tests can exercise every refusal.
 * Android's own installer still enforces signatures; these checks exist so the app never starts a
 * download or an install session it already knows is unsafe.
 */
internal object UpdateInstallPolicy {
    fun decide(
        installed: InstalledBuild,
        downloaded: DownloadedApk,
        expected: NativeRelease,
        debugBuild: Boolean,
        installedPackageName: String,
        deviceSdkInt: Int,
    ): InstallDecision {
        if (debugBuild) return InstallDecision.Blocked(UnsafeInstallReason.DebugBuild)
        if (installed.debuggable) return InstallDecision.Blocked(UnsafeInstallReason.DebuggableBuild)
        if (downloaded.packageName != installedPackageName || downloaded.packageName != installed.packageName) {
            return InstallDecision.Blocked(UnsafeInstallReason.WrongPackage)
        }
        if (downloaded.versionCode <= installed.versionCode) {
            return InstallDecision.Blocked(UnsafeInstallReason.NotNewer)
        }
        // The tag-derived version must match the APK the workflow actually signed, otherwise the
        // asset and release metadata disagree (or an unrelated APK was renamed).
        if (downloaded.versionCode != expected.versionCode) {
            return InstallDecision.Blocked(UnsafeInstallReason.WrongVersionCode)
        }
        if (downloaded.versionName != expected.version) {
            return InstallDecision.Blocked(UnsafeInstallReason.WrongVersionName)
        }
        if (downloaded.debuggable == true) {
            return InstallDecision.Blocked(UnsafeInstallReason.DebuggableBuild)
        }
        val minSdk = downloaded.minSdkVersion
        if (downloaded.debuggable == null || minSdk == null) {
            return InstallDecision.Blocked(UnsafeInstallReason.Unverifiable)
        }
        if (minSdk > deviceSdkInt) {
            return InstallDecision.Blocked(UnsafeInstallReason.IncompatibleSdk)
        }
        if (installed.signerHashes.isEmpty() || downloaded.signerHashes.isEmpty()) {
            return InstallDecision.Blocked(UnsafeInstallReason.Unverifiable)
        }
        // The app does not ship signing-key rotation, so the active signer set must be identical.
        // Exact equality also rejects adding or dropping any co-signer.
        if (installed.signerHashes != downloaded.signerHashes) {
            return InstallDecision.Blocked(UnsafeInstallReason.SignerMismatch)
        }
        return InstallDecision.Allowed
    }

    /** Cheap pre-download gate for facts already known from the installed package and release. */
    fun preflight(
        installed: InstalledBuild,
        expected: NativeRelease,
        debugBuild: Boolean,
    ): InstallDecision {
        if (debugBuild) return InstallDecision.Blocked(UnsafeInstallReason.DebugBuild)
        if (installed.debuggable) return InstallDecision.Blocked(UnsafeInstallReason.DebuggableBuild)
        if (expected.versionCode <= installed.versionCode) {
            return InstallDecision.Blocked(UnsafeInstallReason.NotNewer)
        }
        return InstallDecision.Allowed
    }

    /** A callback is only ours when its session ID matches the session this process committed. */
    fun isCurrentSession(activeSessionId: Int?, callbackSessionId: Int): Boolean =
        activeSessionId != null && activeSessionId >= 0 && activeSessionId == callbackSessionId
}
