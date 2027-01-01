package kr.kivilab.appbot.ui

import kotlin.math.exp
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Decides whether a finalized sentence's text and audio may enter the app-private clip ring.
 *
 * The ring is meant to hold the sound of spoken sentences. Two kinds of clips are kept out:
 *  - filler-only lines ("음", "음 어", the merged line "음, 어, 흠"): [DictationFillerFilter] already
 *    decides what a filler is, and the same judgment is reused here so a filler line never stores audio.
 *    Every other line, including short replies such as "네" and an empty text, goes to the acoustic
 *    test only.
 *  - clips with weak evidence of speech: shorter than the recognizer's own minimum utterance, near
 *    digital silence, only a brief transient, or a low-frequency periodic sound such as snoring or a
 *    hum (almost all of its active frames are low-frequency tones).
 *
 * Conservative by design: there is no snore audio benchmark yet, so a broadband whisper must pass.
 * Per 20 ms frame the DC mean is removed first (phone microphones carry a DC bias that would
 * otherwise look like a low tone), then:
 *  - an active frame is one whose level reaches 10 % of the 90th-percentile candidate frame level (a single
 *    pop or plosive cannot push the whisper body under the active floor) and an absolute floor;
 *  - the reference level is the 90th percentile of the candidate frames only (frames at or above
 *    [ACTIVE_ABS_FLOOR]), so digital-silence padding or long internal pauses do not pull it down to zero;
 *  - the clip is too quiet when that reference is below [MIN_FRAME_LEVEL_DBFS]
 *    (silence padding does not dilute a short whisper the way whole-clip RMS would);
 *  - a frame is a low-frequency tone when its one-pole low-band (< [LOWPASS_CUTOFF_HZ]) energy share is
 *    at least [LOW_BAND_MIN_SHARE] AND its lag-1 autocorrelation is at least [PERIODIC_MIN_R1].
 *    Whisper and fricatives are broadband noise (low-band share ~0.1, lag-1 correlation ~0); voiced
 *    speech has formants above the band. Only when at least [LOW_TONE_MIN_SHARE] of the active frames
 *    are such tones does the clip count as non-speech. Breath noise and whispers are both broadband,
 *    so a noisy clip is kept.
 *
 * Pure JVM, no Android types, no audio retained or logged; stateless and thread-safe; reads the
 * caller's PCM without changing it.
 */
internal object DictationClipSpeechGuard {
    enum class Verdict { KEEP, SKIP_FILLER, SKIP_NONSPEECH }

    /** Analysis frame: 20 ms at 16 kHz, the same frame length the offline VAD uses. */
    const val FRAME_MS = 20
    /** The VAD admits an utterance only after 5 speech frames (100 ms), and the retained utterance is at least 200 ms. */
    const val MIN_CLIP_MS = 100L
    /** Above-floor audio a kept clip must contain (three 20 ms frames; safe for a 100 ms single syllable). */
    const val MIN_ACTIVE_MS = 60L
    /** A clip whose reference (candidate-frame 90th percentile) level is below this is near digital silence (0 dBFS = full scale). */
    const val MIN_FRAME_LEVEL_DBFS = -64.0
    /** Absolute active-frame floor in 16-bit RMS units (about -66 dBFS). */
    const val ACTIVE_ABS_FLOOR = 16.0
    /** A frame is active when its RMS reaches this share of the 90th-percentile frame RMS. */
    const val ACTIVE_REF_SHARE = 0.10
    /** One-pole low-pass cutoff that splits the low band from the rest of the frame. */
    const val LOWPASS_CUTOFF_HZ = 450.0
    /** Low-band energy share of a frame at or above which the frame is low-band dominated. */
    const val LOW_BAND_MIN_SHARE = 0.85
    /** Lag-1 autocorrelation at or above which the frame is a periodic tone rather than noise. */
    const val PERIODIC_MIN_R1 = 0.90
    /** Share of active low-tone frames at which the clip is a low-frequency periodic sound, not speech. */
    const val LOW_TONE_MIN_SHARE = 0.85

    /** True when [text] is a filler-only line, raw ("음 어") or merged ("음, 어, 흠"). Never true for blank text. */
    fun isFillerText(text: String): Boolean {
        if (text.isBlank()) return false
        return DictationFillerFilter.fillerOnlyLine(text) != null || DictationFillerFilter.isFillerLine(text.trim())
    }

