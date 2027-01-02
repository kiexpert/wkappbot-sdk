package kr.kivilab.appbot.ui

import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/** What the current capture shows and counts. The capture worker publishes a new immutable [Snapshot]; readers never touch
 * the worker or the UI. Memory only: nothing here is stored or logged. */
internal class DictationLiveStats(private val now: () -> Long = System::currentTimeMillis) {
    /** [correcting]: the sentence ended and its row waits for the final decode. */
    data class Line(val utterance: Long, val lane: LiveWordLane, val text: String, val correcting: Boolean,
        val revision: Long, val changedAtMs: Long,
        /** The anonymous number of the screen line these words are on; null while the voice is not told apart. */
        val speaker: Int? = null)
    data class Snapshot(val lines: List<Line> = emptyList(), val liveUpdates: Long = 0, val finals: Long = 0,
        val finalsFromLive: Long = 0, val droppedClips: Long = 0, val startedAtMs: Long? = null,
        // The streaming recognizer only; worker_timing.live_preview times the Whisper prefix decoder instead.
        val streamOpen: Boolean = false, val streamsBegun: Long = 0, val wordUpdates: Long = 0,
        val streamFailures: Long = 0, val lastStreamFailed: Boolean = false,
        // Levels and counts only, never sound: the last utterance and the utterances that ended with no word.
        val inputDbfs: Int? = null, val liftDb: Int? = null, val silentStreams: Long = 0,
        // Utterances that began while no streaming engine was ready (or the grant was off): they got no live words.
        val streamsNotBegun: Long = 0,
        // Additive reason counters beside dropped_clips / finals_from_live_words: they never change those totals.
        val droppedBracketRemark: Long = 0, val droppedArchiveRefusal: Long = 0, val droppedNoLive: Long = 0,
        /** Filler-only single-word finals joined into the previous filler line without a new line ("음, 어"). */
        val mergedFiller: Long = 0,
        val fromLiveDecodeNull: Long = 0, val finalLimitHits: Long = 0, val collapsedRepeatLoop: Long = 0,
        /** Repeat count of the last folded final ([FinalFold.repeats]), a diagnostic value without any text. */
        val collapsedRepeatLast: Int = 0,
        /** Fusion between the Whisper final and the whole-clip SenseVoice live text ([DictationFusion]). */
        val whisperWon: Long = 0, val senseVoiceWon: Long = 0, val altPreserved: Long = 0,
        /** Last fresh Silero VAD probability (0..1), recorded as a metric only; never gates collection. */
        val vadProbability: Float? = null) {
        /** One additive reason counter, by name. */
        fun reason(kind: Reason): Long = when (kind) {
            Reason.DROPPED_BRACKET_REMARK -> droppedBracketRemark
            Reason.DROPPED_ARCHIVE_REFUSAL -> droppedArchiveRefusal
            Reason.DROPPED_NO_LIVE -> droppedNoLive
            Reason.MERGED_FILLER -> mergedFiller
            Reason.FROM_LIVE_DECODE_NULL -> fromLiveDecodeNull
            Reason.FINAL_LIMIT_HIT -> finalLimitHits
            Reason.COLLAPSED_REPEAT_LOOP -> collapsedRepeatLoop
        }
    }

    @Volatile private var state = Snapshot()
    fun snapshot(): Snapshot = state

    @Synchronized fun start() { state = Snapshot(startedAtMs = now()) }

    /** What the screen holds: the rows awaiting their final, then the current one. */
    fun observe(presentation: SingleRouteLivePresentation<OfflineDictationResults.Route>, permitted: Boolean,
        speakerOf: (Long) -> Int? = { null }) {
        val current = presentation.current()?.takeIf { permitted && it.route.isAuthorized() }
        val held = if (permitted) presentation.held().filter { it.first.isAuthorized() }.map { it.second } else emptyList()
        observe(current?.view, current?.ordinal ?: 0, held, speakerOf)
    }

