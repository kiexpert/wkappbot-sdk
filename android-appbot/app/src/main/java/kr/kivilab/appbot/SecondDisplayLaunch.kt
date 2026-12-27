package kr.kivilab.appbot

import android.app.ActivityManager
import android.app.ActivityOptions
import android.app.KeyguardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.display.DisplayManager
import android.os.Build
import android.view.accessibility.AccessibilityWindowInfo
import org.json.JSONObject

/**
 * app_launch with a displayId: opens a covered app on an EMPTY second display so it has a live window again. Android
 * allows this only on a display the system owns (DeX, external monitor); it refuses every display this app could create
 * itself (measured, API 34 and 36). Nothing on screen is moved: an app that already has a window, and a display that
 * shows another app, are refused. Android may move the keyboard focus to that display.
 */
internal object SecondDisplayLaunch {
    private const val ATTEMPTS = 20

    fun run(svc: AppBotA11yService, pkg: String, intent: Intent, displayId: Int): String {
        if (Build.VERSION.SDK_INT < 30) return refused("unsupported", "a second display needs Android 11 or newer")
        if (svc.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked != false)
            return refused("device_locked", "the phone is locked")
        if (displayId < 0 || svc.getSystemService(DisplayManager::class.java)?.getDisplay(displayId) == null)
            return refused("no_such_display", "no display has that id (see a11y_windows displayIds)")
        svc.allWindows().firstOrNull { it.root?.packageName?.toString() == pkg }?.let {
            return JSONObject(refused("already_visible", "the app has a window now; it was not moved. Read it with a11y_tree"))
                .put("displayId", svc.displayOf(it)).toString()
        }
        val homes = homePackages(svc.packageManager)
        val busy = svc.windowsOfDisplay(displayId).any {
            it.type == AccessibilityWindowInfo.TYPE_APPLICATION && it.root?.packageName?.toString().let { p -> p == null || p !in homes }
        }
        if (busy) return refused("display_busy", "that display shows another app; nothing was opened over it")
        val am = svc.getSystemService(ActivityManager::class.java)
        if (am?.isActivityStartAllowedOnDisplay(svc, displayId, intent) != true)
            return refused("display_refused", "Android does not let this app start that activity on display $displayId")
        try {
            svc.startActivity(intent, ActivityOptions.makeBasic().setLaunchDisplayId(displayId).toBundle())
        } catch (e: SecurityException) {
            return refused("display_refused", e.message.orEmpty())
        } catch (_: Exception) {
            return refused("launch_rejected", "Android rejected the launcher request")
        }
        repeat(ATTEMPTS) {
            val window = svc.windowsOfDisplay(displayId).firstOrNull { it.root?.packageName?.toString() == pkg }
            if (window != null) return JSONObject().put("ok", true).put("package", pkg).put("displayId", displayId)
                .put("windowId", window.id).put("obtained", CoveredTrees.obtained(svc, window.id)).toString()
            Thread.sleep(250)
        }
        return refused("launch_unconfirmed", "the request was sent; no window of the app appeared on that display", requested = true)
    }

    private fun homePackages(pm: PackageManager): Set<String> =
        listOf(Intent.CATEGORY_HOME, Intent.CATEGORY_SECONDARY_HOME).flatMap { category ->
            pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(category), PackageManager.MATCH_ALL)
        }.mapTo(HashSet()) { it.activityInfo.packageName }

    private fun refused(code: String, detail: String, requested: Boolean = false): String =
        JSONObject().put("ok", false).put("error", code).put("detail", detail).put("launchRequested", requested).toString()
}
