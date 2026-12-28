package kr.kivilab.appbot

import android.app.Instrumentation
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import java.io.File

/** Real Compose accessibility/PNG proof with synthetic streaming words, not ASR. */
internal class DictationLaneScrollProof(private val instrumentation: Instrumentation) {
    private val app get() = instrumentation.targetContext
    private val automation get() = instrumentation.uiAutomation
    private fun nodes(root: AccessibilityNodeInfo?): Sequence<AccessibilityNodeInfo> = sequence {
        if (root != null && root.refresh()) {
            if (root.isVisibleToUser && root.packageName?.toString() == app.packageName) yield(root)
            for (i in 0 until root.childCount) yieldAll(nodes(root.getChild(i)))
        }
    }
    private fun tag(n: AccessibilityNodeInfo) = n.viewIdResourceName?.substringAfterLast('/')
    private fun current(name: String) = nodes(automation.rootInActiveWindow).singleOrNull { tag(it) == name }
    private fun bounds(n: AccessibilityNodeInfo) = Rect().also(n::getBoundsInScreen)
    private fun await(detail: String, predicate: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 15_000
        while (SystemClock.uptimeMillis() < deadline) {
            if (predicate()) return
            SystemClock.sleep(100)
        }
        error("Streaming lane fixture failed: $detail")
    }
    private fun click(name: String) = await("click $name") {
        current(name)?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true
    }
    private fun lane(name: String) = current("dictation_live_lane_$name")
    private fun tail(name: String) = lane(name)?.stateDescription?.toString()?.endsWith("최신 부분") == true
    private fun earlier(name: String) = lane(name)?.stateDescription?.toString()?.endsWith("이전 부분") == true
    private fun ellipse(name: String) = current("dictation_lane_viewport_$name")?.let { parent ->
        nodes(parent).any { tag(it) == "dictation_left_ellipsis" && it.text?.toString() == "…" }
    } == true
    private fun scroll(name: String, forward: Boolean) {
        val n = requireNotNull(lane(name))
        val action = if (forward) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
        val alt = if (forward) AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_RIGHT.id
            else AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_LEFT.id
        check(n.performAction(action) || n.performAction(alt)) { "Actual lane accessibility scroll failed" }
    }
    private fun until(name: String, forward: Boolean, goal: () -> Boolean) {
        repeat(30) {
            if (goal()) return
            scroll(name, forward)
            SystemClock.sleep(450)
        }
        error("Actual lane did not reach requested end")
    }
    private fun screenshot(output: File, name: String) {
        instrumentation.waitForIdleSync()
        val bitmap = requireNotNull(automation.takeScreenshot())
        try {
            File(output, name).outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        } finally { bitmap.recycle() }
    }
    fun run() {
        val fixture = instrumentation.startActivitySync(Intent().setClassName(
            app, "kr.kivilab.appbot.DebugDictationProgressFixtureActivity")
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK).putExtra("fixture_lane_scroll", true))
        val output = File(app.filesDir, "dictation-multi-source-visual")
        try {
            check(output.isDirectory)
            for ((scale, suffix) in listOf("1.0" to "100", "1.3" to "130")) {
                if (scale == "1.3") click("fixture_lane_large")
                await("short scale $scale") {
                    current("fixture_lane_scale")?.text?.toString() == scale &&
                        current("fixture_lane_revision")?.text?.toString() == "0" &&
                        lane("center")?.text?.toString()?.contains("짧은 CENTER") == true
                }
                instrumentation.waitForIdleSync()
                val row = bounds(requireNotNull(current("fixture_lane_row")))
                val name = bounds(requireNotNull(current("local_dictation_live_speaker_label")))
                val short = listOf("left", "center", "right").associateWith { bounds(requireNotNull(lane(it))) }
                check(name.left == row.left && short.values.all { it.height() > 0 })
                screenshot(output, "15-lane-short-$suffix.png")
                fun geometry() {
                    val now = bounds(requireNotNull(current("fixture_lane_row")))
                    val fixed = requireNotNull(current("local_dictation_live_speaker_label"))
                    check(fixed.text?.toString()?.trim() == "화자 1 :" && bounds(fixed) == name)
                    check(now == row) { "Streaming words changed the row height or width" }
                    for ((id, prior) in short) {
                        val current = bounds(requireNotNull(lane(id)))
                        check(current.height() == prior.height() && current.left >= name.right && current.right <= row.right) {
                            "Lane $id wrapped or escaped the viewport: $prior -> $current"
                        }
                    }
                }
                click("fixture_lane_next")
                await("long lanes at tail") {
                    lane("center")?.text?.toString()?.contains("최신끝1-CENTER") == true &&
                        tail("center") && tail("right") && ellipse("center") && ellipse("right")
                }
                geometry()
                screenshot(output, "16-lane-tail-$suffix.png")
                until("center", false) { earlier("center") && !ellipse("center") }
                check(tail("right") && ellipse("right"))
                click("fixture_lane_next")
                await("manual anchor survives growth") {
                    lane("center")?.text?.toString()?.contains("최신끝2-CENTER") == true &&
                        earlier("center") && !ellipse("center") && tail("right") && ellipse("right")
                }
                geometry()
                screenshot(output, "17-lane-manual-$suffix.png")
                until("center", true) { tail("center") && ellipse("center") }
                geometry()
                screenshot(output, "18-lane-return-$suffix.png")
                instrumentation.sendStatus(0, android.os.Bundle().apply {
                    putString("stream", "\nLANE-DENSITY: scale=$scale row=$row fixed=$name one-line=$short\n")
                })
            }
        } catch (failure: Throwable) {
            if (current("fixture_lane_scroll") != null) runCatching { screenshot(output, "failure-lane-scroll.png") }
            throw failure
        } finally {
            instrumentation.runOnMainSync { fixture.finish() }
        }
    }
}