    /** One line per utterance and input-channel lane, without the waiting label. The screen joins those of one speaker. */
    @Synchronized fun observe(view: LocalCaptionPreview.View?, utterance: Long = 0,
        held: List<DictationLiveRows.Row> = emptyList(), speakerOf: (Long) -> Int? = { null }) {
        var changed = 0L
        val rows = held.map { Triple(it.utteranceOrdinal ?: 0, it.view, true) } +
            listOfNotNull(view?.let { Triple(utterance, it, false) })
        val lines = rows.flatMap { (id, row, correcting) ->
            lanes(row, correcting).map { (lane, text) ->
                val old = state.lines.firstOrNull { it.utterance == id && it.lane == lane }
                if (old != null && old.text == text) old.copy(correcting = correcting, speaker = speakerOf(id))
                else Line(id, lane, text, correcting, (old?.revision ?: 0) + 1, now(), speakerOf(id)).also { changed++ }
            }
        }
        if (lines != state.lines) state = state.copy(lines = lines, liveUpdates = state.liveUpdates + changed)
    }

    private fun lanes(view: LocalCaptionPreview.View, correcting: Boolean): Map<LiveWordLane, String> {
        val label = SingleRouteLivePresentation.CORRECTING
        val words = if (correcting) view.words.filterNot { it.text == label && !it.stable } else view.words
        val text = view.stable + view.tentative
        val shown = if (view.words.isEmpty()) mapOf(LiveWordLane.CENTER to
            if (correcting) text.removeSuffix(label).trim() else text)
        else words.groupBy { it.lane }.toSortedMap().mapValues { (_, own) -> own.joinToString(" ") { it.text } }
        // A waiting row is listed even without words.
        return if (correcting) shown.ifEmpty { mapOf(LiveWordLane.CENTER to "") } else shown.filterValues { it.isNotBlank() }
    }

    @Synchronized fun submitted(archived: Boolean, fromLive: Boolean) {
        state = when {
            !archived -> state.copy(droppedClips = state.droppedClips + 1)
            fromLive -> state.copy(finalsFromLive = state.finalsFromLive + 1)
            else -> state.copy(finals = state.finals + 1)
        }
    }

    /** The dictation worker each additive reason counter is observed on (dictation_status counters.reason_threads). */
    enum class ThreadTag(val key: String) {
        CAPTURE("capture"), VAD("vad"), LIVE_WINDOW("live_window"), FINAL_QUEUE("final_queue"), ARCHIVE("archive")
    }

    /** Why a clip was dropped, or a sentence came from its live words: additive, never part of [submitted]. */
    enum class Reason(val thread: ThreadTag, val key: String) {
        DROPPED_BRACKET_REMARK(ThreadTag.ARCHIVE, "dropped_bracket_remark"),
        DROPPED_ARCHIVE_REFUSAL(ThreadTag.ARCHIVE, "dropped_archive_refusal"),
        DROPPED_NO_LIVE(ThreadTag.FINAL_QUEUE, "dropped_no_live"),
        /** A filler-only final ("음", "어") joined into the previous filler line instead of starting a new line. */
        MERGED_FILLER(ThreadTag.ARCHIVE, "merged_filler"),
        FROM_LIVE_DECODE_NULL(ThreadTag.FINAL_QUEUE, "from_live_decode_null"),
        FINAL_LIMIT_HIT(ThreadTag.FINAL_QUEUE, "final_limit_hits"),
        /** A decoded final that was one phrase repeated over and over was archived as that phrase once. */
        COLLAPSED_REPEAT_LOOP(ThreadTag.ARCHIVE, "collapsed_repeat_loop")
    }

