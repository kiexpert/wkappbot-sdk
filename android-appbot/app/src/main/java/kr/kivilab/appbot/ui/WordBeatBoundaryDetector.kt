package kr.kivilab.appbot.ui

/**
 * Worker-owned acoustic timing hint, not a linguistic segmenter. A sufficiently
 * long valley after accepted speech may justify asking the real decoder for a
 * provisional prefix sooner. It never invents text, silence labels or speakers.
 *
 * One call per 20 ms PCM frame and the existing VAD result. Only scalar timing
 * and envelope statistics are retained; no audio, FFT or token is modified.
 */
internal class WordBeatBoundaryDetector {
    private var referenceEnergy = 0
    private var pulseAge = 0
    private var gapFrames = 0
    private var activeFrames = 0
    private var havePulse = false
    private var cueInGap = false
    private var syllableFrames = DEFAULT_PERIOD
    private var observations = 0

    /** Advisory period in 20 ms units, null until an actual pulse pair is observed. */
    val estimatedSyllableFrames: Int?
        get() = syllableFrames.takeIf { observations > 0 }

    /**
     * True at most once per candidate valley. The caller may ignore the cue
     * under load or authorization changes. Frame boundaries must come from the
     * existing capture worker; reset before a new utterance or route.
     */
    fun observe(frame: ShortArray, voiced: Boolean): Boolean {
        require(frame.size == FRAME_SAMPLES)
        var energy = 0
        for (sample in frame) {
            val value = sample.toInt()
            energy += if (value < 0) -value else value
        }
        energy /= FRAME_SAMPLES
        if (havePulse) pulseAge = minOf(pulseAge + 1, MAX_PERIOD + 1)
        // Relative valley aids softly voiced speech during VAD hangover.
        // Silence by itself is never a word or syllable.
        val valley = !voiced || (referenceEnergy > 0 && energy * 4 <= referenceEnergy)
        if (valley) {
            gapFrames = minOf(gapFrames + 1, MAX_GAP)
            // A gap appreciably longer than a typical within-syllable dip is
            // a candidate only. Keep the first guess conservative until rhythm
            // has been observed; use hysteresis via cueInGap.
            val threshold = ((syllableFrames * 3 + 3) / 4).coerceIn(MIN_WORD_GAP, MAX_WORD_GAP)
            if (!cueInGap && activeFrames >= MIN_ACTIVITY && gapFrames >= threshold) {
                cueInGap = true
                return true
            }
            // Adapt to abrupt level changes (e.g. a quieter speaker), but never
            // let a true VAD-negative gap seed a pulse.
            if (gapFrames >= MAX_GAP && voiced && energy > 0) referenceEnergy = energy
            return false
        }
        if (!havePulse || gapFrames >= MIN_DIP) {
            if (havePulse && !cueInGap && pulseAge in MIN_PERIOD..MAX_PERIOD) {
                syllableFrames = if (observations == 0) pulseAge
                    else (syllableFrames * 3 + pulseAge + 2) / 4
                observations = minOf(observations + 1, 255)
            }
            havePulse = true
            pulseAge = 0
        }
        if (cueInGap || gapFrames >= MAX_GAP) activeFrames = 0
        cueInGap = false
        gapFrames = 0
        activeFrames = minOf(activeFrames + 1, MIN_ACTIVITY)
        referenceEnergy = if (referenceEnergy == 0) energy
            else (referenceEnergy * 7 + energy + 4) / 8
        return false
    }

    fun reset() {
        referenceEnergy = 0
        pulseAge = 0
        gapFrames = 0
        activeFrames = 0
        havePulse = false
        cueInGap = false
        syllableFrames = DEFAULT_PERIOD
        observations = 0
    }

    private companion object {
        const val FRAME_SAMPLES = 320
        const val MIN_PERIOD = 5
        const val MAX_PERIOD = 23
        const val DEFAULT_PERIOD = 10
        const val MIN_DIP = 2
        const val MIN_WORD_GAP = 4
        const val MAX_WORD_GAP = 12
        const val MAX_GAP = 16
        const val MIN_ACTIVITY = 8 // 160 ms accepted non-valley activity
    }
}
