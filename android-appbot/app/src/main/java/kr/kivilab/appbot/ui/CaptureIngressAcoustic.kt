package kr.kivilab.appbot.ui

/** Capture-side, unclassified display only. The first real nonquiet 20ms frame
 * can appear immediately; the existing complete 100ms measurement then replaces
 * it. No copied PCM, phoneme, speaker, VAD decision or utterance identity. */
internal class CaptureIngressAcoustic(private val publish: (DictationLiveProgress?) -> Unit) {
    private val first = LiveAcousticShorthand()
    private var awaitingActivity = true
    private val weak = WeakInputObservation()
    private var weakRise = false
    private val complete = UnclassifiedAcousticWindow { progress ->
        awaitingActivity = progress == null
        publish(progress ?: if (weakRise) DictationLiveProgress.weakInput() else null)
    }

    fun offer(frame: ShortArray) {
        if (awaitingActivity) {
            first.offer(frame)
            val glyph = first.snapshot().single()
            first.clear()
            if (glyph != '·') {
                awaitingActivity = false
                publish(DictationLiveProgress.unclassified(glyph.toString()))
            }
        }
        weakRise = weak.offer(frame) ?: false
        complete.offer(frame)
    }

    fun clear() {
        first.clear()
        complete.clear()
        weak.clear()
        weakRise = false
        awaitingActivity = true
    }
}

/** Raw-input visibility only, never a speech/whisper test. Observe the previous
 * second's quietest complete 100ms mean; keep just ten numeric measurements.
 * Constant weak noise settles; energy rises (including noise pulses) remain
 * observable. Existing strong glyphs always take priority. No extra PCM held. */
internal class WeakInputObservation {
    private val history = ArrayDeque<Long>(10)
    private var absolute = 0L
    private var samples = 0
    private var frames = 0

    fun offer(frame: ShortArray): Boolean? {
        for (sample in frame) absolute += kotlin.math.abs(sample.toInt())
        samples += frame.size
        if (++frames < 5) return null
        val mean = if (samples == 0) 0L else absolute / samples
        val quiet = history.minOrNull() ?: 0L
        val rise = mean < 32L && mean >= maxOf(8L, 2L * quiet + 2L)
        if (history.size == 10) history.removeFirst()
        history.addLast(mean)
        absolute = 0; samples = 0; frames = 0
        return rise
    }

    fun clear() {
        history.clear()
        absolute = 0; samples = 0; frames = 0
    }
}
