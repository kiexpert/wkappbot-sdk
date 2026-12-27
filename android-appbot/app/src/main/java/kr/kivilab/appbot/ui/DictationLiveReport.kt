package kr.kivilab.appbot.ui

import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/** What the current capture shows and counts. The capture worker publishes a new immutable [Snapshot]; readers never touch
 * the worker or the UI. Memory only: nothing here is stored or logged. */
internal class DictationLiveStats(private val now: () -> Long = System::currentTimeMillis) {
    data class Line(val lane: LiveWordLane, val text: String, val revision: Long, val changedAtMs: Long)
    data class Snapshot(val lines: List<Line> = emptyList(), val liveUpdates: Long = 0, val finals: Long = 0,
        val droppedClips: Long = 0, val startedAtMs: Long? = null,
        // The streaming recognizer only; worker_timing.live_preview times the Whisper prefix decoder instead.
        val streamOpen: Boolean = false, val streamsBegun: Long = 0, val wordUpdates: Long = 0,
        val streamFailures: Long = 0, val lastStreamFailed: Boolean = false)

    @Volatile private var state = Snapshot()
    fun snapshot(): Snapshot = state

    @Synchronized fun start() { state = Snapshot(startedAtMs = now()) }

    /** The current live row, or null when there is none. One line per input-channel lane, as the screen lays it out. */
    @Synchronized fun observe(view: LocalCaptionPreview.View?) {
        val shown: Map<LiveWordLane, String> = when {
            view == null -> emptyMap()
            view.words.isEmpty() -> mapOf(LiveWordLane.CENTER to view.stable + view.tentative)
            else -> view.words.groupBy { it.lane }.toSortedMap().mapValues { (_, words) -> words.joinToString(" ") { it.text } }
        }.filterValues { it.isNotBlank() }
        var changed = 0L
        val lines = shown.map { (lane, text) ->
            val old = state.lines.firstOrNull { it.lane == lane }
            if (old != null && old.text == text) old
            else Line(lane, text, (old?.revision ?: 0) + 1, now()).also { changed++ }
        }
        if (changed != 0L || lines.size != state.lines.size) state = state.copy(lines = lines, liveUpdates = state.liveUpdates + changed)
    }

    /** A clip is one decoded sentence; it is dropped when it could not be saved. */
    @Synchronized fun outcome(outcome: OfflineDictationPipeline.Outcome) {
        if (outcome == OfflineDictationPipeline.Outcome.ARCHIVED) state = state.copy(finals = state.finals + 1)
        if (outcome == OfflineDictationPipeline.Outcome.FINAL_NOT_SAVED) state = state.copy(droppedClips = state.droppedClips + 1)
    }

    @Synchronized fun streamBegun() {
        state = state.copy(streamOpen = true, streamsBegun = state.streamsBegun + 1, lastStreamFailed = false)
    }
    @Synchronized fun streamWords() { state = state.copy(wordUpdates = state.wordUpdates + 1) }
    @Synchronized fun streamFailed() {
        state = state.copy(streamOpen = false, streamFailures = state.streamFailures + 1, lastStreamFailed = true)
    }
    @Synchronized fun streamEnded() { if (state.streamOpen) state = state.copy(streamOpen = false) }

    /** The row is gone with the capture; the counters stay readable until the next start. */
    @Synchronized fun stop() { state = state.copy(lines = emptyList(), streamOpen = false) }

    companion object { val current = DictationLiveStats() }
}

/** Counts what the streaming recognizer did, without changing what the utterance sees. */
internal class CountedLiveWordStream(private val inner: LiveWordStream, private val stats: DictationLiveStats) : LiveWordStream {
    override val failed: Boolean get() = inner.failed
    override fun begin(): Boolean = inner.begin().also { if (it) stats.streamBegun() }
    override fun frame(pcm: ShortArray, offset: Int, count: Int, balanceDb: Float?): OfflineDictationPipeline.Observation.Partial? {
        val failedBefore = inner.failed
        return inner.frame(pcm, offset, count, balanceDb).also {
            if (it != null) stats.streamWords()
            if (!failedBefore && inner.failed) stats.streamFailed()
        }
    }
    override fun reset() { inner.reset(); stats.streamEnded() }
}

/** The `dictation_status` additions to `dictation status`. Recognized words appear only while [json]'s grant holds. */
internal object DictationLiveReport {
    const val TOOL = "dictation_status"
    const val DEFAULT_SENTENCES = 5
    const val MAX_SENTENCES = 20
    private const val MAX_TEXT = 500
    const val MODEL_ID = "sherpa-onnx-streaming-zipformer-korean-2024-06-16"
    const val DESCRIPTION = "Read dictation state without opening or changing anything: live word model, engine, capture, input mode, " +
        "processing line, live rows, last saved sentences and counters. Never starts or stops the microphone and returns no audio. " +
        "Recognized words are included only while the owner's Settings switch \"MCP 창 캡처 허용\" is on; otherwise counts, lengths and times."

