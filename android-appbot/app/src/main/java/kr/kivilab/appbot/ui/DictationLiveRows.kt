package kr.kivilab.appbot.ui

/** Presentation-only snapshots. Stream IDs must be stable, genuine producer IDs, not guessed
 * speaker labels. Null means the existing single unclassified capture route. Ordering is input
 * order (producer keeps stream creation order); replacements never edit or join archive rows. */
internal object DictationLiveRows {
    /** A provider-owned utterance lifecycle, not inferred from a missing token.
     * Legacy single-stream snapshots retain their existing UNSPECIFIED behavior. */
    enum class SourceState { UNSPECIFIED, ACTIVE, ENDED }

    /** A current producer observation, never a remembered association. Only the
     * authorized capture provider may attach actual progress to its genuine key.
     * A null key explicitly represents unassigned sound, not a new speaker. */
    data class Row(val streamId: String?, val view: LocalCaptionPreview.View,
        val progress: DictationLiveProgress? = null,
        val sourceState: SourceState = SourceState.UNSPECIFIED,
        // Optional provider-owned transient track ID and a real, provisional
        // speaker association. No UI-generated IDs or last-row guesses.
        val trackId: String? = null,
        val provisionalStreamId: String? = null,
        // An anonymous session-local alias from the producer, never a raw
        // stream identifier or guessed personal identity.
        val speakerLabel: String? = null,
        // Provider-confirmed speech candidate identity, not merely a fluctuating
        // acoustic/noise track. Only an explicit actual hint opens another row.
        val speakerCandidate: Boolean = false,
        // Presentation-only ordinal; never written into archive/IME/provider IDs.
        val unknownOrdinal: Int? = null,
        // A worker-observed VAD utterance ordinal, not a speaker/route identity.
        // Only the actual single-route utterance adapter supplies this field.
        val utteranceOrdinal: Long? = null,
        /** The sentence ended and only awaits its final text: nothing spoken after it may be drawn on this row. */
        val finished: Boolean = false) {
        val displayStreamId: String? get() = streamId ?: provisionalStreamId
        val hasSpeakerHint: Boolean get() = displayStreamId != null || (speakerCandidate && !trackId.isNullOrBlank())
        fun providerSpeakerLabel(): String? {
            val label = speakerLabel?.takeIf { displayStreamId != null &&
                it.isNotBlank() && it.length <= 24 && it.none { c -> c.isISOControl() } } ?: return null
            return if (streamId == null) label.removeSuffix("?") + "?" else label
        }
        fun displaySpeakerLabel(): String = providerSpeakerLabel() ?: if (unknownOrdinal == 0) "언논" else "언논 ${unknownOrdinal ?: 1}"
        val key: String get() = displayStreamId?.let { "live:source:$it" }
            ?: trackId?.takeIf { hasSpeakerHint }?.let { "live:track:$it" }
            ?: utteranceOrdinal?.takeIf { it > 0 && trackId == null }?.let { "live:utterance:$it" }
            // One unassigned acoustic slot must not share an actual single-route
            // text row key when an independent acoustic-only track arrives later.
            ?: "live:unassigned-acoustic".takeIf { !trackId.isNullOrBlank() && !hasText }
            ?: "live:unclassified"
        val unknownIdentity: String get() = if (hasSpeakerHint)
            trackId?.takeIf { it.isNotBlank() }?.let { "track:$it" } ?: key else "unclassified"
        val hasText: Boolean get() = (view.stable + view.tentative).isNotBlank()
        fun displayProgress(): DictationLiveProgress? = progress.takeUnless { hasText }
        fun showProgress(): Boolean = !hasText && (progress != null || sourceState == SourceState.ACTIVE)
    }

