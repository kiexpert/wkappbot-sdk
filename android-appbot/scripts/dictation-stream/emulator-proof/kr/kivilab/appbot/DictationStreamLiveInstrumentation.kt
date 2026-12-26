package kr.kivilab.appbot

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.graphics.Bitmap
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.unit.dp
import kr.kivilab.appbot.ui.BoundedOfflineUtterance
import kr.kivilab.appbot.ui.DictationLiveProgress
import kr.kivilab.appbot.ui.DictationLiveRows
import kr.kivilab.appbot.ui.DictationLiveSourceRow
import kr.kivilab.appbot.ui.DictationStreamEngine
import kr.kivilab.appbot.ui.LocalCaptionPreview
import kr.kivilab.appbot.ui.OfflineDictationPipeline
import kr.kivilab.appbot.ui.StreamingLiveWords
import java.io.File
import java.util.Locale

/**
 * Emulator proof of the live word row: Korean wavs, 20 ms frames at real-time pace, through BoundedOfflineUtterance,
 * StreamingLiveWords, DictationStreamEngine (JNI), LocalCaptionPreview and DictationLiveSourceRow. The voice detector is a
 * fake level threshold and the endpoint decoder discards: this proves the live row, not Whisper, VAD or the microphone.
 */
class DictationStreamLiveInstrumentation : Instrumentation() {
    private val report = StringBuilder()
    private val row = mutableStateOf<DictationLiveRows.Row?>(null)
    private val caption = mutableStateOf("")

    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        start()
    }

    override fun onStart() {
        val result = Bundle()
        val out = File(targetContext.filesDir, "dictation-stream-proof/out").apply { mkdirs() }
        try {
            prove(out)
            report.appendLine("PASS: live words arrived one by one in the real live row")
            finish(Activity.RESULT_OK, result.apply { putString("stream", "\n$report") })
        } catch (failure: Throwable) {
            report.appendLine("FAIL: live word proof: ${failure.stackTraceToString()}")
            runCatching { screenshot(File(out, "failure.png")) }
            finish(Activity.RESULT_CANCELED, result.apply { putString("stream", "\n$report") })
        } finally {
            runCatching { File(out, "report.txt").writeText(report.toString()) }
        }
    }

    private fun say(line: String) {
        report.appendLine(line)
        File(targetContext.filesDir, "dictation-stream-proof/out/report.txt").writeText(report.toString())
    }

    @OptIn(ExperimentalComposeUiApi::class)
    private fun prove(out: File) {
        check(targetContext.packageName == "kr.kivilab.appbot.debug")
        check(Build.HARDWARE in listOf("ranchu", "goldfish"))
        val automation = uiAutomation
        automation.serviceInfo = automation.serviceInfo.also {
            it.flags = it.flags or AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or
                AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS
        }
        check(DictationStreamEngine.packaged) { "engine libraries are not in this APK or did not load" }
        val loadStart = SystemClock.uptimeMillis()
        DictationStreamEngine.load(targetContext)
        while (DictationStreamEngine.current() == null && SystemClock.uptimeMillis() - loadStart < 120_000) SystemClock.sleep(50)
        checkNotNull(DictationStreamEngine.current()) { "engine did not open the four model files within 120 s" }
        say("device: ${Build.SUPPORTED_ABIS.first()} API ${Build.VERSION.SDK_INT}, ${java.lang.Runtime.getRuntime().availableProcessors()} CPUs; " +
            "engine loaded in ${SystemClock.uptimeMillis() - loadStart} ms")

        val activity = startActivitySync(Intent().setClassName(targetContext,
            "kr.kivilab.appbot.DebugDictationProgressFixtureActivity").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as ComponentActivity
        runOnMainSync {
            activity.setContent {
                MaterialTheme {
                    Surface(Modifier.fillMaxSize().semantics { testTagsAsResourceId = true }) {
                        Column(Modifier.padding(horizontal = 12.dp, vertical = 48.dp)) {
                            Text(caption.value, style = MaterialTheme.typography.labelLarge)
                            row.value?.let { DictationLiveSourceRow(it, MaterialTheme.typography.titleLarge) }
                        }
                    }
                }
            }
        }
        waitForIdleSync()
        val wavs = File(targetContext.filesDir, "dictation-stream-proof").listFiles { f -> f.name.endsWith(".wav") }
            .orEmpty().sortedBy { it.name }
        check(wavs.isNotEmpty()) { "no test wavs were pushed" }
        val short = wavs.map { it.name to replay(it, out) }.filter { it.second < 3 }
        check(short.isEmpty()) { "fewer than 3 distinct growing rendered texts: $short" }
    }

    /** Returns the most distinct growing texts that one utterance of this wav rendered. */
    private fun replay(wav: File, out: File): Int {
        val bytes = wav.readBytes()
        val speech = ShortArray((bytes.size - 44) / 2) {
            ((bytes[44 + 2 * it].toInt() and 0xff) or (bytes[45 + 2 * it].toInt() shl 8)).toShort()
        }
        val pcm = speech.copyOf(speech.size + 16_000) // one second of silence so the endpoint fires
        var progress: DictationLiveProgress? = null
        val detector = object : BoundedOfflineUtterance.Detector {
            override fun speech(frame: ShortArray) =
                Math.sqrt(frame.sumOf { it.toDouble() * it } / frame.size) > VOICE_RMS
            override fun reset() {}
        }
        val recognizer = BoundedOfflineUtterance(detector,
            { _, _ -> OfflineDictationPipeline.Observation.Discard }, null, retainLeadingAudio = true,
            onProgress = { progress = it },
            liveStream = StreamingLiveWords { DictationStreamEngine.current() })
        val preview = LocalCaptionPreview().apply { check(start(1)) }
        var step = 0L
        var onset = -1.0
        var onsetAt = 0L
        var paused = 0L
        var utterance = 1
        var longest = 0
        var grown = 0
        var most = 0
        var shots = 0
        var worstFrame = 0L
        val name = wav.nameWithoutExtension
        runOnMainSync { row.value = null; caption.value = "${wav.name} (waiting for voice)" }
        say("== ${wav.name}: ${seconds(speech.size / 16000.0)} s")
        val begun = SystemClock.elapsedRealtimeNanos()
        val frame = ShortArray(320)
        var index = 0
        while ((index + 1) * 320 <= pcm.size) {
            // A frame is delivered when a microphone would have finished recording it; screenshot pauses are excluded.
            val due = begun + paused + (index + 1) * 20_000_000L
            val wait = due - SystemClock.elapsedRealtimeNanos()
            if (wait > 0) Thread.sleep(wait / 1_000_000, (wait % 1_000_000).toInt())
            pcm.copyInto(frame, 0, index * 320, (index + 1) * 320)
            val at = (index + 1) * 0.02
            if (onset < 0 && detector.speech(frame)) {
                onset = index * 0.02
                onsetAt = SystemClock.elapsedRealtimeNanos() - 20_000_000L - paused
            }
            val before = SystemClock.elapsedRealtimeNanos()
            val seen = recognizer.acceptPcm16(frame, 320)
            worstFrame = maxOf(worstFrame, SystemClock.elapsedRealtimeNanos() - before)
            index++
            if (seen is OfflineDictationPipeline.Observation.Partial) {
                val view = checkNotNull(preview.update(1, ++step, seen.text, seen.words)) { "preview refused: ${seen.text}" }
                val pauseStart = SystemClock.elapsedRealtimeNanos()
                val shown = view.words.takeLast(8).joinToString(" ") { it.text }
                val expected = if (view.words.size > 8) "… $shown" else shown
                val label = "${wav.name} t=${seconds(at)}s"
                runOnMainSync {
                    caption.value = label
                    row.value = DictationLiveRows.Row(null, view, progress, DictationLiveRows.SourceState.ACTIVE)
                }
                val rendered = awaitRendered(expected)
                val renderedAt = SystemClock.elapsedRealtimeNanos()
                val grew = seen.text.length > longest
                if (grew) { longest = seen.text.length; grown++; most = maxOf(most, grown) }
                val first = if (step == 1L) " | first word %.2f s after voice onset in audio, %.2f s by the clock to on-screen".format(
                    Locale.ROOT, at - onset, (renderedAt - paused - onsetAt) / 1e9) else ""
                say("u$utterance t=${seconds(at)}s words=${view.words.size}${if (grew) " +" else " ~"} on screen: \"$rendered\"$first")
                if (grew) { screenshot(File(out, "$name-u$utterance-%03d-t${seconds(at)}s.png".format(Locale.ROOT, grown))); shots++ }
                paused += SystemClock.elapsedRealtimeNanos() - pauseStart
            } else if (seen is OfflineDictationPipeline.Observation.Discard) {
                say("u$utterance endpoint at t=${seconds(at)}s after $grown growing texts")
                preview.resetUtterance(1)
                step = 0; longest = 0; grown = 0; utterance++
                onset = -1.0 // the next utterance measures its own onset
            }
        }
        val late = (SystemClock.elapsedRealtimeNanos() - begun - paused) / 1e9 - index * 0.02
        say("${wav.name}: most growing texts in one utterance=$most, screenshots=$shots, " +
            "worst 20ms frame=${worstFrame / 1_000_000} ms, finished ${seconds(late)} s behind real time")
        recognizer.reset()
        return most
    }

    private fun seconds(value: Double) = "%.2f".format(Locale.ROOT, value)

    /** The live lane's text as the accessibility tree reports it: what is really composed, not what was passed in. */
    private fun awaitRendered(expected: String): String {
        val deadline = SystemClock.uptimeMillis() + 10_000
        var last: String? = null
        while (SystemClock.uptimeMillis() < deadline) {
            last = find(uiAutomation.rootInActiveWindow, "dictation_live_lane_center")?.text?.toString()
            if (last == expected) return last
            SystemClock.sleep(10)
        }
        error("live row shows \"$last\", expected \"$expected\"")
    }

    private fun find(node: AccessibilityNodeInfo?, tag: String): AccessibilityNodeInfo? {
        if (node == null || !node.refresh()) return null
        if (node.viewIdResourceName?.substringAfterLast('/') == tag) return node
        for (i in 0 until node.childCount) find(node.getChild(i), tag)?.let { return it }
        return null
    }

    private fun screenshot(file: File) {
        waitForIdleSync()
        SystemClock.sleep(80) // let the composed frame reach the display
        val bitmap = checkNotNull(uiAutomation.takeScreenshot())
        try {
            file.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        } finally { bitmap.recycle() }
    }

    private companion object { const val VOICE_RMS = 400.0 }
}
