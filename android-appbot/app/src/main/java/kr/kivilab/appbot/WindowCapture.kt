package kr.kivilab.appbot

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.graphics.Bitmap
import android.os.Build
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** The Android side of [WindowCapturePolicy]: the owner's switch, the window check and takeScreenshotOfWindow. */
internal object WindowCapture {
    private const val PREFS = "appbot_window_capture"
    private const val ENABLED = "enabled"
    val activity = ToolActivity { SystemClock.elapsedRealtime() }

    fun enabled(ctx: Context): Boolean = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(ENABLED, false)

    /** Called only from the app's own settings screen, never from a tool. False = not changed (an MCP call just ran). */
    fun setEnabledByOwner(ctx: Context, on: Boolean): Boolean {
        if (on && !activity.ownerMayEnable()) return false
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(ENABLED, on).apply()
        return true
    }

    class Result(val bitmap: Bitmap?, val packageName: String?, val displayId: Int, val refusal: WindowCapturePolicy.Refusal?)

    private fun refused(code: String, message: String) = Result(null, null, 0, WindowCapturePolicy.Refusal(code, message))
    private fun refused(r: WindowCapturePolicy.Refusal) = Result(null, null, 0, r)

    private class Checked(val packageName: String, val displayId: Int)

    /** The window as it is now: captureable ([Checked]) or why not. */
    @android.annotation.TargetApi(34)
    private fun check(svc: AppBotA11yService, windowId: Int): Pair<Checked?, WindowCapturePolicy.Refusal?> {
        val w = svc.allWindows().firstOrNull { it.id == windowId }
            ?: return null to WindowCapturePolicy.Refusal("no_window", "No window with that windowId.")
        val root = w.root?.takeIf { it.windowId == windowId }
        val pkg = root?.packageName?.toString()
        val scan = root?.let {
            WindowCapturePolicy.scan<AccessibilityNodeInfo>(it,
                { n -> n.isPassword || n.isAccessibilityDataSensitive }, { n -> n.childCount }, { n, i -> n.getChild(i) })
        }
        val refusal = WindowCapturePolicy.window(w.type == AccessibilityWindowInfo.TYPE_APPLICATION, pkg, svc.packageName, scan)
        return if (refusal != null || pkg == null) null to refusal else Checked(pkg, svc.displayOf(w)) to null
    }

    /** One window's own pixels. Consent and the window are checked before and again after Android returns the image. */
    fun capture(svc: AppBotA11yService, windowId: Int?, mode: WindowCapturePolicy.Mode): Result {
        WindowCapturePolicy.preflight(mode, windowId != null, Build.VERSION.SDK_INT, enabled(svc))?.let { return refused(it) }
        if (Build.VERSION.SDK_INT < 34 || windowId == null) return refused("unsupported", "windowOnly needs Android 14.")
        val (before, why) = check(svc, windowId)
        if (before == null) return refused(why ?: WindowCapturePolicy.failure(5))
        return shoot(svc, windowId, before)
    }

    @android.annotation.TargetApi(34)
    private fun shoot(svc: AppBotA11yService, windowId: Int, before: Checked): Result {
        val latch = CountDownLatch(1)
        val shot = arrayOfNulls<Bitmap>(1)
        val failure = intArrayOf(-1)
        val executor = Executors.newSingleThreadExecutor()
        try {
            svc.takeScreenshotOfWindow(windowId, executor, object : AccessibilityService.TakeScreenshotCallback {
                override fun onSuccess(result: AccessibilityService.ScreenshotResult) {
                    try {
                        val hb = result.hardwareBuffer
                        val hw = Bitmap.wrapHardwareBuffer(hb, result.colorSpace)
                        shot[0] = hw?.copy(Bitmap.Config.ARGB_8888, false)
                        hw?.recycle()
                        hb.close()
                    } catch (_: Exception) { shot[0] = null }
                    latch.countDown()
                }
                override fun onFailure(errorCode: Int) { failure[0] = errorCode; latch.countDown() }
            })
            if (!latch.await(6, TimeUnit.SECONDS)) return refused("timeout", "Android did not return a screenshot within 6 s.")
        } finally {
            executor.shutdown()
        }
        val bitmap = shot[0] ?: return refused(WindowCapturePolicy.failure(failure[0]))
        val (after, why) = check(svc, windowId)
        if (!enabled(svc) || after == null || after.packageName != before.packageName) {
            bitmap.recycle()
            return refused(why ?: WindowCapturePolicy.Refusal("target_changed", "The window or the owner's permission changed during the capture."))
        }
        return Result(bitmap, after.packageName, after.displayId, null)
    }
}
