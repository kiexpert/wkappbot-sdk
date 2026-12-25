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
        val sourceState: SourceState = SourceState.UNSPECIFIED) {
        val key: String get() = streamId?.let { "live:source:$it" } ?: "live:unclassified"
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
            DictationWorkerTiming.Stage.PLAIN_ASR, DictationWorkerTiming.Stage.LEXICAL_ASR -> add(RunningStage.RECOGNIZING)
            DictationWorkerTiming.Stage.ACOUSTIC_HINT -> add(RunningStage.ACOUSTIC_REVIEW)
            // Fast per-frame VAD and archive timing are diagnostic-only; avoid
            // flickering existing row status labels.
            DictationWorkerTiming.Stage.VAD, DictationWorkerTiming.Stage.ARCHIVE, null -> Unit
        }
    }
    data class Snapshot(val rows: List<Row>, val progress: DictationLiveProgress?, val captureActive: Boolean = false,
        val stages: List<RunningStage> = emptyList()) {
        fun displayRows(): List<Row> = project(rows)
        fun displayProgress(): DictationLiveProgress? = progress.takeIf { displayRows().isEmpty() }
        /** Render the fallback through the very same keyed row as a current preview,
         * not a second composable slot. Never join global queue progress to text. */
        fun renderRows(): List<Row> = displayRows().ifEmpty {
            if (showProgressSlot()) listOf(Row(null, LocalCaptionPreview.View("", ""),
                progress, SourceState.ACTIVE)) else emptyList()
        }
        /** A neutral slot is present only for a real active, authorized capture.
         * Genuine text rows keep their priority and do not gain a phantom speaker. */
        fun showProgressSlot(): Boolean = displayRows().isEmpty() && (captureActive || progress != null)
    }

    // Current capture observation is UI-only; keep authoritative decoder
    // progress when it is collecting or no newer accepted frame is queued.
    fun selectProgress(decoder: DictationLiveProgress?, backlogged: Boolean,
        capture: () -> DictationLiveProgress?): DictationLiveProgress? =
        if (decoder?.stage == DictationLiveProgress.Stage.DECODING && backlogged)
            capture()?.takeIf { it.stage == DictationLiveProgress.Stage.UNCLASSIFIED } ?: decoder
        else decoder

    fun project(input: List<Row>): List<Row> {
        // Complete current authorized provider snapshot. An ongoing source must
        // remain ACTIVE across empty token updates/internal decode chunks; ENDED
        // requires actual source-local end evidence. No UI cache resurrects a
        // revoked/missing source or archives/merges utterances. Last update wins,
        // but the original insertion order/row key is retained.
        val ordered = linkedMapOf<String, Row>()
        for (row in input) {
            if (row.streamId != null && row.streamId.isBlank()) continue
            if (row.sourceState != SourceState.ENDED && (row.hasText || row.showProgress())) ordered[row.key] = row
            else ordered.remove(row.key)
        }
        return ordered.values.toList()
    }
}

/** Presentation only. Current archive and single live microphone have no verified
 * speaker name. Genuine producer IDs still key independent rows; an opaque ID is
 * not a name or proof of a person's identity. */
internal object DictationChatPresentation {
    enum class State { FINAL, PARTIAL, WAITING, UNCLASSIFIED, COLLECTING, DECODING }
    data class Line(val stable: String, val tentative: String, val state: State, val acoustic: Boolean = false) {
        val prefix: String get() = if (state == State.WAITING) "" else if (state == State.UNCLASSIFIED) {
            if (acoustic) "미확정 음향 : =" else "미확정 음향 : "
        } else if (acoustic) "익명 : =" else "익명 : "
        val text: String get() = stable + tentative
    }
    fun confirmed(text: String) = Line(text, "", State.FINAL)
    fun live(row: DictationLiveRows.Row) = Line(row.view.stable, row.view.tentative, State.PARTIAL)
    /** Only producer-attached current-row evidence may accompany a text hypothesis.
     * The global capture/worker preview may belong to a different queued utterance. */
    fun attachedAcoustic(row: DictationLiveRows.Row): String? =
        row.progress?.takeIf { row.hasText && row.sourceState == DictationLiveRows.SourceState.ACTIVE &&
            it.stage != DictationLiveProgress.Stage.UNCLASSIFIED }
            ?.let { encodeAcoustic(it.shorthand) }
    fun pending(progress: DictationLiveProgress?): Line {
        if (progress == null) return Line("", "(대기 중)…", State.WAITING)
        val code = encodeAcoustic(progress.shorthand)
        val state = when (progress.stage) {
            DictationLiveProgress.Stage.UNCLASSIFIED -> State.UNCLASSIFIED
            DictationLiveProgress.Stage.COLLECTING -> State.COLLECTING
            DictationLiveProgress.Stage.DECODING -> State.DECODING
        }
        return if (code == null) {
            val placeholder = if (state == State.UNCLASSIFIED) "(대기 중)…" else "(속기 중)…"
            Line("", placeholder, state)
        } else Line("", code, state, acoustic = true)
    }

