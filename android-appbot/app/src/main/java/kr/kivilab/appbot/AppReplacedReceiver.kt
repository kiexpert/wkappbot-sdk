package kr.kivilab.appbot

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * The package installer kills our process on a same-signer update.
 * Restore the owner's explicit fixed-bridge choice, never an implicit remote grant.
 *
 * Android 10+ blocks background activity starts except for exempt apps. AppBot qualifies through
 * (a) the SYSTEM_ALERT_WINDOW grant (the Eye overlay's), which allows the direct start below, and
 * (b) its system-bound AccessibilityService: the system rebinds it after the update and
 * onServiceConnected finishes the launch if (a) did not. No notification is ever posted; if both are
 * refused the app simply stays in Recents. A brand-new first install cannot self-launch (a never-opened
 * app is in the stopped state and gets no broadcast): the installer's Open button is the road there.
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
        private const val TAG = "AppBotRelaunch"
        private const val KEY_RELAUNCH_PENDING = "relaunch_pending"

        /** May also be called by the installer success callback, whichever arrives first. */
        fun reopenAfterOwnerUpdate(context: Context) {
            if (!UpdateManager.consumeOpenAfterUpdate(context)) return
            context.getSharedPreferences(McpServer.PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_RELAUNCH_PENDING, true).commit()
            val ok = startMain(context)
            android.util.Log.i(TAG, "relaunch: direct start from receiver ${if (ok) "issued" else "refused"}; a11y rebind finishes it if MainActivity does not resume")
        }

        /** AppBotA11yService.onServiceConnected: if the direct start did not bring MainActivity up, start it now (once per update). */
        fun finishRelaunchFromA11y(context: Context) {
            val p = context.getSharedPreferences(McpServer.PREFS, Context.MODE_PRIVATE)
            if (!p.getBoolean(KEY_RELAUNCH_PENDING, false)) return
            p.edit().remove(KEY_RELAUNCH_PENDING).commit()
            val ok = startMain(context)
            android.util.Log.i(TAG, "relaunch: a11y onServiceConnected start ${if (ok) "issued" else "refused"}")
        }

        /** MainActivity.onResume: the app is in front, nothing left to do. */
        fun clearRelaunchPending(context: Context) {
            context.getSharedPreferences(McpServer.PREFS, Context.MODE_PRIVATE).edit().remove(KEY_RELAUNCH_PENDING).apply()
        }

        private fun startMain(context: Context): Boolean = try {
            context.startActivity(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP))
            true
        } catch (e: RuntimeException) { false }
    }
}
