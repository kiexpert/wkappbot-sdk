package kr.kivilab.appbot

import android.content.ComponentName
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import android.os.PowerManager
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

    /** True for a debug build (AGP sets this manifest flag); never a Play Store signing fact. */
    fun isDebugBuild(ctx: Context): Boolean =
        (ctx.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0

    /** Needed for UpdateManager's PackageInstaller session to actually offer an install. */
    fun canInstallUnknownApps(ctx: Context): Boolean = ctx.packageManager.canRequestPackageInstalls()

    fun appVersionName(ctx: Context): String = try {
        ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: "unknown"
    } catch (_: Exception) {
        "unknown"
    }
}