    /** Immutable UI-only provider seam: genuine per-stream text, or a non-text recognition
     * progress marker from the one existing unclassified route. No archive/IME side effects. */
    enum class RunningStage(val label: String) {
        COLLECTING("음향 수집 중"), RECOGNIZING("인식 중"), ACOUSTIC_REVIEW("음향 검토 중")
    }
    fun runningStages(decoder: DictationLiveProgress?, captureObserved: Boolean,
        working: DictationWorkerTiming.Stage?): List<RunningStage> = buildList {
        if (captureObserved || decoder?.stage == DictationLiveProgress.Stage.COLLECTING) add(RunningStage.COLLECTING)
        when (working) {
            DictationWorkerTiming.Stage.PLAIN_ASR, DictationWorkerTiming.Stage.LEXICAL_ASR,
            DictationWorkerTiming.Stage.LIVE_PREVIEW -> add(RunningStage.RECOGNIZING)
            DictationWorkerTiming.Stage.ACOUSTIC_HINT -> add(RunningStage.ACOUSTIC_REVIEW)
            // Fast per-frame VAD and archive timing are diagnostic-only; avoid
            // flickering existing row status labels.
            DictationWorkerTiming.Stage.VAD, DictationWorkerTiming.Stage.ARCHIVE, null -> Unit
        }
    }
    data class Snapshot(val rows: List<Row>, val progress: DictationLiveProgress?, val captureActive: Boolean = false,
        val stages: List<RunningStage> = emptyList(),
        /** One-line numbers badge from the same capture; null when the producer has none. */
        val badge: DictationStatusBadge.Model? = null) {
        fun displayRows(): List<Row> = project(rows)
        fun displayProgress(): DictationLiveProgress? {
            val current = displayRows()
            if (current.isEmpty()) return progress
            // Preserve the existing non-text acoustic backdrop for the real
            // single VAD utterance, never global queued/unassigned evidence.
            return current.singleOrNull()?.takeIf { it.utteranceOrdinal != null && !it.hasText }?.progress
        }
        /** Render the fallback through the very same keyed row as a current preview,
         * not a second composable slot. Never join global queue progress to text. */
        fun renderRows(): List<Row> = displayRows().ifEmpty {
            if (showProgressSlot()) listOf(Row(null, LocalCaptionPreview.View("", ""),
                progress, SourceState.ACTIVE)) else emptyList()
        }
        data class UnassignedTail(val hostKey: String, val progress: DictationLiveProgress)
        /** Layout-only placement. Do not alter provider rows, keys, text or
         * attached source evidence. Unknown acoustic code can visually follow
         * the last active named row until its own genuine association arrives. */
        fun unassignedTail(): UnassignedTail? {
            val current = renderRows()
            val unknown = current.lastOrNull { !it.hasSpeakerHint && !it.hasText &&
                it.progress?.stage == DictationLiveProgress.Stage.UNCLASSIFIED } ?: return null
            val evidence = unknown.progress ?: return null
            if (DictationChatPresentation.displayAcoustic(evidence) == null) return null
            val host = current.lastOrNull { (it.hasSpeakerHint || it.hasText) &&
                it.sourceState == SourceState.ACTIVE && !it.finished } ?: return null
            return UnassignedTail(host.key, evidence)
        }
        fun presentationRows(): List<Row> {
            val current = renderRows()
            if (unassignedTail() == null &&
                current.none { (it.hasSpeakerHint || it.hasText) && it.sourceState == SourceState.ACTIVE && !it.finished }) return current
            return current.filterNot { !it.hasSpeakerHint && !it.hasText &&
                (it.progress?.stage == DictationLiveProgress.Stage.UNCLASSIFIED ||
                    it.key == "live:unassigned-acoustic") }
        }
        /** A neutral slot is present only for a real active, authorized capture.
         * Genuine text rows keep their priority and do not gain a phantom speaker. */
        fun showProgressSlot(): Boolean = displayRows().isEmpty() && (captureActive || progress != null)
    }

    /** Session-local display aliases; they never establish physical speaker identity.
     * Track identity wins over temporary source keys so a provisional relocation
     * keeps its ordinal. A missing snapshot resets this UI-only session cache. */
    class UnknownAliases {
        private val assigned = linkedMapOf<String, Int>()
        fun project(snapshot: Snapshot?): List<Row> {
            if (snapshot == null) {
                assigned.clear()
                return emptyList()
            }
            return snapshot.presentationRows().map { row ->
                if (row.providerSpeakerLabel() != null) row else {
                    val ordinal = assigned[row.unknownIdentity] ?: run {
                        // Bounded cache: never invent/reuse a distinct ordinal after
                        // exhaustion; use unnumbered existing provider label instead.
                        if (assigned.size >= 1024) 0 else (assigned.size + 1).also {
                            assigned[row.unknownIdentity] = it
                        }
                    }
                    row.copy(unknownOrdinal = ordinal)
                }
            }
        }
    }

    // Current capture observation is UI-only and explicitly unclassified.
    // Before the first VAD decision it may populate only the neutral slot.
    // Once collecting, keep the authoritative source-local decoder progress.
    fun selectProgress(decoder: DictationLiveProgress?, backlogged: Boolean,
        capture: () -> DictationLiveProgress?): DictationLiveProgress? =
        if (decoder == null || (decoder.stage == DictationLiveProgress.Stage.DECODING && backlogged))
            capture()?.takeIf { it.stage == DictationLiveProgress.Stage.UNCLASSIFIED } ?: decoder
        else decoder

