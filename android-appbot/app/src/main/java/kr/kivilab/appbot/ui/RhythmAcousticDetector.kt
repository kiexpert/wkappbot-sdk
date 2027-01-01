package kr.kivilab.appbot.ui

/**
 * Shipped utterance boundary for dictation: the WkHush frame's own physical amplitude rhythm.
 *
 * It never asks Silero whether a frame is speech. An optional [metric] detector (Silero VAD) is
 * polled only for its fresh probability — recorded as a metric, null when unavailable or
 * failing — and its boolean answer is deliberately discarded. A missing/corrupt model, a
 * native open failure, or Silero output that is all-negative or all-positive therefore leaves
 * the boundary, the live acoustic glyph and every authorized PCM frame feeding the native
 * wkhush token tracker identical.
 */
internal class RhythmAcousticDetector(
    metric: BoundedOfflineUtterance.Detector? = null,
) : BoundedOfflineUtterance.Detector {
    private var metric: BoundedOfflineUtterance.Detector? = metric
    private var freshProbability: Float? = null
    private var quietFrames = 0
    private var active = false

    /** Fresh Silero score (0..1) when that optional metric is available; null otherwise. Never gates frames. */
    override val probabilityUpdate: Float? get() = freshProbability

    override fun speech(frame: ShortArray): Boolean {
        freshProbability = null
        if (frame.isNotEmpty()) pollMetric(frame)
        var absolute = 0L
        for (sample in frame) {
            val value = sample.toInt()
            absolute += if (value < 0) -value else value
        }
        val mean = if (frame.isEmpty()) 0L else absolute / frame.size
        if (mean >= ACTIVE_MEAN) {
            active = true
            quietFrames = 0
            return true
        }
        if (!active) return false
        quietFrames++
        if (quietFrames > HANGOVER_FRAMES) {
            active = false
            return false
        }
        return true
    }

    private fun pollMetric(frame: ShortArray) {
        val current = metric ?: return
        try {
            // Boolean is Silero's own VAD answer and is ignored on purpose; only the score is kept.
            current.speech(frame)
            freshProbability = current.probabilityUpdate
        } catch (_: RuntimeException) {
            dropMetric()
        } catch (_: LinkageError) {
            dropMetric()
        }
    }

    private fun dropMetric() {
        freshProbability = null
        metric = null
    }

    override fun reset() {
        quietFrames = 0
        active = false
        freshProbability = null
        val current = metric ?: return
        try {
            current.reset()
        } catch (_: RuntimeException) {
            dropMetric()
        } catch (_: LinkageError) {
            dropMetric()
        }
    }

    override fun close() {
        quietFrames = 0
        active = false
        freshProbability = null
        val current = metric ?: return
        metric = null
        try {
            current.close()
        } catch (_: RuntimeException) {
            // An optional metric's close failure never affects capture or the token tracker.
        } catch (_: LinkageError) {
        }
    }

    private companion object {
        /** Physical activity boundary: mean |sample| >= 128 (frames 32..127 stay idle acoustic glyph only). */
        const val ACTIVE_MEAN = 128L
        /** Two 20 ms frames of physical hangover across a dip inside one syllable. */
        const val HANGOVER_FRAMES = 2
    }
}
