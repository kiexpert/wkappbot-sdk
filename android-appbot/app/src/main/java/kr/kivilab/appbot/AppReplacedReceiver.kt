package kr.kivilab.appbot

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build

/**
 * The package installer kills our process on a same-signer update.
 * Restore the owner's explicit fixed-bridge choice, never an implicit remote grant.
 *
 * Android 10+ can block background activity launches. Reopening the UI is best effort;
 * the system notification is the owner-controlled fallback when launch is blocked.
 */
class AppReplacedReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return

        if (DeviceBridge.ownerEnabled(context)) {
            try {
                context.startForegroundService(Intent(context, McpServer::class.java))
            } catch (e: RuntimeException) {
                UpdateManager.recordError(context, "Could not restart MCP service after update: ${e.javaClass.simpleName}")
            }
        }

        reopenAfterOwnerUpdate(context)
    }

    companion object {
        private const val UPDATE_CHANNEL_ID = "appbot_updated"
        private const val UPDATE_NOTIFICATION_ID = 8766

        /** May also be called by the installer success callback, whichever arrives first. */
        fun reopenAfterOwnerUpdate(context: Context) {
            if (!UpdateManager.consumeOpenAfterUpdate(context)) return
            val open = Intent(context, MainActivity::class.java).addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            )
            // A direct open is permitted only on platforms where the package installer provides
            // a suitable background activity launch exemption. Never circumvent system policy.
            try { context.startActivity(open) } catch (_: RuntimeException) { }
            notifyTapToOpen(context, open)
        }

        private fun notifyTapToOpen(context: Context, open: Intent) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) return

            val nm = context.getSystemService(NotificationManager::class.java) ?: return
            nm.createNotificationChannel(NotificationChannel(
                UPDATE_CHANNEL_ID, "WKAppBot updates", NotificationManager.IMPORTANCE_DEFAULT
            ))
            val pending = PendingIntent.getActivity(
                context, 0, open,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val notification = Notification.Builder(context, UPDATE_CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_menu_view)
                .setContentTitle("WKAppBot 업데이트 완료")
                .setContentText("앱을 열려면 누르세요")
                .setContentIntent(pending)
                .setAutoCancel(true)
                .build()
            try { nm.notify(UPDATE_NOTIFICATION_ID, notification) }
            catch (_: SecurityException) { }
        }
    }
}