    fun project(input: List<Row>): List<Row> {
        // Complete current authorized provider snapshot. An ongoing source must
        // remain ACTIVE across empty token updates/internal decode chunks; ENDED
        // requires actual source-local end evidence. No UI cache resurrects a
        // revoked/missing source or archives/merges utterances. Last update wins,
        // but the original insertion order/row key is retained.
        // Only a genuine stable track may move between provisional and verified
        // speakers. Discard older snapshots for that track before row grouping.
        val lastTrackIndex = HashMap<String, Int>()
        input.forEachIndexed { index, row ->
            row.trackId?.takeIf { it.isNotBlank() }?.let { lastTrackIndex[it] = index }
        }
        val ordered = linkedMapOf<String, Row>()
        for ((index, row) in input.withIndex()) {
            if (row.trackId != null && (row.trackId.isBlank() || lastTrackIndex[row.trackId] != index)) continue
            if (row.streamId != null && row.streamId.isBlank()) continue
            if (row.provisionalStreamId != null &&
                (row.provisionalStreamId.isBlank() || row.trackId.isNullOrBlank())) continue
            if (row.sourceState != SourceState.ENDED && (row.hasText || row.showProgress())) ordered[row.key] = row
            else if (row.trackId == null || ordered[row.key]?.trackId == row.trackId) ordered.remove(row.key)
        }
        return ordered.values.toList()
    }
}

/** Presentation only. Current archive and single live microphone have no verified
 * speaker name. Genuine producer IDs still key independent rows; an opaque ID is
 * not a name or proof of a person's identity. */
internal object DictationChatPresentation {
    enum class State { FINAL, PARTIAL, WAITING, UNCLASSIFIED, COLLECTING, DECODING }
    data class Line(val stable: String, val tentative: String, val state: State, val acoustic: Boolean = false,
        val speakerLabel: String? = null,
        // Provider-confirmed speech candidate identity, not merely a fluctuating
        // acoustic/noise track. Only an explicit actual hint opens another row.
        val speakerCandidate: Boolean = false,
        // Presentation-only ordinal; never written into archive/IME/provider IDs.
        val unknownOrdinal: Int? = null) {
        // Identity is independent of recognition state. Anonymous is the existing
        // unclassified route, not a newly identified person.
        val prefix: String get() = "${speakerLabel ?: "익명"} : " + if (acoustic) "=" else ""
        val text: String get() = stable + tentative
    }
    /** Only the finalized archive presenter may request a visual sentence terminator.
     * Original entry, review eligibility, edit value and IME content stay intact. */
    fun confirmed(text: String, finalizedSentence: Boolean = false, speakerLabel: String? = null): Line {
        val end = text.indexOfLast { !it.isWhitespace() }
        val tail = if (end >= 0) text.substring(0, end + 1)
            .trimEnd { it in "”’)]」』" || it.code == 34 || it.code == 39 } else ""
        val punctuated = tail.lastOrNull()?.let { it in ".!?…。！？" } == true
        val display = if (finalizedSentence && end >= 0 && !punctuated)
            text.substring(0, end + 1) + "." + text.substring(end + 1) else text
        return Line(display, "", State.FINAL, speakerLabel = speakerLabel)
    }
    fun live(row: DictationLiveRows.Row) = Line(row.view.stable, row.view.tentative, State.PARTIAL,
        speakerLabel = row.displaySpeakerLabel())
    /** Only producer-attached current-row evidence may accompany a text hypothesis.
     * The global capture/worker preview may belong to a different queued utterance. */
    fun attachedAcoustic(row: DictationLiveRows.Row): String? =
        row.progress?.takeIf { row.hasText && row.sourceState == DictationLiveRows.SourceState.ACTIVE &&
            (it.stage != DictationLiveProgress.Stage.UNCLASSIFIED ||
                (row.hasSpeakerHint && !row.trackId.isNullOrBlank())) }
            ?.let { displayAcoustic(it) }
    fun pending(progress: DictationLiveProgress?, speakerLabel: String? = "언논 1"): Line {
        if (progress == null) return Line("", "(대기 중)…", State.WAITING, speakerLabel = speakerLabel)
        val code = displayAcoustic(progress)
        val state = when (progress.stage) {
            DictationLiveProgress.Stage.UNCLASSIFIED -> State.UNCLASSIFIED
            DictationLiveProgress.Stage.COLLECTING -> State.COLLECTING
            DictationLiveProgress.Stage.DECODING -> State.DECODING
        }
        return if (code == null) {
            val placeholder = if (state == State.UNCLASSIFIED) "(대기 중)…" else "(속기 중)…"
            Line("", placeholder, state, speakerLabel = speakerLabel)
        } else Line("", code, state, acoustic = true, speakerLabel = speakerLabel)
    }

