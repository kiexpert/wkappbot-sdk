package kr.kivilab.appbot

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import kr.kivilab.appbot.ui.DictationForegroundGate
import kr.kivilab.appbot.ui.DictationQueueSnapshot
import kr.kivilab.appbot.ui.DictationStreamEngine
import kr.kivilab.appbot.ui.PrivateDictationArchive
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Emulator proof of the real dictation screen on microphone audio. It taps the app's own buttons (consent, start dictation,
 * open records) and then only watches: live lane text from the accessibility tree and saved sentences from the app's archive.
 * It draws nothing and feeds the recognizer nothing; the audio comes from the host through the emulator microphone.
 */
class DictationRealAudioObserver : Instrumentation() {
    private lateinit var dir: File

    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        start()
    }

    override fun onStart() {
        dir = File(targetContext.filesDir, "real-audio").apply { mkdirs() }
        try {
            observe()
            finish(Activity.RESULT_OK, Bundle().apply { putString("stream", "\nobserver stopped\n") })
        } catch (failure: Throwable) {
            event("error", "text" to failure.stackTraceToString())
            finish(Activity.RESULT_CANCELED, Bundle().apply { putString("stream", "\n${failure.stackTraceToString()}") })
        }
    }

    private fun event(kind: String, vararg fields: Pair<String, Any?>) {
        val line = JSONObject().put("kind", kind).put("at", System.currentTimeMillis())
        fields.forEach { line.put(it.first, it.second) }
        File(dir, "events.jsonl").appendText(line.toString() + "\n")
    }

    private fun observe() {
        check(targetContext.packageName == "kr.kivilab.appbot.debug")
        check(Build.HARDWARE in listOf("ranchu", "goldfish"))
        uiAutomation.serviceInfo = uiAutomation.serviceInfo.also {
            it.flags = it.flags or AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or
                AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS
        }
        check(DictationStreamEngine.packaged) { "streaming engine libraries did not load" }
        check(McpServer.offlineDictationEngineAvailable()) { "this build or device refuses offline dictation" }
        startActivitySync(Intent().setClassName(targetContext, "kr.kivilab.appbot.MainActivity").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        var deadline = SystemClock.uptimeMillis() + 300_000
        var tappedAt = -60_000L
        while (McpServer.instance?.dictationCanaryPhase != DictationForegroundGate.Phase.ACTIVE) {
            check(SystemClock.uptimeMillis() < deadline) { "dictation never became active: ${texts()}" }
            val front = uiAutomation.rootInActiveWindow?.packageName?.toString()
            val consent = first { tag(it) == "consent_continue_button" }
            // The first launch opens the system accessibility settings once; dictation does not need it, so go back.
            if (front != null && front != targetContext.packageName) uiAutomation.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
            else if (consent != null) click(consent)
            else if (SystemClock.uptimeMillis() - tappedAt > 30_000) first { it.text?.toString() == "자동 받아쓰기 켜기" }?.let {
                click(it)
                tappedAt = SystemClock.uptimeMillis()
                event("start-tapped")
            }
            SystemClock.sleep(1000)
        }
        event("active")
        deadline = SystemClock.uptimeMillis() + 60_000
        while (first { tag(it) == "dictation_records_back" } == null) {
            check(SystemClock.uptimeMillis() < deadline) { "records screen did not open: ${texts()}" }
            first { tag(it) == "home_dictation_open" }?.let { click(it) }
            SystemClock.sleep(1000)
        }
        SystemClock.sleep(5000) // the streaming model loads off the capture worker
        event("ready", "screen" to texts().toString())
        var live = ""
        var saved = 0
        var phase = ""
        var archiveAt = 0L
        var queueAt = 0L
        deadline = SystemClock.uptimeMillis() + 90 * 60_000
        while (!File(dir, "stop").exists() && SystemClock.uptimeMillis() < deadline) {
            val shown = JSONArray()
            walk(uiAutomation.rootInActiveWindow) { node ->
                val tag = tag(node)
                if (tag.startsWith("dictation_live_lane_") || tag == "dictation_live_horizontal_body") {
                    node.text?.toString()?.takeIf { it.isNotBlank() }?.let { shown.put(JSONObject().put("tag", tag).put("text", it)) }
                }
            }
            if (shown.toString() != live) { live = shown.toString(); event("live", "lanes" to shown) }
            val now = McpServer.instance?.dictationCanaryPhase?.name ?: "NO_SERVICE"
            if (now != phase) { phase = now; event("phase", "phase" to now) }
            if (SystemClock.uptimeMillis() - queueAt >= 2000) {
                queueAt = SystemClock.uptimeMillis()
                queueCounts()?.let { (counts, lost) -> event("queue", "counts" to counts, "lost" to lost) }
            }
            if (SystemClock.uptimeMillis() - archiveAt >= 500) {
                archiveAt = SystemClock.uptimeMillis()
                val entries = PrivateDictationArchive.openExisting(targetContext)?.use { it.recent(500) }.orEmpty()
                if (entries.size > saved) {
                    entries.take(entries.size - saved).asReversed().forEach {
                        event("final", "spokenAt" to it.spokenAt(), "text" to it.displayedText())
                    }
                    saved = entries.size
                }
            }
            SystemClock.sleep(150)
        }
        event("stopped", "screen" to texts().toString())
    }

    /** The app's own capture counters (numbers only): which kind of loss raised its "input missing" notice. */
    private fun queueCounts(): Pair<String, Boolean>? {
        val server = McpServer.instance ?: return null
        val read = McpServer::class.java.getDeclaredMethod("dictationQueueSnapshot").apply { isAccessible = true }
        val q = read.invoke(server) as? DictationQueueSnapshot ?: return null
        return "ring dropped samples ${q.droppedSamples}, route-discarded samples ${q.routeDiscardedSamples}, " +
            "platform estimated lost samples ${q.platformEstimatedLostSamples}, peak queued ${q.peakMillis} ms" to q.historicalLoss
    }

    private fun tag(node: AccessibilityNodeInfo) = node.viewIdResourceName?.substringAfterLast('/').orEmpty()

    private fun walk(node: AccessibilityNodeInfo?, visit: (AccessibilityNodeInfo) -> Unit) {
        if (node == null || !node.refresh()) return
        visit(node)
        for (i in 0 until node.childCount) walk(node.getChild(i), visit)
    }

    private fun first(match: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? {
        var found: AccessibilityNodeInfo? = null
        walk(uiAutomation.rootInActiveWindow) { if (found == null && match(it)) found = it }
        return found
    }

    private fun click(node: AccessibilityNodeInfo) {
        var at: AccessibilityNodeInfo? = node
        while (at != null && !at.isClickable) at = at.parent
        at?.performAction(AccessibilityNodeInfo.ACTION_CLICK)
    }

    private fun texts(): List<String> {
        val out = ArrayList<String>()
        walk(uiAutomation.rootInActiveWindow) { node -> node.text?.toString()?.takeIf { it.isNotBlank() }?.let(out::add) }
        return out
    }
}