    /** Filler text first (counted separately), then the acoustic speech evidence of the clip. */
    fun evaluate(text: String, pcm: ShortArray, count: Int,
        sampleRateHz: Int = DictationClipFormat.SAMPLE_RATE_HZ): Verdict {
        if (isFillerText(text)) return Verdict.SKIP_FILLER
        return if (hasSpeechEvidence(pcm, count, sampleRateHz)) Verdict.KEEP else Verdict.SKIP_NONSPEECH
    }

    /** True when the clip is long, loud and varied enough to be speech rather than silence, a click or a low tone. */
    private fun hasSpeechEvidence(pcm: ShortArray, count: Int, sampleRateHz: Int): Boolean {
        if (count <= 0 || count > pcm.size || sampleRateHz <= 0) return false
        if (count * 1000L / sampleRateHz < MIN_CLIP_MS) return false
        val frame = max(1, sampleRateHz * FRAME_MS / 1000)
        val frames = count / frame
        if (frames == 0) return false

        // Frame levels use DC-removed samples: a constant offset or a constant frame carries no speech.
        val levels = DoubleArray(frames)
        for (f in 0 until frames) {
            val base = f * frame
            var sum = 0.0
            for (i in 0 until frame) sum += pcm[base + i].toInt()
            val mean = sum / frame
            var squares = 0.0
            for (i in 0 until frame) {
                val x = pcm[base + i].toInt() - mean
                squares += x * x
            }
            levels[f] = sqrt(squares / frame)
        }
        val reference = candidateReference(levels)
        if (reference <= 0.0) return false
        if (20.0 * log10(reference / FULL_SCALE) < MIN_FRAME_LEVEL_DBFS) return false
        val activeFloor = max(ACTIVE_ABS_FLOOR, reference * ACTIVE_REF_SHARE)
        val alpha = 1.0 - exp(-2.0 * Math.PI * LOWPASS_CUTOFF_HZ / sampleRateHz)
        var active = 0
        var lowTone = 0
        for (f in 0 until frames) {
            val level = levels[f]
            if (level <= 0.0 || level < activeFloor) continue
            active++
            val base = f * frame
            var sum = 0.0
            for (i in 0 until frame) sum += pcm[base + i].toInt()
            val mean = sum / frame
            var squares = 0.0
            var product = 0.0
            var lowpass = 0.0
            var lowSquares = 0.0
            var previous = 0.0
            for (i in 0 until frame) {
                val x = pcm[base + i].toInt() - mean
                squares += x * x
                if (i > 0) product += x * previous
                previous = x
                lowpass += alpha * (x - lowpass)
                lowSquares += lowpass * lowpass
            }
            if (squares <= 0.0) continue
            val lowShare = lowSquares / squares
            val r1 = product / squares
            if (lowShare >= LOW_BAND_MIN_SHARE && r1 >= PERIODIC_MIN_R1) lowTone++
        }
        if (active == 0) return false
        if (active.toLong() * frame * 1000L / sampleRateHz < MIN_ACTIVE_MS) return false
        // lowTone / active >= LOW_TONE_MIN_SHARE (0.85), compared in integers.
        if (lowTone * 100 >= active * 85) return false
        return true
    }

    /**
     * 90th percentile of the frames at or above [ACTIVE_ABS_FLOOR] only. Silent frames (exact zero or
     * below the absolute floor) are not candidates: with long internal pauses or trailing silence a
     * percentile over all frames would be zero and discard a sentence that does contain speech.
     * Returns 0 when there is no candidate frame at all.
     */
    private fun candidateReference(levels: DoubleArray): Double {
        var candidates = 0
        for (level in levels) if (level >= ACTIVE_ABS_FLOOR) candidates++
        if (candidates == 0) return 0.0
        val kept = DoubleArray(candidates)
        var at = 0
        for (level in levels) if (level >= ACTIVE_ABS_FLOOR) kept[at++] = level
        return percentile(kept, 0.90)
    }

    /** Nearest-rank percentile [q] (0..1) of [values]; sorts a copy, so the caller's array is untouched. */
    private fun percentile(values: DoubleArray, q: Double): Double {
        val sorted = values.copyOf()
        sorted.sort()
        val rank = kotlin.math.ceil(q * sorted.size).toInt().coerceIn(1, sorted.size)
        return sorted[rank - 1]
    }

    private const val FULL_SCALE = 32768.0
}
