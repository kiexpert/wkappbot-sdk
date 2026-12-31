package kr.kivilab.appbot

import android.app.AppOpsManager
import android.content.ComponentName
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import android.os.PowerManager
import android.os.Process
import android.provider.Settings

/**
 * Shared, pure device-state checks. Used by both MainActivity's setup checklist (a UI a human
 * reads) and McpServer's /health route (a JSON a model or the spokesman reads) so the two never
 * disagree about what "done" means for the same gate.
 */
object DeviceChecks {

    fun isAccessibilityServiceEnabled(ctx: Context): Boolean {
        val want = ComponentName(ctx, AppBotA11yService::class.java).flattenToString()
        val enabled = Settings.Secure.getString(ctx.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
            ?: return false
        return enabled.split(':').any { it.equals(want, ignoreCase = true) }
    }

    fun isIgnoringBatteryOptimizations(ctx: Context): Boolean {
        val pm = ctx.getSystemService(Context.POWER_SERVICE) as PowerManager
        return pm.isIgnoringBatteryOptimizations(ctx.packageName)
    }

    fun hasNotificationPermission(ctx: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return true
        return ctx.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
    }

    /** Whether this app may draw over other apps (the browser lens and eye overlay). Read-only. */
    fun canDrawOverlays(ctx: Context): Boolean = runCatching { Settings.canDrawOverlays(ctx) }.getOrDefault(false)

    /** The Shizuku package whose installation the precheck reports (installed or not only; no service state). */
    const val SHIZUKU_PACKAGE = "moe.shizuku.privileged.api"

    /** Whether the Shizuku app is installed: a package lookup only (the manifest queries this exact package). */
    fun isShizukuInstalled(ctx: Context): Boolean = runCatching {
        ctx.packageManager.getPackageInfo(SHIZUKU_PACKAGE, 0); true
    }.getOrDefault(false)

    /** True for a debug build (AGP sets this manifest flag); never a Play Store signing fact. */
    fun isDebugBuild(ctx: Context): Boolean =
        (ctx.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0

    /** Needed for UpdateManager's PackageInstaller session to actually offer an install. */
    // The Google Play build declares no REQUEST_INSTALL_PACKAGES, and canRequestPackageInstalls() throws SecurityException without it (found by the emulator-play proof). The Play build never installs packages, so the "install unknown apps" gate counts as satisfied there and its settings screen is never opened.
    fun canInstallUnknownApps(ctx: Context): Boolean = Distribution.PLAY || runCatching { ctx.packageManager.canRequestPackageInstalls() }.getOrDefault(false)

    /**
     * Android 13+'s Restricted Settings gate has no supported public API to query -- the
     * "android:access_restricted_settings" app-op string is the best available signal (the same
     * best-effort technique used elsewhere in the Android dev community for this exact gap); any
     * failure (OEM difference, a future Android version removing the op) is treated as "still
     * restricted" rather than ever showing a false checkmark in the accessibility wizard.
     */
    fun isRestrictedSettingsLifted(ctx: Context): Boolean = try {
        val appOps = ctx.getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
        val mode = appOps.unsafeCheckOpNoThrow("android:access_restricted_settings", Process.myUid(), ctx.packageName)
        mode == AppOpsManager.MODE_ALLOWED
    } catch (_: Exception) {
        false
    }

    fun appVersionName(ctx: Context): String = try {
        ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: "unknown"
    } catch (_: Exception) {
        "unknown"
    }
}
