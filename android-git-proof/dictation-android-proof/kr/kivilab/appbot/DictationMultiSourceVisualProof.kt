package kr.kivilab.appbot

import android.app.Instrumentation
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import java.io.File

/** Real emulator accessibility + UiAutomation screenshot proof of the synthetic Compose fixture. */
internal class DictationMultiSourceVisualProof(private val instrumentation: Instrumentation) {
    private val app get() = instrumentation.targetContext
    private val automation get() = instrumentation.uiAutomation
    private fun nodes(root: AccessibilityNodeInfo?): Sequence<AccessibilityNodeInfo> = sequence {
        if (root != null) {
            yield(root)
            for (i in 0 until root.childCount) yieldAll(nodes(root.getChild(i)))
        }
    }
    private fun ownedVisible(root: AccessibilityNodeInfo?) = nodes(root).filter {
        it.packageName?.toString() == app.packageName && it.isVisibleToUser
    }.toList()
    private fun tag(node: AccessibilityNodeInfo) = node.viewIdResourceName?.substringAfterLast('/')
    private fun bounds(node: AccessibilityNodeInfo) = Rect().also(node::getBoundsInScreen)

    private data class ExpectedRow(val label: String, val text: String)
    private fun awaitRowSnapshot(expected: Map<String, ExpectedRow>) {
        val deadline = SystemClock.uptimeMillis() + 15_000
        while (SystemClock.uptimeMillis() < deadline) {
            val root = automation.rootInActiveWindow
            val visible = ownedVisible(root)
            // Each outer wrapper preserves fixture source identity while the actual row
            // independently exposes the production preview/progress semantics.
            val rows = visible.filter { tag(it)?.startsWith("fixture_multi_row_") == true }
            val ids = rows.map { tag(it)!!.removePrefix("fixture_multi_row_") }
            if (ids.size == expected.size && ids.toSet() == expected.keys) {
                val matches = rows.all { row ->
                    val expectation = expected.getValue(tag(row)!!.removePrefix("fixture_multi_row_"))
                    val children = ownedVisible(row)
                    val labels = children.filter { tag(it) == "local_dictation_live_speaker_label" }
                    labels.size == 1 && labels.single().text?.toString()?.trim() == expectation.label &&
                        children.any { it.text?.toString()?.trim() == expectation.text } &&
                        bounds(labels.single()).left == bounds(row).left && bounds(row).height() > 0
                }
                if (matches) {
                    val rowBounds = rows.map(::bounds).sortedBy { it.top }
                    check(rowBounds.zipWithNext().all { (a, b) -> a.bottom <= b.top }) {
                        "Simultaneous source rows overlap"
                    }
                    return
                }
            }
            SystemClock.sleep(100)
        }
        error("Expected three independent live rows, their exact current texts and fixed labels")
    }

    private fun screenshot(file: File) {
        instrumentation.waitForIdleSync()
        val bitmap = requireNotNull(automation.takeScreenshot())
        try {
            check(bitmap.width > 0 && bitmap.height > 0)
            file.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            check(file.length() > 0)
        } finally { bitmap.recycle() }
    }

    private fun next() {
        val deadline = SystemClock.uptimeMillis() + 15_000
        while (SystemClock.uptimeMillis() < deadline) {
            val next = ownedVisible(automation.rootInActiveWindow).firstOrNull {
                tag(it) == "fixture_multi_next"
            }
            if (next != null && next.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return
            SystemClock.sleep(100)
        }
        error("Cannot advance synthetic provider revision")
    }

    fun run() {
        val fixture = instrumentation.startActivitySync(Intent().setClassName(
            app, "kr.kivilab.appbot.DebugDictationProgressFixtureActivity")
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK).putExtra("fixture_multi_source", true))
        try {
            val output = File(app.filesDir, "dictation-multi-source-visual").apply {
                check(!exists()); check(mkdir())
            }
            awaitRowSnapshot(mapOf("fixture-a" to ExpectedRow("화자 1 :", "첫째 준비 =Ag"),
                "fixture-d" to ExpectedRow("화자 2 :", "셋째 확인 =EQ"),
                "unassigned" to ExpectedRow("미확정 음향 :", "=AQ")))
            screenshot(File(output, "01-unassigned.png"))
            next()
            awaitRowSnapshot(mapOf("fixture-a" to ExpectedRow("화자 1 :", "첫째 준비 완료 =Aw"),
                "fixture-d" to ExpectedRow("화자 2 :", "셋째 장치 점검 =Eg"),
                "fixture-b" to ExpectedRow("화자 3? :", "둘째 연결 중 =Ag")))
            screenshot(File(output, "02-provisional.png"))
            next()
            awaitRowSnapshot(mapOf("fixture-a" to ExpectedRow("화자 1 :", "첫째 전송 시작 =BA"),
                "fixture-d" to ExpectedRow("화자 2 :", "셋째 점검 완료 =Ew"),
                "fixture-c" to ExpectedRow("화자 3 :", "둘째 연결 완료 =FA")))
            screenshot(File(output, "03-reassigned.png"))
        } finally {
            instrumentation.runOnMainSync { fixture.finish() }
        }
    }
}
