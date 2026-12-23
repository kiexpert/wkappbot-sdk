package kr.kivilab.appbot.ui

/** Presentation-only snapshots. Stream IDs must be stable, genuine producer IDs, not guessed
 * speaker labels. Null means the existing single unclassified capture route. Ordering is input
 * order (producer keeps stream creation order); replacements never edit or join archive rows. */
internal object DictationLiveRows {
    data class Row(val streamId: String?, val view: LocalCaptionPreview.View) {
        val key: String get() = streamId?.let { "live:source:$it" } ?: "live:unclassified"
    }

    /** Immutable UI-only provider seam: genuine per-stream text, or a non-text recognition
     * progress marker from the one existing unclassified route. No archive/IME side effects. */
    data class Snapshot(val rows: List<Row>, val progress: DictationLiveProgress?) {
        fun displayRows(): List<Row> = project(rows)
        fun displayProgress(): DictationLiveProgress? = progress.takeIf { displayRows().isEmpty() }
    }

    fun project(input: List<Row>): List<Row> {
        // Each producer snapshot may contain one update per stream. Last update wins,
        // but the original insertion order/row key is retained.
        val ordered = linkedMapOf<String, Row>()
        for (row in input) {
            if (row.streamId != null && row.streamId.isBlank()) continue
            if ((row.view.stable + row.view.tentative).isNotBlank()) ordered[row.key] = row
            else ordered.remove(row.key)
        }
        return ordered.values.toList()
    }
}

/** Endpoint recognizer's actual VAD-buffer/decode phase, not a text hypothesis or speaker ID.
 * Quantized retained buffer duration avoids a UI snapshot for every 20 ms block. */
internal data class DictationLiveProgress(val stage: Stage, val tenths: Int, val shorthand: String = "") {
    enum class Stage { COLLECTING, DECODING }
    companion object {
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
