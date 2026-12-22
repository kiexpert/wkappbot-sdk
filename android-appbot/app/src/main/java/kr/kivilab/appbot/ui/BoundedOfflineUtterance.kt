package kr.kivilab.appbot.ui

/**
 * Worker-owned 20 ms frame boundary. A caller must provide a verified offline detector.
 * Neither this component nor an unreviewed decoder can make text keyboard-eligible.
 */
internal class BoundedOfflineUtterance(
    private val detector: Detector,
    private val decode: (ShortArray, Int) -> OfflineDictationPipeline.Observation,
    private val probe: ((ShortArray, Int) -> OfflineWhisperSession.LexicalProbe?)?,
) : OfflineDictationPipeline.Recognizer {
    constructor(detector: Detector, decode: (ShortArray, Int) -> OfflineDictationPipeline.Observation) :
        this(detector, decode, null)
    interface Detector : AutoCloseable {
        fun speech(frame: ShortArray): Boolean
        fun reset()
        override fun close() = reset()
    }

    private val frame = ShortArray(FRAME)
    private val utterance = ShortArray(FRAME * LIMIT)
    private var partial = 0
    private var frames = 0
    private var speech = 0
    private var quiet = 0

    override val betweenUtterances get() = partial == 0 && frames == 0

    override fun acceptPcm16(pcm: ShortArray, length: Int): OfflineDictationPipeline.Observation =
        acceptPcm16(pcm, length, null)

    override fun acceptPcm16(pcm: ShortArray, length: Int,
        onProbe: ((ShortArray, Int, OfflineWhisperSession.LexicalProbe) -> Unit)?,
    ): OfflineDictationPipeline.Observation {
        require(length in 0..minOf(FRAME, pcm.size))
        val take = minOf(FRAME - partial, length)
        pcm.copyInto(frame, partial, 0, take)
        partial += take
        if (partial < FRAME) return OfflineDictationPipeline.Observation.None
        val result = try {
            endpoint(onProbe)
        } catch (failure: RuntimeException) {
            clearUtterance()
            detector.reset()
            throw failure
        } finally {
            frame.fill(0)
            partial = 0
        }
        if (take < length) pcm.copyInto(frame, 0, take, length)
        partial = length - take
        return result
    }

    private fun endpoint(onProbe: ((ShortArray, Int, OfflineWhisperSession.LexicalProbe) -> Unit)?): OfflineDictationPipeline.Observation {
        val voiced = detector.speech(frame)
        if (!voiced && frames == 0) return OfflineDictationPipeline.Observation.None
        frame.copyInto(utterance, frames++ * FRAME)
        if (voiced) { speech++; quiet = 0 } else quiet++
        if (quiet < END_SILENCE && frames < LIMIT) return OfflineDictationPipeline.Observation.None
        return try {
            if (speech < MIN_SPEECH) return OfflineDictationPipeline.Observation.Discard
            val retained = (frames - (quiet - TAIL).coerceAtLeast(0)) * FRAME
            utterance.fill(0, retained, frames * FRAME)
            if (probe != null && onProbe != null) {
                // One ASR call, not baseline followed by a second confidence decode.
                val result = probe.invoke(utterance, retained) ?: return OfflineDictationPipeline.Observation.Discard
                onProbe(utterance, retained, result)
                return OfflineDictationPipeline.Observation.None
            }
            when (val result = decode(utterance, retained)) {
                is OfflineDictationPipeline.Observation.Endpoint ->
                    if (result.evidence == OfflineDictationResults.Evidence.CONFIRMED_CAPTION)
                        result.copy(evidence = OfflineDictationResults.Evidence.CONFIRMED_REVIEW) else result
                else -> result
            }
        } finally {
            clearUtterance()
        }
    }

    private fun clearUtterance() {
        utterance.fill(0)
        frames = 0
        speech = 0
        quiet = 0
    }

    override fun reset() {
        frame.fill(0)
        partial = 0
        clearUtterance()
        detector.reset()
    }

    private companion object {
        const val FRAME = 320
        const val LIMIT = 900
        const val MIN_SPEECH = 5
        const val END_SILENCE = 32
        const val TAIL = 5
    }
}