    /** Display only two recent provisional chunks, each bounded in width. Full
     * source-owned glyph evidence remains intact in progress.shorthand. A question
     * mark denotes an acoustic timing candidate, never a confirmed word boundary. */
    fun displayAcoustic(progress: DictationLiveProgress): String? {
        val glyphs = progress.shorthand
        if (glyphs.isEmpty() || encodeAcoustic(glyphs) == null) return null
        val cuts = progress.candidateBreaks.filter { it in 1 until glyphs.length }.distinct().sorted()
        val start = cuts.lastOrNull() ?: 0
        val current = checkNotNull(encodeAcoustic(glyphs.substring(start).takeLast(12)))
        if (start == 0) return current
        val before = cuts.getOrNull(cuts.lastIndex - 1) ?: 0
        val previous = checkNotNull(encodeAcoustic(glyphs.substring(before, start).takeLast(12)))
        return "$previous ? =$current"
    }

    /** The code as the row shows it: status words and sound codes stand in parentheses, recognized words do not. */
    fun shownCode(code: String): String = "(=$code)"

    /** A row that already has words: its state and the newest acoustic code share one pair of parentheses at the line end. */
    fun wordsState(code: String?): String = if (code == null) "(미확정)" else "(미확정 =$code)"

    /** Code of the newest acoustic chunk only, at most 6 glyphs. The unassigned tail is used only when the row
     * has no progress of its own. Null for a finished or ended row or without evidence. UI-only; never counted as a word. */
    fun liveTail(row: DictationLiveRows.Row, unassigned: DictationLiveProgress?): String? {
        if (row.finished) return null
        val own = row.progress
        val source = if (own != null) own.takeIf { row.sourceState == DictationLiveRows.SourceState.ACTIVE }
            else unassigned.takeIf { row.sourceState != DictationLiveRows.SourceState.ENDED }
        val glyphs = source?.shorthand?.takeIf { it.isNotEmpty() } ?: return null
        val cuts = checkNotNull(source).candidateBreaks.filter { it in 1 until glyphs.length }.distinct().sorted()
        val start = cuts.lastOrNull() ?: 0
        return encodeAcoustic(glyphs.substring(start).takeLast(6))
    }

    fun rhythmLabel(progress: DictationLiveProgress?): String? =
        progress?.estimatedSyllableFrames?.takeIf { it in 5..23 }?.let { "추정 박자 ${it * 20}ms" }

    // Lossless UI-only compression of real acoustic bins; never phonetic output.
    fun encodeAcoustic(glyphs: String): String? = CompactAcousticDisplayCodec.encode(glyphs)
    fun decodeAcoustic(code: String): String? = CompactAcousticDisplayCodec.decode(code)

}

/** Decorative neutral shadow only. Never changes foreground, line metrics or
 * source identity. If independent text contrast cannot be established, omit it. */
internal object DictationNeutralShadow {
    data class Appearance(val alpha: Float, val blurDp: Float, val offsetDp: Float)
    fun appearance(surface: Float, foreground: Float, fontScale: Float): Appearance? {
        if (surface !in 0f..1f || foreground !in 0f..1f || !fontScale.isFinite() || fontScale <= 0f) return null
        val contrast = (maxOf(surface, foreground) + .05f) / (minOf(surface, foreground) + .05f)
        if (contrast < 4.5f) return null
        // Smaller blur at larger type sizes prevents a broad outline/glow.
        val scale = fontScale.coerceAtLeast(1f)
        return Appearance(if (surface < .5f) .24f else .30f, (.65f / scale).coerceAtLeast(.25f), .25f)
    }
}

/** Endpoint recognizer's actual VAD-buffer/decode phase, not a text hypothesis or speaker ID.
 * Quantized retained buffer duration avoids a UI snapshot for every 20 ms block. */
