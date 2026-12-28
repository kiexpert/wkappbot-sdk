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
        private const val A11Y_GRACE_MS = 3000L
        private const val DEBUG_PREFS = "appbot_debug"
        private const val KEY_DEBUG_REFUSE_DIRECT_START = "refuse_direct_start"

        /** May also be called by the installer success callback, whichever arrives first. */
        fun reopenAfterOwnerUpdate(context: Context) {
            if (!UpdateManager.consumeOpenAfterUpdate(context)) return
            context.getSharedPreferences(McpServer.PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_RELAUNCH_PENDING, true).commit()
            // Debug builds only (CI): act as if the OS refused the direct start, so the accessibility-rebind road is
            // exercised for real even on an emulator that lets the direct start through. Own prefs file: the app
            // never rewrites it from memory, so it survives the install that kills the process.
            val refuseForTest = DeviceChecks.isDebugBuild(context) &&
                context.getSharedPreferences(DEBUG_PREFS, Context.MODE_PRIVATE).getBoolean(KEY_DEBUG_REFUSE_DIRECT_START, false)
            val ok = if (refuseForTest) false else startMain(context)
            android.util.Log.i(TAG, "relaunch: start ${if (ok) "issued" else "refused"} from receiver; the a11y rebind starts it only if MainActivity is still not up after ${A11Y_GRACE_MS} ms")
        }

        /**
         * AppBotA11yService.onServiceConnected: the system rebinds the service right after the update, usually in the same
         * instant as the receiver's start. Wait a short grace period and start MainActivity only if it still has not
         * resumed (MainActivity.onResume clears the flag), so a working direct start is never followed by a second one.
         */
        fun finishRelaunchFromA11y(context: Context) {
            val appCtx = context.applicationContext
            val p = appCtx.getSharedPreferences(McpServer.PREFS, Context.MODE_PRIVATE)
            if (!p.getBoolean(KEY_RELAUNCH_PENDING, false)) return
            android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                val prefs = appCtx.getSharedPreferences(McpServer.PREFS, Context.MODE_PRIVATE)
                if (!prefs.getBoolean(KEY_RELAUNCH_PENDING, false)) {
                    android.util.Log.i(TAG, "relaunch: a11y rebind found MainActivity already up, no second start")
                    return@postDelayed
                }
                prefs.edit().remove(KEY_RELAUNCH_PENDING).commit()
                val ok = startMain(appCtx)
                android.util.Log.i(TAG, "relaunch: start ${if (ok) "issued" else "refused"} from a11y rebind (direct start did not bring MainActivity up)")
            }, A11Y_GRACE_MS)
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
