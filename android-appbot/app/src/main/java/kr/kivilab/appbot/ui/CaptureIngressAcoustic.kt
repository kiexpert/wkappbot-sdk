package kr.kivilab.appbot.ui

/** Capture-side, unclassified display only. The first real nonquiet 20ms frame
 * can appear immediately; the existing complete 100ms measurement then replaces
 * it. No copied PCM, phoneme, speaker, VAD decision or utterance identity. */
internal class CaptureIngressAcoustic(private val publish: (DictationLiveProgress?) -> Unit) {
    private val first = LiveAcousticShorthand()
    private var awaitingActivity = true
    private val complete = UnclassifiedAcousticWindow { progress ->
        awaitingActivity = progress == null
        publish(progress)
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
        complete.offer(frame)
    }

    fun clear() {
        first.clear()
        complete.clear()
        awaitingActivity = true
    }
}
