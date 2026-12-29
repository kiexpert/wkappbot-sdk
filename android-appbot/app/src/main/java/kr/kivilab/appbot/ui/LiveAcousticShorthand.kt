package kr.kivilab.appbot.ui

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