    /** `limit` alone, an integer; null = bad arguments. */
    fun limit(args: JSONObject): Int? = when {
        args.length() == 0 -> DEFAULT_SENTENCES
        args.length() == 1 && (args.opt("limit") is Int || args.opt("limit") is Long) ->
            (args.opt("limit") as Number).toLong().coerceIn(0, MAX_SENTENCES.toLong()).toInt()
        else -> null
    }

    data class Model(val downloadingBytes: Long?, val presentBytes: Long, val totalBytes: Long, val ready: Boolean)
    data class Sentence(val atMs: Long, val text: String)
    data class Inputs(val model: Model, val engineLoaded: Boolean, val active: Boolean, val mode: DictationStereoTrial.Mode?,
        val backlog: DictationBacklogMonitor.Level, val queueLost: Boolean, val stats: DictationLiveStats.Snapshot,
        val saved: List<Sentence>?, val versionCode: Long, val nowMs: Long)

    /** [grant] is null while the owner's switch is off, else its generation: a change while building withholds the words. */
    fun json(inputs: Inputs, grant: () -> Long?): JSONObject {
        val before = grant()
        val out = build(inputs, before != null)
        return if (before != null && grant() != before) build(inputs, false) else out
    }

    private fun build(i: Inputs, words: Boolean): JSONObject {
        fun spoken(line: JSONObject, text: String) = line.put("speaker", JSONObject.NULL)
            .put("text", if (words) text.take(MAX_TEXT) else JSONObject.NULL).put("chars", text.length)
        val downloading = i.model.downloadingBytes
        val started = i.stats.startedAtMs != null
        val mode = i.mode.takeIf { i.active }
        return JSONObject()
            .put("live_model", JSONObject()
                .put("state", when { downloading != null -> "downloading"; i.model.ready -> "ready"; else -> "absent" })
                .put("id", MODEL_ID)
                .put("percent", downloading?.let { it * 100 / i.model.totalBytes } ?: JSONObject.NULL)
                .put("bytes", downloading ?: i.model.presentBytes).put("total_bytes", i.model.totalBytes))
            .put("live_engine_loaded", i.engineLoaded)
            .put("live_stream", JSONObject()
                .put("state", if (i.active && i.stats.streamOpen) "streaming" else "idle")
                .put("idle_reason", when {
                    !i.active -> "dictation_off"
                    i.stats.streamOpen -> null
                    !i.engineLoaded -> when {
                        downloading != null -> "model_downloading"
                        !i.model.ready -> "model_absent"
                        else -> "engine_not_loaded"
                    }
                    i.stats.lastStreamFailed -> "last_stream_failed"
                    else -> "waiting_for_speech"
                } ?: JSONObject.NULL)
                .put("streams_begun", if (started) i.stats.streamsBegun else JSONObject.NULL)
                .put("word_updates", if (started) i.stats.wordUpdates else JSONObject.NULL)
                .put("failures", if (started) i.stats.streamFailures else JSONObject.NULL))
            .put("dictation_active", i.active)
            .put("input_mode", when {
                mode == null -> null
                mode == DictationStereoTrial.Mode.VERIFIED_STEREO -> "stereo"
                mode == DictationStereoTrial.Mode.MONO || mode.name.startsWith("FALLBACK_") -> "mono"
                else -> null // still negotiating, or no input at all: the note says which
            } ?: JSONObject.NULL)
            .put("input_note", mode?.displayKorean() ?: JSONObject.NULL)
            .put("processing_status", DictationQueuePresentation.label(i.backlog, i.active) ?: JSONObject.NULL)
            .put("input_loss", if (started) i.queueLost || i.backlog == DictationBacklogMonitor.Level.LOST else JSONObject.NULL)
            .put("text_access", if (words) "granted" else "owner_switch_off")
            .put("live_lines", JSONArray(i.stats.lines.takeIf { i.active }.orEmpty().map {
                spoken(JSONObject().put("lane", it.lane.name.lowercase(Locale.ROOT)), it.text)
                    .put("revision", it.revision).put("age_ms", (i.nowMs - it.changedAtMs).coerceAtLeast(0))
            }))
            .put("saved_sentences", i.saved?.let { saved -> JSONArray(saved.map { spoken(JSONObject().put("at_ms", it.atMs), it.text) }) }
                ?: JSONObject.NULL)
            .put("counters", if (!started) JSONObject.NULL else JSONObject().put("since_ms", i.stats.startedAtMs)
                .put("live_updates", i.stats.liveUpdates).put("finals", i.stats.finals).put("dropped_clips", i.stats.droppedClips))
            .put("version_code", i.versionCode)
    }
}
