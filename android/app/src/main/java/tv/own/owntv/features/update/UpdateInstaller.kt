package tv.own.owntv.features.update

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import java.io.File

/** The MIME type every Android installer app filters for an APK. */
internal const val APK_MIME_TYPE = "application/vnd.android.package-archive"

/** Which app took the APK, for the message shown while it installs. */
internal data class ExternalInstaller(val packageName: String?, val label: String?)

/** Pure install-path rules, kept free of Context so JVM tests can cover them. */
internal object UpdateInstallerPolicy {
    /**
     * From Android 8 every app needs its own "install unknown apps" grant, and no install path —
     * PackageInstaller session or hand-off to another app — works without it. The updater asks for
     * the grant before it downloads anything, because the failure the session reports without it
     * says nothing about what the user has to change.
     */
    fun needsInstallPermission(sdkInt: Int, canRequestPackageInstalls: Boolean): Boolean =
        sdkInt >= Build.VERSION_CODES.O && !canRequestPackageInstalls

    /**
     * A hand-off needs the APK *and* the release it belongs to. The Activity reports which installer
     * took the APK; without the release the manager cannot name the update, so a successful launch
     * would read as a dead end — and the failure path deletes a file the installer may still open.
     */
    fun canHandOff(stagedApk: Boolean, releaseKnown: Boolean): Boolean = stagedApk && releaseKnown
}

/**
 * The install paths that do not depend on PackageInstaller's own confirmation activity.
 *
 * Some Android TV boxes ship without a working system installer UI: a session commits, no
 * confirmation activity exists to open it, and the updater waits for a callback the device can
 * never send. Every other app on such a box installs by asking Android for the per-app "install
 * unknown apps" grant and then handing the APK to whichever app owns installs there. This object
 * does the same. Android still shows its confirmation and still checks the signature; the app only
 * supplies the file.
 *
 * [openExternalInstaller] must be called from a foreground Activity. Android 14+ silently drops an
 * installer launch from the background, and a silently dropped launch is exactly what left the
 * session path stuck.
 */
internal object UpdateInstaller {
    /**
     * The per-app unknown-sources screen, then screens that exist on boxes without it: the
     * app-wide list, and this app's own info page, which carries the same switch.
     */
    fun permissionSettingsIntents(packageName: String): List<Intent> {
        val pkg = Uri.parse("package:$packageName")
        return listOf(
            Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, pkg),
            Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES),
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, pkg),
        )
    }

    /** The per-app grant, read defensively: a few OEM package managers throw on the query. */
    fun canRequestPackageInstalls(context: Context): Boolean =
        runCatching { context.packageManager.canRequestPackageInstalls() }.getOrDefault(false)

    /** Opens the first permission screen this device has; false when it has none. */
    fun openPermissionSettings(context: Context): Boolean =
        permissionSettingsIntents(context.packageName).any { start(context, it) }

    /**
     * Hands [apk] to whichever app installs packages here, the way a file manager or Downloader
     * does: a content:// APK opened with the archive MIME type. Returns null when this device has
     * nothing that opens one.
     */
    fun openExternalInstaller(context: Context, apk: File): ExternalInstaller? {
        val uri = apkUri(context, apk) ?: return null
        for (intent in externalInstallIntents(uri)) {
            if (!start(context, intent)) continue
            val packageName = runCatching {
                context.packageManager.resolveActivity(intent, 0)?.activityInfo?.packageName
            }.getOrNull()
            return ExternalInstaller(packageName, packageName?.let { label(context, it) })
        }
        return null
    }

    /**
     * In order: the current intent (ACTION_VIEW with the archive MIME type), the pre-Android-10
     * ACTION_INSTALL_PACKAGE some OEM builds still only handle, then the installer activities
     * themselves for boxes that kept the activity but lost the intent filter Android's session
     * callback resolves through. Each is started, not resolved: package visibility can hide a
     * handler that startActivity would still reach.
     */
    @Suppress("DEPRECATION")
    fun externalInstallIntents(uri: Uri): List<Intent> {
        val intents = listOf(
            Intent(Intent.ACTION_VIEW).setDataAndType(uri, APK_MIME_TYPE),
            Intent(Intent.ACTION_INSTALL_PACKAGE).setDataAndType(uri, APK_MIME_TYPE),
        ) + INSTALLER_ACTIVITIES.map { (packageName, className) ->
            Intent(Intent.ACTION_VIEW).setDataAndType(uri, APK_MIME_TYPE).setClassName(packageName, className)
        }
        return intents.onEach { it.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION) }
    }

    /** The activities that confirm an install on the installer builds Android has shipped. */
    private val INSTALLER_ACTIVITIES = listOf(
        "com.android.packageinstaller" to "com.android.packageinstaller.PackageInstallerActivity",
        "com.google.android.packageinstaller" to "com.google.android.packageinstaller.PackageInstallerActivity",
        "com.android.packageinstaller" to "com.android.packageinstaller.InstallStart",
    )

    /** Both paths the provider in AndroidManifest.xml exposes are under files/ and cache/. */
    private fun apkUri(context: Context, apk: File): Uri? = runCatching {
        FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", apk)
    }.getOrNull()

    private fun start(context: Context, intent: Intent): Boolean {
        if (context !is Activity) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return runCatching { context.startActivity(intent) }.isSuccess
    }

    private fun label(context: Context, packageName: String): String? = runCatching {
        val pm = context.packageManager
        pm.getApplicationLabel(pm.getApplicationInfo(packageName, 0)).toString()
    }.getOrNull()
}
