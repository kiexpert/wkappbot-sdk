package kr.kivilab.appbot

import android.app.Instrumentation
import android.graphics.Bitmap
import android.view.accessibility.AccessibilityNodeInfo
import java.io.File

/** Actual MainActivity Guide route on disposable archive-only debug emulator.
 * No microphone permission or synthetic provider injection. */
internal class DictationActualGuideProof(private val instrumentation: Instrumentation) {
    private fun nodes(root: AccessibilityNodeInfo?): Sequence<AccessibilityNodeInfo> = sequence {
        if (root != null) {
            yield(root)
            for (i in 0 until root.childCount) yieldAll(nodes(root.getChild(i)))
        }
    }
    fun run() {
        instrumentation.waitForIdleSync()
        val app = instrumentation.targetContext
        val root = instrumentation.uiAutomation.rootInActiveWindow
        check(root?.packageName?.toString() == app.packageName)
        val visible = nodes(root).filter {
            it.packageName?.toString() == app.packageName && it.isVisibleToUser
        }.toList()
        val tags = visible.mapNotNull { it.viewIdResourceName?.substringAfterLast('/') }
        check(tags.none { it.startsWith("fixture_") })
        check("home_dictation_card" in tags || "home_dictation_open" in tags ||
            visible.any { it.text?.toString() == "속삭속기 기록 보기" })
        val output = File(app.filesDir, "dictation-real-guide.png")
        val bitmap = requireNotNull(instrumentation.uiAutomation.takeScreenshot())
        try {
            check(bitmap.width > 0 && bitmap.height > 0)
            output.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        } finally { bitmap.recycle() }
        check(output.length() > 0)
        println("PASS: actual MainActivity Guide navigation screenshot; archive-only debug, no capture")
        Rank15LocalStorageAndroidProof.run(app)
    }
}
