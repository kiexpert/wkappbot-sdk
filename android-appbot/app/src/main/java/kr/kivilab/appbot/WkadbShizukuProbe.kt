package kr.kivilab.appbot

/**
 * Shizuku facts for `wkadb_status`, normalized fail-closed into [WkadbPolicy.ShizukuFacts].
 *
 * No Shizuku binder service is wired in this build. The Android probe ([WkadbDeviceProbe]) asks
 * PackageManager only whether the Shizuku app is installed; it never requests a permission, binds a
 * service or starts anything. So:
 *  - installed: observed (true / false / unknown);
 *  - running, permissionGranted: not observable yet, so they stay false (never claimed) and the
 *    status carries [Signals.detection] saying what was actually checked;
 *  - a contradicting answer (running or permission without installed, permission without running) is
 *    dropped instead of trusted.
 *
 * Pure Kotlin/JVM (no Android imports): the normalization is unit-tested on the JVM.
 */
internal object WkadbShizukuProbe {
    /** Shizuku's application id: the app that hosts the privileged shell service. */
    const val PACKAGE = "moe.shizuku.privileged.api"

    /** Stable strings written to `wkadb_status.shizuku.detection`. */
    const val DETECTION_NONE = "none"
    const val DETECTION_PACKAGE_MANAGER = "package_manager"

    /** Raw probe answers; null means "not observed" and is never treated as true. */
    data class Signals(
        val installed: Boolean? = null,
        val running: Boolean? = null,
        val permissionGranted: Boolean? = null,
        val detection: String = DETECTION_NONE,
    )

    /** Fail-closed normalization: a dependent fact counts only when the fact it rests on is true. */
    fun facts(signals: Signals): WkadbPolicy.ShizukuFacts {
        val installed = signals.installed == true
        val running = installed && signals.running == true
        val granted = running && signals.permissionGranted == true
        return WkadbPolicy.ShizukuFacts(installed = installed, running = running, permissionGranted = granted)
    }
}