    @Synchronized fun reason(kind: Reason) {
        state = when (kind) {
            Reason.DROPPED_BRACKET_REMARK -> state.copy(droppedBracketRemark = state.droppedBracketRemark + 1)
            Reason.DROPPED_ARCHIVE_REFUSAL -> state.copy(droppedArchiveRefusal = state.droppedArchiveRefusal + 1)
            Reason.DROPPED_NO_LIVE -> state.copy(droppedNoLive = state.droppedNoLive + 1)
            Reason.MERGED_FILLER -> state.copy(mergedFiller = state.mergedFiller + 1)
            Reason.FROM_LIVE_DECODE_NULL -> state.copy(fromLiveDecodeNull = state.fromLiveDecodeNull + 1)
            Reason.FINAL_LIMIT_HIT -> state.copy(finalLimitHits = state.finalLimitHits + 1)
            Reason.COLLAPSED_REPEAT_LOOP -> state.copy(collapsedRepeatLoop = state.collapsedRepeatLoop + 1)
        }
    }

    /** One fusion outcome ([DictationFusion]) counted beside the additive reason counters, never among them. */
    @Synchronized fun fusion(outcome: DictationFusion.Outcome) {
        state = when (outcome) {
            DictationFusion.Outcome.WHISPER_KEPT -> state.copy(whisperWon = state.whisperWon + 1)
            DictationFusion.Outcome.SENSE_VOICE_USED -> state.copy(senseVoiceWon = state.senseVoiceWon + 1)
            DictationFusion.Outcome.WHISPER_WITH_ALT -> state.copy(altPreserved = state.altPreserved + 1)
        }
    }

    /** The repeat count of a folded final, beside its count: lets the speech-rate line be checked against real use. */
    @Synchronized fun repeatCollapsed(repeats: Int) {
        if (repeats > 0) state = state.copy(collapsedRepeatLast = repeats)
    }

    @Synchronized fun streamBegun() {
        state = state.copy(streamOpen = true, streamsBegun = state.streamsBegun + 1, lastStreamFailed = false)
    }
    @Synchronized fun streamWords() { state = state.copy(wordUpdates = state.wordUpdates + 1) }
    @Synchronized fun streamFailed() {
        state = state.copy(streamOpen = false, streamFailures = state.streamFailures + 1, lastStreamFailed = true)
    }
    @Synchronized fun streamEnded() { if (state.streamOpen) state = state.copy(streamOpen = false) }
    @Synchronized fun streamNotBegun() { state = state.copy(streamsNotBegun = state.streamsNotBegun + 1) }

    /** Metric only: the latest fresh Silero VAD probability, no effect on recognition or collection. */
    @Synchronized fun vadProbability(score: Float) {
        if (score.isFinite() && score in 0f..1f) state = state.copy(vadProbability = score)
    }

    /** One begun stream ended: its input level and lift replace the last values; [words] false counts a silent stream. */
    @Synchronized fun streamUtterance(levels: LiftReadout?, words: Boolean) {
        state = state.copy(inputDbfs = levels?.inputDbfs, liftDb = levels?.liftDb,
            silentStreams = state.silentStreams + if (words) 0 else 1)
    }

    /** The row is gone with the capture; the counters stay readable until the next start. */
    @Synchronized fun stop() { state = state.copy(lines = emptyList(), streamOpen = false) }

    companion object { val current = DictationLiveStats() }
}

