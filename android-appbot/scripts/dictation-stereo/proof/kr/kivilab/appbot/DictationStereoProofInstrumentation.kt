package kr.kivilab.appbot

import android.accessibilityservice.AccessibilityServiceInfo
import android.annotation.SuppressLint
import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.graphics.Rect
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.MicrophoneInfo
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.unit.dp
import java.io.File
import kr.kivilab.appbot.ui.*

/**
 * Stereo proof on an emulator. NUMBERS ONLY are reported: no sample, word or screenshot leaves the device.
 *  mic:  what the real Android recorder APIs and the app's own capture source see while the host injects two-channel audio.
 *  lanes: PCM-BOUNDARY proof (synthetic route metadata, no microphone): public test speech placed in two channels goes through
 *  the real channel reader, capture pump, utterance framing, streaming engine and live row on screen.
 */
class DictationStereoProofInstrumentation : Instrumentation() {
    private val report = StringBuilder()
    private val row = mutableStateOf<DictationLiveRows.Row?>(null)
    private var failures = 0
    /** Start times of the last replay's words, and the stream frame where its voice began. */
    private var wordStarts = emptyList<Float>()
    private var onsetFrame = 0

    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        start()
    }

    private fun say(line: String) {
        report.appendLine(line)
        sendStatus(0, Bundle().apply { putString("stream", "\n$line") })
    }

    private fun expect(ok: Boolean, what: String) {
        if (!ok) failures++
        say((if (ok) "PASS: " else "FAIL: ") + what)
    }

    @OptIn(ExperimentalComposeUiApi::class)
    override fun onStart() {
        try {
            check(targetContext.packageName == "kr.kivilab.appbot.debug")
            check(Build.HARDWARE in listOf("ranchu", "goldfish"))
            uiAutomation.serviceInfo = uiAutomation.serviceInfo.also {
                it.flags = it.flags or AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or
                    AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS
            }
            // A foreground activity: Android silences a background recorder.
            val activity = startActivitySync(Intent().setClassName(targetContext,
                ComponentActivity::class.java.name).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as ComponentActivity
            runOnMainSync {
                activity.setContent {
                    MaterialTheme {
                        Surface(Modifier.fillMaxSize().semantics { testTagsAsResourceId = true }) {
                            Column(Modifier.padding(horizontal = 12.dp, vertical = 96.dp)) {
                                row.value?.let { DictationLiveSourceRow(it, MaterialTheme.typography.titleMedium) }
                            }
                        }
                    }
                }
            }
            waitForIdleSync()
            startTiming()
            rawRecorder()
            appSource()
            lanes()
        } catch (failure: Throwable) {
            // Class name and line only: a message could carry recognized text.
            expect(false, "crashed: ${failure.javaClass.simpleName} at ${failure.stackTrace.firstOrNull()}")
        }
        say("RESULT failures=$failures")
        finish(Activity.RESULT_OK, Bundle().apply { putString("stream", "\n$report") })
    }

    private fun figures(s: StereoCaptureContract.Signal?) = if (s == null) "no frames" else
        "frames=${s.frames} identical_permille=${s.identicalPermille} correlation_permille=${s.correlationPermille} " +
            "rms_first=${s.firstRms} rms_second=${s.secondRms}"

    /** App capture open to the first frame the capture lifecycle admits, for successive dictation starts in one process. */
    @SuppressLint("MissingPermission")
    private fun startTiming() {
        // One plain mono open first, so the audio HAL's cold start is not charged to the first app start.
        val warm = AudioRecord(MediaRecorder.AudioSource.MIC, 16_000, AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT, 64_000)
        try { warm.startRecording(); warm.read(ShortArray(3_200), 0, 3_200) } finally { warm.release() }
        for (start in 1..4) {
            val results = OfflineDictationResults({ _, _, _, _, _ -> OfflineDictationResults.Write.INSERTED })
            val lifecycle = DictationCaptureLifecycle(results)
            val owner = checkNotNull(lifecycle.start(true, true, true, true))
            val modes = mutableListOf<DictationStereoTrial.Mode>()
            var diagnostic: StereoCaptureContract.StartupDiagnostic? = null
            val begun = SystemClock.elapsedRealtimeNanos()
            val source = checkNotNull(AndroidDictationPcmSource.open(targetContext, { true }, { diagnostic = it }) { modes.add(it) })
            val opened = SystemClock.elapsedRealtimeNanos()
            var admitted = 0L
            LocalPcmCapture(lifecycle, owner, source, { true }) { _, _, _ ->
                if (admitted == 0L) admitted = SystemClock.elapsedRealtimeNanos()
            }.use { capture ->
                val end = SystemClock.uptimeMillis() + 10_000
                while (admitted == 0L && SystemClock.uptimeMillis() < end &&
                    capture.tick() != LocalPcmCapture.Tick.CLOSED) Thread.sleep(2)
            }
            expect(admitted != 0L, "start $start admitted a frame")
            say("start: $start open_ms=${(opened - begun) / 1_000_000} first_admitted_frame_ms=${(admitted - begun) / 1_000_000} " +
                "mode=${modes.lastOrNull()} status=${diagnosticJson(diagnostic)}")
        }
    }

    private fun diagnosticJson(diagnostic: StereoCaptureContract.StartupDiagnostic?) =
        DictationStatus.result(DictationStatus.Route.ALL, true, DictationForegroundGate.Phase.ACTIVE, { "not_read" },
            { WhisperReviewStore.Mode.OFF }, { null }, stereoDiagnostic = { diagnostic })
            .optJSONObject("stereo_startup_diagnostic")?.optJSONObject("detail")?.opt("signal")

    /** The platform's own answer, outside the app's gate. */
    @SuppressLint("MissingPermission")
    private fun rawRecorder() {
        val mask = AudioFormat.CHANNEL_IN_STEREO
        val min = AudioRecord.getMinBufferSize(16_000, mask, AudioFormat.ENCODING_PCM_16BIT)
        val record = AudioRecord(MediaRecorder.AudioSource.MIC, 16_000, mask, AudioFormat.ENCODING_PCM_16BIT, maxOf(min, 64_000))
        try {
            record.startRecording()
            say("mic: raw stereo recorder channels=${record.channelCount} rate=${record.sampleRate} state=${record.recordingState}")
            val scratch = ShortArray(640)
            // The same reads through the app's channel reader and lane classifier. The route gate is NOT involved here.
            val reader = StereoCaptureContract.Reader()
            val route = StereoCaptureContract.DirectRoute(1, 1, 2, "synthetic-first", "synthetic-second")
            val mono = ShortArray(320)
            var energy: ChannelEnergy? = null
            var meter = StereoCaptureContract.SignalMeter()
            var second = 0
            val begun = SystemClock.uptimeMillis()
            while (second < 18) {
                val count = record.read(scratch, 0, scratch.size)
                check(count >= 0) { "read failed" }
                meter.observe(scratch, count)
                reader.read(mono, route, { route }, { true }) { out, limit ->
                    minOf(count, limit).also { scratch.copyInto(out, 0, 0, it) }
                }
                reader.lastEnergy?.let { energy = energy?.plus(it) ?: it }
                if (meter.frames >= 16_000 || SystemClock.uptimeMillis() - begun > 60_000) {
                    val signal = meter.result()
                    val lane = energy?.balanceDb()?.let { StereoLaneClassifier.lane(listOf(it)).name }
                    // Seconds that carried injected audio only; the rest is the idle noise floor.
                    say("mic: raw second ${++second} ${figures(signal)} channels=${reader.signalState} " +
                        "lane=${if (signal != null && signal.firstRms > 200) lane else "idle"}")
                    energy = null
                    meter = StereoCaptureContract.SignalMeter()
                }
            }
            say("mic: routed_device_present=${record.routedDevice != null} " +
                "configured_device_present=${record.activeRecordingConfiguration?.audioDevice != null}")
            val mics = record.activeMicrophones.map { mic ->
                StereoCaptureContract.Mic(mic.id, mic.description, mic.channelMapping.map {
                    StereoCaptureContract.Channel(it.first, it.second == MicrophoneInfo.CHANNEL_MAPPING_DIRECT)
                })
            }
            say("mic: active_microphones=${mics.size} shapes=${StereoCaptureContract.micShapes(mics)} " +
                "mapping=${StereoCaptureContract.mappingKind(mics)}")
        } finally {
            record.release()
        }
    }

    /** The app's own capture source, with its own gate and its own status fields. */
    private fun appSource() {
        val modes = mutableListOf<DictationStereoTrial.Mode>()
        var diagnostic: StereoCaptureContract.StartupDiagnostic? = null
        val source = AndroidDictationPcmSource.open(targetContext, { true }, { diagnostic = it }) { modes.add(it) }
        if (source == null) { expect(false, "app capture source did not open; modes=$modes"); return }
        source.use {
            val buffer = ShortArray(320)
            var frames = 0
            var positioned = 0
            val balances = mutableListOf<Int>()
            val end = SystemClock.uptimeMillis() + 8_000
            while (SystemClock.uptimeMillis() < end) {
                if (source.needsRestart) source.restartAfterDiscontinuity()
                val count = source.read(buffer)
                if (count > 0) {
                    frames++
                    source.frameEnergy()?.balanceDb()?.let { positioned++; if (positioned % 25 == 0) balances.add(it.toInt()) }
                    source.frameAccepted()
                } else Thread.sleep(10)
            }
            say("mic: app source modes=$modes reads=$frames reads_with_position=$positioned balance_db_samples=$balances")
            val status = DictationStatus.result(DictationStatus.Route.ALL, true, DictationForegroundGate.Phase.ACTIVE,
                { "not_read" }, { WhisperReviewStore.Mode.OFF }, { null }, stereoMode = { modes.lastOrNull() },
                stereoDiagnostic = { diagnostic })
            say("mic: status stereo_mode=${status.opt("stereo_mode")} stereo_startup_diagnostic=${status.opt("stereo_startup_diagnostic")}")
            val verified = modes.lastOrNull() == DictationStereoTrial.Mode.VERIFIED_STEREO
            expect(verified || positioned == 0, "no position is reported without verified stereo")
            say("mic: VERIFIED_STEREO on this emulator = $verified")
        }
    }

    private enum class Feed { STEREO, MONO, DUPLICATED }

    private fun lanes() {
        check(DictationStreamEngine.packaged) { "engine libraries did not load" }
        DictationStreamEngine.load(targetContext)
        val deadline = SystemClock.uptimeMillis() + 120_000
        while (DictationStreamEngine.current() == null && SystemClock.uptimeMillis() < deadline) SystemClock.sleep(50)
        val engine = checkNotNull(DictationStreamEngine.current()) { "engine not ready" }
        val clips = (0..2).map { wav(File(targetContext.filesDir, "stereo-proof/$it.wav")) }
        val alone = clips.map { clip ->
            engine.reset()
            var tokens = emptyList<StreamingAsr.Token>()
            var at = 0
            val padded = clip.copyOf(clip.size + 8_000)
            while (at + 320 <= padded.size) { tokens = engine.feed(padded, at, 320); at += 320 }
            engine.reset()
            tokens.count { it.text.startsWith(" ") || it.text.startsWith("▁") }
        }
        say("lanes (PCM boundary, no microphone): word starts per clip alone = $alone")

        val room = java.util.Random(11)
        val pairs = ArrayList<Short>()
        fun add(first: Int, second: Int) {
            pairs.add((first + room.nextGaussian() * 40).toInt().coerceIn(-32768, 32767).toShort())
            pairs.add((second + room.nextGaussian() * 40).toInt().coerceIn(-32768, 32767).toShort())
        }
        fun pause(samples: Int) = repeat(samples) { add(0, 0) }
        pause(8_000)
        listOf(1.0 to .3, .6 to .6, .3 to 1.0).forEachIndexed { k, (first, second) ->
            clips[k].forEach { add((it * first).toInt(), (it * second).toInt()) }
            pause(6_400)
        }
        val mix = pairs.toShortArray()

        val stereo = replay(mix, Feed.STEREO)
        // Speaker changes in stream seconds: the stream begins 10 lead frames before the first voiced frame.
        val origin = (onsetFrame - 10) * .02
        var sample = 8_000
        val begins = clips.map { clip -> (sample / 16_000.0 - origin).also { sample += clip.size + 6_400 } }
        say("lanes: speaker_begin_s=${begins.map { "%.2f".format(java.util.Locale.ROOT, it) }} " +
            "words=${stereo.mapIndexed { i, w -> w.lane.name.take(1) + "@" + "%.2f".format(java.util.Locale.ROOT, wordStarts.getOrElse(i) { -1f }) }}")
        val counts = LiveWordLane.entries.map { lane -> stereo.count { it.lane == lane } }
        val order = stereo.zipWithNext().count { (a, b) -> a.lane > b.lane }
        say("lanes: stereo words=${stereo.size} left,centre,right=$counts positioned=${stereo.count { it.positioned }} " +
            "out_of_speaker_order=$order")
        expect(counts.all { it > 0 } && stereo.all { it.positioned }, "left, centre and right speakers each hold words")
        expect(order == 0, "lanes follow the speaking order left, centre, right")
        val drawn = drawn()
        say("lanes: on screen $drawn")
        expect(drawn.keys == setOf("left", "center", "right"), "three lane lines are on screen")
        expect(drawn["left"]?.let { it.first <= 5 } == true, "the left line starts at the left edge")
        expect(drawn["right"]?.let { it.second <= 5 } == true, "the right line ends at the right edge")
        expect(drawn["center"]?.let { kotlin.math.abs(it.first - it.second) <= 6 } == true, "the centre line is centred")

        for (feed in listOf(Feed.MONO, Feed.DUPLICATED)) {
            val words = replay(mix, feed)
            val shown = drawn()
            say("lanes: $feed words=${words.size} positioned=${words.count { it.positioned }} " +
                "outside_centre=${words.count { it.lane != LiveWordLane.CENTER }} on screen $shown")
            expect(words.isNotEmpty() && words.none { it.positioned || it.lane != LiveWordLane.CENTER },
                "$feed input gives no word a position")
            expect(shown.keys == setOf("center") && shown.getValue("center").first <= 5,
                "$feed input draws one start-aligned line")
        }
    }

    private fun wav(file: File): ShortArray {
        val bytes = file.readBytes()
        val all = ShortArray((bytes.size - 44) / 2) {
            ((bytes[44 + 2 * it].toInt() and 0xff) or (bytes[45 + 2 * it].toInt() shl 8)).toShort()
        }
        return all.copyOf(minOf(all.size, 56_000)) // 3.5 s at most, so three clips fit one utterance
    }

    /** Plays [mix] in real time through the capture graph and leaves the last live row on screen. */
    private fun replay(mix: ShortArray, feed: Feed): List<LiveWord> {
        val route = StereoCaptureContract.DirectRoute(1, 1, 2, "synthetic-first", "synthetic-second")
        val reader = StereoCaptureContract.Reader()
        var stereo = feed != Feed.MONO
        var at = 0
        var restart = false
        val begun = SystemClock.elapsedRealtimeNanos()
        val source = object : LocalPcmCapture.Source {
            override val needsRestart get() = restart
            override fun activeDeviceId() = 1
            override fun restartAfterDiscontinuity(): Boolean { restart = false; return true }
            override fun frameEnergy() = if (stereo) reader.lastEnergy else null
            override fun read(buffer: ShortArray): Int {
                val due = ((SystemClock.elapsedRealtimeNanos() - begun) * 16_000 / 1_000_000_000).toInt()
                if (at + 640 > mix.size || due < at / 2 + 320) return 0
                val frame = mix.copyOfRange(at, at + 640)
                at += 640
                if (feed == Feed.DUPLICATED) for (i in 0 until 320) frame[2 * i + 1] = frame[2 * i]
                if (!stereo) { for (i in 0 until 320) buffer[i] = frame[2 * i]; return 320 }
                reader.read(buffer, route, { route }, { true }) { scratch, _ -> frame.copyInto(scratch); 640 }
                    ?.let { return it }
                stereo = false
                restart = true
                return 0
            }
            override fun close() = reader.reset()
        }
        val results = OfflineDictationResults({ _, _, _, _, _ -> OfflineDictationResults.Write.INSERTED })
        val lifecycle = DictationCaptureLifecycle(results)
        val owner = checkNotNull(lifecycle.start(true, true, true, true))
        var voiced = false
        var heard = 0
        val recording = object : StreamingAsr {
            override fun feed(pcm: ShortArray, offset: Int, count: Int): List<StreamingAsr.Token> =
                checkNotNull(DictationStreamEngine.current()).feed(pcm, offset, count).also { tokens ->
                    val starts = tokens.filterIndexed { i, t -> i == 0 || t.text.startsWith(" ") || t.text.startsWith("▁") }
                    if (starts.isNotEmpty()) wordStarts = starts.map { it.startSeconds }
                }
            override fun reset() { DictationStreamEngine.current()?.reset() }
        }
        val detector = object : BoundedOfflineUtterance.Detector {
            // One utterance for the whole mix, so all three speakers stay in the live row together.
            override fun speech(frame: ShortArray): Boolean {
                if (!voiced) {
                    voiced = kotlin.math.sqrt(frame.sumOf { it.toDouble() * it } / frame.size) > 400
                    heard++
                    if (voiced) onsetFrame = heard - 1
                }
                return voiced
            }
            override fun reset() { voiced = false }
        }
        val utterance = BoundedOfflineUtterance(detector, { _, _ -> OfflineDictationPipeline.Observation.Discard },
            null, retainLeadingAudio = true, liveStream = StreamingLiveWords { recording })
        var latest: LocalCaptionPreview.View? = null
        OfflineDictationPipeline(results, lifecycle, owner, source, { true }, utterance, asynchronousCapture = true).use { graph ->
            var idleSince = 0L
            while (true) {
                val outcome = graph.advance()
                check(outcome != OfflineDictationPipeline.Outcome.CLOSED)
                graph.currentPreview()?.takeIf { it.words.isNotEmpty() }?.let { latest = it }
                if (at + 640 > mix.size && !graph.backlogged && outcome == OfflineDictationPipeline.Outcome.QUIET) {
                    if (idleSince == 0L) idleSince = SystemClock.uptimeMillis()
                    if (SystemClock.uptimeMillis() - idleSince > 500) break
                } else idleSince = 0
                if (!graph.backlogged) Thread.sleep(5)
            }
        }
        val view = checkNotNull(latest) { "no live words" }
        runOnMainSync { row.value = DictationLiveRows.Row(null, view, null, DictationLiveRows.SourceState.ACTIVE) }
        waitForIdleSync()
        SystemClock.sleep(600)
        return view.words
    }

    /** For each lane line on screen: the blank share (percent of the line width) left and right of its drawn text. */
    private fun drawn(): Map<String, Pair<Int, Int>> {
        val boxes = linkedMapOf<String, Rect>()
        fun walk(node: AccessibilityNodeInfo?) {
            if (node == null || !node.refresh()) return
            val tag = node.viewIdResourceName?.substringAfterLast('/').orEmpty()
            if (tag.startsWith("dictation_live_lane_")) boxes[tag.removePrefix("dictation_live_lane_")] =
                Rect().also(node::getBoundsInScreen)
            for (i in 0 until node.childCount) walk(node.getChild(i))
        }
        walk(uiAutomation.rootInActiveWindow)
        val screen = checkNotNull(uiAutomation.takeScreenshot())
        try {
            return boxes.mapValues { (_, box) ->
                val background = screen.getPixel(1, box.centerY())
                val inked = (box.left until box.right).filter { x ->
                    (box.top until box.bottom).any { y -> distance(screen.getPixel(x, y), background) > 120 }
                }
                if (inked.isEmpty()) 100 to 100 else
                    (inked.first() - box.left) * 100 / box.width() to (box.right - 1 - inked.last()) * 100 / box.width()
            }
        } finally { screen.recycle() }
    }

    private fun distance(a: Int, b: Int) = listOf(16, 8, 0).sumOf { kotlin.math.abs((a shr it and 0xff) - (b shr it and 0xff)) }
}
