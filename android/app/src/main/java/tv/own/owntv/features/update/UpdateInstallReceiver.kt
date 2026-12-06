package tv.own.owntv.features.update

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import org.koin.core.context.GlobalContext

/** The one action our app-private install-result receiver accepts. */
internal fun updateInstallStatusAction(packageName: String): String =
    "$packageName.features.update.INSTALL_STATUS"

/**
 * Receives the PackageInstaller result for our own committed session. It is declared
 * `android:exported="false"` in the manifest and the commit callback names it explicitly, so no
 * other app can deliver a result here. [AppUpdateManager.onInstallResult] additionally requires the
 * broadcast to carry the exact session ID this process committed.
 */
class UpdateInstallReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != updateInstallStatusAction(context.packageName)) return
        GlobalContext.getOrNull()
            ?.getOrNull<AppUpdateManager>()
            ?.onInstallResult(intent)
    }
}
