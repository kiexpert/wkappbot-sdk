package kr.kivilab.appbot

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller

/**
 * Target of the PendingIntent passed to PackageInstaller.Session.commit() in UpdateManager.
 * STATUS_PENDING_USER_ACTION carries the system's own install-confirmation Intent, which this
 * must forward via startActivity -- that confirmation, and the tap on it, are the device owner's;
 * this receiver never approves anything on its own.
 */
class UpdateInstallReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                @Suppress("DEPRECATION")
                val confirmIntent = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
                if (confirmIntent == null) {
                    UpdateManager.recordError(context, "install confirmation intent was missing")
                    return
                }
                confirmIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                try {
                    context.startActivity(confirmIntent)
                } catch (e: Exception) {
                    UpdateManager.recordError(context, "could not launch install confirmation: ${e.message}")
                }
            }
            PackageInstaller.STATUS_SUCCESS -> {
                UpdateManager.recordError(context, null)
                UpdateManager.markInstallResult(success = true)
                // The app process may be replaced before this callback arrives.
                // The package-replaced receiver races safely on a one-shot persisted flag.
                AppReplacedReceiver.reopenAfterOwnerUpdate(context)
            }
            else -> {
                val msg = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
                UpdateManager.recordError(context, "install failed: status=$status message=$msg")
                UpdateManager.markInstallResult(success = false)
                UpdateManager.clearOpenAfterUpdate(context)
            }
        }
    }
}
