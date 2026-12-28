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
        // API 34 actual screenshot 4067fa11 displayed revision 2 correctly,
        // but the cached accessibility child retained revision 1 text for one
        // stable keyed row. Refresh each node from the active hierarchy; if it
        // was removed during recomposition, this poll cannot claim it is visible.
        if (root != null && root.refresh()) {
            yield(root)
            for (i in 0 until root.childCount) yieldAll(nodes(root.getChild(i)))
        }
    }
    private fun ownedVisible(root: AccessibilityNodeInfo?) = nodes(root).filter {
        it.packageName?.toString() == app.packageName && it.isVisibleToUser
    }.toList()
    private fun tag(node: AccessibilityNodeInfo) = node.viewIdResourceName?.substringAfterLast('/')
    private fun bounds(node: AccessibilityNodeInfo) = Rect().also(node::getBoundsInScreen)

    /** [said] is a status that the row no longer shows as text but must still say (stateDescription). */
    private data class ExpectedRow(val label: String, val text: String, val said: String? = null)
    private fun awaitRowSnapshot(expected: Map<String, ExpectedRow>) {
        val deadline = SystemClock.uptimeMillis() + 15_000
        while (SystemClock.uptimeMillis() < deadline) {
            val root = automation.rootInActiveWindow
            val visible = ownedVisible(root)
            // Each outer wrapper preserves fixture source identity while the actual row
            // independently exposes the production preview/progress semantics.
            val rows = visible.filter { tag(it)?.startsWith("fixture_multi_row_") == true }
            val ids = rows.map { tag(it)!!.removePrefix("fixture_multi_row_") }
            if (root?.packageName?.toString() == app.packageName &&
                ids.size == expected.size && ids.toSet() == expected.keys &&
                (expected.isNotEmpty() || visible.any { tag(it) == "fixture_multi_archive" })) {
                val matches = rows.all { row ->
                    val expectation = expected.getValue(tag(row)!!.removePrefix("fixture_multi_row_"))
                    val children = ownedVisible(row)
                    val labels = children.filter { tag(it) == "local_dictation_live_speaker_label" }
                    labels.size == 1 && labels.single().text?.toString()?.trim() == expectation.label &&
                        children.any { it.text?.toString()?.trim() == expectation.text } &&
                        (expectation.said == null || children.any { it.stateDescription?.toString()?.contains(expectation.said) == true }) &&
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
        error("Expected live rows and fixed labels: $expected; observed synthetic fixture: ${syntheticRowsDescription()}")
    }

    private fun syntheticRowsDescription(): String {
        val root = automation.rootInActiveWindow
        val visible = ownedVisible(root)
        if (root?.packageName?.toString() != app.packageName ||
            visible.none { tag(it)?.startsWith("fixture_multi_") == true }) return "fixture not visible"
        return visible.filter { tag(it)?.startsWith("fixture_multi_row_") == true }.joinToString(" | ") { row ->
            val children = ownedVisible(row).mapNotNull { node ->
                node.text?.toString()?.let { "${tag(node)}=$it" }
            }
            "${tag(row)} bounds=${bounds(row)} contents=$children"
        }.take(4000)
    }
    private fun failureScreenshot(name: String) {
        val visible = ownedVisible(automation.rootInActiveWindow)
        if (visible.none { tag(it)?.startsWith("fixture_multi_") == true }) return
        val directory = File(app.filesDir, "dictation-multi-source-visual")
        if (directory.isDirectory) runCatching { screenshot(File(directory, name)) }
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

    private fun scrollArchiveWhileLive() {
        fun archiveRows() = ownedVisible(automation.rootInActiveWindow).mapNotNull(::tag)
            .filter { it.startsWith("fixture_archive_row_") }.toSet()
        val initial = archiveRows()
        check(initial.isNotEmpty())
        val list = ownedVisible(automation.rootInActiveWindow).single {
            tag(it) == "fixture_multi_archive"
        }
        check(list.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD))
        val deadline = SystemClock.uptimeMillis() + 15_000
        while (SystemClock.uptimeMillis() < deadline) {
            val current = archiveRows()
            if (current.isNotEmpty() && current != initial) return
            SystemClock.sleep(100)
        }
        error("Archive did not scroll independently of live strip")
    }

    private fun clickFixture(tagName: String) {
        val deadline = SystemClock.uptimeMillis() + 15_000
        while (SystemClock.uptimeMillis() < deadline) {
            val next = ownedVisible(automation.rootInActiveWindow).firstOrNull {
                tag(it) == tagName
            }
            if (next != null && next.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return
            SystemClock.sleep(100)
        }
        error("Cannot activate synthetic fixture $tagName")
    }

    private fun next() = clickFixture("fixture_multi_next")

    fun run() {
        val fixture = instrumentation.startActivitySync(Intent().setClassName(
            app, "kr.kivilab.appbot.DebugDictationProgressFixtureActivity")
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK).putExtra("fixture_multi_source", true))
        try {
            val output = File(app.filesDir, "dictation-multi-source-visual").apply {
                check(!exists()); check(mkdir())
            }
            awaitRowSnapshot(mapOf("fixture-a" to ExpectedRow("언논 1 :", "첫째 준비 (=Ag)"),
                "fixture-d" to ExpectedRow("언논 2 :", "셋째 확인 (=EQ)", "미확정 음향 · 화자 미배정")))
            val guide = ownedVisible(automation.rootInActiveWindow)
            check(guide.any { tag(it) == "home_dictation_card" })
            check(guide.any { tag(it) == "home_dictation_feed" })
            val compactState = guide.single { tag(it) == "dictation_guide_current_state" }
            check(compactState.text?.toString() == "마이크 활성 · 모노(경로 없음) · 처리 중")
            check(compactState.stateDescription?.toString()?.contains("스테레오 연결 경로 정보 없음") == true)
            check(guide.none { tag(it) == "dictation_guide_queue_state" || tag(it) == "dictation_capture_route_status" })
            check(guide.none { it.text?.toString() == "실시간 속기" })
            check(guide.none { it.text?.toString()?.contains("받아쓰기가 밀리고 있어요.") == true })
            check(guide.count { it.text?.toString()?.contains("일부 음성이 빠졌어요.") == true } == 1)
            check(guide.none { it.text?.toString()?.contains("교정중") == true })
            screenshot(File(output, "01-unassigned.png"))
            clickFixture("fixture_full_records")
            awaitRowSnapshot(mapOf("fixture-a" to ExpectedRow("언논 1 :", "첫째 준비 (=Ag)"),
                "fixture-d" to ExpectedRow("언논 2 :", "셋째 확인 (=EQ)", "미확정 음향 · 화자 미배정")))
            next()
            awaitRowSnapshot(mapOf("fixture-a" to ExpectedRow("언논 1 :", "첫째 준비 완료 (=Aw)"),
                "fixture-d" to ExpectedRow("언논 2 :", "셋째 장치 점검 (=Eg)"),
                "fixture-b" to ExpectedRow("언논 3 :", "둘째 연결 중 (=Ag)")))
            scrollArchiveWhileLive()
            awaitRowSnapshot(mapOf("fixture-a" to ExpectedRow("언논 1 :", "첫째 준비 완료 (=Aw)"),
                "fixture-d" to ExpectedRow("언논 2 :", "셋째 장치 점검 (=Eg)"),
                "fixture-b" to ExpectedRow("언논 3 :", "둘째 연결 중 (=Ag)")))
            screenshot(File(output, "02-provisional.png"))
            next()
            awaitRowSnapshot(mapOf("fixture-a" to ExpectedRow("언논 1 :", "첫째 전송 시작 (=BA)"),
                "fixture-d" to ExpectedRow("언논 2 :", "셋째 점검 완료 (=Ew)"),
                "fixture-c" to ExpectedRow("화자 3 :", "둘째 연결 완료 (=FA)")))
            screenshot(File(output, "03-reassigned.png"))
            next()
            // A real active empty provider update keeps its speaker row; ended B is removed.
            awaitRowSnapshot(mapOf("fixture-a" to ExpectedRow("언논 1 :", "(대기 중)…"),
                "fixture-d" to ExpectedRow("언논 2 :", "셋째 점검 완료 (=Ew)")))
            next()
            // Complete revoked snapshot clears every live row, while archive fixture survives.
            awaitRowSnapshot(emptyMap())
        } catch (failure: Throwable) {
            failureScreenshot("failure-manual.png")
            throw failure
        } finally {
            instrumentation.runOnMainSync { fixture.finish() }
        }
    }
    /** Timed independent replay. No input events: assert each individual source revision. */
    fun runTimedReplay() {
        val fixture = instrumentation.startActivitySync(Intent().setClassName(
            app, "kr.kivilab.appbot.DebugDictationProgressFixtureActivity")
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK).putExtra("fixture_multi_replay", true))
        try {
            val output = File(app.filesDir, "dictation-multi-source-visual")
            check(output.isDirectory)
            val a2 = ExpectedRow("화자 1 :", "The morning dream arrived at the center (=Ag)")
            val a4 = ExpectedRow("화자 1 :", "The morning train arrives at the central station. Please keep a ticket ready. (=Aw)")
            val d2 = ExpectedRow("화자 2 :", "The bloomer book is lying beside (=EQ)")
            val d4 = ExpectedRow("화자 2 :", "The bloomer book is lying beside the open window, coated on the table. (=Ew)")
            val d2Unassigned = ExpectedRow("화자 2 :", "The bloomer book is lying beside (=EQ)",
                "미확정 음향 · 화자 미배정")
            val b2 = ExpectedRow("화자 3? :", "Power Engineering Project (=Eg)")
            val b4 = ExpectedRow("화자 3 :", "Our engineering project improves voicing speech the next (=FA)")
            awaitRowSnapshot(mapOf("fixture-a" to a2, "fixture-d" to d2Unassigned))
            screenshot(File(output, "04-replay-initial.png"))
            awaitRowSnapshot(mapOf("fixture-a" to a2, "fixture-d" to d2, "fixture-b" to b2))
            awaitRowSnapshot(mapOf("fixture-a" to a4, "fixture-d" to d2, "fixture-b" to b2))
            // Long live text must show a fixed ellipsis after its fixed label,
            // not an unlabeled clipped string. Screenshot checks latest suffix.
            val rowA = ownedVisible(automation.rootInActiveWindow).single { tag(it) == "fixture_multi_row_fixture-a" }
            val ellipseDeadline = SystemClock.uptimeMillis() + 5_000
            while (SystemClock.uptimeMillis() < ellipseDeadline &&
                ownedVisible(automation.rootInActiveWindow).none { tag(it) == "dictation_left_ellipsis" }) {
                SystemClock.sleep(50)
            }
            check(ownedVisible(automation.rootInActiveWindow).any { tag(it) == "dictation_left_ellipsis" &&
                it.text?.toString() == "…" })
            check(rowA.isVisibleToUser)
            screenshot(File(output, "05-replay-independent.png"))
            awaitRowSnapshot(mapOf("fixture-a" to a4, "fixture-d" to d4, "fixture-b" to b2))
            awaitRowSnapshot(mapOf("fixture-a" to a4, "fixture-d" to d4, "fixture-c" to b4))
            screenshot(File(output, "06-replay-confirmed.png"))
        } catch (failure: Throwable) {
            failureScreenshot("failure-replay.png")
            throw failure
        } finally {
            instrumentation.runOnMainSync { fixture.finish() }
        }
    }

    /** Real scroll interaction and actual production pending control. The
     * model/connection stages are explicit synthetic inputs, not mic startup. */
    fun runFollowAndCancel() {
        val fixture = instrumentation.startActivitySync(Intent().setClassName(
            app, "kr.kivilab.appbot.DebugDictationProgressFixtureActivity")
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK).putExtra("fixture_multi_follow", true))
        try {
            val output = File(app.filesDir, "dictation-multi-source-visual")
            fun current(tagName: String) = ownedVisible(automation.rootInActiveWindow).firstOrNull { tag(it) == tagName }
            fun await(detail: String, predicate: () -> Boolean) {
                val deadline = SystemClock.uptimeMillis() + 15_000
                while (SystemClock.uptimeMillis() < deadline) {
                    if (predicate()) return
                    SystemClock.sleep(100)
                }
                error("Synthetic UX proof failed: $detail")
            }
            fun bodyContains(expected: String) = current("dictation_live_horizontal_body")?.let { node ->
                ownedVisible(node).any { it.text?.toString()?.contains(expected) == true }
            } == true
            fun tail() = current("dictation_live_horizontal_body")?.stateDescription?.toString() == "최신 부분"
            fun earlier() = current("dictation_live_horizontal_body")?.stateDescription?.toString() == "이전 부분"
            fun left() = earlier() && current("dictation_left_ellipsis") == null
            fun scrollStep(forward: Boolean) {
                val node = requireNotNull(current("dictation_live_horizontal_body"))
                val action = if (forward) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
                // Horizontal-specific actions are advertised on some Android builds.
                val alternate = if (forward) AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_RIGHT.id
                    else AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_LEFT.id
                check(node.performAction(action) || node.performAction(alternate)) { "Cannot scroll actual Compose row" }
            }
            fun scrollToEnd(forward: Boolean, goal: () -> Boolean) {
                repeat(30) {
                    if (goal()) return
                    scrollStep(forward)
                    SystemClock.sleep(450)
                }
                error("Actual horizontal scroll did not reach requested end")
            }
            fun assertName() {
                val name = requireNotNull(current("local_dictation_live_speaker_label"))
                check(name.text?.toString()?.trim() == "화자 1 :" && bounds(name).left == bounds(requireNotNull(current("fixture_multi_follow"))).left)
            }
            await("initial actual tail") { tail() && current("dictation_left_ellipsis") != null }
            assertName()
            // A delayed real fixture revision overlaps an accessibility scroll.
            // The host test independently forces the exact single-sample race.
            clickFixture("fixture_follow_overlap")
            scrollStep(false)
            await("overlapping revision keeps earlier position") { bodyContains("최신 끝 1") && earlier() }
            SystemClock.sleep(750)
            check(earlier() && bodyContains("최신 끝 1"))
            screenshot(File(output, "07-overlap-manual.png"))
            scrollToEnd(false, ::left)
            screenshot(File(output, "07-horizontal-manual.png"))
            clickFixture("fixture_follow_next")
            await("new revision delivered without losing manual anchor") {
                bodyContains("최신 끝 2") && left()
            }
            assertName()
            screenshot(File(output, "08-horizontal-anchor-preserved.png"))
            scrollToEnd(true, ::tail)
            clickFixture("fixture_follow_next")
            await("return to tail resumes latest suffix") {
                bodyContains("최신 끝 3") && tail() &&
                    current("dictation_left_ellipsis") != null
            }
            assertName()
            screenshot(File(output, "09-horizontal-follow-resumed.png"))
            for ((stage, button) in listOf("MODELS" to "fixture_prepare_models", "CONNECTION" to "fixture_prepare_connection")) {
                clickFixture(button)
                await("visible cancel during $stage") { current("fixture_prepare_stage")?.text?.toString() == stage &&
                    current("dictation_cancel_preparation")?.isEnabled == true }
                screenshot(File(output, "10-cancel-$stage.png"))
                clickFixture("dictation_cancel_preparation")
                await("cancel returns to idle") { current("fixture_prepare_stage")?.text?.toString() == "IDLE" &&
                    current("dictation_cancel_preparation") == null }
                clickFixture("fixture_prepare_late")
                await("old startup revision refused") { current("fixture_prepare_late_result")?.text?.toString() == "BLOCKED" }
            }
            screenshot(File(output, "11-late-start-blocked.png"))
        } catch (failure: Throwable) {
            failureScreenshot("failure-follow-cancel.png")
            throw failure
        } finally {
            instrumentation.runOnMainSync { fixture.finish() }
        }
    }
    /** Same 360dp and same font scale; inspect actual accessible bounds, not
     * a theoretical font pixel count. Compare the r1499 legacy composition
     * against shared production compact header/row typography. */
    fun runDensity() {
        val fixture = instrumentation.startActivitySync(Intent().setClassName(
            app, "kr.kivilab.appbot.DebugDictationProgressFixtureActivity")
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK).putExtra("fixture_multi_density", true))
        try {
            val output = File(app.filesDir, "dictation-multi-source-visual")
            fun current(tagName: String) = ownedVisible(automation.rootInActiveWindow).firstOrNull { tag(it) == tagName }
            fun awaitVariant(variant: String, scale: String) {
                val deadline = SystemClock.uptimeMillis() + 15_000
                while (SystemClock.uptimeMillis() < deadline) {
                    if (current("fixture_density_variant")?.text?.toString() == variant &&
                        current("fixture_density_scale")?.text?.toString() == scale &&
                        current("fixture_density_row_density-a") != null) {
                        instrumentation.waitForIdleSync(); return
                    }
                    SystemClock.sleep(100)
                }
                error("Density comparison not ready: $variant scale $scale")
            }
            data class Metrics(val width: Int, val header: Int, val pitch: Int, val rowHeight: Int,
                val stopHeight: Int, val statusHeight: Int, val density: Float)
            fun measure(compact: Boolean): Metrics {
                val card = bounds(requireNotNull(current("home_dictation_card")))
                val a = bounds(requireNotNull(current("fixture_density_row_density-a")))
                val b = bounds(requireNotNull(current("fixture_density_row_density-b")))
                val stop = bounds(requireNotNull(current("dictation_stop_capture")))
                val density = requireNotNull(current("fixture_density_dpi")?.text).toString().toFloat()
                val state = current("dictation_guide_current_state")
                if (compact) {
                    check(state?.text?.toString() == "마이크 활성 · 모노(경로 없음) · 처리 중")
                    check(state?.stateDescription?.toString()?.contains("스테레오 연결 경로 정보 없음") == true)
                    check(current("dictation_guide_queue_state") == null && current("dictation_capture_route_status") == null)
                    check(current("fixture_density_empty") == null)
                } else check(current("fixture_density_empty") != null)
                check(kotlin.math.abs(card.width() - 360 * density) <= 2 * density) { "Expected identical 360dp card" }
                check(stop.height() + 1 >= 48 * density) { "Stop target smaller than 48dp: $stop" }
                check(a.height() > 0 && b.height() > 0 && b.top >= a.bottom) { "CJK rows overlap" }
                return Metrics(card.width(), a.top - card.top, b.top - a.top, a.height(), stop.height(),
                    state?.let { bounds(it).height() } ?: 0, density)
            }
            for ((scale, suffix) in listOf("1.0" to "100", "1.3" to "130")) {
                if (scale == "1.3") clickFixture("fixture_density_scale_large")
                awaitVariant("R1499", scale)
                val old = measure(false)
                screenshot(File(output, "12-density-old-$suffix.png"))
                clickFixture("fixture_density_toggle")
                awaitVariant("COMPACT", scale)
                val now = measure(true)
                screenshot(File(output, "13-density-new-$suffix.png"))
                check(old.width == now.width && old.density == now.density)
                check(now.header + 36 * now.density < old.header) { "Header did not materially compact: $old -> $now" }
                check(now.pitch < old.pitch && now.rowHeight <= now.pitch) { "CJK pitch did not reduce: $old -> $now" }
                // Default size must fit a single natural label line. Larger
                // accessibility scales may wrap, never clip mandatory status.
                if (scale == "1.0") check(now.statusHeight <= 20 * now.density) { "Default status wrapped: $now" }
                instrumentation.sendStatus(0, android.os.Bundle().apply {
                    putString("stream", "\nDENSITY: fontScale=$scale old=$old new=$now\n")
                })
            }
            for ((reason, suffix) in listOf("입력 접근 거부" to "denied", "모노 열기 실패" to "mono")) {
                clickFixture("fixture_density_failure")
                val deadline = SystemClock.uptimeMillis() + 15_000
                while (SystemClock.uptimeMillis() < deadline &&
                    current("dictation_guide_current_state")?.text?.toString()?.contains("직전 실패: $reason") != true) {
                    SystemClock.sleep(100)
                }
                val state = requireNotNull(current("dictation_guide_current_state"))
                check(state.text?.toString() == "마이크 비활성 · 직전 실패: $reason · 입력 누락")
                check(state.stateDescription?.toString()?.contains("직전 시도:") == true)
                check(current("dictation_stop_capture") == null)
                screenshot(File(output, "14-density-terminal-$suffix.png"))
            }
        } catch (failure: Throwable) {
            failureScreenshot("failure-density.png")
            throw failure
        } finally {
            instrumentation.runOnMainSync { fixture.finish() }
        }
    }
}