/** Counts what the streaming recognizer did, without changing what the utterance sees. */
internal class CountedLiveWordStream(private val inner: LiveWordStream, private val stats: DictationLiveStats) : LiveWordStream {
    override val failed: Boolean get() = inner.failed
    override val wholeClipWindow: Boolean get() = inner.wholeClipWindow
    override val tailComplete: Boolean get() = inner.tailComplete
    override val levels: LiftReadout? get() = inner.levels
    // Per utterance: whether its stream began and whether it showed any word.
    private var begun = false
    private var words = false
    override fun begin(): Boolean = inner.begin().also {
        if (it) { stats.streamBegun(); begun = true; words = false } else stats.streamNotBegun()
    }
    override fun frame(pcm: ShortArray, offset: Int, count: Int, balanceDb: Float?): OfflineDictationPipeline.Observation.Partial? {
        return counted { inner.frame(pcm, offset, count, balanceDb) }
    }
    // The interface defaults to null: without this the tail flush would never run.
    override fun finish() = counted { inner.finish() }
    override fun finish(late: (OfflineDictationPipeline.Observation.Partial) -> Unit) =
        counted { inner.finish { stats.streamWords(); late(it) } }
    private fun counted(read: () -> OfflineDictationPipeline.Observation.Partial?): OfflineDictationPipeline.Observation.Partial? {
        val failedBefore = inner.failed
        return read().also {
            if (it != null) { stats.streamWords(); words = true }
            if (!failedBefore && inner.failed) stats.streamFailed()
        }
    }
    override fun reset() {
        // Read the levels before the inner reset clears the utterance's energy count.
        if (begun) stats.streamUtterance(inner.levels, words)
        begun = false
        words = false
        inner.reset()
        stats.streamEnded()
    }
}

/** The `dictation_status` additions to `dictation status`. Recognized words appear only while [json]'s grant holds. */
internal object DictationLiveReport {
    const val TOOL = "dictation_status"
    const val DEFAULT_SENTENCES = 5
    const val MAX_SENTENCES = 20
    private const val MAX_TEXT = 500
    const val MODEL_ID = "sherpa-onnx-streaming-zipformer-korean-2024-06-16"
    const val DESCRIPTION = "Read dictation state without opening or changing anything: shipped wkhush-only mode (asr_mode), capture, " +
        "input mode, processing line, live rows, last saved sentences and counters. Never starts or stops the microphone and returns no audio. " +
        "Recognized words are included only while the owner's Settings switch \"MCP 창 캡처 허용\" is on; otherwise counts, lengths and times. " +
        "The local clip ring shows only counts, bytes and the newest file name, never audio or clip text."

    /** `limit` alone, an integer; null = bad arguments. */
    fun limit(args: JSONObject): Int? = when {
        args.length() == 0 -> DEFAULT_SENTENCES
        args.length() == 1 && (args.opt("limit") is Int || args.opt("limit") is Long) ->
            (args.opt("limit") as Number).toLong().coerceIn(0, MAX_SENTENCES.toLong()).toInt()
        else -> null
    }

    data class Model(val downloadingBytes: Long?, val presentBytes: Long, val totalBytes: Long, val ready: Boolean,
        val id: String = MODEL_ID)
    data class Sentence(val atMs: Long, val text: String)
    data class Inputs(val model: Model, val engineLoaded: Boolean, val active: Boolean, val mode: DictationStereoTrial.Mode?,
        val backlog: DictationBacklogMonitor.Level, val queueLost: Boolean, val stats: DictationLiveStats.Snapshot,
        val saved: List<Sentence>?, val versionCode: Long, val nowMs: Long,
        val clips: DictationClipSummary? = null)

    /** [grant] is null while the owner's switch is off, else its generation: a change while building withholds the words. */
    fun json(inputs: Inputs, grant: () -> Long?): JSONObject {
        val before = grant()
        val out = build(inputs, before != null)
        return if (before != null && grant() != before) build(inputs, false) else out
    }

