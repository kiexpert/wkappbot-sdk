package kr.kivilab.appbot

import android.Manifest
import android.accessibilityservice.AccessibilityServiceInfo
import android.app.Activity
import android.app.Instrumentation
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle

/** Independent instrument entry; never executes archive/capture paths. */
class DictationMultiSourceVisualInstrumentation : Instrumentation() {
    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        start()
    }
    override fun onStart() {
        val result = Bundle()
        try {
            val app = targetContext
            check(app.packageName == "kr.kivilab.appbot.debug")
            check(app.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0)
            check(Build.HARDWARE in listOf("ranchu", "goldfish"))
            check(app.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)
            val automation = uiAutomation
            val info = automation.serviceInfo
            info.flags = info.flags or AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or
                AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS
            automation.serviceInfo = info
            check(automation.serviceInfo.flags and AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS != 0)
            DictationMultiSourceVisualProof(this).apply {
                run()
                runTimedReplay()
                runFollowAndCancel()
                runDensity()
            }
            DictationLaneScrollProof(this).run()
            result.putString("stream", "\nPASS: three simultaneous synthetic speaker revisions and screenshot proof\nPASS: horizontal reading anchor and pending preparation cancellation proof\nPASS: same-width compact Guide density and accessible stop proof\nPASS: actual streaming lane one-line tail and reading anchor proof\n")
            finish(Activity.RESULT_OK, result)
        } catch (failure: Throwable) {
            result.putString("stream", "\nFAIL: synthetic multi-source proof: ${failure.stackTraceToString()}\n")
            finish(Activity.RESULT_CANCELED, result)
        }
    }
}
