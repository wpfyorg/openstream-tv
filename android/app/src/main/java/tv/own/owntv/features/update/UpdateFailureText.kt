package tv.own.owntv.features.update

import android.text.format.Formatter
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import tv.own.owntv.R

@Composable
internal fun updateFailureText(failure: AppUpdateManager.Failure): String = when (failure) {
    is AppUpdateManager.Failure.CheckHttp -> stringResource(R.string.update_failed_check_http, failure.code.toString())
    AppUpdateManager.Failure.NoCompatibleApk -> stringResource(R.string.update_no_compatible_apk)
    AppUpdateManager.Failure.InvalidReleaseResponse -> stringResource(R.string.update_invalid_release_response)
    AppUpdateManager.Failure.CheckNetwork -> stringResource(R.string.update_failed_check)
    is AppUpdateManager.Failure.DownloadHttp -> stringResource(R.string.update_failed_download_http, failure.code.toString())
    AppUpdateManager.Failure.EmptyDownload -> stringResource(R.string.update_empty_download)
    AppUpdateManager.Failure.DownloadNetwork -> stringResource(R.string.update_failed_download)
    AppUpdateManager.Failure.Install -> stringResource(R.string.update_install_failed)
    AppUpdateManager.Failure.NoInstaller -> stringResource(R.string.ost_update_no_installer)
    is AppUpdateManager.Failure.NotEnoughSpace -> stringResource(
        R.string.update_not_enough_space,
        Formatter.formatShortFileSize(LocalContext.current, failure.requiredBytes),
    )
    AppUpdateManager.Failure.DamagedDownload -> stringResource(R.string.update_damaged_download)
    AppUpdateManager.Failure.DownloadTooLarge -> stringResource(R.string.ost_update_download_too_large)
    is AppUpdateManager.Failure.UnsafeInstall -> when (failure.reason) {
        UnsafeInstallReason.DebugBuild -> stringResource(R.string.ost_update_install_debug_build)
        UnsafeInstallReason.DebuggableBuild -> stringResource(R.string.ost_update_install_debuggable)
        UnsafeInstallReason.IncompatibleSdk -> stringResource(R.string.ost_update_install_incompatible_sdk)
        UnsafeInstallReason.WrongPackage -> stringResource(R.string.ost_update_install_wrong_package)
        UnsafeInstallReason.NotNewer -> stringResource(R.string.ost_update_install_not_newer)
        UnsafeInstallReason.WrongVersionCode -> stringResource(R.string.ost_update_install_wrong_version)
        UnsafeInstallReason.WrongVersionName -> stringResource(R.string.ost_update_install_wrong_version)
        UnsafeInstallReason.SignerMismatch -> stringResource(R.string.ost_update_install_signer_mismatch)
        UnsafeInstallReason.Unverifiable -> stringResource(R.string.ost_update_install_unverifiable)
    }
    // The installer's own wording names the real cause when it gives one; fall back when it doesn't.
    is AppUpdateManager.Failure.InstallRejected -> failure.message
        ?.let { stringResource(R.string.update_install_rejected, it) }
        ?: stringResource(R.string.update_install_failed)
}
