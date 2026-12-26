package kr.kivilab.appbot.ui

/**
 * Optional same-worker preview of the *current* VAD utterance.
 * No extra decoder, PCM copies, text predictions, archive, or IME admission.
 * The producer keeps capturing during a preview; a growing queue makes the
 * next preview ineligible. The native deadline is cooperative, not a hard RT guarantee.
 */
internal class LiveWordPreviewCadence(
    private val decode: (ShortArray, Int) -> String?,
    private val canAttempt: () -> Boolean,
    private val nowNanos: () -> Long = System::nanoTime,
) {
    private var nextFrame = FIRST_FRAME
    private var nextBoundaryFrame = FIRST_BOUNDARY_FRAME
    private var lastText: String? = null

    fun observe(pcm: ShortArray, frames: Int, voicedFrames: Int, boundaryCue: Boolean = false): OfflineDictationPipeline.Observation {
        val regular = frames >= nextFrame && voicedFrames >= MIN_VOICE
        val boundary = boundaryCue && frames >= nextBoundaryFrame && voicedFrames >= MIN_BOUNDARY_VOICE
        if ((!regular && !boundary) || !canAttempt())
            return OfflineDictationPipeline.Observation.None
        val start = nowNanos()
        // Only the live borrowed prefix; unreached buffer tail stays excluded.
        val text = try { decode(pcm, frames * FRAME) }
            catch (_: RuntimeException) { null }
        val spent = (nowNanos() - start).coerceAtLeast(0L)
        // Keep optional cost below about one quarter of the next fresh audio interval.
        val adaptiveFrames = ((spent / 5_000_000L) + 1L).coerceAtMost(MAX_INTERVAL.toLong()).toInt()
        nextFrame = frames + maxOf(if (text == null) RETRY_INTERVAL else BASE_INTERVAL, adaptiveFrames)
        nextBoundaryFrame = frames + maxOf(if (text == null) RETRY_INTERVAL else BOUNDARY_INTERVAL, adaptiveFrames)
        if (text.isNullOrBlank() || text == lastText) return OfflineDictationPipeline.Observation.None
        lastText = text
        return OfflineDictationPipeline.Observation.Partial(text)
    }

    fun reset() {
        nextFrame = FIRST_FRAME
        nextBoundaryFrame = FIRST_BOUNDARY_FRAME
        lastText = null
    }

    private companion object {
        const val FRAME = 320
        const val FIRST_FRAME = 140 // 2.8s: initial host probe produced useful prefix here; shorter probes timed out
        const val MIN_VOICE = 30
        const val FIRST_BOUNDARY_FRAME = 120
        const val MIN_BOUNDARY_VOICE = 20
        const val BOUNDARY_INTERVAL = 50 // advisory boundary can advance a real decode by up to 600ms
        const val BASE_INTERVAL = 80 // 1.6s fresh audio, not UI animation
        const val RETRY_INTERVAL = 125 // 2.5s after a timeout/no text
        const val MAX_INTERVAL = 900
    }
}
