package kr.kivilab.appbot

import android.accessibilityservice.AccessibilityService
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.Build
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** The Android side of [WindowCapturePolicy]: the owner's switch, the window check and takeScreenshotOfWindow. */
internal object WindowCapture {
    private const val PREFS = "appbot_window_capture"
    private const val ENABLED = "enabled"
    private const val GENERATION = "generation"
    val activity = ToolActivity { SystemClock.elapsedRealtime() }

    private fun grant(ctx: Context): OwnerGrant {
        val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return OwnerGrant(object : GrantStore {
            override val enabled: Boolean get() = prefs.getBoolean(ENABLED, false)
            override val generation: Long get() = prefs.getLong(GENERATION, 0L)
            override fun write(enabled: Boolean, generation: Long) =
                prefs.edit().putBoolean(ENABLED, enabled).putLong(GENERATION, generation).apply()
        })
    }

    fun enabled(ctx: Context): Boolean = grant(ctx).enabled

    /** Taken when the lock screen is asked for; its answer counts only while this has not moved. */
    fun generation(ctx: Context): Long = grant(ctx).generation

    private fun deviceSecure(ctx: Context): Boolean = ctx.getSystemService(KeyguardManager::class.java)?.isDeviceSecure == true

    /** Turning off is free. */
    fun disable(ctx: Context) = grant(ctx).disable()

    /** Why the lock screen is not even shown, or null. */
    fun enableBlocked(ctx: Context): WindowCapturePolicy.Refusal? =
        WindowCapturePolicy.enable(deviceSecure(ctx), true, activity.ownerMayEnable())

    /** The phone's own PIN / pattern / password / biometric screen; null when no lock is set. */
    @Suppress("DEPRECATION")
    fun ownerLockIntent(ctx: Context): Intent? = ctx.getSystemService(KeyguardManager::class.java)
        ?.createConfirmDeviceCredentialIntent("MCP 창 캡처 허용", "휴대폰 주인인지 확인합니다.")

    /**
     * The only way the switch turns on: the result of [ownerLockIntent], handed over by the app's own settings screen.
     * No tool, intent, extra or debug hook calls this. Null = now on.
     */
    fun enableAfterOwnerLock(ctx: Context, askedAt: Long?, confirmed: Boolean): WindowCapturePolicy.Refusal? =
        grant(ctx).enable(askedAt, deviceSecure(ctx), confirmed, activity.ownerMayEnable())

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
        val grantedAt = generation(svc) // read before the switch, so an off-and-on in between is seen
        WindowCapturePolicy.preflight(mode, windowId != null, Build.VERSION.SDK_INT, enabled(svc))?.let { return refused(it) }
        if (Build.VERSION.SDK_INT < 34 || windowId == null) return refused("unsupported", "windowOnly needs Android 14.")
        val (before, why) = check(svc, windowId)
        if (before == null) return refused(why ?: WindowCapturePolicy.failure(5))
        return shoot(svc, windowId, before, grantedAt)
    }

    /** Never shut down: a callback that arrives after the timeout must still run, to release its buffer. */
    private val callbacks = Executors.newSingleThreadExecutor { r -> Thread(r, "window-capture").apply { isDaemon = true } }

    @android.annotation.TargetApi(34)
    private fun shoot(svc: AppBotA11yService, windowId: Int, before: Checked, grantedAt: Long): Result {
        val latch = CountDownLatch(1)
        val shot = LateResult<Bitmap> { it.recycle() }
        val failure = AtomicInteger(-1)
        svc.takeScreenshotOfWindow(windowId, callbacks, object : AccessibilityService.TakeScreenshotCallback {
            override fun onSuccess(result: AccessibilityService.ScreenshotResult) {
                val hb = result.hardwareBuffer
                try {
                    val hw = Bitmap.wrapHardwareBuffer(hb, result.colorSpace)
                    try { hw?.copy(Bitmap.Config.ARGB_8888, false)?.let { shot.offer(it) } } finally { hw?.recycle() }
                } catch (_: Exception) { // no image: reported below as a failed screenshot
                } finally {
                    hb.close()
                    latch.countDown()
                }
            }
            override fun onFailure(errorCode: Int) { failure.set(errorCode); latch.countDown() }
        })
        val (answered, bitmap) = try {
            shot.receive { latch.await(6, TimeUnit.SECONDS) }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            return refused("cancelled", "The capture was cancelled.")
        }
        if (!answered) return refused("timeout", "Android did not return a screenshot within 6 s.")
        if (bitmap == null) return refused(WindowCapturePolicy.failure(failure.get()))
        val (after, why) = check(svc, windowId)
        val refusal = if (after == null) why ?: WindowCapturePolicy.failure(5) else
            WindowCapturePolicy.after(enabled(svc), generation(svc) == grantedAt, before.packageName, before.displayId, after.packageName, after.displayId)
        if (refusal != null || after == null) {
            bitmap.recycle()
            return refused(refusal ?: WindowCapturePolicy.failure(5))
        }
        return Result(bitmap, after.packageName, after.displayId, null)
    }
}
