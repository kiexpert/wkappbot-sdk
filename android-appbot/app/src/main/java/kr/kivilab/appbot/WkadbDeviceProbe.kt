@file:Suppress("DEPRECATION")
package kr.kivilab.appbot

import android.content.Context
import android.content.pm.PackageManager

/**
 * Thin Android side of [WkadbShizukuProbe]: asks PackageManager only, fail-closed, read-only.
 *
 * Running and permission stay unobserved (null) because the Shizuku binder service is not wired in
 * this build. Callers must not call this while the owner switch is off (default OFF: nothing probed).
 */
internal object WkadbDeviceProbe {
    /**
     * Shizuku install state: true when the package is present, false when PackageManager says it is
     * not installed, null (treated as not installed by [WkadbShizukuProbe.facts]) for any other
     * PackageManager failure.
     */
    fun signals(ctx: Context): WkadbShizukuProbe.Signals {
        val installed: Boolean? = try {
            ctx.packageManager.getPackageInfo(WkadbShizukuProbe.PACKAGE, 0)
            true
        } catch (e: PackageManager.NameNotFoundException) {
            false
        } catch (e: RuntimeException) {
            null
        }
        return WkadbShizukuProbe.Signals(installed = installed, detection = WkadbShizukuProbe.DETECTION_PACKAGE_MANAGER)
    }
}
