package kr.kivilab.appbot.ui

/**
 * Worker-owned 20 ms frame boundary. A caller must provide a verified offline detector.
 * Neither this component nor an unreviewed decoder can make text keyboard-eligible.
 */
internal class BoundedOfflineUtterance(
    private val detector: Detector,
    private val decode: (ShortArray, Int) -> OfflineDictationPipeline.Observation,
    private val probe: ((ShortArray, Int) -> OfflineWhisperSession.LexicalProbe?)?,
    private val retainLeadingAudio: Boolean = false,
    private val onWeakCandidate: (() -> Unit)? = null,
    private val onProgress: ((DictationLiveProgress?) -> Unit)? = null,
    private val livePreview: LiveWordPreviewCadence? = null,
    private val liveStream: LiveWordStream? = null,
    /** Hand each finished sentence to the pipeline undecoded, so this thread keeps reading frames. */
    private val deferFinals: Boolean = false,
    /** Words that became readable only when the utterance ended; called before the final decode. */
    private val onLiveTail: ((OfflineDictationPipeline.Observation.Partial) -> Unit)? = null,
    /** A copy of the speech so far, for telling voices apart: while it is spoken and once when it ended. The receiver wipes it. */
    private val onVoice: ((pcm: ShortArray, ended: Boolean) -> Unit)? = null,
    /** Asked while the ending utterance is still the current one: who takes its words that are read too late for [onLiveTail]. */
    private val lateWords: (() -> (OfflineDictationPipeline.Observation.Partial) -> Unit)? = null,
    /** Experimental noise-token mask (PR #1454, synthetic-only evidence): null (the default) = off, no frame is skipped. */
    private val noiseMask: NoiseTokenMask? = null,
    /** Metric-only observer of each fresh Silero VAD probability (0..1). Never gates utterance, glyph or token collection. */
    private val onVadProbability: ((Float) -> Unit)? = null,
) : OfflineDictationPipeline.Recognizer {
    constructor(detector: Detector, decode: (ShortArray, Int) -> OfflineDictationPipeline.Observation) :
        this(detector, decode, null)
    interface Detector : AutoCloseable {
        fun speech(frame: ShortArray): Boolean
        /** A fresh native probability update only, not a repeated interpolated value. */
        val probabilityUpdate: Float? get() = null
        fun reset()
        override fun close() = reset()
    }

    private val frame = ShortArray(FRAME)
    private val utterance = ShortArray(FRAME * LIMIT)
    private val lead = ShortArray(if (retainLeadingAudio) FRAME * LEAD else 0)
    private var leadCount = 0
    private var leadNext = 0
    private var partial = 0
    private var frames = 0
    private var speech = 0
    private var quiet = 0
    private var weakStreak = 0
    private var idleQuietFrames = 0
    private var progress: DictationLiveProgress? = null
    private var balance: Float? = null
    private var streaming = false
    // True once this utterance's live stream has shown a word; until then the Whisper prefix stays the fallback.
    private var streamShown = false
    private val shorthand = if (onProgress != null) LiveAcousticShorthand() else null
    private val wordBeat = if (livePreview != null || onProgress != null) WordBeatBoundaryDetector() else null
    private val unclassified = if (onProgress != null) UnclassifiedAcousticWindow(::publishProgress) else null

    override val betweenUtterances get() = partial == 0 && frames == 0
    override val presentationIdleSettled get() = betweenUtterances && idleQuietFrames >= IDLE_SETTLE_FRAMES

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
            clearLead()
            weakStreak = 0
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

    override fun frameBalance(db: Float?) { balance = db }

    private fun endpoint(onProbe: ((ShortArray, Int, OfflineWhisperSession.LexicalProbe) -> Unit)?): OfflineDictationPipeline.Observation {
        val voiced = detector.speech(frame)
        if (voiced || frames != 0) idleQuietFrames = 0
        // Silero VAD probability is a metric only: it is recorded (onVadProbability) and may
        // mark a weak acoustic candidate, but it never admits, blocks or settles scene text or
        // token collection. The VAD boundary decision is detector.speech() alone.
        detector.probabilityUpdate?.let { probability ->
            try { onVadProbability?.invoke(probability) } catch (_: RuntimeException) {}
            if (probability >= .15f && probability < .5f) {
                if (weakStreak < 6) {
                    weakStreak++
                    if (weakStreak == 5) onWeakCandidate?.invoke()
                }
            } else weakStreak = 0
        }
        var leadWords: OfflineDictationPipeline.Observation.Partial? = null
        if (frames == 0) {
            if (!voiced) {
                unclassified?.offer(frame)
                // Count only complete observed VAD-negative frames, never waiting
                // time, missing capture, a decode gap, or unresolved acoustic evidence.
                idleQuietFrames = if (progress == null)
                    (idleQuietFrames + 1).coerceAtMost(IDLE_SETTLE_FRAMES) else 0
                // Retain only a short, worker-owned lead-in while every frame still reaches VAD.
                // Never treat a VAD-negative frame as verified speech or decode it on its own.
                if (retainLeadingAudio) {
                    frame.copyInto(lead, leadNext * FRAME)
                    leadNext = (leadNext + 1) % LEAD
                    leadCount = minOf(LEAD, leadCount + 1)
                }
                return OfflineDictationPipeline.Observation.None
            }
            unclassified?.clear()
            streaming = liveStream?.begin() == true
            streamShown = false
            if (retainLeadingAudio) {
                val oldest = (leadNext - leadCount + LEAD) % LEAD
                repeat(leadCount) { i ->
                    val at = ((oldest + i) % LEAD) * FRAME
                    lead.copyInto(utterance, frames++ * FRAME, at, at + FRAME)
                    if (streaming) leadWords = liveStream?.frame(utterance, (frames - 1) * FRAME, FRAME, null) ?: leadWords
                    // Existing lead audio is already copied into the utterance. Only
                    // the last <=100ms contributes to the display glyph, after VAD
                    // has actually accepted this first frame. No idle display.
                    if (i >= leadCount - 5) shorthand?.offer(lead, at, FRAME)
                }
                shorthand?.finishBlock()
                clearLead()
            }
        }
        frame.copyInto(utterance, frames++ * FRAME)
        val words = if (streaming) liveStream?.frame(utterance, (frames - 1) * FRAME, FRAME, balance) else null
        if (liveStream?.failed == true) streaming = false
        if (voiced) { speech++; quiet = 0 } else quiet++
        shorthand?.offer(frame)
        val wordBoundaryCue = wordBeat?.observe(frame, voiced) == true
        // A real acoustic candidate changes display segmentation, never endpoint
        // admission, even when optional live decoding is unavailable.
        if (wordBoundaryCue) shorthand?.markCandidateBoundary()
        if (quiet < END_SILENCE && frames < LIMIT) {
            // Only once per 100ms, plus the first buffered frame. This preserves
            // the existing presentation cadence even when the provisional glyph changes.
            if (progress == null || progress?.stage == DictationLiveProgress.Stage.UNCLASSIFIED || frames % 5 == 0)
                publishProgress(DictationLiveProgress.collecting(frames, shorthand?.snapshot().orEmpty(),
                    shorthand?.boundaries().orEmpty(), wordBeat?.estimatedSyllableFrames))
            if (voiced && (speech == LiveUtteranceSpeakers.FIRST_FRAMES || speech == LiveUtteranceSpeakers.SECOND_FRAMES))
                offerVoice(frames * FRAME, ended = false)
            // A stream that has shown no word yet leaves the Whisper prefix as its fallback, so the row is never blank.
            if (streaming && (words != null || leadWords != null)) streamShown = true
            if (streaming && streamShown) return words ?: leadWords ?: OfflineDictationPipeline.Observation.None
            if (livePreview == null) return OfflineDictationPipeline.Observation.None
            // Experimental noise-token mask (PR #1454): a frame that is not speech stays in the utterance for the
            // final decode, but does not trigger a live preview attempt.
            if (noiseMask != null && noiseMask.token(frame, 0, FRAME) != NoiseToken.SPEECH)
                return OfflineDictationPipeline.Observation.None
            return livePreview.observe(utterance, frames, speech, wordBoundaryCue)
        }
        return try {
            if (speech < MIN_SPEECH) return OfflineDictationPipeline.Observation.Discard
            val retained = (frames - (quiet - TAIL).coerceAtLeast(0)) * FRAME
            utterance.fill(0, retained, frames * FRAME)
            if (streaming) {
                val late = lateWords?.invoke()
                val tail = if (late == null) liveStream?.finish() else liveStream?.finish(late)
                (tail ?: words)?.let { onLiveTail?.invoke(it) }
            }
            publishProgress(DictationLiveProgress.decoding(retained, shorthand?.snapshot().orEmpty(),
                shorthand?.boundaries().orEmpty(), wordBeat?.estimatedSyllableFrames))
            if (speech >= LiveUtteranceSpeakers.FIRST_FRAMES) offerVoice(retained, ended = true)
            if (deferFinals) return OfflineDictationPipeline.Observation.PendingFinal(utterance.copyOf(retained),
                probe.takeIf { onProbe != null }, decode).also {
                // Read before clearUtterance() resets the live stream: this sentence's row words came from SenseVoice,
                // and only when the last read finished (a cut prefix with late words pending is never used for fusion).
                it.liveWindowWords = streaming && streamShown && liveStream?.wholeClipWindow == true &&
                    liveStream?.tailComplete == true
            }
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

    private fun publishProgress(next: DictationLiveProgress?) {
        if (progress == next) return
        progress = next
        // A display-only observer must not interrupt the recognizer or its PCM wipe.
        try { onProgress?.invoke(next) } catch (_: RuntimeException) {}
    }

    private fun offerVoice(samples: Int, ended: Boolean) {
        // Display only, like onProgress: it must not interrupt the recognizer.
        try { onVoice?.invoke(utterance.copyOf(samples), ended) } catch (_: RuntimeException) {}
    }

    private fun clearUtterance() {
        publishProgress(null)
        shorthand?.clear()
        unclassified?.clear()
        livePreview?.reset()
        liveStream?.reset()
        streaming = false
        streamShown = false
        wordBeat?.reset()
        utterance.fill(0)
        frames = 0
        speech = 0
        quiet = 0
    }

    private fun clearLead() {
        lead.fill(0); leadCount = 0; leadNext = 0
    }

    override fun reset() {
        frame.fill(0)
        partial = 0
        clearUtterance()
        clearLead()
        weakStreak = 0
        idleQuietFrames = 0
        detector.reset()
    }

    private companion object {
        const val FRAME = 320
        const val IDLE_SETTLE_FRAMES = 125 // 2.5 seconds of actual complete 20 ms quiet frames
        const val LEAD = 10 // at most 200 ms, kept only in volatile worker memory
        const val LIMIT = 900
        const val MIN_SPEECH = 5
        const val END_SILENCE = 32
        const val TAIL = 5
    }
}

/** Timing-only wrapper: one invocation per existing complete VAD frame, no
 * copied PCM or changed detector threshold/state/exception behaviour. */
internal class MeasuredVadDetector(
    private val detector: BoundedOfflineUtterance.Detector,
    private val measure: (() -> Boolean) -> Boolean,
) : BoundedOfflineUtterance.Detector by detector {
    override fun speech(frame: ShortArray): Boolean = measure { detector.speech(frame) }
}

/**
 * Experimental per-20 ms-frame noise-token vocabulary from the synthetic study PR #1454 (`experiments/audio-tokens-v2`).
 * Preview gating only: no token admits, drops or rewrites a sentence, its audio or its archive text.
 */
internal enum class NoiseToken { SPEECH, SILENCE, NOISE_WHITE, NOISE_PINK, WIND, CLIP, IMPULSE, HUM }

/**
 * Opt-in noise-token mask (PR #1454: synthetic-only evidence, no human-speech or phone measurement yet).
 * Left null (off, the shipped default) on [BoundedOfflineUtterance]; a frame passes only as [NoiseToken.SPEECH].
 */
internal fun interface NoiseTokenMask {
    /** Token of the complete 20 ms frame of [count] samples at [offset]; only [NoiseToken.SPEECH] lets a preview run. */
    fun token(frame: ShortArray, offset: Int, count: Int): NoiseToken
}