internal data class DictationLiveProgress(val stage: Stage, val tenths: Int, val shorthand: String = "",
    // Candidate glyph boundaries are not verified words or text timestamps.
    val candidateBreaks: List<Int> = emptyList(), val estimatedSyllableFrames: Int? = null) {
    enum class Stage { UNCLASSIFIED, COLLECTING, DECODING }
    companion object {
        fun unclassified(shorthand: String) = DictationLiveProgress(Stage.UNCLASSIFIED, shorthand.length, shorthand)
        fun collecting(frames: Int, shorthand: String = "", breaks: List<Int> = emptyList(), rhythm: Int? = null) =
            DictationLiveProgress(Stage.COLLECTING, frames / 5, shorthand, breaks, rhythm)
        fun decoding(retainedSamples: Int, shorthand: String = "", breaks: List<Int> = emptyList(), rhythm: Int? = null) =
            DictationLiveProgress(Stage.DECODING, retainedSamples / 1600, shorthand, breaks, rhythm)
    }
}

/** Non-linguistic live acoustic notation. One glyph per 100ms of the existing
 * VAD utterance, plus a provisional glyph for its incomplete final block.
 * Encodes mean absolute signal strength and zero-crossing density only; not
 * a phoneme, whispered character, speech classifier or speaker identity.
 * No PCM/FFT/ASR, threshold affects display alone. Worker-owned and reset with
 * the utterance. The existing 18s endpoint bound yields at most 181 glyphs
 * (one extra partial block only when the retained lead-in is under 100ms). */
internal class LiveAcousticShorthand {
    private val glyphs = StringBuilder(181)
    private val candidateBreaks = ArrayList<Int>()
    private var pendingBreak = false
    private var absolute = 0L
    private var crossings = 0
    private var samples = 0
    private var previous = 0
    private var frames = 0

    fun offer(frame: ShortArray, offset: Int = 0, count: Int = frame.size) {
        require(offset >= 0 && count > 0 && offset <= frame.size - count)
        for (i in offset until offset + count) {
            val x = frame[i].toInt()
            absolute += kotlin.math.abs(x)
            if (x != 0) {
                if (previous != 0 && (x < 0) != (previous < 0)) crossings++
                previous = x
            }
            samples++
        }
        frames++
        if (frames == 5) finishBlock()
    }

    /** Commit a partial lead-in block when the first VAD-positive frame arrives.
     * The preceding acoustic signal is not labeled as speech. */
    fun finishBlock() {
        if (frames == 0) return
        glyphs.append(glyph())
        if (pendingBreak) recordCandidateBreak()
        absolute = 0; crossings = 0; samples = 0; frames = 0; previous = 0
    }

    /** The detector's actual valley cue is projected onto the next existing
     * completed glyph. Do not split/flush a basic measurement or alter PCM. */
    fun markCandidateBoundary() {
        if (frames == 0) recordCandidateBreak() else pendingBreak = true
    }

    private fun recordCandidateBreak() {
        pendingBreak = false
        val end = glyphs.length
        if (end > 0 && candidateBreaks.lastOrNull() != end) candidateBreaks.add(end)
    }

    fun boundaries(): List<Int> = candidateBreaks.toList()

    private fun glyph(): Char {
        val mean = if (samples == 0) 0L else absolute / samples
        if (mean < 32) return '·'
        val strength = when { mean < 128 -> 0; mean < 512 -> 1; mean < 2048 -> 2; else -> 3 }
        // High crossing density is a texture cue only, never a whisper label.
        return if (crossings * 8 > samples) "⠁⠃⠇⡇"[strength] else "▁▂▃▄"[strength]
    }

    fun snapshot(): String = if (frames == 0) glyphs.toString() else glyphs.toString() + glyph()

    fun clear() {
        // Only non-linguistic display glyphs; no PCM or text retained.
        glyphs.setLength(0)
        candidateBreaks.clear()
        pendingBreak = false
        absolute = 0; crossings = 0; samples = 0; frames = 0; previous = 0
    }
}

/** Idle-route acoustic activity only. Preserve the existing feature definition,
 * publish once per complete 100ms block, and keep a rolling display of at most
 * 12 glyphs. A silent/near-silent block clears the entire preview; no extra PCM
 * buffer, speaker assignment, speech admission or persistent record. */
internal class UnclassifiedAcousticWindow(private val publish: (DictationLiveProgress?) -> Unit) {
    private val block = LiveAcousticShorthand()
    private val recent = StringBuilder(12)
    private var frames = 0

    fun offer(frame: ShortArray) {
        block.offer(frame)
        if (++frames < 5) return
        val glyph = block.snapshot().single()
        block.clear()
        frames = 0
        if (glyph == '·') {
            recent.setLength(0)
            publish(null)
            return
        }
        if (recent.length == 12) recent.deleteCharAt(0)
        recent.append(glyph)
        publish(DictationLiveProgress.unclassified(recent.toString()))
    }

    fun clear() {
        block.clear()
        recent.setLength(0)
        frames = 0
    }
}