    private fun build(i: Inputs, words: Boolean): JSONObject {
        fun spoken(line: JSONObject, text: String, speaker: Int? = null) = line.put("speaker", speaker ?: JSONObject.NULL)
            .put("text", if (words) text.take(MAX_TEXT) else JSONObject.NULL).put("chars", text.length)
        val downloading = i.model.downloadingBytes
        val started = i.stats.startedAtMs != null
        val mode = i.mode.takeIf { i.active }
        return JSONObject()
            .put("live_model", JSONObject()
                .put("state", when { downloading != null -> "downloading"; i.model.ready -> "ready"; else -> "absent" })
                .put("id", i.model.id)
                .put("percent", downloading?.let { it * 100 / i.model.totalBytes } ?: JSONObject.NULL)
                .put("bytes", downloading ?: i.model.presentBytes).put("total_bytes", i.model.totalBytes))
            .put("live_engine_loaded", i.engineLoaded)
            .put("live_stream", JSONObject()
                .put("state", if (i.active && i.stats.streamOpen) "streaming" else "idle")
                .put("idle_reason", when {
                    !i.active -> "dictation_off"
                    i.stats.streamOpen -> null
                    // Shipped wkhush-only policy: no external sentence model is part of the session.
                    else -> "external_asr_off"
                } ?: JSONObject.NULL)
                .put("streams_begun", if (started) i.stats.streamsBegun else JSONObject.NULL)
                .put("word_updates", if (started) i.stats.wordUpdates else JSONObject.NULL)
                .put("failures", if (started) i.stats.streamFailures else JSONObject.NULL)
                .put("input_level_dbfs", i.stats.inputDbfs ?: JSONObject.NULL)
                .put("lift_db", i.stats.liftDb ?: JSONObject.NULL)
                .put("silent_streams", if (started) i.stats.silentStreams else JSONObject.NULL)
                .put("streams_not_begun", if (started) i.stats.streamsNotBegun else JSONObject.NULL))
            .put("dictation_active", i.active)
            .put("asr_mode", DictationAsrPolicy.WIRE_NAME)
            // Pure-token wkhush syllable decoder (.wkdec) diagnostics: MCP JSON only, never UI text.
            .put("decoder_status", WkhushDecoderStatus.json())
            // Metric only: Silero VAD probability never gates syllables, tokens or their collection.
            // Null while dictation is off (a last score never outlives the session).
            .put("vad_probability", (if (i.active) i.stats.vadProbability else null) ?: JSONObject.NULL)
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
                spoken(JSONObject().put("lane", it.lane.name.lowercase(Locale.ROOT)).put("utterance", it.utterance)
                    .put("state", if (it.correcting) "correcting" else "live"), it.text, it.speaker)
                    .put("revision", it.revision).put("age_ms", (i.nowMs - it.changedAtMs).coerceAtLeast(0))
            }))
            .put("saved_sentences", i.saved?.let { saved -> JSONArray(saved.map { spoken(JSONObject().put("at_ms", it.atMs), it.text) }) }
                ?: JSONObject.NULL)
            .put("clip_ring", i.clips?.toJson() ?: JSONObject.NULL)
            .put("counters", if (!started) JSONObject.NULL else JSONObject().put("since_ms", i.stats.startedAtMs)
                .put("live_updates", i.stats.liveUpdates).put("finals", i.stats.finals).put("finals_from_live_words", i.stats.finalsFromLive)
                .put("dropped_clips", i.stats.droppedClips)
                .put("dropped_bracket_remark", i.stats.droppedBracketRemark)
                .put("dropped_archive_refusal", i.stats.droppedArchiveRefusal)
                .put("dropped_no_live", i.stats.droppedNoLive)
                .put("merged_filler", i.stats.mergedFiller)
                .put("from_live_decode_null", i.stats.fromLiveDecodeNull)
                .put("final_limit_hits", i.stats.finalLimitHits)
                .put("collapsed_repeat_loop", i.stats.collapsedRepeatLoop)
                .put("collapsed_repeat_last", i.stats.collapsedRepeatLast)
                .put("whisper_won", i.stats.whisperWon)
                .put("sensevoice_won", i.stats.senseVoiceWon)
                .put("alt_preserved", i.stats.altPreserved)
                // The same additive counters grouped by the worker thread that observes them.
                .put("reason_threads", JSONObject().apply {
                    for (tag in DictationLiveStats.ThreadTag.entries) put(tag.key, JSONObject().apply {
                        for (reason in DictationLiveStats.Reason.entries)
                            if (reason.thread == tag) put(reason.key, i.stats.reason(reason))
                    })
                }))
            .put("version_code", i.versionCode)
    }
}
