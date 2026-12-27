package kr.kivilab.appbot

import android.app.NotificationManager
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
        if (intent.action == UpdateManager.ACTION_DISMISS_UPDATE) {
            val sessionId = intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1)
            if (sessionId >= 0) runCatching { context.packageManager.packageInstaller.abandonSession(sessionId) }
            UpdateManager.recordError(context, "owner_dismissed_install_notification")
            UpdateManager.markInstallResult(success = false)
            UpdateManager.clearOpenAfterUpdate(context)
            return
        }
        if (UpdateManager.isSuperseded(intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1))) return
        when (val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                @Suppress("DEPRECATION")
                val confirmIntent = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
                if (confirmIntent == null) {
                    UpdateManager.recordError(context, "install confirmation intent was missing")
                    UpdateManager.markInstallResult(success = false)
                    UpdateManager.clearOpenAfterUpdate(context)
                    return
                }
                confirmIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                val sessionId = intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1)
                try {
                    if (intent.getBooleanExtra(UpdateManager.EXTRA_MCP_UPDATE, false)) {
                        check(sessionId >= 0 && UpdateManager.notifyMcpConfirmation(context, confirmIntent, sessionId)) {
                            "owner confirmation notification unavailable"
                        }
                    } else {
                        UpdateManager.rememberConfirmation(sessionId, confirmIntent)
                        context.startActivity(confirmIntent)
                    }
                } catch (e: Exception) {
                    UpdateManager.recordError(context, "could not offer install confirmation: ${e.message}")
                    UpdateManager.markInstallResult(success = false)
                    UpdateManager.clearOpenAfterUpdate(context)
                    if (sessionId >= 0) runCatching { context.packageManager.packageInstaller.abandonSession(sessionId) }
                }
            }
            PackageInstaller.STATUS_SUCCESS -> {
                context.getSystemService(NotificationManager::class.java).cancel(UpdateManager.UPDATE_NOTICE_ID)
                UpdateManager.recordError(context, null)
                UpdateManager.markInstallResult(success = true)
                // The app process may be replaced before this callback arrives.
                // The package-replaced receiver races safely on a one-shot persisted flag.
                AppReplacedReceiver.reopenAfterOwnerUpdate(context)
            }
            else -> {
                context.getSystemService(NotificationManager::class.java).cancel(UpdateManager.UPDATE_NOTICE_ID)
                val msg = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
                UpdateManager.recordError(context, "install failed: status=$status message=$msg")
                UpdateManager.markInstallResult(success = false)
                AiLifecycleHost.aborted(context) // the app keeps running: a later stop must notify again
                UpdateManager.clearOpenAfterUpdate(context)
            }
        }
    }
}