    // One byte per actual acoustic glyph, serialized as canonical URL-safe
    // Base64 without padding. The feature value uses intensity 1..4 in the
    // low bits, bit 4 for high crossing density, and zero for near-silence.
    // This is not a phonetic code. Unknown glyphs never become invented bits.
    private const val LOW = "▁▂▃▄"
    private const val HIGH = "⠁⠃⠇⡇"
    private val encoder = java.util.Base64.getUrlEncoder().withoutPadding()
    private val decoder = java.util.Base64.getUrlDecoder()
    fun encodeAcoustic(glyphs: String): String? {
        if (glyphs.isEmpty()) return null
        val tokens = ByteArray(glyphs.length)
        for ((i, glyph) in glyphs.withIndex()) {
            val low = LOW.indexOf(glyph)
            val high = HIGH.indexOf(glyph)
            val value = when {
                glyph == '·' -> 0
                low >= 0 -> low + 1
                high >= 0 -> 16 + high + 1
                else -> return null
            }
            tokens[i] = value.toByte()
        }
        return encoder.encodeToString(tokens)
    }

    fun decodeAcoustic(code: String): String? {
        if (code.isEmpty()) return null
        val tokens = try { decoder.decode(code) } catch (_: IllegalArgumentException) { return null }
        if (encoder.encodeToString(tokens) != code) return null
        return buildString(tokens.size) {
            for (token in tokens) {
                val glyph = when (val value = token.toInt() and 255) {
                    0 -> '·'
                    in 1..4 -> LOW[value - 1]
                    in 17..20 -> HIGH[value - 17]
                    else -> return null
                }
                append(glyph)
            }
        }
    }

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
internal data class DictationLiveProgress(val stage: Stage, val tenths: Int, val shorthand: String = "") {
    enum class Stage { UNCLASSIFIED, COLLECTING, DECODING }
    companion object {
        fun unclassified(shorthand: String) = DictationLiveProgress(Stage.UNCLASSIFIED, shorthand.length, shorthand)
        fun collecting(frames: Int, shorthand: String = "") = DictationLiveProgress(Stage.COLLECTING, frames / 5, shorthand)
        fun decoding(retainedSamples: Int, shorthand: String = "") = DictationLiveProgress(Stage.DECODING, retainedSamples / 1600, shorthand)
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
        absolute = 0; crossings = 0; samples = 0; frames = 0; previous = 0
    }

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

/** Pure follow-mode reducer. A growing tail alone never disables following. */
internal object DictationFollowPolicy {
    data class Mode(val following: Boolean = true, val manualScroll: Boolean = false)
    fun observe(mode: Mode, scrolling: Boolean, near: Boolean, automatic: Boolean): Mode = when {
        automatic -> mode
        scrolling -> Mode(near, manualScroll = true)
        mode.manualScroll -> Mode(near, manualScroll = false)
        else -> mode
    }
    fun nearTail(canScrollForward: Boolean, lastIndex: Int?, lastEnd: Int?, count: Int,
                 viewportEnd: Int, distance: Int): Boolean =
        !canScrollForward || (lastIndex != null && lastEnd != null &&
            lastIndex >= count - 2 && lastEnd <= viewportEnd + distance)
}
